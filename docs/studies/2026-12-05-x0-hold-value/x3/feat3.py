# X3 bar features: greeks (gamma, vega, theta), levels, chain OI, relative strength, breadth, day type / prior move.
# Joins onto X2's features.csv rows (pos, m). Inputs from ../x2 (pos, fills, minutes, ctx) and ./ (chain, daily, bnf, breadth).
import csv, collections, math, datetime as dt
X2 = '../x2/'
nan = float('nan')
def key(s): return s[:16]
def tm(s): return dt.datetime.strptime(s[:16], '%Y-%m-%d %H:%M')
N = lambda x: 0.5 * (1 + math.erf(x / math.sqrt(2)))
def greeks(S, K, T, v, call):
    d1 = (math.log(S / K) + 0.5 * v * v * T) / (v * math.sqrt(T)); d2 = d1 - v * math.sqrt(T)
    pdf = math.exp(-d1 * d1 / 2) / math.sqrt(2 * math.pi)
    price = S * N(d1) - K * N(d2) if call else K * N(-d2) - S * N(-d1)
    delta = N(d1) if call else N(d1) - 1
    gamma = pdf / (S * v * math.sqrt(T))
    vega = S * pdf * math.sqrt(T) / 100                       # per 1 vol point
    theta_day = -S * pdf * v / (2 * math.sqrt(T)) / 365.0      # per calendar day
    return price, delta, gamma, vega, theta_day
def iv(price, S, K, T, call):
    if T <= 0 or price <= max(0.0, (S - K) if call else (K - S)) + 1e-6: return nan
    lo, hi = 0.01, 3.0
    for _ in range(50):
        mid = (lo + hi) / 2
        if greeks(S, K, T, mid, call)[0] > price: hi = mid
        else: lo = mid
    return (lo + hi) / 2
MON = {x: j + 1 for j, x in enumerate('JAN FEB MAR APR MAY JUN JUL AUG SEP OCT NOV DEC'.split())}
pos = {r['pos']: r for r in csv.DictReader(open(X2 + 'pos.csv'))}
price_at = {}; oi_at = {}
for r in csv.DictReader(open(X2 + 'minutes.csv')):
    price_at[(r['pos'], key(r['m']))] = float(r['close']); oi_at[(r['pos'], key(r['m']))] = float(r['oi'] or 'nan')
# index minute bars
bars = collections.defaultdict(list)
for r in csv.DictReader(open(X2 + 'ctx.csv')):
    if r['kind'] == 'INDEX': bars[(r['d'], r['u'])].append((key(r['m']), float(r['o']), float(r['h']), float(r['l']), float(r['c'])))
for r in csv.DictReader(open('bnf.csv')):
    bars[(r['d'], 'BANKNIFTY')].append((key(r['m']), float(r['o']), float(r['h']), float(r['l']), float(r['c'])))
bpos = {k: {b[0]: i for i, b in enumerate(v)} for k, v in bars.items()}
def at(k, m):
    t = tm(m)
    for back in range(4):
        i = bpos.get(k, {}).get((t - dt.timedelta(minutes=back)).strftime('%Y-%m-%d %H:%M'))
        if i is not None: return i
    return None
def sig15(k, i):
    b = bars[k]
    if i < 30: return nan
    rets = [math.log(b[j][4] / b[j - 1][4]) for j in range(i - 29, i + 1)]
    return max((sum(x * x for x in rets) / len(rets)) ** .5 * math.sqrt(15) * b[i][4], 1e-9)
# daily: previous day levels, 10-day average daily range
daily = collections.defaultdict(list)
for r in csv.DictReader(open('daily.csv')):
    if int(r['n']) >= 300: daily[r['u']].append((r['d'], float(r['o']), float(r['h']), float(r['l']), float(r['c'])))
prev = {}
for u, v in daily.items():
    for i in range(11, len(v)):
        d, o, h, l, c = v[i]; pd_ = v[i - 1]
        adr = sum((x[2] - x[3]) / x[4] * 100 for x in v[i - 10:i]) / 10
        prev[(v[i][0], u)] = dict(pdh=pd_[2], pdl=pd_[3], pdc=pd_[4], ppdc=v[i - 2][4], adr=adr, inside=pd_[2] <= v[i - 2][2] and pd_[3] >= v[i - 2][3])
