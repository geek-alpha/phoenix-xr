import re, io, sys

path = sys.argv[1] if len(sys.argv) > 1 else 'nvdbg.log'
lines = io.open(path, encoding='utf-8', errors='replace').read().splitlines()

j8, hn, grip, pinch, target = [], [], [], [], []
for l in lines:
    m = re.search(r'j8=(-?[\d.]+),(-?[\d.]+)', l)
    j8.append((float(m.group(1)), float(m.group(2))) if m else None)
    m = re.search(r'hn=(\d+)/(\d+)', l)
    hn.append((int(m.group(1)), int(m.group(2))) if m else None)
    m = re.search(r'grip=([\d.]+)/([\d.]+)', l)
    grip.append((float(m.group(1)), float(m.group(2))) if m else None)
    m = re.search(r'pinch=([\d.]+)/([\d.]+)', l)
    pinch.append((float(m.group(1)), float(m.group(2))) if m else None)
    m = re.search(r'目标=(.)', l)
    target.append(m.group(1) if m else '?')

n = len(lines)
print('lines', n, 'with j8', sum(1 for x in j8 if x))

# longest identical j8 streak = hand data frozen
run = mx = 1
for i in range(1, n):
    if j8[i] and j8[i] == j8[i-1]:
        run += 1
        mx = max(mx, run)
    else:
        run = 1
print('longest frozen j8 streak (lines @400ms):', mx, '=', round(mx * 0.4, 1), 's')

# per-line jump of the index tip in screen units
jumps = []
for i in range(1, n):
    a, b = j8[i-1], j8[i]
    if a and b:
        jumps.append(((b[0]-a[0])**2 + (b[1]-a[1])**2) ** 0.5)
if jumps:
    jumps.sort()
    print('j8 step: median %.3f  p90 %.3f  max %.3f (screen widths per 400ms)' % (
        jumps[len(jumps)//2], jumps[int(len(jumps)*0.9)], jumps[-1]))
    print('steps > 0.10 screen:', sum(1 for x in jumps if x > 0.10), '/', len(jumps))

# hn = frames each hand has been alive: does it keep moving?
if hn:
    deltas = [hn[i][0] - hn[i-1][0] for i in range(1, n) if hn[i] and hn[i-1]]
    frozen = sum(1 for d in deltas if d == 0)
    print('hn stalled samples:', frozen, '/', len(deltas))

if pinch:
    uniq = len(set(pinch))
    print('distinct pinch values:', uniq, 'sample', pinch[:5])

if target:
    from collections import Counter
    c = Counter(target)
    print('target states:', dict(c))
    flick = sum(1 for i in range(1, len(target)) if target[i] != target[i-1])
    print('target switches:', flick, '=', round(flick / max(1, len(target)) * 100, 1), '% of samples')
