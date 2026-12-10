# X1: what a gate could know at each labelled minute (all causal: bars ending at or before m)
import csv, collections, math, datetime as dt
UTC = dt.timezone.utc
def key(s): return s[:16]                                   # 'YYYY-MM-DD HH:MM' (UTC)
def tm(s): return dt.datetime.strptime(s[:16], '%Y-%m-%d %H:%M')
nan = float('nan')
# index bars
idx = collections.defaultdict(list)                        # (day,u) -> [(m,o,h,l,c)]
for r in csv.DictReader(open('idx.csv')):
    idx[(r['d'], r['u'])].append((key(r['m']), float(r['o']), float(r['h']), float(r['l']), float(r['c'])))
ipos = {k: {b[0]: i for i, b in enumerate(v)} for k, v in idx.items()}
fut = collections.defaultdict(list)
for r in csv.DictReader(open('fut.csv')):
    fut[(r['d'], r['u'])].append((key(r['m']), float(r['c']), float(r['vol'] or 0), float(r['vwap']) if r['vwap'] else nan))
fpos = {k: {b[0]: i for i, b in enumerate(v)} for k, v in fut.items()}
def at(table, pos, k, m):                                   # newest bar index ending <= m
    t = tm(m)
    for back in range(0, 4):
        i = pos.get(k, {}).get((t - dt.timedelta(minutes=back)).strftime('%Y-%m-%d %H:%M'))
        if i is not None: return i
    return None
OPEN_UTC = '03:46'                                          # first bar ending after 09:15 IST
days = sorted({d for d, u in idx})
def daystats(d, u):
    bars = [b for b in idx[(d, u)] if b[0][11:] >= OPEN_UTC and b[0][11:] <= '10:00']
    if not bars: return None
    return dict(open=bars[0][1], high=max(b[2] for b in bars), low=min(b[3] for b in bars), close=bars[-1][4])
prev_range = {}
for u in ('NIFTY', 'SENSEX'):
    for i, d in enumerate(days):
        p = daystats(days[i-1], u) if i > 0 else None      # 28 Sep: previous day is held-out, left blank
        prev_range[(d, u)] = (p['high'] - p['low']) / p['close'] * 100 if p else nan
pos = {r['pos']: r for r in csv.DictReader(open('pos.csv'))}
mins = {(r['pos'], key(r['m'])): r for r in csv.DictReader(open('minutes2.csv'))}
labels = list(csv.DictReader(open('labels.csv')))
# book: premium held per session-minute, by direction
book = collections.defaultdict(lambda: [0.0, 0.0, 0])        # (session,m) -> [CE prem, PE prem, n]
for r in labels:
    P = pos[r['pos']]; side = P['symbol'].split()[2]
    b = book[(P['session_id'], key(r['m']))]; v = float(r['held']) * float(r['bid'])
    b[0 if side == 'CE' else 1] += v; b[2] += 1
