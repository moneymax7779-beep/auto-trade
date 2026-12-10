"""A-511: CPR width as a day-type forecast (descriptive). As registered in docs/EXPERIMENT-LEDGER.md."""
import csv, io, json, random, subprocess
from collections import defaultdict
HELD = {'2026-09-22', '2026-09-23', '2026-09-24', '2026-09-25'}
IDX = ['NIFTY', 'SENSEX']
def sql(q):
    r = subprocess.run(["docker", "exec", "autotrade-postgres", "psql", "-U", "autotrade", "-d", "autotrade", "-XAt",
                        "-c", "copy (" + q + ") to stdout csv header"], capture_output=True, text=True, check=True)
    return list(csv.DictReader(io.StringIO(r.stdout)))
def load(u):
    rows = sql(f"""select (bar_start at time zone 'Asia/Kolkata')::date::text d,
        to_char(bar_start at time zone 'Asia/Kolkata','HH24:MI') m, open o, high h, low l, close c
        from hist.candle where underlying='{u}' and kind='INDEX' and source='upstox-v3'
        and bar_start >= '2024-01-01' and (bar_start at time zone 'Asia/Kolkata')::date <= '2026-10-06'
        and to_char(bar_start at time zone 'Asia/Kolkata','HH24:MI') between '09:15' and '15:29'
        order by bar_start""")
    days = defaultdict(list)
    for r in rows:
        if r['d'] in HELD: continue
        days[r['d']].append((r['m'], float(r['o']), float(r['h']), float(r['l']), float(r['c'])))
    dropped = {d: len(v) for d, v in days.items() if len(v) < 300}
    print(u, 'sessions', len(days), 'dropped (<300 min):', dropped)
    return {d: v for d, v in sorted(days.items()) if len(v) >= 300}
def rank(x, hist):  # percentile rank of x among hist
    return sum(1 for h in hist if h < x) / len(hist)
def tercile(r): return 'N' if r < 1/3 else ('W' if r > 2/3 else 'M')
rec = []
for u in IDX:
    D = load(u); ds = list(D)
    info = {}
    for d in ds:
        b = D[d]; H = max(x[2] for x in b); L = min(x[3] for x in b); O = b[0][1]; C = b[-1][4]
        info[d] = dict(H=H, L=L, O=O, C=C, first=b[0][0], last=b[-1][0])
    # CPR only from the previous KEPT session; skip a day if the previous calendar session was dropped/held
    widths, ranges, locs = [], [], []
    for i in range(1, len(ds)):
        p, d = info[ds[i - 1]], info[ds[i]]
        P = (p['H'] + p['L'] + p['C']) / 3; BC = (p['H'] + p['L']) / 2; TC = 2 * P - BC
        w = abs(TC - BC) / P; rng = (p['H'] - p['L']) / P; loc = abs(2 * (p['C'] - p['L']) / (p['H'] - p['L']) - 1)
        row = None
        if len(widths) >= 60:
            hw, hr, hl = widths[-60:], ranges[-60:], locs[-60:]
            prev20 = [info[x]['H'] - info[x]['L'] for x in ds[max(0, i - 20):i]]
            b = D[ds[i]]; lo, hi = min(TC, BC), max(TC, BC)
            inside_after = any(x[0] >= '09:30' and x[3] <= hi and x[2] >= lo for x in b)
            row = dict(idx=u, d=ds[i], w=w, wt=tercile(rank(w, hw)), rt=tercile(rank(rng, hr)), lt=tercile(rank(loc, hl)),
                       trend=abs(d['C'] - d['O']) / (d['H'] - d['L']) >= 0.5, eff=abs(d['C'] - d['O']) / (d['H'] - d['L']),
                       rr=(d['H'] - d['L']) / (sum(prev20) / len(prev20)), oc=abs(d['C'] - d['O']) / d['O'] * 100,
                       virgin=not inside_after, P=P, TC=TC, BC=BC, prevH=p['H'], prevL=p['L'], prevC=p['C'],
                       O=d['O'], C=d['C'], H=d['H'], L=d['L'])
            rec.append(row)
        widths.append(w); ranges.append(rng); locs.append(loc)
