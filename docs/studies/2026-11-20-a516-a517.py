#!/usr/bin/env python3
"""A-516 overnight short ATM straddle and A-517 wide-opening-range day runner.
Rules, periods and pass criteria are the A-516 / A-517 ledger rows, registered before this file ran.
Read-only: index/VIX cache in .local/a414/data, option bars from hist.candle on the Mac DB.
Usage: python3 docs/studies/2026-11-20-a516-a517.py  (writes .local/a516/result.txt and rows.json)"""
import csv, io, json, math, os, random, statistics, subprocess, sys
from collections import defaultdict

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
DATA = os.path.join(ROOT, '.local', 'a414', 'data')
OUT = os.path.join(ROOT, '.local', 'a516')
STEP = {'NIFTY': 50, 'SENSEX': 100}
LOT = {'NIFTY': 65, 'SENSEX': 20}
PERIODS = [('P1', '2024-10-01', '2025-06-30'), ('P2', '2025-07-01', '2025-12-31'), ('P3', '2026-01-01', '2026-09-25')]
HELD_OUT = {'2026-09-22', '2026-09-23', '2026-09-24', '2026-09-25'}
START, END = '2024-10-01', '2026-09-25'


def sql(q):
    r = subprocess.run(["docker", "exec", "autotrade-postgres", "psql", "-U", "autotrade", "-d", "autotrade", "-XAt", "-c",
                        "copy (" + q + ") to stdout csv"], capture_output=True, text=True, check=True)
    return list(csv.reader(io.StringIO(r.stdout)))


def hm(s):
    h, m = s.split(':')[:2]
    return int(h) * 60 + int(m)


def period(d):
    for p, a, b in PERIODS:
        if a <= d <= b:
            return p
    return None


def load_idx(u):
    idx = defaultdict(dict)
    for ts, o, h, l, c in csv.reader(open(os.path.join(DATA, f'idx_{u}.csv'))):
        d, t = ts.split()
        if '09:15' <= t <= '15:29':
            idx[d][hm(t)] = (float(o), float(h), float(l), float(c))
    return idx


def load_vix():
    v = defaultdict(dict)
    for ts, c in csv.reader(open(os.path.join(DATA, 'vix.csv'))):
        d, t = ts.split()
        v[d][hm(t)] = float(c)
    return v


def at(series, t, back=6):
    """Close at minute t, else the last close within `back` minutes before."""
    for k in range(t, t - back - 1, -1):
        if k in series:
            return series[k]
    return None


def expiries(u):
    return sorted(r[0] for r in sql(f"select distinct expiry::text from hist.candle where underlying='{u}' and kind='OPTION' "
                                     f"and expiry is not null"))


def boot(vals, keys, n=2000, seed=516):
    """Mean and 95 % CI, resampling days (keys) with all their values."""
    byk = defaultdict(list)
    for v, k in zip(vals, keys):
        byk[k].append(v)
    ks = list(byk)
    rnd = random.Random(seed)
    ms = []
    for _ in range(n):
        xs = [v for k in rnd.choices(ks, k=len(ks)) for v in byk[k]]
        ms.append(sum(xs) / len(xs))
    ms.sort()
    return sum(vals) / len(vals), ms[int(0.025 * n)], ms[int(0.975 * n) - 1]


# ---------------------------------------------------------------- A-516

