# X1b: two-condition rules from the gate design (layers 1-4); specified after seeing the single-feature screen (stated in the study)
import csv, collections, random, itertools
rows = list(csv.DictReader(open('features.csv')))
alldays = sorted({r['day'] for r in rows}); H1 = set(alldays[:23])
def f(r, c):
    try: v = float(r[c]); return v if v == v else None
    except: return None
def run(sub, cond):
    P = collections.defaultdict(list)
    for r in rows:
        if sub == 'all' or (sub == '0dte') == (r['dte'] == '0'): P[r['pos']].append(r)
    tot = h1 = h2 = 0.0; n = 0
    for p, ms in P.items():
        for r in ms:
            if cond(r):
                g = -float(r['hold_value']); tot += g; n += 1; h1 += g if r['day'] in H1 else 0; h2 += g if r['day'] not in H1 else 0
                break
    return tot, h1, h2, n, P
def ok(*vals): return all(v is not None for v in vals)
H = []
for a, b in itertools.product((-0.5, -1, -1.5, -2, -3), (0, -5, -10, -20)):
    H.append((f"thesis: idx_progress<={a} & pnl<={b}%", lambda r, a=a, b=b: ok(f(r,'idx_progress'), f(r,'pnl_pct')) and f(r,'idx_progress') <= a and f(r,'pnl_pct') <= b))
for a, b in itertools.product((1, 1.5, 2, 3), (5, 10, 20)):
    H.append((f"structure: idx_pullback>={a}sd & held>={b}m", lambda r, a=a, b=b: ok(f(r,'idx_pullback')) and f(r,'idx_pullback') >= a and f(r,'min_held') >= b))
for a, b in itertools.product((0.2, 0.3, 0.5, 0.8), (0, -0.5)):
    H.append((f"decay: decay_ratio>={a} & idx_mom15<={b}", lambda r, a=a, b=b: ok(f(r,'decay_ratio'), f(r,'idx_mom15')) and f(r,'decay_ratio') >= a and f(r,'idx_mom15') <= b))
for a, b in itertools.product((100, 150, 200), (0, -2, -4)):
    H.append((f"book: book_prem>={a}% & day_side<={b}", lambda r, a=a, b=b: ok(f(r,'day_side')) and f(r,'book_prem_pct') >= a and f(r,'day_side') <= b))
for g, t in itertools.product((40, 60, 80), (0.3, 0.4, 0.5)):
    H.append((f"range-day giveback: giveback>={g} & trendness<={t}", lambda r, g=g, t=t: ok(f(r,'giveback'), f(r,'trendness')) and f(r,'giveback') >= g and f(r,'trendness') <= t))
for g, t in itertools.product((40, 60), (0.9, 1.2)):
    H.append((f"quiet-prev giveback: giveback>={g} & prev_range>={t}", lambda r, g=g, t=t: ok(f(r,'giveback'), f(r,'prev_range_pct')) and f(r,'giveback') >= g and f(r,'prev_range_pct') >= t))
random.seed(11)
for sub in ('all', '0dte'):
    res = []
    for name, cond in H:
        tot, h1, h2, n, P = run(sub, cond)
        if n < 10: continue
        pl = sorted(sum(-float(random.choice(P[p])['hold_value']) for p in random.sample(list(P), n)) for _ in range(300))[285]
        res.append((name, n, tot, h1, h2, pl))
    passed = [x for x in res if x[3] > 0 and x[4] > 0]
    print(f"\n[{sub}] rules {len(res)}  both halves > 0: {len(passed)}  and > placebo p95: {sum(x[2] > x[5] for x in passed)}")
    print(f"{'rule':<52}{'n':>4}{'total':>12}{'H1':>11}{'H2':>11}{'plac95':>10}")
    for x in sorted(res, key=lambda x: -min(x[3], x[4]))[:12]:
        print(f"{x[0]:<52}{x[1]:>4}{x[2]:>12,.0f}{x[3]:>11,.0f}{x[4]:>11,.0f}{x[5]:>10,.0f}")
