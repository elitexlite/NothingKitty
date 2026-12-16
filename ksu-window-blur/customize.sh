set -e
# Runs while the module is installed (KernelSU, Magisk, APatch, WeaveMask).
ui_print "- NothingKit WindowBlur"
# The options live outside the module, so an update keeps them; system.prop is rebuilt from them.
mkdir -p /data/adb/nothingkit
sh "$MODPATH/nkblur.sh" apply
ui_print "- Reboot, then open the module's WebUI for the options"
