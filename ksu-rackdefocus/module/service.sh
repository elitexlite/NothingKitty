#!/system/bin/sh
# Confirms a patched boot and watches for SurfaceFlinger crashing with the patch.
# - post-fs-data's `pending` is removed as soon as boot has completed with the patched SF and SF
#   never restarted on the way (its process started when init first started it): a boot that got
#   that far composited the boot animation, the lock screen and every window, so the patch works.
#   A reboot after that is never counted against it (the old rule, SF up for 60 s, disabled the
#   module whenever the phone was rebooted within a minute of booting).
# - For the rest of the boot, a SurfaceFlinger restart (a crash: nothing restarts SF on purpose,
#   and doing so restarts zygote) disables the module for the next boot.
MODDIR=${0%/*}
STATE=/data/adb/nk_rackdefocus
log() { echo "$(date '+%F %T') $*" >> $STATE/log; }
until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 2; done
pid=$(pidof surfaceflinger)
hash=$(sha256sum /proc/$pid/exe | cut -d' ' -f1)
log "boot completed, surfaceflinger $pid $hash"
[ -f $STATE/pending ] || exit 0
if [ "$hash" != "$(cat $MODDIR/patched.sha256)" ]; then
    rm -f $STATE/pending
    log "not patched (mount gone?), nothing to confirm"
    exit 0
fi

# SF's start (clock ticks since boot, /proc/<pid>/stat field 22) against init's first start of the
# service (ro.boottime.surfaceflinger, ns since boot): more than 3 s apart means SF restarted.
ticks=$(getconf CLK_TCK 2>/dev/null || echo 100)
start=$(awk '{ print $22 }' /proc/$pid/stat)
first=$(getprop ro.boottime.surfaceflinger)
late=$(awk -v s="$start" -v t="$ticks" -v f="$first" 'BEGIN { print (f == "" || s / t - f / 1e9 > 3) ? 1 : 0 }')
if [ "$late" = 1 ]; then
    rm -f $STATE/pending
    touch $STATE/disable
    sync
    log "surfaceflinger restarted during boot (started ${start} ticks, first start ${first} ns): disabled"
    exit 0
fi
rm -f $STATE/pending
sync
log "confirmed"

while sleep 30; do
    now=$(pidof surfaceflinger)
    [ -z "$now" ] && continue
    if [ "$now" != "$pid" ]; then
        touch $STATE/disable
        sync
        log "surfaceflinger restarted ($pid -> $now): disabled for the next boot"
        exit 0
    fi
done
