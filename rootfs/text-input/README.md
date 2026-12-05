# Android composed-text delivery

`omdroid-ime-type` is Omdroid's Wayland virtual-keyboard helper. It reads UTF-8
from standard input, with deletion counts or a named control key in arguments.
Text never goes through a command line, clipboard, or persistent file. Literal
characters use printable evdev codes so clients do not interpret them as Escape
or other physical control keys. Large inputs use bounded keymap batches.

Build against the same locked ARM development sysroot as the runtime:

```sh
python3 rootfs/text-input/build.py \
  --sysroot /path/to/arm-sysroot \
  --linker /path/to/host-tools/usr/bin/ld.lld \
  --output rootfs/overlay/etc/phoshdroid/bin/omdroid-ime-type
```

If the extracted linker has private shared libraries, include its `usr/lib` in
`LD_LIBRARY_PATH` for this command. The build maps source/generator paths out of
the executable and uses the vendored protocol with its embedded license.

The APK overlay carries the helper and repairs its execute bit. The Python
transport in `complete/omdroid-ime.py` handles framing, compositor focus, and the
separate XWayland route. It is launched as a Hyprland child so display variables
refer to the inner desktop. See the launch contract for lifecycle and failure
semantics. Host protocol/unit tests and device input tests are both required;
compilation alone does not establish Android keyboard behavior.