def a516(u, idx, days, exps, log):
    nights = []
    for i, d in enumerate(days[:-1]):
        n = days[i + 1]
        if d < START or n > END or d in HELD_OUT or n in HELD_OUT:
            continue
        e = next((x for x in exps if x > d), None)
        if e is None:
            continue
        ser_d = {k: v[3] for k, v in idx[d].items()}
        spot = at(ser_d, hm('15:25'))
        if spot is None:
            continue
        K = round(spot / STEP[u]) * STEP[u]
        rows = sql(f"""select strike, option_type, to_char(bar_start at time zone 'Asia/Kolkata','YYYY-MM-DD HH24:MI'), close
            from hist.candle where underlying='{u}' and kind='OPTION' and expiry='{e}'
            and ((bar_start >= '{d} 15:13+05:30' and bar_start <= '{d} 15:29+05:30')
              or (bar_start >= '{n} 09:15+05:30' and bar_start <= '{n} 10:01+05:30'))""")
        px = defaultdict(lambda: defaultdict(dict))        # (strike, type) -> day -> minute -> close
        for s, ty, ts, c in rows:
            dd, tt = ts.split()
            if float(c) > 0:
                px[(float(s), ty)][dd][hm(tt)] = float(c)
        def leg(k, ty, day, t):
            return at(px.get((float(k), ty), {}).get(day, {}), t)
        sce, spe = leg(K, 'CE', d, hm('15:25')), leg(K, 'PE', d, hm('15:25'))
        if sce is None or spe is None:
            log['A-516 skip: no 15:25 straddle'] += 1
            continue
        credit = sce + spe
        ser_n = {k: v for k, v in idx[n].items()}
        gap = (ser_n[min(ser_n)][0] / at({k: v[3] for k, v in idx[d].items()}, hm('15:29')) - 1) if ser_n else None
        rec = dict(u=u, d=d, n=n, e=e, K=K, credit=credit, sce=sce, spe=spe, gap=gap,
                   dte=sum(1 for x in days if d < x <= e), weekend=(n > d and (
                       __import__('datetime').date.fromisoformat(n) - __import__('datetime').date.fromisoformat(d)).days > 1))
        for lab, t in (('x0920', '09:20'), ('x0916', '09:16'), ('x0930', '09:30'), ('x1000', '10:00')):
            bce, bpe = leg(K, 'CE', n, hm(t)), leg(K, 'PE', n, hm(t))
            if bce is None or bpe is None:
                rec[lab] = None
                continue
            pts = credit - bce - bpe
            res = {}
            for c_lab, c in (('light', 0.005), ('base', 0.01), ('stress', 0.02)):
                cost = sum(max(c * p, 0.05) for p in (sce, spe, bce, bpe))
                res[c_lab] = (pts - cost) * LOT[u]
            res['pts'] = pts
            rec[lab] = res
        # iron fly, descriptive: wings at the nearest stored strikes at least one credit away
        strikes = sorted({k for (k, ty) in px if ty == 'CE'} & {k for (k, ty) in px if ty == 'PE'})
        wc = next((k for k in strikes if k >= K + credit), None)
        wp = next((k for k in reversed(strikes) if k <= K - credit), None)
        if wc is not None and wp is not None and rec['x0920']:
            a, b = leg(wc, 'CE', d, hm('15:25')), leg(wp, 'PE', d, hm('15:25'))
            c_, d_ = leg(wc, 'CE', n, hm('09:20')), leg(wp, 'PE', n, hm('09:20'))
            if None not in (a, b, c_, d_):
                bce, bpe = leg(K, 'CE', n, hm('09:20')), leg(K, 'PE', n, hm('09:20'))
                pts = (credit - a - b) - (bce + bpe - c_ - d_)
                cost = sum(max(0.01 * p, 0.05) for p in (sce, spe, bce, bpe, a, b, c_, d_))
                rec['fly'] = dict(base=(pts - cost) * LOT[u], width=max(wc - K, K - wp), net_credit=credit - a - b)
        if rec['x0920'] is None:
            log['A-516 skip: no 09:20 straddle'] += 1
            continue
        nights.append(rec)
        if len(nights) % 50 == 0:
            print(f'{u} nights {len(nights)} ({d})', file=sys.stderr)
    return nights


