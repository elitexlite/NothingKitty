#!/system/bin/sh
set -e
# The manager's Action button: what the phone does now.
MODDIR=${0%/*}
sh "$MODDIR/nkblur.sh" status
echo
if [ "$(getprop ro.surface_flinger.supports_background_blur)" = 1 ]; then
  echo "Window blur is on."
else
  echo "Window blur is off: reboot after installing, or turn it on in the WebUI."
fi
