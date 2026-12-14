#!/usr/bin/env python3
"""Counts the interruption artifacts of a tools/ab run (docs/window-ownership.md §7).

Usage: check.py <trace.log> [frames dir]
  trace.log: `logcat -s NothingKit` with trace flags `xg`, lines cut to what follows "TRACE ".
  frames:    tools/screen captures (<uptime ms>.jpg); needs numpy and Pillow.

From the log:
  stuck      app swipes whose window got no write within 80 ms of the swipe's start, or whose
             recents animation failed (the window does not follow the finger, then home at once)
  staletake  swipes SwipeOverlap took as the app's although a launch, a close or a swipe on the
             home screen came after the finish back to the app
  unmasked   an icon layer's mask cleared while the layer was still being placed (a square icon)
From the frames:
  dark       the screen going dark for under 150 ms right after a swipe's start
A hidden window that stays on screen (the ghost of a cut close) is not counted here: other layers
cross it, so frames alone can't tell. That needs SurfaceFlinger's own layer states (run.sh with
LAYERS=1 records them; docs/window-ownership.md §7.3 says what to look for).
"""
import bisect, os, re, sys

MOD = 1000000
log = sys.argv[1]
frames = sys.argv[2] if len(sys.argv) > 2 else None

ev = []          # (t, kind, arg)
writes = {}      # surface -> [(t, scale, x, y)]
clears = []      # (t, layer)
placed = {}      # layer -> [t]
pending = {}
for line in open(log, errors='replace'):
    p = line.split()
    if len(p) < 3 or not p[0].isdigit():
        continue
    t = int(p[0])
    if p[1] == 'S' and p[2] == 'E' and len(p) > 5:
        ev.append((t, p[3], p[4], p[6] if len(p) > 6 else '0'))
    elif 'GW' in p[1:4]:
        g = p.index('GW')
        kind = p[g + 1]
        m = re.search(r'Task=(\d+)#', line)
        layer = re.search(r'icon layer#(\d+)', line)
        if m and kind == 'matrix':
            pending[m.group(1)] = float(p[-3])
        elif m and kind == 'pos' and m.group(1) in pending:
            writes.setdefault(m.group(1), []).append((t, pending.pop(m.group(1)), float(p[-3]), float(p[-2])))
        elif layer and kind == 'clear':
            clears.append((t, layer.group(1)))
        elif layer and kind == 'matrix':
            placed.setdefault(layer.group(1), []).append(t)
    elif 'close cut by a launch' in line:
        ev.append((t, 'CUT', '', ''))
    elif 'the gesture takes the app' in line:
        ev.append((t, 'TAKE', '', ''))
    elif 'home intent' in line:
        ev.append((t, 'HOME_INTENT', '', ''))

all_writes = sorted(t for w in writes.values() for (t, _, _, _) in w)

def any_write(a, b):
    i = bisect.bisect_left(all_writes, a)
    return i < len(all_writes) and all_writes[i] <= b

stuck, staletake, cuts, swipes = [], [], [], []
to_app = None
dirty = False
last_end = {}
for i, (t, k, a, flag) in enumerate(ev):
    if k == 'RECENTS_FINISH_SENT':
        to_app, dirty = (t, False) if flag == '0' else (None, False)
    elif k in ('LAUNCH_STARTED', 'CLOSE_STARTED', 'HOME_SWIPE_START'):
        dirty = True
    elif k == 'TAKE' and (to_app is None or dirty):
        staletake.append(t)
    elif k == 'FLIGHT_END_REQUESTED':
        last_end = {'t': t, 'task': a}
    elif k == 'CUT' and last_end and t - last_end['t'] < 20:
        cuts.append((t, last_end['task']))
    elif k == 'APP_SWIPE_START':
        swipes.append(t)
        if not any_write(t, t + 80):
            stuck.append((t, 'no window write in 80 ms'))
    elif k in ('RECENTS_ANIM_FAILED', 'HOME_INTENT'):
        stuck.append((t, k.lower()))

unmasked = []
for t, layer in clears:
    ts = placed.get(layer, [])
    i = bisect.bisect_right(ts, t)
    if i < len(ts) and ts[i] - t < 300 and i > 0 and t - ts[i - 1] < 100:
        unmasked.append((t, layer))

dark = []
if frames:
    import numpy as np
    from PIL import Image
    names = sorted(int(f[:-4]) for f in os.listdir(frames) if f.endswith('.jpg'))
    times = [n % MOD for n in names]
    cache = {}

    def frame(i):
        if i not in cache:
            if len(cache) > 64:
                cache.clear()
            cache[i] = np.asarray(Image.open('%s/%d.jpg' % (frames, names[i])).convert('L'), dtype=np.float32)
        return cache[i]

    if names:
        h, w = frame(0).shape
        lum = [float(frame(i)[int(h * 0.08):int(h * 0.55), int(w * 0.06):int(w * 0.94)].mean()) for i in range(len(names))]
        for t in swipes:
            a = bisect.bisect_left(times, t - 150)
            b = bisect.bisect_left(times, t)
            c = bisect.bisect_right(times, t + 120)
            if b - a < 4 or c - b < 3:
                continue
            base = sorted(lum[a:b])[(b - a) // 2]
            low = [times[i] for i in range(b, c) if lum[i] < 0.4 * base]
            if len(low) >= 2:
                dark.append((t, low[0], low[-1]))

def show(name, items, total=None):
    print('%-9s %3d%s' % (name, len(items), '' if total is None else ' of %d' % total))
    for it in items[:12]:
        print('           ' + ' '.join(str(x) for x in it) if isinstance(it, tuple) else '           %s' % it)

print('%d app swipes, %d cut closes, %d window writes' % (len(swipes), len(cuts), len(all_writes)))
show('stuck', stuck, len(swipes))
show('staletake', staletake)
show('unmasked', unmasked)
if frames:
    show('dark', dark, len(swipes))
