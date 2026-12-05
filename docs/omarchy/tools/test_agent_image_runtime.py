#!/usr/bin/env python3
"""Check agent pruning retains the runtime identity and accepts either tar layout."""
import io
import json
from pathlib import Path
import re
import shlex
import subprocess
import tarfile
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
PACKAGER = ROOT / "rootfs/package-omarchy-rootfs.sh"
VERIFIER = ROOT / "rootfs/verify-agent-image.sh"


class AgentImageRuntimeTest(unittest.TestCase):
    def test_pruning_keeps_only_runtime_descriptor_and_identity(self):
        source = PACKAGER.read_text()
        start = source.index("AGENT_EXCLUDE_PATHS=(")
        end = source.index("# A later `pacman -S`", start)
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            stage = work / "stage"
            retained = {
                "var/lib/pacman/local/omdroid-graphics-runtime-test/desc": "signed cohort descriptor",
                "usr/share/omdroid/graphics-runtime.json": "cohort manifest",
                "usr/share/omdroid/runtime-target": "target identity",
                "etc/phoshdroid/ai/omdroid-ai.sh": "headless entry point",
                "usr/share/licenses/omdroid-graphics-runtime/hyprland-LICENSE": "license notice",
                "usr/bin/git": "git executable",
                "usr/lib/git-core/git": "git backend",
                "usr/lib/python3.14/ensurepip/_bundled/pip-26.2.2-py3-none-any.whl": "offline pip wheel",
            }
            removed = ["var/lib/pacman/local/hyprland-test/desc", "usr/bin/Hyprland",
                       "usr/share/omarchy/shell/shell.qml", "usr/share/fonts/font.ttf",
                       "usr/share/libalpm/hooks/quickshell-check.hook",
                       "etc/skel/.local/share/nvim/lazy/theme/extras/hyprland/theme.conf",
                       "usr/bin/gitk", "usr/bin/vapoursynth", "usr/lib/libvapoursynth.so",
                       "usr/share/fish/vendor_conf.d/vapoursynth.fish"]
            for name, content in (retained | {name: "desktop" for name in removed}).items():
                path = stage / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(content)
            subprocess.run(["bash", "-euc", 'WORK="$1"; VARIANT=agent\n' + source[start:end],
                            "test", str(work)], check=True, capture_output=True)
            for name, content in retained.items():
                self.assertEqual(content, (stage / name).read_text())
            for name in removed:
                self.assertFalse((stage / name).exists())

    def test_verifier_accepts_flat_and_dot_prefixed_archives_and_rejects_missing_runtime(self):
        required = shlex.split(re.search(r"required=\(\n(.*?)\n\)", VERIFIER.read_text(), re.S)[1], comments=True)
        with tempfile.TemporaryDirectory() as directory:
            work = Path(directory)
            library = work / "icd.so"
            subprocess.run(["cc", "-shared", "-nostdlib", "-x", "c", "-", "-o", str(library)],
                           input="int test_icd(void) { return 0; }", text=True, check=True)
            members = {name.removeprefix("./"): b"fixture" for name in required}
            members["opt/omarchy-android/mesa/root/usr/lib/libvulkan_freedreno.so"] = library.read_bytes()
            members["usr/lib/libvulkan.so.1"] = b"fixture"
            members["usr/lib/libvulkan.so.1.2.3"] = b"fixture"
            members["opt/omarchy-android/mesa/freedreno_icd.json"] = json.dumps({
                "ICD": {"library_path": "/opt/omarchy-android/mesa/root/usr/lib/libvulkan_freedreno.so"}
            }).encode()
            members["usr/share/licenses/omdroid-graphics-runtime/hyprland-LICENSE"] = b"license notice"
            for prefix in ["", "./"]:
                for invalid in [None, "missing", "wrong-driver", "desktop"]:
                    with self.subTest(prefix=prefix, invalid=invalid):
                        image = work / "image.tar.gz"
                        with tarfile.open(image, "w:gz") as archive:
                            case_members = dict(members)
                            if invalid == "desktop":
                                case_members["usr/bin/Hyprland"] = b"desktop executable"
                            if invalid == "wrong-driver":
                                case_members["opt/omarchy-android/mesa/freedreno_icd.json"] = json.dumps({
                                    "ICD": {"library_path": "/usr/lib/libvulkan_freedreno.so"}
                                }).encode()
                            for name, data in case_members.items():
                                if invalid == "missing" and name == "usr/bin/bash":
                                    continue
                                info = tarfile.TarInfo(prefix + name)
                                if name == "usr/local/bin/sudo":
                                    info.type = tarfile.SYMTYPE
                                    info.linkname = "/etc/phoshdroid/sudo"
                                    archive.addfile(info)
                                else:
                                    info.mode = 0o755
                                    info.size = len(data)
                                    archive.addfile(info, io.BytesIO(data))
                        result = subprocess.run(["bash", str(VERIFIER), str(image)], capture_output=True, text=True)
                        self.assertEqual(1 if invalid else 0, result.returncode, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
