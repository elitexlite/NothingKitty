#!/usr/bin/env python3
"""Discontinuities in the recents probe's lines (trace flag `R`): probe.py <log> [touch file] [ops file].

Per card (task id) on screen: a jump (centre or width moving more than 3× the neighbouring frames'
steps and over 40 px), an alpha step over 0.4 in one frame, a card appearing / vanishing mid-screen at
alpha > 0.4, and a thumbnail state falling back to background / uninitialized while shown. RecentsView's
own alpha or content alpha stepping over 0.4 too.
"""
import re
import sys

W = 1260
frames = []  # (t, state, rva, ca, x, {id: (l, t, r, b, a, u)})
for line in open(sys.argv[1], errors="ignore"):
    m = re.search(r"TRACE (\d+) R f=\d+ st=(\S+) rv a=(\S+) ca=(\S+) s=\S+ ty=\S+ x=(-?\d+)(.*)", line)
    if not m:
        continue
    cards = {}
    for c in re.finditer(r"\| (-?\d+):(-?\d+),(-?\d+),(-?\d+),(-?\d+) a(\S+) (\S+)", m.group(6)):
        cards[int(c.group(1))] = tuple(int(c.group(k)) for k in range(2, 6)) + (float(c.group(6)), c.group(7))
    frames.append((int(m.group(1)), m.group(2), float(m.group(3)), float(m.group(4)), int(m.group(5)), cards))

downs, names = [], []
if len(sys.argv) > 3:
    downs = [float(x) * 1000 % 1e6 for x in re.findall(r"\[\s*([\d.]+)\]\s+EV_KEY\s+BTN_TOUCH\s+DOWN", open(sys.argv[2]).read())]
    names = open(sys.argv[3]).read().split()


def op_at(t):
    k = max((i for i, d in enumerate(downs) if d <= t), default=-1)
    return f"#{k} {names[k] if 0 <= k < len(names) else '?'} +{t - downs[k]:.0f}" if k >= 0 else "-"


def onscreen(c):
    return c[2] > W * 0.1 and c[0] < W * 0.9


events = []
for i in range(1, len(frames)):
    t, st, rva, ca, x, cards = frames[i]
    p = frames[i - 1]
    if t - p[0] > 60:
        continue  # a gap in the lines: nothing drawn in between
    shown_before = any(o[4] > 0.4 and onscreen(o) and "L" not in o[5] for o in p[5].values())
    if (abs(rva - p[2]) > 0.4 or abs(ca - p[3]) > 0.4) and shown_before:
        events.append((t, "rv-alpha", f"a {p[2]}→{rva} ca {p[3]}→{ca} {p[1]}→{st}"))
    for tid, c in cards.items():
        o = p[5].get(tid)
        if "L" in c[5] or (o and "L" in o[5]):
            continue  # the live tile: the app's window draws it
        if o is None:
            if c[4] > 0.4 and onscreen(c) and p[2] > 0.4:
                events.append((t, "appear", f"{tid} {c}"))
            continue
        if abs(c[4] - o[4]) > 0.4:
            events.append((t, "alpha", f"{tid} {o[4]}→{c[4]}"))
        if c[5] != o[5] and c[4] > 0.3 and onscreen(c) and any(ch in "BU" for ch in c[5]):
            events.append((t, "thumb", f"{tid} {o[5]}→{c[5]}"))
        cx, ocx = (c[0] + c[2]) / 2, (o[0] + o[2]) / 2
        w, ow = c[2] - c[0], o[2] - o[0]
        step = max(abs(cx - ocx), abs(w - ow), abs(c[1] - o[1]))
        ref = []
        for j in (i - 2, i + 1):
            if 0 < j < len(frames):
                a, b = frames[j - 1][5].get(tid), frames[j][5].get(tid)
                if a and b:
                    ref.append(max(abs((a[0] + a[2]) / 2 - (b[0] + b[2]) / 2), abs((a[2] - a[0]) - (b[2] - b[0])), abs(a[1] - b[1])))
        if step > 40 and c[4] > 0.2 and (onscreen(c) or onscreen(o)) and step > 3 * max(ref + [0]):
            events.append((t, "jump", f"{tid} step {step:.0f} vs {max(ref + [0]):.0f} ({o[0]},{o[1]},{o[2]},{o[3]})→({c[0]},{c[1]},{c[2]},{c[3]}) {st}"))
    for tid, o in p[5].items():
        if tid not in cards and o[4] > 0.4 and onscreen(o) and rva > 0.4 and "L" not in o[5]:
            events.append((t, "vanish", f"{tid} {o}"))

for t, kind, why in events:
    print(f"{t} {kind:8} {why}   {op_at(t)}")
from collections import Counter
kinds = Counter(k for _, k, _ in events)
print(f"{len(frames)} frames, {len(events)} events: " + " ".join(f"{k} {n}" for k, n in sorted(kinds.items())))
