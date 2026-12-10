# X3 registered tests C1-C6 on bars + exploratory decile screen of the new features + partial-booking grid.
import csv, collections, random, statistics, sys
X2 = '../x2/'
a = list(csv.DictReader(open(X2 + 'features.csv'))); b = list(csv.DictReader(open('feat3.csv')))
assert len(a) == len(b) and all(x['pos'] == y['pos'] and x['m'] == y['m'] for x, y in zip(a, b))
rows = [dict(x, **y) for x, y in zip(a, b)]
def v(r, c):
    try: z = float(r[c]); return z if z == z else None
    except Exception: return None
for r in rows: r['_g'] = -float(r['hold_value'])
days = sorted({r['day'] for r in rows}); H1 = set(days[: len(days) // 2])
P = collections.defaultdict(list)
for r in rows: P[r['pos']].append(r)
pos = {r['pos']: r for r in csv.DictReader(open(X2 + 'pos.csv'))}
alldays = [l.split(',')[0] for l in open(X2 + 'sessions.csv')]
base_day = collections.defaultdict(float)
for p in pos.values(): base_day[p['d']] += float(p['net'])
random.seed(11); plist = list(P)
pc = {}
def placebo(n, frac=1.0):
    if n not in pc:
        pc[n] = sorted(sum(random.choice(P[p])['_g'] for p in random.sample(plist, n)) for _ in range(400))[380]
    return pc[n] * frac
def first(cond):
    """effect by position: (minute index, gain) of the first minute cond holds"""
    hits = {}
    for p, ms in P.items():
        for j, r in enumerate(ms):
            if cond(r): hits[p] = j; break
    return hits
def stats(effect_by_pos):
    tot = h1 = 0.0; byday = collections.defaultdict(float)
    for p, g in effect_by_pos.items():
        d = P[p][0]['day']; tot += g; byday[d] += g
        if d in H1: h1 += g
    return tot, h1, tot - h1, byday
def ratio(byday, half=None):
    xs = [base_day[d] + byday.get(d, 0) for d in alldays if half is None or (d in H1) == half]
    return statistics.mean(xs) / statistics.pstdev(xs)
def report(name, eff, n, frac):
    tot, h1, h2, byday = stats(eff); pl = placebo(n, frac) if n else 0
    ok = tot > 0 and h1 > 0 and h2 > 0 and tot > pl
    r0 = (ratio({}, True), ratio({}, False)); r1 = (ratio(byday, True), ratio(byday, False))
    print(f"{name:<44} n={n:>5} total {tot:>12,.0f} H1 {h1:>11,.0f} H2 {h2:>11,.0f} plac95 {pl:>10,.0f} "
          f"mean/sd H1 {r0[0]:.3f}->{r1[0]:.3f} H2 {r0[1]:.3f}->{r1[1]:.3f}  {'PASS' if ok else 'FAIL'}")
    return tot, h1, h2, byday, ok
def full(cond):
    h = first(cond); return {p: P[p][j]['_g'] for p, j in h.items()}, len(h)
def half(cond, f=0.5):
    h = first(cond); return {p: f * P[p][j]['_g'] for p, j in h.items()}, len(h)
def book_then_be(level, f=0.5):
    eff = {}; n = 0
    for p, ms in P.items():
        for j, r in enumerate(ms):
            pn = v(r, 'pnl_pct')
            if pn is not None and pn >= level:
                g = f * r['_g']; n += 1
                for r2 in ms[j + 1:]:
                    q = v(r2, 'pnl_pct')
                    if q is not None and q <= 0: g += (1 - f) * r2['_g']; break
                eff[p] = g; break
    return eff, n
if 'reg' in sys.argv or len(sys.argv) == 1:
    print(f"{len(P)} positions, {len(days)} days with positions, {len(alldays)} days; baseline net {sum(base_day.values()):,.0f}")
    ge = lambda c, t: (lambda r: v(r, c) is not None and v(r, c) >= t)
    REG = [
     ('C1 delta+gamma move < 15-min decay', lambda r: v(r, 'c1_gap') is not None and v(r, 'c1_gap') < 0, 'full'),
     ('C2 book half +20% at level ahead', lambda r: (v(r,'pnl_pct') or -1) >= 20 and v(r,'lvl_ahead_sig') is not None and v(r,'lvl_ahead_sig') <= 0.25, 'half'),
     ('C3 own OI +2% & opposite OI falling (15m)', lambda r: v(r,'own_oi_chg15') is not None and v(r,'own_oi_chg15') > 2 and v(r,'opp_oi_chg15') < 0, 'full'),
     ('C4 sister index -1 sig against, own < 0.5', lambda r: v(r,'sis_mom15') is not None and v(r,'sis_mom15') <= -1 and v(r,'own_mom15_sig') < 0.5, 'full'),
     ('C4b breadth against (< 30 % with)', lambda r: v(r,'breadth_with') is not None and v(r,'breadth_with') < 0.30, 'full'),
     ('C5 book half +20% after 1.0x ADR range', lambda r: (v(r,'pnl_pct') or -1) >= 20 and v(r,'range_adr') is not None and v(r,'range_adr') >= 1.0, 'half'),
    ]
    for name, cond, kind in REG:
        eff, n = full(cond) if kind == 'full' else half(cond)
        report(name, eff, n, 1.0 if kind == 'full' else 0.5)
    eff, n = book_then_be(50); report('C6 book half +50%, rest breakeven', eff, n, 0.5)
    print('-- sensitivity (not registered): C1 with calendar-time decay')
    eff, n = full(lambda r: v(r, 'c1cal_gap') is not None and v(r, 'c1cal_gap') < 0); report('C1cal', eff, n, 1.0)
    print('-- exploratory partial booking grid')
    for lvl in (10, 20, 30, 50, 75, 100, 150):
        for f in (0.33, 0.5):
            eff, n = half(lambda r, l=lvl: (v(r, 'pnl_pct') or -1e9) >= l, f); report(f'book {f:.2f} at +{lvl}%, rest strategy', eff, n, f)
            eff, n = book_then_be(lvl, f); report(f'book {f:.2f} at +{lvl}%, rest breakeven', eff, n, f)
    print('-- size reference: the same book at 75 % size (mean/sd is size-free; shown for the absolute cut)')
if 'screen' in sys.argv:
    NEW = [c for c in b[0] if c not in ('pos', 'm')]
    res = []
    for c in NEW:
        vals = sorted(x for x in (v(r, c) for r in rows) if x is not None)
        if len(set(vals)) < 3: continue
        ths = sorted(set(vals[int(len(vals) * q / 10)] for q in range(1, 10)))
        for geq in (True, False):
            line = []
            for t in ths:
                h = first(lambda r: v(r, c) is not None and (v(r, c) >= t if geq else v(r, c) <= t))
                n = len(h)
                if n < 15: line.append(None); continue
                tot, h1, h2, _ = stats({p: P[p][j]['_g'] for p, j in h.items()})
                line.append((t, n, tot, h1, h2, placebo(n)))
            for j, x in enumerate(line):
                if not x: continue
                t, n, tot, h1, h2, pl = x
                both = h1 > 0 and h2 > 0
                nb = [line[k] for k in (j - 1, j + 1) if 0 <= k < len(line) and line[k]]
                stable = both and any(y[3] > 0 and y[4] > 0 for y in nb)
                res.append((c, '>=' if geq else '<=', t, n, tot, h1, h2, pl, both, tot > pl, stable))
    print(f"exploratory: {len(res)} rules; both halves {sum(r[8] for r in res)}; both+placebo {sum(r[8] and r[9] for r in res)}; "
          f"+stable {sum(r[8] and r[9] and r[10] for r in res)}")
    for r in sorted(res, key=lambda r: -min(r[5], r[6]))[:25]:
        print(f"{r[0]:<18}{r[1]:>3}{r[2]:>10.3f}{r[3]:>6}{r[4]:>12,.0f}{r[5]:>11,.0f}{r[6]:>11,.0f}{r[7]:>11,.0f}  "
              + ('B' if r[8] else '-') + ('P' if r[9] else '-') + ('S' if r[10] else '-'))
    w = csv.writer(open('screen3.csv', 'w')); w.writerow('feat op t n tot h1 h2 p95 both beats stable'.split()); w.writerows(res)
