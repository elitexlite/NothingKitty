#!/system/bin/sh
set -eu
# NothingKit WindowBlur: options in /data/adb/nothingkit/blur.conf -> this module's system.prop.
#   nkblur.sh apply          rewrite system.prop from the options (the next boot reads it)
#   nkblur.sh get KEY [DEF]  an option
#   nkblur.sh set KEY VALUE  change an option, then apply
#   nkblur.sh status         key=value lines for the WebUI
case "$0" in */*) MODDIR=${0%/*} ;; *) MODDIR=. ;; esac
CONF=${NKBLUR_CONF:-/data/adb/nothingkit/blur.conf}

get() { # KEY DEFAULT
  v=$(sed -n "s/^$1=//p" "$CONF" 2>/dev/null | tail -n 1)
  echo "${v:-$2}"
}

apply() {
  blur=$(get blur 1); expensive=$(get expensive 1); renderer=$(get renderer default)
  {
    echo "# Written by nkblur.sh from $CONF. Change the options in the WebUI, not here."
    if [ "$blur" = 1 ]; then
      # Phone (3a) ships supports_background_blur=0: SurfaceFlinger, WindowManager and every app then
      # treat window blur as unsupported, so nothing can be frosted.
      echo "ro.surface_flinger.supports_background_blur=1"
      echo "persist.sys.sf.disable_blurs=0"
      echo "persist.sysui.disableBlur=false"
    fi
    # Tells the power HAL that frames with blur are heavy (a GPU boost), as Iconify does.
    [ "$expensive" = 1 ] && echo "ro.sf.blurs_are_expensive=1"
    case "$renderer" in
      skiaglthreaded|skiavkthreaded) echo "debug.renderengine.backend=$renderer" ;;
    esac
  } > "$MODDIR/system.prop.new" && mv "$MODDIR/system.prop.new" "$MODDIR/system.prop"
}

case "${1:-}" in
  apply) apply ;;
  get) get "${2:-}" "${3:-}" ;;
  set)
    case "${2:-}:${3:-}" in
      blur:0|blur:1|expensive:0|expensive:1|devsetting:0|devsetting:1|renderer:default|renderer:skiaglthreaded|renderer:skiavkthreaded) ;;
      *) echo "invalid option or value" >&2; exit 1 ;;
    esac
    mkdir -p "$(dirname "$CONF")"
    { grep -v "^$2=" "$CONF" 2>/dev/null; echo "$2=$3"; } > "$CONF.new" && mv "$CONF.new" "$CONF"
    apply
    ;;
  status)
    echo "model=$(getprop ro.product.model)"
    echo "build=$(getprop ro.build.display.id)"
    echo "live_blur=$(getprop ro.surface_flinger.supports_background_blur)"
    echo "live_renderer=$(getprop debug.renderengine.backend)"
    echo "conf_blur=$(get blur 1)"
    echo "conf_expensive=$(get expensive 1)"
    echo "conf_devsetting=$(get devsetting 1)"
    echo "conf_renderer=$(get renderer default)"
    echo "dev_disable_blurs=$(settings get global disable_window_blurs 2>/dev/null)"
    echo "battery_saver=$(settings get global low_power 2>/dev/null)"
    echo "app=$(pm list packages io.github.kev1nweng.nothingkit 2>/dev/null | head -n 1)"
    ;;
  *) echo "usage: nkblur.sh apply|get KEY [DEF]|set KEY VALUE|status" >&2; exit 1 ;;
esac
