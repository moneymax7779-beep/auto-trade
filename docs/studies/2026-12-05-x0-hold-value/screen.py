# X1 screen: "exit at the first minute feature >= t (or <= t)" for decile thresholds; effect = -(hold value) at that minute
import csv, collections, random, sys
rows = list(csv.DictReader(open('features.csv')))
SUB = sys.argv[1] if len(sys.argv) > 1 else 'all'
if SUB == '0dte': rows = [r for r in rows if r['dte'] == '0']
if SUB == 'non0dte': rows = [r for r in rows if r['dte'] != '0']
days = sorted({r['day'] for r in rows}); alldays = sorted({r['day'] for r in csv.DictReader(open('features.csv'))})
H1 = set(alldays[:23])
P = collections.defaultdict(list)
for r in rows: P[r['pos']].append(r)
skip = {'pos','day','strategy','m','hold_value','dir','book_same_share'}
feats = [c for c in rows[0] if c not in skip]
def val(r, c):
    try: v = float(r[c]); return v if v == v else None
    except: return None
def rule(c, t, ge):
    tot = h1 = h2 = 0.0; n = 0
    for p, ms in P.items():
        for r in ms:
            v = val(r, c)
            if v is not None and (v >= t if ge else v <= t):
                g = -float(r['hold_value']); tot += g; n += 1
                if r['day'] in H1: h1 += g
                else: h2 += g
                break
    return tot, h1, h2, n
random.seed(7); plist = list(P)
def placebo(n, draws=400):
    out = []
    for _ in range(draws):
        out.append(sum(-float(random.choice(P[p])['hold_value']) for p in random.sample(plist, n)))
    out.sort(); return out[int(.95 * draws)]
pcache = {}
res = []
for c in feats:
    v = sorted(x for x in (val(r, c) for r in rows) if x is not None)
    if len(set(v)) < 3: continue
    ths = sorted(set(v[int(len(v) * q / 10)] for q in range(1, 10)))
    for ge in (True, False):
        line = []
        for t in ths:
            tot, h1, h2, n = rule(c, t, ge)
            if n < 15: line.append(None); continue
            if n not in pcache: pcache[n] = placebo(n)
            line.append((t, tot, h1, h2, n, pcache[n]))
        for j, x in enumerate(line):
            if x is None: continue
            t, tot, h1, h2, n, p95 = x
            both = h1 > 0 and h2 > 0
            nb = [line[k] for k in (j - 1, j + 1) if 0 <= k < len(line) and line[k]]
            stable = both and any(y[2] > 0 and y[3] > 0 for y in nb)
            res.append(dict(feat=c, op='>=' if ge else '<=', t=t, n=n, tot=tot, h1=h1, h2=h2, p95=p95, both=both,
                            beats=tot > p95, stable=stable))
tested = len(res); passed = [r for r in res if r['both'] and r['beats']]
print(f"[{SUB}] positions {len(P)}  rules tested {tested}  both halves > 0: {sum(r['both'] for r in res)}  "
      f"both + beats placebo p95: {len(passed)}  + stable neighbour: {sum(r['stable'] and r['beats'] for r in res)}")
print(f"{'feature':<16}{'op':>3}{'thresh':>10}{'n':>5}{'total':>12}{'H1':>11}{'H2':>11}{'plac95':>11}  flags")
for r in sorted(res, key=lambda r: -min(r['h1'], r['h2']))[:25]:
    fl = ('B' if r['both'] else '-') + ('P' if r['beats'] else '-') + ('S' if r['stable'] else '-')
    print(f"{r['feat']:<16}{r['op']:>3}{r['t']:>10.3f}{r['n']:>5}{r['tot']:>12,.0f}{r['h1']:>11,.0f}{r['h2']:>11,.0f}{r['p95']:>11,.0f}  {fl}")
csv.DictWriter(open(f'screen-{SUB}.csv', 'w'), fieldnames=list(res[0])).writeheader()
w = csv.DictWriter(open(f'screen-{SUB}.csv', 'w'), fieldnames=list(res[0])); w.writeheader(); w.writerows(res)
