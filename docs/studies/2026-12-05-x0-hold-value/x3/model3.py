# C7: walk-forward gradient boosting over every X2 + X3 feature. Target = hold value / held premium (clipped +-3).
# Train on all earlier quarters (>= 3), test the next. Exit at the first minute prediction < -tau; tau picked inside training.
import csv, collections, random, datetime as dt, sys
import numpy as np
from sklearn.ensemble import HistGradientBoostingRegressor
X2 = '../x2/'
a = list(csv.DictReader(open(X2 + 'features.csv'))); b = list(csv.DictReader(open('feat3.csv')))
rows = [dict(x, **y) for x, y in zip(a, b)]
def ts(s):
    s = s.replace('+00', '')
    s = s.split('.')[0]
    return dt.datetime.strptime(s, '%Y-%m-%d %H:%M:%S')
fills = collections.defaultdict(list)
for r in csv.DictReader(open(X2 + 'fills.csv')):
    fills[r['pos']].append((ts(r['at']), 1 if r['order_side'] == 'BUY' else -1, int(r['qty'])))
price = {}
for r in csv.DictReader(open(X2 + 'minutes.csv')): price[(r['pos'], r['m'][:16])] = float(r['close'])
strats = sorted({r['strategy'] for r in rows})
skip = {'pos', 'day', 'strategy', 'm', 'hold_value', 'dir', 'pos_x', 'm_x'}
feats = [c for c in rows[0] if c not in skip]
X = np.full((len(rows), len(feats) + len(strats)), np.nan); y = np.zeros(len(rows)); g = np.zeros(len(rows))
for i, r in enumerate(rows):
    for j, c in enumerate(feats):
        try: X[i, j] = float(r[c])
        except Exception: pass
    X[i, len(feats) + strats.index(r['strategy'])] = 1.0
    mt = dt.datetime.strptime(r['m'], '%Y-%m-%d %H:%M')
    held = sum(s * q for t, s, q in fills[r['pos']] if t <= mt)
    prem = held * price.get((r['pos'], r['m']), np.nan)
    hv = float(r['hold_value'])
    y[i] = np.clip(hv / prem, -3, 3) if prem and prem == prem and prem > 0 else 0.0
    g[i] = -hv
X[:, len(feats):] = np.nan_to_num(X[:, len(feats):])
day = np.array([r['day'] for r in rows]); posid = np.array([r['pos'] for r in rows])
q = np.array([f"{d[:4]}Q{(int(d[5:7]) - 1) // 3 + 1}" for d in day]); Q = sorted(set(q))
print('quarters', Q, 'features', len(feats) + len(strats))
def first_gain(mask, pred, tau):
    """sum of gain at the first minute pred < -tau, per position, over rows in mask (rows are in position/time order)"""
    tot = 0.0; hit = {}; seen = set()
    for i in np.where(mask)[0]:
        p = posid[i]
        if p in seen: continue
        if pred[i] < -tau: seen.add(p); hit[p] = i; tot += g[i]
    return tot, hit
TAUS = [0.0, 0.02, 0.05, 0.1, 0.15, 0.2, 0.3, 0.5, 0.75, 1.0]
def model(seed=0):
    return HistGradientBoostingRegressor(max_iter=200, learning_rate=0.05, max_leaf_nodes=15, min_samples_leaf=200,
                                         l2_regularization=1.0, random_state=seed)
VARIANT = sys.argv[1] if len(sys.argv) > 1 else 'all'
sub = np.ones(len(rows), bool)
if VARIANT == '0dte': sub = X[:, feats.index('dte')] == 0
results = []; allhits = {}
for k in range(3, len(Q)):
    tr = np.isin(q, Q[:k]) & sub; te = (q == Q[k]) & sub
    # tau inside training: fit on the first 2/3 of training quarters, choose tau on the last 1/3
    kin = max(2, (2 * k) // 3)
    itr = np.isin(q, Q[:kin]) & sub; iva = np.isin(q, Q[kin:k]) & sub
    m1 = model().fit(X[itr], y[itr]); pv = m1.predict(X[iva])
    full_pred = np.zeros(len(rows)); full_pred[iva] = pv
    best = max(TAUS, key=lambda t: first_gain(iva, np.where(iva, full_pred, 9), t)[0])
    vgain = first_gain(iva, np.where(iva, full_pred, 9), best)[0]
    m = model().fit(X[tr], y[tr]); pred = np.full(len(rows), 9.0); pred[te] = m.predict(X[te])
    tot, hit = first_gain(te, pred, best)
    if vgain <= 0: tot, hit = 0.0, {}       # the training check found no positive tau: the model stays out
    allhits.update(hit)
    results.append((Q[k], best, round(vgain), len(hit), round(tot)))
    print(f"test {Q[k]}: tau {best} (inner-val gain {vgain:,.0f})  exits {len(hit):>4}  gain {tot:>12,.0f}")
tot = sum(r[4] for r in results); pos_q = sum(r[4] > 0 for r in results)
tdays = sorted({day[i] for i in range(len(rows)) if q[i] in Q[3:] and sub[i]}); T1 = set(tdays[: len(tdays) // 2])
h1 = sum(g[i] for i in allhits.values() if day[i] in T1); h2 = tot - h1
# placebo: same number of random-minute exits on test positions
P = collections.defaultdict(list)
for i in range(len(rows)):
    if q[i] in Q[3:] and sub[i]: P[posid[i]].append(i)
random.seed(5); n = len(allhits)
pl = sorted(sum(g[random.choice(P[p])] for p in random.sample(list(P), n)) for _ in range(400))[380] if n else 0
ok = tot > 0 and h1 > 0 and h2 > 0 and tot > pl and pos_q >= 0.6 * len(results)
print(f"[{VARIANT}] C7 total {tot:,.0f}  test halves {h1:,.0f} | {h2:,.0f}  positive quarters {pos_q}/{len(results)}  "
      f"exits {n}  placebo95 {pl:,.0f}  {'PASS' if ok else 'FAIL'}")
# what the model 'knows': hindsight correlation of prediction with label on test rows
