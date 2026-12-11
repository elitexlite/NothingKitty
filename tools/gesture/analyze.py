#!/usr/bin/env python3
"""Summarise one tools/gesture/run.sh run: python3 analyze.py <scenario> <base path>."""
import re
import statistics as st
import sys

scen, base = sys.argv[1], sys.argv[2]


def read(path):
    try:
        return open(path, errors="ignore").read()
    except FileNotFoundError:
        return ""


# Kernel touch-up times (CLOCK_MONOTONIC, ms).
ups = [float(m.group(1)) * 1000 for m in re.finditer(r"\[\s*([\d.]+)\]\s+EV_KEY\s+BTN_TOUCH\s+UP", read(base + ".touch"))]

# Focus changes and launch times from the event log (-v monotonic: seconds first).
focus, launch_ms = [], []
for line in read(base + ".log").splitlines():
    p = line.split()
    if not p:
        continue
    try:
        t = float(p[0]) * 1000
    except ValueError:
        continue
    m = re.search(r"Focus entering \S+ ([\w.]+)/", line)
    if m and "recents_animation_input_consumer" not in line:
        focus.append((t, m.group(1)))
    m = re.search(r"wm_activity_launch_time.*,(\d+)\]", line)
    if m:
        launch_ms.append(int(m.group(1)))


def after(t, pkg=None, within=3000):
    for ft, fp in focus:
        if t < ft <= t + within and (pkg is None or pkg in fp):
            return ft - t, fp
    return None, None


def med(xs):
    return f"{st.median(xs):.0f}" if xs else "-"


g = read(base + ".gestures")
health = (
    f"withoutFocus {g.count('LauncherWithoutFocusInputConsumer')}  "
    f"canceled {g.count('RecentsAnimationCallbacks.onAnimationCanceled')}  "
    f"timedOut {g.count('Recents animation start has timed out')}"
)

if scen == "launchvis":
    import os
    from PIL import Image, ImageChops, ImageStat
    d = base + ".frames"
    frames = sorted((int(f.split(".")[0]), f) for f in os.listdir(d) if f.endswith(".jpg"))
    def img(f):
        return Image.open(os.path.join(d, f)).convert("L").resize((105, 233))
    first, half = [], []
    for u in ups:
        pre = [f for t, f in frames if t <= u]
        post = [(t, f) for t, f in frames if u < t <= u + 700]
        if not pre or not post:
            continue
        ref = img(pre[-1])
        diffs = [(t - u, ImageStat.Stat(ImageChops.difference(ref, img(f))).mean[0]) for t, f in post]
        end = diffs[-1][1]
        f1 = next((dt for dt, v in diffs if v > 1.0), None)
        f2 = next((dt for dt, v in diffs if v > end / 2), None)
        if f1 is not None: first.append(f1)
        if f2 is not None: half.append(f2)
    print(f"S1 visual: taps {len(ups)}  up→first change med {med(first)} ms {first}  up→half-way med {med(half)} ms {half}")
elif scen == "launch":
    # Each tap is one up; the app's focus follows it.
    d = [x for x in (after(u, "amazon")[0] for u in ups) if x is not None]
    print(f"S1 launch: taps {len(ups)}  focused {len(d)}  tap→focus med {med(d)} ms (min {min(d):.0f} max {max(d):.0f})  "
          f"launch_time med {med(launch_ms)} ms" if d else f"S1 launch: no focus after {len(ups)} taps")
elif scen == "interrupt":
    # Ups alternate: tap, swipe. The swipe's up → launcher focus.
    swipes = ups[1::2]
    d = [x for x in (after(u, "launcher")[0] for u in swipes) if x is not None]
    print(f"S2 interrupt: swipes {len(swipes)}  home {len(d)}  swipe up→launcher focus med {med(d)} ms  | {health}")
    print("   " + read(base + ".result").replace("\n", "; "))
elif scen.startswith("switch"):
    # Completed switches: app focus changes between the two apps.
    apps = [(t, p) for t, p in focus if "launcher" not in p]
    switches = sum(1 for a, b in zip(apps, apps[1:]) if a[1] != b[1])
    d = [x for x in (after(u)[0] for u in ups) if x is not None]
    print(f"S7 {scen}: swipes {len(ups)}  app changes {switches}  up→next focus med {med(d)} ms  | {health}")
elif scen == "recents":
    # From the launcher's own gesture log: the release (ACTION_UP) → settled on RECENTS.
    def wall(x):
        h, m, sec = x.split(":")
        return (int(h) * 3600 + int(m) * 60 + float(sec)) * 1000
    ev = sorted((wall(m.group(1)), m.group(2)) for m in re.finditer(r"(\d\d:\d\d:\d\d\.\d+)-\d+\s+(.*)", g))
    up, settle = None, []
    for t, e in ev:
        if "ACTION_UP" in e:
            up = t
        elif "onSettledOnEndTarget RECENTS" in e and up is not None:
            settle.append(round(t - up))
            up = None
    print(f"S10 recents: settled {len(settle)}/5  release→settled {settle} ms (0.4.1: ≈465)  | {health}")
elif scen == "flicks":
    print("S4/S5 flicks: " + read(base + ".result").replace("\n", "; "))
    import re as _re
    for l in read(base + ".log").splitlines():
        m = _re.search(r"TRACE \d+ (W (release at|unfitted release|flight waits|flight leaves|release during|hand-over).*)", l)
        if m:
            print("   " + m.group(1)[:120])
elif scen == "verdict":
    res = read(base + ".result")
    up_home = sum(1 for l in res.splitlines() if l.startswith("up") and "launcher" in l)
    side_switch = sum(1 for l in res.splitlines() if l.startswith("side") and "chrome" in l)
    print(f"S6 verdict: up→home {up_home}/10  sideways→other app {side_switch}/10  | {health}")
elif scen == "reverse":
    res = read(base + ".result")
    home = res.count("com.nothing.launcher")
    print(f"S8 reverse: runs {res.count('gap')}  ended home {home}  | {health}")
