#!/bin/sh
# Rapid two-app interruption run with captures and the checker (docs/window-ownership.md §7).
#
# Usage: tools/ab/run.sh <label> <seed> [flags] [cycles] [third]
#   label:  name of the run; output in $OUT/<label>-<seed>/ (trace.log, frames/, report.txt)
#   LAYERS=1 in the environment also records SurfaceFlinger's layer states (layers.pftrace).
#   flags:  extra debug.nothingkit.trace flags on top of `xg` (N = native launcher, o = no director,
#           8 = window channel off, F = recents fade off)
# ANDROID_SERIAL selects the phone. Starts on the home screen; the two apps should have been
# opened once. The panel is lit for the run only (tools/panel pause) and the trace flags are left
# as set: clear them with `setprop debug.nothingkit.trace ''` and restart the launcher at the end.
set -e
cd "$(dirname "$0")/../.."
LABEL=$1; SEED=$2; FLAGS=${3:-}; CYCLES=${4:-40}; THIRD=${5:-}
OUT=${OUT:-${TMPDIR:-/tmp}/nk-ab}/$LABEL-$SEED; rm -rf "$OUT"; mkdir -p "$OUT/frames"
focus() { adb shell 'dumpsys window | grep -o "mCurrentFocus=Window{[^ ]* u0 [^/ }]*"' </dev/null | sed 's/.* //'; }
[ "$(focus)" = com.nothing.launcher ] || { echo "ABORT: $(focus) in front (expects the home screen)"; exit 1; }
adb shell "setprop debug.nothingkit.trace 'xg$FLAGS'; am force-stop com.nothing.launcher; input keyevent HOME; sleep 5" </dev/null
[ "$(focus)" = com.nothing.launcher ] || { echo "ABORT: launcher not in front after its restart"; exit 1; }
python3 tools/ab/gen.py "$SEED" "$CYCLES" $THIRD > "$OUT/script.txt"
MS=$(awk '/^sleep/{s+=$2} /^swipe/{s+=$6} END{print s+4000}' "$OUT/script.txt")
tools/panel/run.sh pause $((MS / 1000 + 20)) >/dev/null
if [ -n "$LAYERS" ]; then
  # SurfaceFlinger's layer tree at every commit (open in ui.perfetto.dev / Winscope).
  adb shell "perfetto -o /data/misc/perfetto-traces/nk-ab.pftrace -t $((MS / 1000 + 6))s -b 256mb --txt -c - >/dev/null 2>&1 &" <<CFG
buffers { size_kb: 262144 }
data_sources { config { name: "android.surfaceflinger.layers" surfaceflinger_layers_config { mode: MODE_ACTIVE trace_flags: TRACE_FLAG_INPUT trace_flags: TRACE_FLAG_BUFFERS } } }
CFG
fi
adb logcat -c </dev/null
adb logcat -v monotonic -s NothingKit NKTouch </dev/null > "$OUT/logcat.txt" & LC=$!
(tools/screen/run.sh "$MS" 4 >/dev/null 2>&1 &)
sleep 2
tools/touch/run.sh < "$OUT/script.txt" >/dev/null 2>&1 || echo "touch script aborted"
sleep 3
kill $LC 2>/dev/null || true
adb shell 'cd /data/local/tmp/nks && tar cf - .' </dev/null | tar xf - -C "$OUT/frames"
adb shell 'rm -rf /data/local/tmp/nks; input keyevent HOME' </dev/null
if [ -n "$LAYERS" ]; then
  sleep 6
  adb pull /data/misc/perfetto-traces/nk-ab.pftrace "$OUT/layers.pftrace" >/dev/null && adb shell rm /data/misc/perfetto-traces/nk-ab.pftrace </dev/null
fi
tools/panel/run.sh resume >/dev/null
sed -E 's/^.*TRACE //' "$OUT/logcat.txt" > "$OUT/trace.log"
python3 tools/ab/check.py "$OUT/trace.log" "$OUT/frames" | tee "$OUT/report.txt"
