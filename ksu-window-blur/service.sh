#!/system/bin/sh
set -e
# After boot: Developer options' "Disable window-level blurs" switch turns the blur off for good
# otherwise; clear it unless the option is off.
MODDIR=${0%/*}
until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 2; done
if [ "$(sh "$MODDIR/nkblur.sh" get devsetting 1)" = 1 ] &&
   [ "$(settings get global disable_window_blurs)" = 1 ]; then
  settings put global disable_window_blurs 0
fi