def per(d): return 'P1' if d < '2025-01-01' else ('P2' if d < '2026-01-01' else 'P3')
for r in rec: r['per'] = per(r['d'])
json.dump(rec, open('rows.json', 'w'))
def rate(rs, k='trend'): return (sum(1 for r in rs if r[k]) / len(rs)) if rs else float('nan')
def mean(rs, k): return sum(r[k] for r in rs) / len(rs) if rs else float('nan')
L = [f"A-511 rows: {len(rec)} index-days ({rec[0]['d']}..{rec[-1]['d']}), held-out excluded"]
def table(sel, label):
    L.append(f"\n{label}")
    for t in 'NMW':
        rs = [r for r in sel if r['wt'] == t]
        L.append(f"  CPR {t}: n={len(rs):4d} trend {rate(rs)*100:5.1f} %  eff {mean(rs,'eff'):.3f}  range ratio {mean(rs,'rr'):.3f}"
                 f"  |O->C| {mean(rs,'oc'):.3f} %  CPR untouched after 09:30 {rate(rs,'virgin')*100:5.1f} %")
    n = [r for r in sel if r['wt'] == 'N']; w = [r for r in sel if r['wt'] == 'W']
    diff = (rate(n) - rate(w)) * 100
    L.append(f"  narrow - wide trend rate: {diff:+.1f} pp"); return diff
diffs = {}
for p in ('P1', 'P2', 'P3'):
    diffs[p] = table([r for r in rec if r['per'] == p], f"{p} pooled")
pooled = table(rec, "ALL pooled")
for u in IDX: table([r for r in rec if r['idx'] == u], f"ALL {u} (reported)")
# bootstrap by day (cluster both indices of a day)
random.seed(511)
byday = defaultdict(list)
for r in rec: byday[r['d']].append(r)
days = list(byday); bs = []
for _ in range(2000):
    s = [x for d in random.choices(days, k=len(days)) for x in byday[d]]
    n = [r for r in s if r['wt'] == 'N']; w = [r for r in s if r['wt'] == 'W']
    bs.append((rate(n) - rate(w)) * 100)
bs.sort(); lo, hi = bs[49], bs[1949]
L.append(f"\npooled narrow-wide {pooled:+.1f} pp, day-bootstrap 95 % CI [{lo:+.1f}, {hi:+.1f}]")
strat = {}
for t in 'NMW':
    rs = [r for r in rec if r['rt'] == t]
    n = [r for r in rs if r['wt'] == 'N']; w = [r for r in rs if r['wt'] == 'W']
    strat[t] = (rate(n) - rate(w)) * 100
    L.append(f"  within prior-day-range tercile {t}: n={len(rs)} (narrow {len(n)}, wide {len(w)}) narrow-wide {strat[t]:+.1f} pp")
L.append("\ncontrols (reported): trend rate by prior-day-range tercile and prior-close-location tercile")
for k, nm in (('rt', 'prior range'), ('lt', 'prior close |2pos-1|')):
    L.append("  " + nm + ": " + "  ".join(f"{t}: {rate([r for r in rec if r[k]==t])*100:.1f} % (n={sum(1 for r in rec if r[k]==t)})" for t in 'NMW'))
c1 = all(diffs[p] >= 10 for p in diffs); c2 = lo > 0; c3 = all(v > 0 for v in strat.values())
L.append(f"\n(1) each period >= +10 pp: {c1} {[round(diffs[p],1) for p in diffs]}   (2) CI > 0: {c2}   (3) within range terciles > 0: {c3}")
L.append("VERDICT: " + ("PASS" if c1 and c2 and c3 else "FAIL"))
print('\n'.join(L)); open('result.txt', 'w').write('\n'.join(L) + '\n')
