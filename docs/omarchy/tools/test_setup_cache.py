#!/usr/bin/env python3
"""Exercise cached setup against a disposable guest, never the host desktop."""
import json
import os
from pathlib import Path
import shutil
import runpy
import subprocess
import tempfile
import unittest

SOURCE = Path(__file__).resolve().parents[3] / "rootfs/overlay/etc/phoshdroid"


class SetupCacheTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.home = self.root / "home/omarchy"
        self.directory = self.root / "etc/phoshdroid/complete"
        shutil.copytree(SOURCE / "complete", self.directory)
        shutil.copy(SOURCE / "omdroid-ui.sh", self.directory.parent)
        self.binary = self.root / "bin"
        self.usrbin = self.root / "usrbin"
        self.omarchy = self.root / "usr/share/omarchy"
        for path in (self.binary, self.usrbin, self.omarchy / "bin", self.home / ".config/hypr",
                     self.home / ".config/omarchy", self.home / ".config/omdroid"):
            path.mkdir(parents=True, exist_ok=True)
        (self.omarchy / "omdroid-platform").write_text("pinned-1")
        # Also let this suite run independently of the pinned-desktop PR: older
        # helpers still adapt these source files before recognizing that marker.
        replacements = runpy.run_path(str(self.directory / "agents-override.py"))["REPLACEMENTS"]
        for name, pairs in replacements.items():
            target = self.omarchy / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text("\n".join(original for original, _ in pairs) + "\n")
        (self.home / ".config/hypr/looknfeel.lua").write_text("-- user content\n")
        (self.home / ".config/omarchy/shell.json").write_text('{"bar":{"id":"omarchy.bar"}}\n')
        (self.home / ".config/omdroid/ui").write_text("desktop\n")
        self.env = dict(os.environ, HOME=str(self.home), XDG_CONFIG_HOME=str(self.home / ".config"),
                        OMDROID_COMPLETE_DIR=str(self.directory), OMDROID_COMPLETE_BIN=str(self.binary),
                        OMDROID_COMPLETE_USRBIN=str(self.usrbin), OMDROID_COMPLETE_OMARCHY_BIN=str(self.omarchy / "bin"),
                        OMDROID_COMPLETE_REAL_XTE=str(self.root / "real-terminal"),
                        OMDROID_COMPLETE_NVIM="omdroid-test-missing-nvim", OMDROID_COMPLETE_NANO="bash",
                        OMDROID_COMPLETE_LOG=str(self.root / "setup.log"))

    def tearDown(self):
        self.temp.cleanup()

    def run_setup(self, kind="complete", args=(), **env):
        script = self.directory / "setup.sh" if kind == "complete" else self.directory.parent / "omdroid-ui.sh"
        if kind == "ui":
            env["OMDROID_ROOT"] = str(self.root)
        command = ["bash", str(script), *args] if kind == "ui" else ["python3", str(self.directory / "setup-cache.py"), kind, str(script)]
        return subprocess.run(command,
                              env=dict(self.env, **env), text=True, capture_output=True, timeout=15)

    def test_unchanged_setup_is_reused_and_same_size_user_edit_invalidates(self):
        self.assertEqual(0, self.run_setup().returncode)
        self.assertIn("setup: complete unchanged", self.run_setup().stdout)
        target = self.home / ".config/hypr/looknfeel.lua"
        previous = target.stat()
        target.write_text(target.read_text().replace("user content", "edit content"))
        os.utime(target, ns=(previous.st_atime_ns, previous.st_mtime_ns))
        result = self.run_setup()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertNotIn("setup: complete unchanged", result.stdout)
        self.assertIn("edit content", target.read_text())
        self.assertIn("setup: complete unchanged", self.run_setup().stdout)

    def test_missing_managed_file_and_replaced_link_are_repaired(self):
        self.run_setup()
        menu = self.home / ".config/omarchy/extensions/omarchy-menu.jsonc"
        menu.unlink()
        link = self.binary / "omarchy-system-lock"
        link.unlink()
        link.symlink_to("/different-target")
        result = self.run_setup()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(menu.is_file())
        self.assertEqual(str(self.directory / "bin/omarchy-system-lock"), os.readlink(link))

    def test_curated_installer_adoption_preserves_customizations_and_restores_upstream(self):
        link = self.binary / "omarchy-pkg-add-curated"
        ours = self.directory / "bin/omarchy-pkg-add-curated"
        upstream = self.omarchy / "bin/omarchy-pkg-add-curated"
        upstream.write_text("#!/bin/sh\nexit 0\n")
        self.assertEqual(0, self.run_setup().returncode)
        self.assertEqual(str(ours), os.readlink(link))
        self.assertIn("setup: complete unchanged", self.run_setup().stdout)
        link.unlink()
        self.assertEqual(0, self.run_setup().returncode)
        self.assertEqual(str(ours), os.readlink(link))
        link.unlink()
        link.write_text("custom launcher\n")
        self.assertEqual(0, self.run_setup().returncode)
        self.assertEqual("custom launcher\n", link.read_text())
        link.unlink()
        link.symlink_to("/custom/launcher")
        self.assertEqual(0, self.run_setup().returncode)
        self.assertEqual("/custom/launcher", os.readlink(link))
        link.unlink()
        link.symlink_to(upstream)
        self.assertEqual(0, self.run_setup().returncode)
        self.assertEqual(str(ours), os.readlink(link))
        self.assertEqual(0, self.run_setup(OMDROID_COMPLETE="0").returncode)
        self.assertEqual(str(upstream), os.readlink(link))

    def test_settings_payload_and_helper_changes_invalidate(self):
        self.run_setup()
        result = self.run_setup(OMDROID_COMPLETE_BANNERS="0")
        self.assertNotIn("setup: complete unchanged", result.stdout)
        self.assertNotIn("omdroid complete >>>", (self.home / ".config/hypr/looknfeel.lua").read_text())
        self.run_setup()
        (self.omarchy / "omdroid-platform").write_text("pinned-2")
        self.assertNotIn("setup: complete unchanged", self.run_setup().stdout)
        helper = self.directory / "omdroid-menu-ext.py"
        helper.write_text(helper.read_text() + "\n# new helper revision\n")
        self.assertNotIn("setup: complete unchanged", self.run_setup().stdout)

    def test_new_terminal_and_symlinked_config_edit_invalidate(self):
        self.run_setup()
        terminal = self.root / "real-terminal"
        terminal.write_text("#!/bin/sh\n")
        terminal.chmod(0o755)
        self.assertNotIn("setup: complete unchanged", self.run_setup().stdout)
        self.assertFalse((self.binary / "xdg-terminal-exec").is_symlink())
        look = self.home / ".config/hypr/looknfeel.lua"
        actual = self.root / "custom-look.lua"
        look.rename(actual)
        look.symlink_to(actual)
        self.run_setup()
        actual.write_text(actual.read_text().replace("user content", "edit content"))
        self.assertNotIn("setup: complete unchanged", self.run_setup().stdout)

    def test_failed_setup_is_retried_and_corrupt_cache_is_ignored(self):
        helper = self.directory / "omdroid-menu-ext.py"
        helper.write_text("raise RuntimeError('fixture failure')\n")
        for _ in range(2):
            result = self.run_setup()
            self.assertNotEqual(0, result.returncode)
            self.assertNotIn("setup: complete unchanged", result.stdout)
        shutil.copy(SOURCE / "complete/omdroid-menu-ext.py", helper)
        self.assertEqual(0, self.run_setup().returncode)
        (self.home / ".local/state/omdroid/setup-complete.sha256").write_text("broken\n")
        self.assertNotIn("setup: complete unchanged", self.run_setup().stdout)

    def test_desktop_ui_noop_preserves_user_edits_and_mode_changes(self):
        self.assertEqual(0, self.run_setup("ui").returncode)
        config = self.home / ".config/omarchy/shell.json"
        config.write_text('{"bar":{"id":"custom.bar"}}\n')
        look = self.home / ".config/hypr/looknfeel.lua"
        before = (config.stat().st_mtime_ns, look.stat().st_mtime_ns)
        self.assertEqual(0, self.run_setup("ui").returncode)
        self.assertEqual(before, (config.stat().st_mtime_ns, look.stat().st_mtime_ns))
        self.assertIn("custom.bar", config.read_text())
        (self.home / ".config/omdroid/ui-pin").write_text("mobile")
        self.assertEqual(0, self.run_setup("ui").returncode)
        self.assertIn("omamobile.bar", config.read_text())
        (self.home / ".config/omdroid/ui-pin").write_text("desktop")
        self.assertEqual(0, self.run_setup("ui").returncode)
        self.assertIn("custom.bar", config.read_text())

    def test_escaped_mobile_id_is_removed_in_desktop_mode(self):
        config = self.home / ".config/omarchy/shell.json"
        config.write_text(r'{"bar":{"id":"oma\u006dobile.bar"}}')
        self.assertEqual(0, self.run_setup("ui").returncode)
        self.assertNotIn("bar", config.read_text())

    def test_mobile_ui_and_complete_setup_converge_without_reordering_blocks(self):
        (self.home / ".config/omdroid/ui-pin").write_text("mobile")
        self.assertEqual(0, self.run_setup("ui").returncode)
        self.assertEqual(0, self.run_setup().returncode)
        look = self.home / ".config/hypr/looknfeel.lua"
        before = look.read_bytes()
        modified = look.stat().st_mtime_ns
        for _ in range(2):
            self.assertEqual(0, self.run_setup("ui").returncode)
            self.assertEqual(before, look.read_bytes())
            self.assertEqual(modified, look.stat().st_mtime_ns)
            self.assertIn("setup: complete unchanged", self.run_setup().stdout)

    def test_mobile_reapply_preserves_user_rules_after_the_managed_blocks(self):
        (self.home / ".config/omdroid/ui-pin").write_text("mobile")
        self.run_setup("ui")
        self.run_setup()
        look = self.home / ".config/hypr/looknfeel.lua"
        user_rule = "-- user override\nhl.config({ general = { gaps_out = 8 } })\n"
        look.write_text(look.read_text() + user_rule)
        before = look.read_bytes()
        self.run_setup("ui")
        self.assertEqual(before, look.read_bytes())
        result = self.run_setup()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertNotIn("setup: complete unchanged", result.stdout)
        self.assertIn(user_rule, look.read_text())
        self.run_setup("ui")
        self.assertIn("setup: complete unchanged", self.run_setup().stdout)
        (self.home / ".config/omdroid/ui-pin").write_text("desktop")
        self.run_setup("ui")
        self.assertNotIn("omdroid mobile ui", look.read_text())
        self.assertIn("omdroid complete", look.read_text())
        self.assertIn(user_rule, look.read_text())

    def test_mobile_animation_change_updates_block_in_place_then_reuses_setup(self):
        (self.home / ".config/omdroid/ui-pin").write_text("mobile")
        self.run_setup("ui")
        self.run_setup()
        look = self.home / ".config/hypr/looknfeel.lua"
        suffix = look.read_text().split("-- <<< omdroid mobile ui <<<", 1)[1]
        self.run_setup("ui", OMDROID_ANIMATIONS="1")
        self.assertNotIn("animations = { enabled = false }", look.read_text())
        self.assertTrue(look.read_text().endswith(suffix))
        result = self.run_setup(OMDROID_ANIMATIONS="1")
        self.assertNotIn("setup: complete unchanged", result.stdout)
        self.run_setup("ui", OMDROID_ANIMATIONS="1")
        self.assertIn("setup: complete unchanged", self.run_setup(OMDROID_ANIMATIONS="1").stdout)
    def test_miss_diagnostics_name_culprit_and_bound_entries(self):
        self.assertEqual(0, self.run_setup().returncode)
        cache = self.home / ".local/state/omdroid/setup-complete.sha256"
        payload = json.loads(cache.read_text())
        self.assertEqual(2, payload["version"])
        self.assertEqual(64, len(payload["digest"]))
        self.assertEqual(5, len(payload["snapshot"]))

        target = self.home / ".config/hypr/looknfeel.lua"
        target.write_text(target.read_text().replace("user content", "diag content"))
        result = self.run_setup()
        self.assertEqual(0, result.returncode, result.stderr)
        miss_lines = [line for line in result.stdout.splitlines() if line.startswith("setup: complete miss:")]
        self.assertEqual(1, len(miss_lines), result.stdout)
        self.assertIn("looknfeel.lua (was ", miss_lines[0])
        self.assertIn(", now ", miss_lines[0])

        # Break 10 tracked entries at once and confirm the single diagnostic line stays bounded to 8.
        for name in ("omarchy-system-lock", "omarchy-system-logout", "omarchy-system-reboot",
                     "omarchy-system-shutdown", "systemctl", "omdroid-session",
                     "xdg-terminal-exec", "omarchy-default-terminal", "omdroid-codex"):
            link = self.binary / name
            if link.exists() or link.is_symlink():
                link.unlink()
            link.symlink_to("/wrong-" + name)
        (self.home / ".config/omarchy/extensions/omarchy-menu.jsonc").unlink()
        many = self.run_setup()
        self.assertEqual(0, many.returncode, many.stderr)
        many_lines = [line for line in many.stdout.splitlines() if line.startswith("setup: complete miss:")]
        self.assertEqual(1, len(many_lines), many.stdout)
        self.assertIn("; +2 more", many_lines[0])

    def test_legacy_digest_only_cache_misses_once_then_rewrites_snapshot(self):
        self.assertEqual(0, self.run_setup().returncode)
        cache = self.home / ".local/state/omdroid/setup-complete.sha256"
        digest = json.loads(cache.read_text())["digest"]
        cache.write_text(digest + "\n")
        first = self.run_setup()
        self.assertEqual(0, first.returncode, first.stderr)
        self.assertNotIn("setup: complete unchanged", first.stdout)
        self.assertIn("digest-only:", first.stdout)
        rewritten = json.loads(cache.read_text())
        self.assertEqual(2, rewritten["version"])
        self.assertEqual(digest, rewritten["digest"])
        second = self.run_setup()
        self.assertIn("setup: complete unchanged", second.stdout)

    def test_mobile_ui_and_complete_do_not_ping_pong_or_miss_on_mode_switch(self):
        (self.home / ".config/omdroid/ui").write_text("mobile\n")
        self.assertEqual(0, self.run_setup("ui").returncode)
        self.assertEqual(0, self.run_setup().returncode)
        look = self.home / ".config/hypr/looknfeel.lua"
        after_boot1 = look.read_text()
        mtime_boot1 = look.stat().st_mtime_ns

        # Boot 2 in mobile mode: omdroid-ui.sh must leave looknfeel.lua intact and complete must hit.
        self.assertEqual(0, self.run_setup("ui").returncode)
        self.assertEqual(after_boot1, look.read_text())
        self.assertEqual(mtime_boot1, look.stat().st_mtime_ns)
        boot2 = self.run_setup()
        self.assertEqual(0, boot2.returncode, boot2.stderr)
        self.assertIn("setup: complete unchanged", boot2.stdout)

        # Switching to desktop and back to mobile must not invalidate complete.
        (self.home / ".config/omdroid/ui").write_text("desktop\n")
        self.assertEqual(0, self.run_setup("ui").returncode)
        self.assertNotIn("omdroid mobile ui", look.read_text())
        self.assertIn("omdroid complete >>>", look.read_text())
        self.assertIn("setup: complete unchanged", self.run_setup().stdout)

        (self.home / ".config/omdroid/ui").write_text("mobile\n")
        self.assertEqual(0, self.run_setup("ui").returncode)
        self.assertIn("omdroid mobile ui", look.read_text())
        self.assertIn("setup: complete unchanged", self.run_setup().stdout)

        # Editing the complete block itself still invalidates and repairs it.
        look.write_text(look.read_text().replace("disable_hyprland_guiutils_check = true", "disable_hyprland_guiutils_check = false"))
        repaired = self.run_setup()
        self.assertNotIn("setup: complete unchanged", repaired.stdout)
        self.assertIn("looknfeel.lua (was ", repaired.stdout)
        self.assertIn("disable_hyprland_guiutils_check = true", look.read_text())

    def test_omdroid_ui_caches_unchanged_run_and_invalidates_on_mode_pin_file_or_force(self):
        shutil.copytree(SOURCE / "omamobile", self.directory.parent / "omamobile")
        (self.home / ".config/omdroid/ui").write_text("mobile\n")

        first = self.run_setup("ui")
        self.assertEqual(0, first.returncode, first.stderr)
        self.assertNotIn("unchanged", first.stdout)
        ui_cache = self.home / ".local/state/omdroid/setup-ui.json"
        self.assertTrue(ui_cache.is_file())
        saved = json.loads(ui_cache.read_text())
        self.assertEqual("mobile", saved["mode"])
        self.assertEqual("auto", saved["pin"])

        # Second unchanged mobile run exits early with a single line and leaves mtimes intact.
        toml = self.home / ".config/omarchy/shell.toml"
        shell_json = self.home / ".config/omarchy/shell.json"
        look = self.home / ".config/hypr/looknfeel.lua"
        mtimes = (toml.stat().st_mtime_ns, shell_json.stat().st_mtime_ns, look.stat().st_mtime_ns)
        second = self.run_setup("ui")
        self.assertEqual(0, second.returncode, second.stderr)
        self.assertEqual(["omdroid-ui: mode mobile unchanged (pin auto, cached)"], second.stdout.splitlines())
        self.assertEqual(mtimes, (toml.stat().st_mtime_ns, shell_json.stat().st_mtime_ns, look.stat().st_mtime_ns))

        # Running complete/setup.sh (adds complete block to looknfeel.lua) must not invalidate ui cache.
        self.assertEqual(0, self.run_setup().returncode)
        after_complete = self.run_setup("ui")
        self.assertEqual(["omdroid-ui: mode mobile unchanged (pin auto, cached)"], after_complete.stdout.splitlines())

        # Changing ui-pin (even to the same effective mode) bypasses the cache.
        (self.home / ".config/omdroid/ui-pin").write_text("mobile\n")
        pinned = self.run_setup("ui")
        self.assertEqual(0, pinned.returncode, pinned.stderr)
        self.assertNotIn("unchanged", pinned.stdout)
        self.assertEqual(["omdroid-ui: mode mobile unchanged (pin mobile, cached)"], self.run_setup("ui").stdout.splitlines())

        # Deleting an owned file or breaking a plugin link bypasses the cache and repairs it.
        toml.unlink()
        bar_link = self.home / ".config/omarchy/plugins/omamobile.bar"
        bar_link.unlink()
        repaired = self.run_setup("ui")
        self.assertNotIn("unchanged", repaired.stdout)
        self.assertTrue(toml.is_file())
        self.assertTrue(bar_link.is_symlink())
        self.assertEqual(["omdroid-ui: mode mobile unchanged (pin mobile, cached)"], self.run_setup("ui").stdout.splitlines())

        # Explicit --force bypasses the cache.
        forced = self.run_setup("ui", args=("--force",))
        self.assertEqual(0, forced.returncode, forced.stderr)
        self.assertNotIn("unchanged", forced.stdout)
        self.assertIn("mode mobile (", forced.stdout)

        # Changing mode bypasses the cache and restores desktop, then caches desktop too.
        (self.home / ".config/omdroid/ui-pin").write_text("desktop\n")
        desktop = self.run_setup("ui")
        self.assertEqual(0, desktop.returncode, desktop.stderr)
        self.assertNotIn("unchanged", desktop.stdout)
        self.assertNotIn("omamobile.bar", shell_json.read_text())
        self.assertFalse(bar_link.exists() or bar_link.is_symlink())
        desktop2 = self.run_setup("ui")
        self.assertEqual(["omdroid-ui: mode desktop unchanged (pin desktop, cached)"], desktop2.stdout.splitlines())


if __name__ == "__main__":
    unittest.main()
