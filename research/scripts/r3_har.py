"""A-866 (R3): har-vix.v1 forecasts, states and the registered comparison.

Without --holdout: design and validation only (the hold-out rows are not computed or written).
With --holdout: opens A-866's hold-out once (atr.registry), evaluates it, writes every forecast to
research.vol_forecast and records the verdict.

usage (in autotrade-research:2): python scripts/r3_har.py [--holdout]
"""
import json
import sys

import numpy as np
import pandas as pd

sys.path.insert(0, '/work')
from atr import db, har, registry, stats  # noqa: E402
import trials  # noqa: E402

T = trials.A866
SYMS = ['NIFTY', 'SENSEX']


def load(conn):
    d = pd.read_sql('select session_date as date, symbol, open, close, rv_intraday, n_bars from ref.index_daily', conn)
    d['date'] = pd.to_datetime(d.date).dt.date
    cal = pd.read_sql("select trade_date from ref.bhavcopy_file where exchange = 'NSE' and status = 'LOADED'", conn)
    sessions = set(pd.to_datetime(cal.trade_date).dt.date)
    irregular = set(d[(d.symbol == 'NIFTY') & (d.n_bars < 300)].date)
    sessions |= set(d[d.symbol == 'NIFTY'].date)           # bars prove a session even before its file is loaded
    regular_cal = sorted(sessions - irregular)
    prev_session = {b: a for a, b in zip(regular_cal, regular_cal[1:])}
    vix = d[d.symbol == 'INDIA_VIX'].set_index('date').close
    series = {}
    for s in SYMS:
        x = d[(d.symbol == s) & (d.n_bars >= 300)].sort_values('date').reset_index(drop=True)
        x['overnight'] = np.log(x.open / x.close.shift(1))
        x['rv_total'] = x.overnight ** 2 + x.rv_intraday
        x['vix'] = x.date.map(vix)
        x['gap_before'] = [i > 0 and prev_session.get(dd) != x.date.iloc[i - 1] for i, dd in enumerate(x.date)]
        x.loc[x.index[0], 'rv_total'] = np.nan                          # no overnight return on the first row
        series[s] = x[['date', 'rv_total', 'vix', 'gap_before']]
    return series


def split_metrics(fc, a, b):
    m = fc[(fc.y_date.notna()) & (fc.date >= a) & (fc.date <= b) & fc.forecast.notna() & fc.realised.notna()
           & (~fc.gap_before)].copy()
    m = m[m.y_date.map(lambda x: x is not None)]
    if len(m) < 10:
        return {'n': int(len(m))}
    out = {'n': int(len(m)), 'from': str(m.date.min()), 'to': str(m.date.max())}
    losses = {}
    for name in ['forecast', 'n1', 'n2', 'n3']:
        f = m[name].astype(float).clip(lower=1e-12)
        losses[name] = har.qlike(m.realised.astype(float), f)
        out[f'qlike_{name}'] = float(losses[name].mean())
        out[f'mse_{name}'] = float(((m.realised.astype(float) - f) ** 2).mean())
    for bench in ['n1', 'n2', 'n3']:
        out[f'dm_vs_{bench}'] = stats.diebold_mariano(losses['forecast'], losses[bench])
    out['states'] = har.state_properties(list(m.state))
    return out


def main():
    holdout = '--holdout' in sys.argv
    conn = db.connect()
    series = load(conn)
    report = {'trial': T['id'], 'model': har.MODEL, 'splits': {}}
    fcs = {}
    for s, x in series.items():
        fc = har.forecast_series(x)
        fcs[s] = fc
        report['splits'][s] = {
            'design': split_metrics(fc, T['design_from'], T['design_to']),
            'validation': split_metrics(fc, T['validation_from'], T['validation_to']),
        }
    if holdout:
        a, b = registry.open_holdout(conn, T['id'])
        for s, fc in fcs.items():
            report['splits'][s]['holdout'] = split_metrics(fc, a, b)
        ok = all(report['splits'][s][p]['dm_vs_n2']['t'] < -1.65 for s in SYMS for p in ('validation', 'holdout'))
        with conn.cursor() as cur:
            cur.execute('delete from research.vol_forecast where model = %s', (har.MODEL,))
            for s, fc in fcs.items():
                for r in fc.itertuples():
                    cur.execute('insert into research.vol_forecast (session_date, symbol, model, forecast_var, '
                                'realised_var, state, reason) values (%s, %s, %s, %s, %s, %s, %s)',
                                (r.date, s, har.MODEL, None if pd.isna(r.forecast) else float(r.forecast),
                                 None if pd.isna(r.realised) else float(r.realised), r.state, r.state_reason))
        conn.commit()
        registry.record_result(conn, T['id'], 'PASS' if ok else 'FAIL', report)
        report['verdict'] = 'PASS' if ok else 'FAIL'
    else:
        # design and validation forecasts are written so R2's design period can use them; no hold-out row is written
        with conn.cursor() as cur:
            cur.execute('delete from research.vol_forecast where model = %s', (har.MODEL,))
            for s, fc in fcs.items():
                for r in fc[fc.date <= T['validation_to']].itertuples():
                    cur.execute('insert into research.vol_forecast (session_date, symbol, model, forecast_var, '
                                'realised_var, state, reason) values (%s, %s, %s, %s, %s, %s, %s)',
                                (r.date, s, har.MODEL, None if pd.isna(r.forecast) else float(r.forecast),
                                 None if pd.isna(r.realised) else float(r.realised), r.state, r.state_reason))
        conn.commit()
    name = '/out/a866-holdout.json' if holdout else '/out/a866-design-validation.json'
    with open(name, 'w') as f:
        json.dump(report, f, indent=1, default=str)
    for s in SYMS:
        for p, v in report['splits'][s].items():
            if 'qlike_forecast' in v:
                print(f"{s:6s} {p:10s} n={v['n']:3d} QLIKE har {v['qlike_forecast']:.4f} RV_d {v['qlike_n1']:.4f} "
                      f"RV_m {v['qlike_n2']:.4f} VIX {v['qlike_n3']:.4f} | DM vs RV_m t={v['dm_vs_n2']['t']:.2f} "
                      f"flicker {v['states'].get('flicker_rate', float('nan')):.2f} days {v['states'].get('days')}")
    print('written', name, report.get('verdict', ''))


if __name__ == '__main__':
    main()