# chain
chain = collections.defaultdict(dict)
for r in csv.DictReader(open('chain.csv')):
    f = lambda c: float(r[c]) if r[c] not in ('', None) else nan
    chain[(r['d'], r['u'], r['x'])][key(r['m'])] = (f('ce_oi'), f('pe_oi'), f('ce_vol'), f('pe_vol'), f('ce_wall'), f('pe_wall'))
def chain_at(ck, m, back=0):
    t = tm(m) - dt.timedelta(minutes=back)
    for b in range(4):
        x = chain[ck].get((t - dt.timedelta(minutes=b)).strftime('%Y-%m-%d %H:%M'))
        if x: return x
    return None
breadth = {}
for r in csv.DictReader(open('breadth.csv')):
    breadth[(r['d'], r['u'], key(r['m']))] = (float(r['adv']), float(r['avg_ret']))
SIS = {'NIFTY': 'SENSEX', 'SENSEX': 'NIFTY'}
ROUND = {'NIFTY': 100, 'SENSEX': 500}
rows = list(csv.DictReader(open(X2 + 'features.csv')))
state = {}
out = []
OPEN = '03:46'
for f in rows:
    p = f['pos']; P = pos[p]; u = P['underlying']; d = f['day']; m = f['m']; a = P['symbol'].split()
    K = float(a[1]); call = a[2] == 'CE'; dirn = 1 if call else -1
    exp = dt.datetime(2000 + int(a[5]), MON[a[4]], int(a[3]), 10, 0)
    x = dict(pos=p, m=m)
    for c in ('gamma15_pct','delta15_pct','theta15_pct','theta15cal_pct','vega_pct','iv_level','money_sig','c1_gap','c1cal_gap',
              'lvl_ahead_sig','lvl_behind_sig','beyond_pd_sig','own_oi_chg15','opp_oi_chg15','own_oi_chg_day','opp_oi_chg_day',
              'support_ratio','wall_ahead_sig','pos_oi_chg','vol_ratio15','sis_mom15','sis_day','rs_day','bnf_mom15','bnf_day',
              'breadth_with','breadth_ret_with','gap_pct','prev_ret','range_adr','adr10','er60','opt_vs_delta15','own_mom15_sig'):
        x[c] = nan
    k = (d, u); i = at(k, m); price = price_at.get((p, m))
    s = state.setdefault(p, dict(prices=[], idx=[], first_oi=None))
    if price is not None: s['prices'].append(price)
    if i is not None and i >= 30 and price:
        b = bars[k]; S = b[i][4]; sg = sig15(k, i)
        s['idx'].append(S)
        T = (exp - tm(m)).total_seconds() / (365 * 86400)
        v = iv(price, S, K, T, call) if T > 0 else nan
        x['own_mom15_sig'] = dirn * (S - b[i - 15][4]) / sg
        if v == v:
            _, delta, gamma, vega, th = greeks(S, K, T, v, call)
            x['gamma15_pct'] = 0.5 * gamma * sg * sg / price * 100
            x['delta15_pct'] = abs(delta) * sg / price * 100
            x['theta15_pct'] = abs(th) * 15 / 375 / price * 100            # registered: day's theta over 375 trading minutes
            x['theta15cal_pct'] = abs(th) * 365 * 15 / 525600 / price * 100  # calendar-time consistent decay per 15 real minutes
            x['vega_pct'] = vega / price * 100; x['iv_level'] = v * 100
            x['money_sig'] = dirn * (S - K) / sg
            x['c1_gap'] = x['delta15_pct'] + x['gamma15_pct'] - x['theta15_pct']
            x['c1cal_gap'] = x['delta15_pct'] + x['gamma15_pct'] - x['theta15cal_pct']
            if len(s['prices']) > 15 and len(s['idx']) > 15:
                x['opt_vs_delta15'] = ((price - s['prices'][-16]) - delta * (S - s['idx'][-16])) / price * 100
        pv = prev.get(k)
        if pv:
            lv = [pv['pdh'], pv['pdl'], pv['pdc']]
            r0 = ROUND[u]; base = math.floor(S / r0) * r0; lv += [base - r0, base, base + r0, base + 2 * r0]
            ahead = [dirn * (L - S) for L in lv if dirn * (L - S) > 0]; behind = [dirn * (S - L) for L in lv if dirn * (S - L) >= 0]
            x['lvl_ahead_sig'] = min(ahead) / sg if ahead else nan
            x['lvl_behind_sig'] = min(behind) / sg if behind else nan
            x['beyond_pd_sig'] = (S - pv['pdh']) / sg if call else (pv['pdl'] - S) / sg
            day = [bb for bb in b[: i + 1] if bb[0][11:] >= OPEN]
            if day:
                op = day[0][1]; hi = max(bb[2] for bb in day); lo = min(bb[3] for bb in day)
                x['gap_pct'] = dirn * (op / pv['pdc'] - 1) * 100
                x['prev_ret'] = dirn * (pv['pdc'] / pv['ppdc'] - 1) * 100
                x['adr10'] = pv['adr']; x['range_adr'] = (hi - lo) / S * 100 / pv['adr']
        if i >= 60:
            path = sum(abs(b[j][4] - b[j - 1][4]) for j in range(i - 59, i + 1))
            x['er60'] = abs(b[i][4] - b[i - 60][4]) / path if path else nan
        # sister index and BANKNIFTY
        for name, uu in (('sis', SIS[u]), ('bnf', 'BANKNIFTY')):
            kk = (d, uu); j = at(kk, m)
            if j is not None and j >= 30:
                bb = bars[kk]; sgs = sig15(kk, j)
                x[name + '_mom15'] = dirn * (bb[j][4] - bb[j - 15][4]) / sgs
                dd = [q for q in bb[: j + 1] if q[0][11:] >= OPEN]
                if dd: x[name + '_day'] = dirn * (bb[j][4] - dd[0][1]) / sgs
        try:
            x['rs_day'] = float(f['day_side']) - x['sis_day']
        except Exception: pass
    br = breadth.get((d, u, m))
    if br: x['breadth_with'] = br[0] if call else 1 - br[0]; x['breadth_ret_with'] = dirn * br[1]
    ck = (d, u, exp.date().isoformat())
    c0 = chain_at(ck, m); c15 = chain_at(ck, m, 15)
    if c0:
        own, opp = (0, 1) if call else (1, 0)
        if c15 and c15[own] and c15[opp]:
            x['own_oi_chg15'] = (c0[own] / c15[own] - 1) * 100; x['opp_oi_chg15'] = (c0[opp] / c15[opp] - 1) * 100
            v15 = chain_at(ck, m, 0)
        first = min(chain[ck]) if chain[ck] else None
        if first:
            cf = chain[ck][first]
            if cf[own] and cf[opp]:
                x['own_oi_chg_day'] = (c0[own] / cf[own] - 1) * 100; x['opp_oi_chg_day'] = (c0[opp] / cf[opp] - 1) * 100
        if c0[own]: x['support_ratio'] = c0[opp] / c0[own]
        wall = c0[4] if call else c0[5]
        if wall == wall and i is not None and i >= 30:
            x['wall_ahead_sig'] = dirn * (wall - bars[k][i][4]) / sig15(k, i)
        vols = [chain_at(ck, m, bk) for bk in range(0, 16)]
        if all(vols):
            v_now = sum(q[2 + own] for q in vols[:5]) / 5; v_prev = sum(q[2 + own] for q in vols[5:]) / 11
            x['vol_ratio15'] = v_now / v_prev if v_prev else nan
    o = oi_at.get((p, m))
    if o == o and o is not None:
        if s['first_oi'] is None: s['first_oi'] = o
        if s['first_oi']: x['pos_oi_chg'] = (o / s['first_oi'] - 1) * 100
    out.append(x)
cols = list(out[0])
w = csv.DictWriter(open('feat3.csv', 'w'), fieldnames=cols); w.writeheader(); w.writerows(out)
print(len(out))
for c in cols[2:]:
    v = sorted(q[c] for q in out if q[c] == q[c])
    if v: print(f"{c:<18} n={len(v):>7} p10={v[len(v)//10]:>9.3f} med={v[len(v)//2]:>9.3f} p90={v[9*len(v)//10]:>9.3f}")
    else: print(c, 'EMPTY')