def report516(nights, w):
    w('# A-516 overnight short ATM straddle\n')
    verdict = {}
    for u in ('NIFTY', 'SENSEX'):
        X = [x for x in nights if x['u'] == u]
        if not X:
            continue
        base = [x['x0920']['base'] for x in X]
        w(f'\n## {u}: {len(X)} nights, {X[0]["d"]} to {X[-1]["d"]}, lot {LOT[u]}\n')
        w('| period | nights | won | total base ₹ | mean base ₹ | mean stressed ₹ | mean light ₹ | mean points before costs | mean credit pts |')
        w('|---|---|---|---|---|---|---|---|---|')
        per_ok = True
        for p, _, _ in PERIODS:
            Y = [x for x in X if period(x['d']) == p]
            if not Y:
                per_ok = False
                continue
            b = [y['x0920']['base'] for y in Y]
            per_ok &= statistics.mean(b) > 0
            w(f"| {p} | {len(Y)} | {sum(v > 0 for v in b)} | {sum(b):,.0f} | {statistics.mean(b):,.0f} | "
              f"{statistics.mean(y['x0920']['stress'] for y in Y):,.0f} | {statistics.mean(y['x0920']['light'] for y in Y):,.0f} | "
              f"{statistics.mean(y['x0920']['pts'] for y in Y):+.2f} | {statistics.mean(y['credit'] for y in Y):.1f} |")
        m, lo, hi = boot(base, [x['d'] for x in X])
        tot = sum(base)
        top5 = sum(sorted(base)[-5:])
        worst = min(base)
        crit = [per_ok, lo > 0, tot - top5 > 0, abs(worst) < tot]
        verdict[u] = all(crit)
        w(f"\nPooled: total ₹{tot:,.0f}, mean ₹{m:,.0f} a night, 95 % day-bootstrap CI [₹{lo:,.0f}, ₹{hi:,.0f}]; "
          f"without the best 5 nights ₹{tot - top5:,.0f}; worst night ₹{worst:,.0f}; best ₹{max(base):,.0f}")
        w(f"Criteria (1) every period > 0: {crit[0]}; (2) CI > 0: {crit[1]}; (3) without best 5 > 0: {crit[2]}; "
          f"(4) worst < total: {crit[3]} -> **{'PASS' if verdict[u] else 'FAIL'}**\n")
        w('Descriptive:')
        for lab in ('x0916', 'x0930', 'x1000'):
            Z = [x[lab]['base'] for x in X if x.get(lab)]
            w(f"- exit {lab[1:3]}:{lab[3:]}: n {len(Z)}, mean base ₹{statistics.mean(Z):,.0f}, total ₹{sum(Z):,.0f}")
        for lab, f in (('weekday nights', lambda x: not x['weekend']), ('weekend / holiday nights', lambda x: x['weekend'])):
            Z = [x['x0920']['base'] for x in X if f(x)]
            if Z:
                w(f"- {lab}: n {len(Z)}, mean ₹{statistics.mean(Z):,.0f}, total ₹{sum(Z):,.0f}")
        for dte in sorted({x['dte'] for x in X}):
            Z = [x['x0920']['base'] for x in X if x['dte'] == dte]
            w(f"- {dte} trading day(s) to expiry at entry: n {len(Z)}, mean ₹{statistics.mean(Z):,.0f}, won {sum(v > 0 for v in Z)}")
        G = sorted(X, key=lambda x: abs(x['gap'] or 0))
        k = len(G) // 4
        for q, Y in enumerate((G[:k], G[k:2 * k], G[2 * k:3 * k], G[3 * k:]), 1):
            w(f"- gap quartile {q} (|gap| {abs(Y[0]['gap'] or 0):.2%}–{abs(Y[-1]['gap'] or 0):.2%}): mean ₹{statistics.mean(y['x0920']['base'] for y in Y):,.0f}")
        F = [x['fly']['base'] for x in X if x.get('fly')]
        if F:
            w(f"- iron fly (wings ≥ 1 credit away), n {len(F)}: mean ₹{statistics.mean(F):,.0f}, total ₹{sum(F):,.0f}, worst ₹{min(F):,.0f}")
        w('- worst 5 nights: ' + '; '.join(f"{x['d']}→{x['n']} ₹{x['x0920']['base']:,.0f} (gap {x['gap']:+.2%})"
                                         for x in sorted(X, key=lambda x: x['x0920']['base'])[:5]))
        w('- best 5 nights: ' + '; '.join(f"{x['d']}→{x['n']} ₹{x['x0920']['base']:,.0f} (gap {x['gap']:+.2%})"
                                        for x in sorted(X, key=lambda x: -x['x0920']['base'])[:5]))
    return verdict


