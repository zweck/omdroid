#!/usr/bin/env python3
"""Preservation checks for the existing-guest migration plan."""
import importlib.util
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import tarfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]
spec = importlib.util.spec_from_file_location('update_plan', ROOT / 'rootfs/guest-update/plan.py')
plan = importlib.util.module_from_spec(spec)
spec.loader.exec_module(plan)
sys.path.insert(0, str(ROOT / 'rootfs/guest-update'))
spec = importlib.util.spec_from_file_location('staged_upgrade', ROOT / 'rootfs/guest-update/upgrade.py')
upgrade = importlib.util.module_from_spec(spec)
spec.loader.exec_module(upgrade)
SERVERS = {name: 'https://example.invalid/' + name for name in ['omarchy', 'core', 'extra']}


class PlanTest(unittest.TestCase):
    def test_progress_replaces_a_complete_record_without_signalling_success(self):
        with tempfile.TemporaryDirectory() as directory:
            state = Path(directory)
            progress = state / 'progress.properties'
            upgrade.report_progress(state, 'downloading')
            with progress.open() as previous:
                upgrade.report_progress(state, 'installing')
                self.assertEqual('format=1\nstage=downloading\n', previous.read())
            self.assertEqual('format=1\nstage=installing\n', progress.read_text())
            self.assertEqual(['progress.properties'], sorted(p.name for p in state.iterdir()))
            with self.assertRaises(ValueError):
                upgrade.report_progress(state, 'complete')
            self.assertEqual('format=1\nstage=installing\n', progress.read_text())

    def test_user_protected_providers_are_retained_and_other_packages_are_not_replacements(self):
        installed = {'jack2', 'noto-fonts-cjk', 'user-app'}
        targets = {'pipewire-jack', 'noto-fonts-cjk-vf', 'new-app'}
        self.assertEqual({'replace': {'noto-fonts-cjk': 'noto-fonts-cjk-vf'},
                          'retain': {'jack2': 'pipewire-jack'}},
                         plan.provider_replacements(installed, targets, {'jack2'}))
        self.assertEqual({'replace': {}, 'retain': {}},
                         plan.provider_replacements(installed, {'new-app'}, set()))

    def test_package_target_changes_without_a_graphics_change(self):
        before = {'packages': [{'name': 'qt6-base', 'version': '6.11.2'}]}
        after = {'packages': [{'name': 'qt6-base', 'version': '6.12.1'}]}
        self.assertNotEqual(plan.runtime_target_id(before, '20261130-4', 'a' * 64),
                            plan.runtime_target_id(after, '20261130-4', 'a' * 64))

    def test_graphics_accepts_only_unchanged_directory_modes_and_checks_contents(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory) / 'root'
            (root / 'usr/lib').mkdir(parents=True)
            (root / 'usr').chmod(0o700)
            library = root / 'usr/lib/example.so'
            library.write_bytes(b'version-one')
            (root / 'usr/lib/alias.so').symlink_to('example.so')
            package = Path(directory) / 'graphics.tar.gz'
            def package_mode(member):
                if member.isdir():
                    member.mode = 0o755
                return member
            with tarfile.open(package, 'w:gz') as archive:
                for name in ['usr', 'usr/lib', 'usr/lib/example.so', 'usr/lib/alias.so']:
                    archive.add(root / name, arcname=name, recursive=False, filter=package_mode)
            before = upgrade.graphics_directory_modes(package, root)
            result = subprocess.CompletedProcess([], 1,
                stdout='omdroid-graphics-runtime: 4 total files, 1 altered files\n',
                stderr='warning: omdroid-graphics-runtime: /usr (Permissions mismatch)\n')
            with patch.object(upgrade, 'run', return_value=result):
                checked = upgrade.validate_graphics(package, before, root)
                self.assertEqual({'/usr': 0o700}, checked['inherited_directory_modes'])
                original_time = library.stat().st_mtime
                library.write_bytes(b'version-two')  # Same size; Qkk metadata alone cannot establish content identity.
                os.utime(library, (original_time, original_time))
                with self.assertRaisesRegex(ValueError, 'content mismatch'):
                    upgrade.validate_graphics(package, before, root)
                library.write_bytes(b'version-one')
                (root / 'usr').chmod(0o777)
                with self.assertRaisesRegex(ValueError, 'inherited directory mode'):
                    upgrade.validate_graphics(package, before, root)

    def test_same_graphics_version_is_reinstalled_with_the_signed_transaction_config(self):
        command = ['pacman', '--config', '/frozen/pacman.conf', '--cachedir', '/verified/packages']
        with patch.object(upgrade, 'run') as run:
            upgrade.refresh_unchanged_graphics(command, '20261202-2', '20261202-2')
            run.assert_called_once_with(command + ['-S', '--noconfirm', '--', 'omdroid-graphics-runtime'])

    def test_graphics_refresh_does_not_install_missing_changed_or_newer_versions(self):
        for installed in [None, '20261202-1', '20261203-1']:
            with self.subTest(installed=installed), patch.object(upgrade, 'run') as run:
                upgrade.refresh_unchanged_graphics(['pacman'], installed, '20261202-2')
                run.assert_not_called()

    def test_graphics_never_waives_file_mode_or_unknown_integrity_failures(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'usr').mkdir()
            (root / 'usr/program').write_text('binary')
            for stderr in [
                'warning: omdroid-graphics-runtime: /usr/program (Permissions mismatch)\n',
                'warning: omdroid-graphics-runtime: /usr/program (Size mismatch)\n',
            ]:
                result = subprocess.CompletedProcess([], 1,
                    stdout='omdroid-graphics-runtime: 1 total files, 1 altered files\n', stderr=stderr)
                with patch.object(upgrade, 'run', return_value=result), self.assertRaises(ValueError):
                    upgrade.validate_graphics(root / 'unused-package', {}, root)

    def test_user_repositories_priority_pins_and_mirror_fallbacks_survive(self):
        original = '''# My settings
[options]
HoldPkg = pacman glibc
IgnorePkg = user-pinned-app
NoUpgrade = etc/custom.conf
[my-packages]
Server = https://private.example.invalid/packages
SigLevel = Optional
[core]
Include = /etc/pacman.d/my-mirrors
[extra]
Include = /etc/pacman.d/my-mirrors
[alarm]
Include = /etc/pacman.d/mirrorlist
'''
        merged = plan.merge_repositories(original, SERVERS)
        for value in ['IgnorePkg = user-pinned-app', 'NoUpgrade = etc/custom.conf',
                      'https://private.example.invalid/packages', '[alarm]',
                      'Include = /etc/pacman.d/my-mirrors', 'SigLevel = Optional']:
            self.assertIn(value, merged)
        self.assertLess(merged.index('[my-packages]'), merged.index('[omarchy]'))
        self.assertLess(merged.index('[omarchy]'), merged.index('[core]'))
        self.assertEqual(merged, plan.merge_repositories(merged, SERVERS))
        temporary = plan.merge_repositories(original, SERVERS, transaction=True)
        self.assertNotIn('SigLevel = Optional', temporary)
        self.assertIn('IgnorePkg = user-pinned-app', temporary)
        self.assertEqual(temporary, plan.merge_repositories(temporary, SERVERS, transaction=True))

    def test_custom_database_path_requires_its_own_plan(self):
        with self.assertRaisesRegex(ValueError, 'Custom DBPath'):
            plan.merge_repositories('[options]\nDBPath = /home/custom-db\n', SERVERS, transaction=True)

    def test_ambiguous_repository_config_is_rejected(self):
        for original in ['[core]\nServer = x\n', '[options]\n[core]\n[core]\n']:
            with self.assertRaises(ValueError):
                plan.merge_repositories(original, SERVERS)

    def test_installed_dependents_keep_nautilus_even_for_extensions(self):
        for dependent in ['xdg-desktop-portal-gnome', 'nautilus-open-any-terminal', 'my-file-workflow']:
            result = plan.choose_file_manager('nautilus', ['nautilus', dependent])
            self.assertEqual('nautilus', result['manager'])
            self.assertEqual([], result['remove'])
            self.assertIn(dependent, result['retain'])

    def test_only_an_unneeded_file_manager_is_removed(self):
        self.assertEqual(['nautilus-typeahead'], plan.choose_file_manager('nautilus-typeahead', ['nautilus-typeahead'])['remove'])
        self.assertEqual('folio', plan.choose_file_manager(None, [])['manager'])
        with self.assertRaises(ValueError):
            plan.choose_file_manager('nautilus', [])

    def test_explicit_upgrade_cannot_override_user_version_pin(self):
        def option(command, **kwargs):
            value = 'qt6-*\n' if command[-1] == 'IgnorePkg' else ''
            return subprocess.CompletedProcess(command, 0, stdout=value)
        with patch.object(upgrade, 'run', side_effect=option):
            with self.assertRaisesRegex(ValueError, 'User package pins.*qt6-base'):
                upgrade.protected_targets(Path('/config'), Path('/inputs'),
                    {'qt6-base': '6.12.1'}, {'qt6-base': '6.11.2'})
            self.assertEqual({'qt6-base'}, upgrade.protected_targets(Path('/config'), Path('/inputs'),
                {'qt6-base': '6.12.1'}, {'qt6-base': '6.12.1'}))

    def test_database_replacement_preserves_but_does_not_reuse_old_signature(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            sync, state = root / 'sync', root / 'state'
            sync.mkdir()
            state.mkdir()
            (sync / 'core.db').write_bytes(b'old database')
            (sync / 'core.db.sig').write_bytes(b'old signature')
            source = root / 'new.db'
            source.write_bytes(b'new verified database')
            upgrade.replace_database(sync, state, source, 'core')
            self.assertEqual(b'new verified database', (sync / 'core.db').read_bytes())
            self.assertFalse((sync / 'core.db.sig').exists())
            self.assertEqual(b'old signature', (state / 'core.db.sig.before').read_bytes())
            self.assertEqual(b'old database', (state / 'core.db.before').read_bytes())

    def test_metapackage_without_files_does_not_break_ownership_scan(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / 'base-3-3').mkdir()
            (root / 'base-3-3/files').write_text('')
            (root / 'bash-5.3-1').mkdir()
            (root / 'bash-5.3-1/files').write_text('%FILES%\nusr/\nusr/bin/bash\n\n')
            self.assertEqual({'usr/', 'usr/bin/bash'}, upgrade.package_owners(root))

    def test_only_verified_unowned_legacy_payload_is_retired(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            file = root / 'old.so'
            file.write_bytes(b'known old library')
            legacy = {'retired_unowned_files': {'old.so': upgrade.digest(file)}}
            with patch.object(upgrade, 'digest', wraps=upgrade.digest), patch('builtins.print'):
                moved = []
                upgrade.retire_legacy_files(root, legacy, {'old.so'}, moved.append)
                self.assertEqual([], moved)
                upgrade.retire_legacy_files(root, legacy, set(), moved.append)
                self.assertEqual(['old.so'], moved)
                file.write_bytes(b'user customized library')
                with self.assertRaisesRegex(ValueError, 'Customized legacy runtime'):
                    upgrade.retire_legacy_files(root, legacy, set(), moved.append)
                self.assertEqual(b'user customized library', file.read_bytes())

    def test_missing_default_cache_does_not_block_downloads(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            staging, existing = root / 'new-cache', root / 'user-cache'
            staging.mkdir()
            existing.mkdir()
            value = str(root / 'omitted-image-cache') + '\n' + str(existing) + '\n'
            with patch.object(upgrade, 'run', return_value=subprocess.CompletedProcess([], 0, stdout=value)):
                self.assertEqual([str(staging), str(existing)], upgrade.package_caches(root / 'config', staging))

    @unittest.skipUnless(shutil.which('pacman-conf'), 'requires the real pacman config parser')
    def test_included_config_cannot_weaken_package_signature_policy(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            override = root / 'mirror.conf'
            override.write_text('SigLevel = Optional TrustAll\nServer = https://example.invalid\n')
            config = root / 'pacman.conf'
            config.write_text(plan.merge_repositories(
                '[options]\nArchitecture = aarch64\n[core]\nInclude = ' + str(override) + '\n',
                SERVERS, transaction=True))
            with self.assertRaisesRegex(ValueError, 'signature policy was overridden: core'):
                upgrade.check_signature_policy(config)
            override.write_text('Server = https://example.invalid\n')
            upgrade.check_signature_policy(config)


if __name__ == '__main__':
    unittest.main()
