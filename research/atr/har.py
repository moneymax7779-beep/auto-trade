"""har-vix.v1 (A-866): next-session total realised variance from HAR terms and India VIX, as of each session's close.

Input: one regular-session series per index (date order) with rv_total (overnight^2 + intraday RV) and the VIX close.
forecast_series() returns, for each session t, the forecast of rv_total(t+1) made only from rows dated <= t, the three
benchmarks, and the vol state. Nothing after t is read for t (tested by appending future rows).
"""
import math

import numpy as np
import pandas as pd

WINDOW = 250          # training rows (sessions whose next-session target is known at t)
STATE_MIN = 60        # forecasts needed before a percentile state is given
STATE_LOOKBACK = 250
EXPANDING_MULT = 1.3
MODEL = 'har-vix.v1'


def qlike(rv, f):
    rv = np.asarray(rv, dtype=float)
    f = np.asarray(f, dtype=float)
    x = rv / f
    return x - np.log(x) - 1.0


def features(df):
    """df: columns date, rv_total, vix (VIX close in points), gap_before (True when the previous exchange session is
    missing from the series). Adds RV_d, RV_w, RV_m, VIX2 and the target y = rv_total of the next row."""
    out = df.copy().reset_index(drop=True)
    out['rv_d'] = out.rv_total
    out['rv_w'] = out.rv_total.rolling(5).mean()
    out['rv_m'] = out.rv_total.rolling(22).mean()
    out['vix2'] = (out.vix / 100.0) ** 2 / 252.0
    out['y'] = out.rv_total.shift(-1)
    out['y_date'] = out.date.shift(-1)
    out['gap_after'] = out.gap_before.astype(bool).shift(-1, fill_value=False)
    return out


def forecast_series(df):
    f = features(df)
    x_cols = ['rv_d', 'rv_w', 'rv_m', 'vix2']
    rows = []
    for i in range(len(f)):
        r = f.iloc[i]
        res = {'date': r.date, 'y_date': r.y_date, 'realised': r.y, 'n1': r.rv_d, 'n2': r.rv_m, 'n3': r.vix2,
               'forecast': None, 'reason': None}
        # training rows: j < i with a known target dated <= t (y of row j is row j+1, dated <= date of row i)
        lo = i - WINDOW
        train = f.iloc[max(0, lo):i]
        train = train.dropna(subset=x_cols + ['y'])
        train = train[~train.gap_after]                     # a target across a data gap is not a one-session target
        if lo < 0 or len(train) < WINDOW * 0.9:
            res['reason'] = 'warm-up: fewer than 250 prior regular sessions'
        elif any(pd.isna(r[c]) for c in x_cols):
            res['reason'] = 'missing input (VIX or RV terms)'
        else:
            X = np.column_stack([np.ones(len(train))] + [train[c].to_numpy(float) for c in x_cols])
            beta, *_ = np.linalg.lstsq(X, train.y.to_numpy(float), rcond=None)
            fc = float(beta[0] + sum(b * float(r[c]) for b, c in zip(beta[1:], x_cols)))
            res['forecast'] = max(fc, 0.1 * float(r.rv_m))
            res['beta'] = [float(b) for b in beta]
        rows.append(res)
    out = pd.DataFrame(rows)
    out['gap_before'] = f.gap_before.to_numpy()
    out['rv_m'] = f.rv_m.to_numpy()
    return add_states(out)


def add_states(out):
    states, reasons = [], []
    prev_fc = None
    hist = []
    for r in out.itertuples():
        fc = r.forecast
        if r.gap_before:
            states.append('UNKNOWN'); reasons.append('data gap: the previous exchange session is missing')
        elif fc is None or (isinstance(fc, float) and math.isnan(fc)):
            states.append('UNKNOWN'); reasons.append(r.reason or 'no forecast')
        elif len(hist) < STATE_MIN:
            states.append('UNKNOWN'); reasons.append(f'state warm-up: {len(hist)} of {STATE_MIN} forecasts')
        else:
            ref = np.array(hist[-STATE_LOOKBACK:])
            pct = float((ref < fc).mean())
            if prev_fc is not None and fc >= EXPANDING_MULT * r.rv_m and fc > prev_fc:
                states.append('EXPANDING'); reasons.append(f'forecast {fc / r.rv_m:.2f} x RV_m and rising')
            elif pct < 0.25:
                states.append('LOW'); reasons.append(f'percentile {pct:.2f}')
            elif pct > 0.75:
                states.append('HIGH'); reasons.append(f'percentile {pct:.2f}')
            else:
                states.append('NORMAL'); reasons.append(f'percentile {pct:.2f}')
        if fc is not None and not (isinstance(fc, float) and math.isnan(fc)):
            hist.append(fc)
            prev_fc = fc
    out['state'] = states
    out['state_reason'] = reasons
    return out


def state_properties(states):
    s = [x for x in states if x != 'UNKNOWN']
    if len(s) < 2:
        return {}
    changes = sum(1 for a, b in zip(s, s[1:]) if a != b)
    spells = {}
    run = s[0]
    spells[run] = 1
    for a, b in zip(s, s[1:]):
        if a != b:
            spells[b] = spells.get(b, 0) + 1
    days = pd.Series(s).value_counts().to_dict()
    return {'flicker_rate': changes / (len(s) - 1), 'days': days, 'spells': spells,
            'mean_spell_days': {k: days[k] / spells[k] for k in days}}