# ---------------------------------------------------------------- A-517

def a517(u, idx, days, exps, vix, log):
    trades = []
    for d in days:
        if d < START or d > END or d in HELD_OUT:
            continue
        bars = idx[d]
        orb = [bars[k] for k in bars if hm('09:15') <= k < hm('09:45')]
        if len(orb) < 20 or hm('09:15') not in bars:
            log['A-517 skip: short opening range'] += 1
            continue
        vv = [vix[d][k] for k in vix.get(d, {}) if k <= hm('09:44')]
        if not vv:
            log['A-517 skip: no VIX'] += 1
            continue
        v = vix[d][max(k for k in vix[d] if k <= hm('09:44'))]
        o = bars[hm('09:15')][0]
        orh, orl = max(b[1] for b in orb), min(b[2] for b in orb)
        r = (orh - orl) / (o * v / 100 / math.sqrt(252))
        mid = (orh + orl) / 2
        ent = None
        for t in range(hm('09:45'), hm('12:00') + 1):
            if t in bars:
                c = bars[t][3]
                if c > orh:
                    ent = (t, 'CE', c); break
                if c < orl:
                    ent = (t, 'PE', c); break
        if ent is None:
            continue
        t0, side, c0 = ent
        tx = hm('15:15')
        for t in range(t0 + 1, hm('15:15') + 1):
            if t in bars and ((side == 'CE' and bars[t][3] < mid) or (side == 'PE' and bars[t][3] > mid)):
                tx = t; break
        e = next((x for x in exps if x >= d), None)
        K = round(c0 / STEP[u]) * STEP[u]
        rows = sql(f"""select to_char(bar_start at time zone 'Asia/Kolkata','HH24:MI'), close from hist.candle
            where underlying='{u}' and kind='OPTION' and expiry='{e}' and strike={K} and option_type='{side}'
            and bar_start >= '{d} 09:15+05:30' and bar_start <= '{d} 15:29+05:30'""")
        ser = {hm(t): float(c) for t, c in rows if float(c) > 0}
        a, b = at(ser, t0), at(ser, tx)
        if a is None or b is None:
            log['A-517 skip: no option price'] += 1
            continue
        buy, sell = a * 1.01, b * 0.99
        ret = (sell - buy) / buy - 0.0008
        trades.append(dict(u=u, d=d, r=r, wide=r > 0.65, side=side, t_in=t0, t_out=tx, stop=tx < hm('15:15'),
                           K=K, e=e, expiry_day=(e == d), opt_in=a, opt_out=b, ret=ret, inr=ret * buy * LOT[u]))
    return trades


