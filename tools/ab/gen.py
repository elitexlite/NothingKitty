#!/usr/bin/env python3
"""Random rapid two-app interruption script for tools/touch (docs/window-ownership.md §7).

Usage: gen.py <seed> [cycles=40] [third]
  Alternates taps on two hotseat icons with swipes home, 50-220 ms apart, so closes are cut by
  launches and launches by swipes, several levels deep. With `third`, every 8 cycles it then opens
  a third icon, waits for it (0.5-1.2 s) and swipes up from it: the swipe the window must follow.
Icons (override with AB_A / AB_B / AB_C as "x y"): Phone, Messages, Chrome on the test phone's hotseat.
"""
import os, random, sys

seed = int(sys.argv[1])
cycles = int(sys.argv[2]) if len(sys.argv) > 2 else 40
third = 'third' in sys.argv[3:]
r = random.Random(seed)
A = os.environ.get('AB_A', '202 2358')
B = os.environ.get('AB_B', '487 2358')
C = os.environ.get('AB_C', '772 2358')

def swipe():
    return 'swipe 630 2790 %d %d %d' % (r.randint(590, 670), r.randint(1500, 1850), r.randint(70, 125))

print('focus com.nothing.launcher')
print('log ab seed %d' % seed)
for i in range(cycles):
    print('tap ' + (A if i % 2 == 0 else B))
    print('sleep %d' % r.randint(50, 220))
    print(swipe())
    print('sleep %d' % r.randint(50, 220))
    if third and i % 8 == 7:
        print('log ab third')
        print('tap ' + r.choice([C, C, A, B]))
        print('sleep %d' % r.randint(500, 1200))
        print('log ab third swipe')
        print('swipe 630 2790 640 1600 260')
        print('sleep 900')
print('sleep 1500')
print('log ab end')
