"""Replace only the shipped Chromium graphics preset in an unpublished guest."""
import hashlib
import os
from pathlib import Path
import stat
import tempfile

import browser_frames

STOCK_SHA256 = 'c451db4944960607e50440cd2b2b71c9a870abfed0d36ba9465cb5d7e2f0346c'
IME_BLOCK = '''# >>> omdroid: text focus drives the Android keyboard (ime-text-focus-host.md)
# Chromium reaches the compositor's text-input protocol only this way.
--enable-wayland-ime
# <<< omdroid
'''
FLAGS = '''# Omdroid: Chromium through Hyprland with the owned Mesa GBM backend.
--ozone-platform=wayland
--password-store=basic
--enable-features=TouchpadOverscrollHistoryNavigation
--load-extension=/usr/share/omarchy/default/chromium/extensions/copy-url,/usr/share/omarchy/default/chromium/extensions/yt-dlp,/usr/share/omarchy/default/chromium/extensions/whatsapp-slim
--use-gl=angle
--use-angle=gl
--disable-features=Vulkan,VulkanFromANGLE,DefaultANGLEVulkan
# Select Wayland software composition before the first page. Android lacks
# Chromium's DRM render node; a late fallback invalidates live WebGL contexts.
# ANGLE/OpenGL continues to render WebGL on the GPU, with compositor readback.
--disable-gpu-compositing
--ignore-gpu-blocklist
--enable-gpu-rasterization
--enable-zero-copy
--disable-gpu-sandbox
--no-sandbox
--disable-dev-shm-usage
'''


def apply(root, installed):
    """Preserve custom flags/session overrides; migrate only validated Chromium.

    The caller must have stopped guest writers and installed the corresponding
    host/guest GBM backend selection. Other browser families are not inferred
    compatible from the Chromium device test.
    """
    root = Path(root)
    if 'chromium' not in installed:
        return {'status': 'Chromium absent; preserved'}
    config = root / 'home/omarchy/.config'
    path = config / 'chromium-flags.conf'
    session = config / 'omdroid/session.env'
    if browser_frames.linked(root, path) or browser_frames.linked(root, session):
        return {'status': 'linked configuration preserved'}
    if not path.is_file() or path.stat().st_size > 128 * 1024:
        return {'status': 'absent or oversized flags preserved'}
    if session.exists():
        if not session.is_file() or session.stat().st_size > 128 * 1024:
            return {'status': 'custom session configuration preserved'}
        # session.env is shell, so do not guess what a nontrivial assignment does.
        if any('CHROMIUM' in line for line in session.read_text(errors='replace').splitlines()
               if not line.lstrip().startswith('#')):
            return {'status': 'explicit browser session setting preserved'}
    before = path.read_bytes()
    original = before
    managed = IME_BLOCK.encode()
    if original.endswith(managed) and original.count(managed) == 1:
        original = original[:-len(managed)]
    if original == FLAGS.encode():
        status = 'current defaults retained'
    elif hashlib.sha256(original).hexdigest() == STOCK_SHA256:
        fd, temporary = tempfile.mkstemp(prefix='.omdroid-browser-', dir=path.parent)
        try:
            with os.fdopen(fd, 'wb') as stream:
                stream.write(FLAGS.encode() + (managed if before != original else b''))
                stream.flush()
                os.fchmod(stream.fileno(), stat.S_IMODE(path.stat().st_mode))
                os.fsync(stream.fileno())
            os.replace(temporary, path)
        finally:
            Path(temporary).unlink(missing_ok=True)
        status = 'stock flags updated'
    else:
        return {'status': 'custom flags preserved'}
    return {'status': status, 'frames': browser_frames.apply(root, browsers=('chromium',))}