def report517(T, w):
    w('\n\n# A-517 wide-opening-range day runner\n')
    W = [x for x in T if x['wide']]
    O = [x for x in T if not x['wide']]
    w(f'{len(T)} trades: WIDE {len(W)}, OTHER {len(O)}\n')
    w('| period | WIDE n | WIDE mean ret | WIDE won | WIDE ₹ total | OTHER n | OTHER mean ret | OTHER ₹ total |')
    w('|---|---|---|---|---|---|---|---|')
    per_ok = True
    for p, _, _ in PERIODS:
        a = [x for x in W if period(x['d']) == p]
        b = [x for x in O if period(x['d']) == p]
        ma = statistics.mean(x['ret'] for x in a) if a else float('nan')
        per_ok &= bool(a) and ma > 0
        w(f"| {p} | {len(a)} | {ma:+.2%} | {sum(x['ret'] > 0 for x in a)} | {sum(x['inr'] for x in a):,.0f} | {len(b)} | "
          f"{statistics.mean(x['ret'] for x in b) if b else float('nan'):+.2%} | {sum(x['inr'] for x in b):,.0f} |")
    # WIDE - OTHER, day bootstrap (dates resampled, both indices of a date together)
    byd = defaultdict(list)
    for x in T:
        byd[x['d']].append(x)
    ds = list(byd)
    rnd = random.Random(517)
    diff = statistics.mean(x['ret'] for x in W) - statistics.mean(x['ret'] for x in O)
    bs = []
    for _ in range(2000):
        xs = [x for d in rnd.choices(ds, k=len(ds)) for x in byd[d]]
        a = [x['ret'] for x in xs if x['wide']]
        b = [x['ret'] for x in xs if not x['wide']]
        if a and b:
            bs.append(statistics.mean(a) - statistics.mean(b))
    bs.sort()
    lo, hi = bs[int(0.025 * len(bs))], bs[int(0.975 * len(bs)) - 1]
    wr = sorted(x['ret'] for x in W)
    top5 = sorted(W, key=lambda x: -x['ret'])[:5]
    no5 = sum(x['inr'] for x in W) - sum(x['inr'] for x in top5)
    crit = [per_ok, diff > 0 and lo > 0, no5 > 0]
    w(f"\nWIDE mean {statistics.mean(wr):+.2%} (median {wr[len(wr) // 2]:+.2%}), ₹ total {sum(x['inr'] for x in W):,.0f}; "
      f"OTHER mean {statistics.mean(x['ret'] for x in O):+.2%}, ₹ total {sum(x['inr'] for x in O):,.0f}")
    w(f"WIDE − OTHER {diff:+.2%}, 95 % day-bootstrap CI [{lo:+.2%}, {hi:+.2%}]; WIDE ₹ without its best 5 days {no5:,.0f}")
    w(f"Criteria (1) WIDE > 0 every period: {crit[0]}; (2) WIDE − OTHER > 0, CI > 0: {crit[1]}; (3) without best 5 > 0: {crit[2]} "
      f"-> **{'PASS' if all(crit) else 'FAIL'}**\n")
    w('Descriptive:')
    for u in ('NIFTY', 'SENSEX'):
        for lab, f in (('WIDE', lambda x: x['wide']), ('OTHER', lambda x: not x['wide'])):
            Z = [x for x in T if x['u'] == u and f(x)]
            if Z:
                w(f"- {u} {lab}: n {len(Z)}, mean {statistics.mean(x['ret'] for x in Z):+.2%}, ₹ {sum(x['inr'] for x in Z):,.0f}, "
                  f"stopped {sum(x['stop'] for x in Z)}")
    for lab, f in (('expiry-day WIDE', lambda x: x['wide'] and x['expiry_day']), ('non-expiry WIDE', lambda x: x['wide'] and not x['expiry_day'])):
        Z = [x for x in T if f(x)]
        if Z:
            w(f"- {lab}: n {len(Z)}, mean {statistics.mean(x['ret'] for x in Z):+.2%}, ₹ {sum(x['inr'] for x in Z):,.0f}")
    return all(crit)


def main():
    os.makedirs(OUT, exist_ok=True)
    vix = load_vix()
    log = defaultdict(int)
    nights, trades = [], []
    for u in ('NIFTY', 'SENSEX'):
        idx = load_idx(u)
        days = sorted(d for d in idx if hm('15:25') in idx[d] or any(k >= hm('15:20') for k in idx[d]))
        exps = expiries(u)
        print(u, 'days', len(days), 'expiries', len(exps), file=sys.stderr)
        nights += a516(u, idx, days, exps, log)
        trades += a517(u, idx, days, exps, vix, log)
    lines = []
    w = lambda s: lines.append(s)
    v = report516(nights, w)
    v2 = report517(trades, w)
    w(f"\nSkips: {dict(log)}")
    open(os.path.join(OUT, 'result.txt'), 'w').write('\n'.join(lines) + '\n')
    json.dump(dict(nights=nights, trades=trades), open(os.path.join(OUT, 'rows.json'), 'w'))
    print('\n'.join(lines))


if __name__ == '__main__':
    main()