out = []; state = {}
for r in labels:
    p = r['pos']; P = pos[p]; u = P['underlying']; d = r['day']; m = key(r['m']); side = P['symbol'].split()[2]
    dirn = 1 if side == 'CE' else -1; M = mins[(p, m)]
    bid = float(r['bid']); ask = float(r['ask']); cost = float(r['avg_cost']); held = float(r['held'])
    s = state.setdefault(p, dict(peak=0, bids=[], iv0=None, idx0=None, best=None))
    s['peak'] = max(s['peak'], bid); s['bids'].append(bid)
    iv = float(M['iv']) if M['iv'] else nan
    if s['iv0'] is None: s['iv0'] = iv
    k = (d, u); i = at(idx, ipos, k, m); bars = idx[k]
    f = dict(pos=p, day=d, strategy=r['strategy'], m=m, hold_value=float(r['hold_value']), dir=dirn)
    f['pnl_pct'] = (bid / cost - 1) * 100
    f['dd_pct'] = (s['peak'] - bid) / s['peak'] * 100
    f['giveback'] = (s['peak'] - bid) / (s['peak'] - cost) * 100 if s['peak'] > cost * 1.05 else nan
    f['min_held'] = float(r['min_held'])
    ist = tm(m) + dt.timedelta(hours=5, minutes=30)
    f['tod'] = (ist.hour * 60 + ist.minute) - (9 * 60 + 15)
    f['min_to_close'] = 15 * 60 + 30 - (ist.hour * 60 + ist.minute)
    MON = {x: j + 1 for j, x in enumerate('JAN FEB MAR APR MAY JUN JUL AUG SEP OCT NOV DEC'.split())}
    a = P['symbol'].split(); f['dte'] = (dt.date(2000 + int(a[5]), MON[a[4]], int(a[3])) - dt.date.fromisoformat(d)).days
    f['spread_pct'] = (ask - bid) / ((ask + bid) / 2) * 100
    f['depth_ratio'] = float(M['bidq']) / held if M['bidq'] else nan
    tb, ts_ = float(M['tbq'] or 0), float(M['tsq'] or 0)
    f['buy_share'] = tb / (tb + ts_) if tb + ts_ > 0 else nan
    f['iv_chg'] = (iv - s['iv0']) * 100 if s['iv0'] == s['iv0'] else nan
    f['delta_abs'] = abs(float(M['delta'])) if M['delta'] else nan
    f['opt_mom5'] = (bid / s['bids'][-6] - 1) * 100 if len(s['bids']) > 5 else nan
    if i is not None and i >= 30:
        c = bars[i][4]; rets = [math.log(bars[j][4] / bars[j-1][4]) for j in range(i - 29, i + 1)]
        sd = (sum(x * x for x in rets) / len(rets)) ** .5; sig15 = max(sd * math.sqrt(15) * c, 1e-9)
        if s['idx0'] is None: s['idx0'] = bars[i][1]; s['best'] = c
        s['best'] = max(s['best'] * dirn, c * dirn) * dirn
        f['sig15_pct'] = sig15 / c * 100
        f['idx_mom5'] = dirn * (c - bars[i-5][4]) / sig15
        f['idx_mom15'] = dirn * (c - bars[i-15][4]) / sig15
        f['idx_progress'] = dirn * (c - s['idx0']) / sig15
        f['idx_pullback'] = dirn * (s['best'] - c) / sig15
        theta, delta = (float(M['theta']) if M['theta'] else nan), (abs(float(M['delta'])) if M['delta'] else nan)
        f['decay_ratio'] = (abs(theta) / 375 * 15) / (delta * sig15) if delta and delta > 0 else nan
        day = [b for b in bars[: i + 1] if b[0][11:] >= OPEN_UTC]
        if day:
            hi, lo, op = max(b[2] for b in day), min(b[3] for b in day), day[0][1]
            f['range_sofar_pct'] = (hi - lo) / c * 100
            f['trendness'] = abs(c - op) / (hi - lo) if hi > lo else nan
            f['day_side'] = dirn * (c - op) / sig15
            orb = [b for b in day if b[0][11:] <= '04:15']
            f['or30_pct'] = (max(b[2] for b in orb) - min(b[3] for b in orb)) / c * 100 if len(orb) >= 30 else nan
    else:
        for x in ('sig15_pct','idx_mom5','idx_mom15','idx_progress','idx_pullback','decay_ratio','range_sofar_pct','trendness','day_side','or30_pct'): f[x] = nan
    f['prev_range_pct'] = prev_range.get((d, u), nan)
    v = (d, 'INDIA_VIX'); vi = at(idx, ipos, v, m)
    if vi is not None:
        vb = [b for b in idx[v][: vi + 1] if b[0][11:] >= OPEN_UTC]
        f['vix_chg'] = idx[v][vi][4] - vb[0][1] if vb else nan
    else: f['vix_chg'] = nan
    fi = at(fut, fpos, k, m)
    if fi is not None and fi >= 35:
        F = fut[k]; c, vw = F[fi][1], F[fi][3]
        f['vwap_side'] = dirn * (c - vw) / c * 100 / f['sig15_pct'] if vw == vw and f.get('sig15_pct') == f.get('sig15_pct') else nan
        v5 = F[fi][2] - F[fi-5][2]; v30 = (F[fi-5][2] - F[fi-35][2]) / 6
        f['futvol_surge'] = v5 / v30 if v30 > 0 else nan
    else: f['vwap_side'] = f['futvol_surge'] = nan
    b = book[(P['session_id'], m)]; tot = b[0] + b[1]
    f['book_prem_pct'] = tot / 500000 * 100
    f['book_same_share'] = (b[0] if side == 'CE' else b[1]) / tot if tot else nan
    f['n_open'] = b[2]
    out.append(f)
cols = list(out[0].keys())
for f in out:
    for c in cols: f.setdefault(c, nan)
w = csv.DictWriter(open('features.csv', 'w'), fieldnames=cols); w.writeheader(); w.writerows(out)
print(len(out), 'rows', len(cols), 'cols')
import statistics
for c in cols[6:]:
    v = [x[c] for x in out if isinstance(x[c], (int, float)) and x[c] == x[c]]
    print(f"{c:<16} n={len(v):>6}  p10={sorted(v)[len(v)//10]:>9.3f}  med={statistics.median(v):>9.3f}  p90={sorted(v)[9*len(v)//10]:>9.3f}")
