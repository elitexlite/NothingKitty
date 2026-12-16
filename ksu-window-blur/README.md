# ksu-window-blur

Turns on system **window blur** (SurfaceFlinger's background blur), which every frosted surface in
NothingKit needs. Phone (3a) ships it off in firmware (`ro.surface_flinger.supports_background_blur=0`
in `/vendor/build.prop`); this module sets it back on before SurfaceFlinger starts.

It only sets system properties and one Settings value: no files are mounted, so it needs no
metamodule and no "Umount modules" setting. Works with KernelSU, Magisk, APatch and WeaveMask.

## Install

Flash the ZIP (CI builds it next to the APK; or `bash ksu-window-blur/build.sh`), reboot, then open
the module's **WebUI** (WeaveMask and KernelSU show an *open* / *WebUI* button on the module).
Without it, NothingKit's home page also has an **Enable blur** button that installs the property part.

## Options (WebUI)

| Option | What it does |
| --- | --- |
| Window blur | `ro.surface_flinger.supports_background_blur=1` (+ `persist.sys.sf.disable_blurs=0`, `persist.sysui.disableBlur=false`). Off leaves the firmware's value |
| GPU boost for blur | `ro.sf.blurs_are_expensive=1`: the power HAL is told frames with blur are heavy |
| Ignore "Disable window-level blurs" | `service.sh` clears that Developer options switch after each boot |
| Renderer | `debug.renderengine.backend`: system default, Vulkan or OpenGL. Experimental |

Options live in `/data/adb/nothingkit/blur.conf` (outside the module, so an update keeps them);
`nkblur.sh apply` rebuilds `system.prop` from them. Changes apply at the next boot.

The WebUI also shows whether blur is on right now, restarts System UI or the launcher, and reboots.
The Action button (Magisk 27+, KernelSU) prints the same status.

## Not in here

- **Blur Lite** (Nothing feature #150, switched with NT Tweaks) must stay **off**: with real blur on,
  the shade refuses it.
- `ksu-rackdefocus` is built for one firmware's SurfaceFlinger; build your own for the 3a if you want
  the lens-defocus blur and the genie.
- Battery saver and a hot phone pause the blur whatever the options say.

## Undo

Disable or remove the module in your root manager and reboot.
