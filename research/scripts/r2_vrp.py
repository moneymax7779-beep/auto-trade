"""A-867 (R2): the delta-hedged ATM straddle panel and the registered tests.

Steps: build the panel from ref.fo_bhavcopy (every regular session, NIFTY and SENSEX, expiry ranks 1 and 2); cost it;
power analysis from the design period (written to research.trial before any hold-out read); H2a / H2b on design and
validation. With --holdout: opens A-867's hold-out once, evaluates it, writes the hold-out rows and the verdict.

Assumptions fixed before computing (10 Dec 2026): costs for a 10-lot position (brokerage per order spread over 10
lots); option half-spreads from /out/a867-spreads.json (rank 1 measured, rank 2 = 1.5 x rank 1); futures half-spreads
from the same file; regular sessions exclude weekend drills and Muhurat sessions.

usage (in autotrade-research:2): python scripts/r2_vrp.py [--holdout]
"""
import datetime as dt
import json
import math
import sys

import numpy as np
import pandas as pd

sys.path.insert(0, '/work')
sys.path.insert(0, '/work/scripts')
from atr import black76, costs, db, har, power, registry, settle, stats, vrp  # noqa: E402
import r3_har  # noqa: E402
import trials  # noqa: E402

T = trials.A867
SYMS = ['NIFTY', 'SENSEX']
LOTS = 10
SPREADS = '/work/config/a867-spreads.v1.json'   # measure_spreads.py output of 10 Dec 2026, frozen
IRREGULAR_EXTRA = {dt.date(2024, 11, 1)}      # Muhurat 2024 (no 1-minute bars in our data, so name it here)


def regular_sessions(conn, und):
    exch = 'NSE' if und == 'NIFTY' else 'BSE'
    files = pd.read_sql("select trade_date from ref.bhavcopy_file where exchange = %(e)s and status = 'LOADED'", conn,
                        params={'e': exch})
    days = set(pd.to_datetime(files.trade_date).dt.date)
    short = pd.read_sql("select session_date from ref.index_daily where symbol = %(s)s and n_bars < 300", conn,
                        params={'s': und})
    bad = set(pd.to_datetime(short.session_date).dt.date) | IRREGULAR_EXTRA
    return sorted(d for d in days if d not in bad)


def load_options(conn, und):
    q = ("select trade_date, expiry, strike::float8 as strike, option_type, close, volume, underlying_price, settle, "
         "lot_size from ref.fo_bhavcopy where underlying = %(u)s and instrument = 'IDO' "
         "and expiry <= trade_date + 35")
    o = pd.read_sql(q, conn, params={'u': und})
    o['trade_date'] = pd.to_datetime(o.trade_date).dt.date
    o['expiry'] = pd.to_datetime(o.expiry).dt.date
    return o


def rv_next_map(conn, und):
    x = r3_har.load(conn)[und]
    return dict(zip(x.date, x.rv_total))


def build_panel(conn, und, spreads):
    sessions = regular_sessions(conn, und)
    pos = {d: i for i, d in enumerate(sessions)}
    o = load_options(conn, und)
    by_day = {d: g for d, g in o.groupby('trade_date')}
    rvn = rv_next_map(conn, und)
    hs1 = spreads['options'][f'{und}:1']['straddle_halfspread_frac_median']
    fut_hs = spreads['futures'][und]['halfspread_frac_median']
    settle_cache = {}

    def settlement(exp):
        if exp not in settle_cache:
            g = by_day.get(exp)
            settle_cache[exp] = None if g is None else settle.from_rows(list(g[g.expiry == exp].settle))
        return settle_cache[exp]

    rows = []
    prev_delta = {}
    for i, t in enumerate(sessions[:-1]):
        g = by_day.get(t)
        if g is None:
            continue
        t1 = sessions[i + 1]
        exps = sorted(e for e in g.expiry.unique() if e > t)
        for rank, exp in enumerate(exps[:2], start=1):
            if exp not in pos and exp <= sessions[-1]:
                continue                                    # expiry on a day we do not hold as a regular session
            n = sum(1 for s in sessions[i + 1:] if s <= exp) if exp <= sessions[-1] else None
            if not n:
                continue
            e = g[g.expiry == exp]
            und_px = float(e.underlying_price.dropna().iloc[0]) if e.underlying_price.notna().any() else None
            if und_px is None:
                continue
            ce = e[(e.option_type == 'CE') & (e.close > 0) & (e.volume > 0)].set_index('strike').close
            pe = e[(e.option_type == 'PE') & (e.close > 0) & (e.volume > 0)].set_index('strike').close
            ks = sorted(set(ce.index) & set(pe.index), key=lambda k: abs(k - und_px))
            if not ks:
                continue
            k = ks[0]
            c, p = float(ce[k]), float(pe[k])
            v, f = c + p, k + c - p
            tau = n / black76.SESSIONS_PER_YEAR
            iv = black76.implied_vol_straddle(v, f, k, tau)
            if iv is None:
                continue
            delta = black76.straddle_delta(f, k, tau, iv)
            vega = black76.vega(f, k, tau, iv) * 2 / 100.0
            lot = int(e.lot_size.dropna().iloc[0])
            # next session, same strike and expiry
            if t1 == exp:
                s = settlement(exp)
                if s is None:
                    continue
                v1, f1 = abs(s - k), s
            else:
                g1 = by_day.get(t1)
                if g1 is None:
                    continue
                e1 = g1[(g1.expiry == exp) & (g1.strike == k)]
                c1 = e1[(e1.option_type == 'CE') & (e1.close > 0)].close
                p1 = e1[(e1.option_type == 'PE') & (e1.close > 0)].close
                if c1.empty or p1.empty:
                    continue
                v1, f1 = float(c1.iloc[0]) + float(p1.iloc[0]), k + float(c1.iloc[0]) - float(p1.iloc[0])
            pnl = vrp.hedged_pnl_short(v, v1, f, f1, delta)
            # costs, points per unit: the sale of the straddle amortised over the sessions to expiry, plus the hedge
            qty = lot * LOTS
            hs = hs1 * (1.0 if rank == 1 else 1.5)
            entry = (costs.option_leg(und, t, c, qty, True) + costs.option_leg(und, t, p, qty, True)) / qty + hs * v
            key = (und, rank)
            d_prev = prev_delta.get(key)
            dd = abs(delta - d_prev) if d_prev is not None else abs(delta)
            hedge_qty = dd * qty
            hedge = 0.0
            if hedge_qty > 0:
                hedge = (costs.future_leg(und, t, f, hedge_qty, True) / qty) + fut_hs * f * dd
            prev_delta[key] = delta
            cost = entry / n + hedge
            rows.append({'session_date': t, 'symbol': und, 'expiry_rank': rank, 'expiry': exp,
                         'sessions_to_expiry': n, 'strike': k, 'forward': f, 'straddle': v, 'iv': iv,
                         'vega_1pt': vega, 'delta': delta, 'next_date': t1, 'next_straddle': v1, 'next_forward': f1,
                         'hedged_pnl_short': pnl, 'rv_next': rvn.get(t1), 'iv_var_day': iv * iv / 252.0,
                         'lot_size': lot, 'cost_points': cost})
    return pd.DataFrame(rows)


def add_signal(conn, panel):
    series = r3_har.load(conn)
    parts = []
    for und, x in series.items():
        fc = har.forecast_series(x)[['date', 'forecast']]
        fc = fc.rename(columns={'date': 'session_date'})
        parts.append(fc.assign(symbol=und))
    fc = pd.concat(parts)
    panel = panel.merge(fc, on=['session_date', 'symbol'], how='left')
    panel['signal'] = panel.iv_var_day - panel.forecast
    panel['u_gross'] = panel.hedged_pnl_short / panel.straddle
    panel['u'] = (panel.hedged_pnl_short - panel.cost_points) / panel.straddle
    panel['u_cost2'] = (panel.hedged_pnl_short - 2 * panel.cost_points) / panel.straddle
    panel['rs_per_lot'] = (panel.hedged_pnl_short - panel.cost_points) * panel.lot_size
    panel['cluster'] = panel.symbol + ':' + panel.expiry.astype(str)
    return panel


def h2a(x):
    if len(x) < 10:
        return {'n': int(len(x))}
    b = stats.cluster_bootstrap_mean(x.u, x.cluster)
    return {'n': int(len(x)), 'expiries': b['clusters'], 'mean_u_net': b['mean'], 'ci95': [b['lo'], b['hi']],
            'p_mean_le_0': b['p_mean_le_0'], 'mean_u_gross': float(x.u_gross.mean()),
            'mean_u_cost2': float(x.u_cost2.mean()), 'sd_u': float(x.u.std(ddof=1)),
            'mean_rs_per_lot_day': float(x.rs_per_lot.mean()), 'mean_cost_share_of_gross':
                float(x.cost_points.mean() / x.hedged_pnl_short.mean()) if x.hedged_pnl_short.mean() > 0 else None,
            'iv_var_day_mean': float(x.iv_var_day.mean()), 'rv_next_mean': float(x.rv_next.dropna().mean()),
            'win_rate': float((x.u > 0).mean())}


def h2b(x, cuts):
    x = x.dropna(subset=['signal'])
    if len(x) < 25 or cuts is None:
        return {'n': int(len(x))}
    q = np.searchsorted(cuts, x.signal.to_numpy(), side='right')
    x = x.assign(q=q)
    out = {'n': int(len(x)), 'quintile_mean_u': {int(k): float(v) for k, v in x.groupby('q').u.mean().items()},
           'quintile_n': {int(k): int(v) for k, v in x.groupby('q').u.size().items()}}
    top, bot = x[x.q == 4], x[x.q == 0]
    if len(top) >= 5:
        out['top'] = stats.cluster_bootstrap_mean(top.u, top.cluster)
    if len(top) >= 5 and len(bot) >= 5:
        # difference of means, resampling expiries within each group
        rng = np.random.default_rng(11)
        def boot(g):
            ks, inv = np.unique(g.cluster, return_inverse=True)
            sums = np.bincount(inv, weights=g.u.to_numpy())
            cnt = np.bincount(inv).astype(float)
            idx = rng.integers(0, len(ks), size=(10000, len(ks)))
            return sums[idx].sum(1) / cnt[idx].sum(1)
        d = boot(top) - boot(bot)
        out['top_minus_bottom'] = {'mean': float(top.u.mean() - bot.u.mean()),
                                   'ci95': [float(np.quantile(d, 0.025)), float(np.quantile(d, 0.975))],
                                   'p_le_0': float((d <= 0).mean())}
    return out


def split(panel, a, b):
    return panel[(panel.session_date >= a) & (panel.session_date <= b)]


def main():
    holdout = '--holdout' in sys.argv
    conn = db.connect()
    spreads = json.load(open(SPREADS))
    panel = pd.concat([build_panel(conn, u, spreads) for u in SYMS], ignore_index=True)
    panel = add_signal(conn, panel)
    if '--check' in sys.argv:                       # sanity only: no power, no verdict, nothing written
        chk = panel[panel.session_date <= T['design_to']]
        print(chk.groupby(['symbol', 'expiry_rank']).agg(rows=('u', 'size'), first=('session_date', 'min'),
              last=('session_date', 'max'), iv_med=('iv', 'median'), tte_med=('sessions_to_expiry', 'median'),
              straddle_med=('straddle', 'median'), pnl_med=('hedged_pnl_short', 'median'),
              cost_med=('cost_points', 'median'), delta_abs_med=('delta', lambda s: s.abs().median())).to_string())
        print(chk.sort_values('hedged_pnl_short').head(3)[['session_date', 'symbol', 'expiry', 'strike', 'straddle',
              'next_straddle', 'forward', 'next_forward', 'iv', 'hedged_pnl_short']].to_string())
        return
    r1 = panel[panel.expiry_rank == 1]
    report = {'trial': T['id'], 'cost_versions': costs.versions(), 'lots_for_costs': LOTS, 'spreads': spreads,
              'panel_rows': int(len(panel)), 'per_index': {}}
    for u in SYMS:
        x = r1[r1.symbol == u]
        des = split(x, T['design_from'], T['design_to'])
        val = split(x, T['validation_from'], T['validation_to'])
        cut_base = des[des.session_date >= dt.date(2025, 1, 1)].signal.dropna()
        cuts = np.quantile(cut_base, [0.2, 0.4, 0.6, 0.8]) if len(cut_base) >= 50 else None
        # power analysis from the design period only
        sd = float(des.u.std(ddof=1))
        b = stats.cluster_bootstrap_mean(des.u, des.cluster)
        iid_var = sd * sd / len(des)
        deff = max(1.0, ((b['hi'] - b['lo']) / 3.92) ** 2 / iid_var)
        n_hold = sum(1 for d in regular_sessions(conn, u) if T['holdout_from'] <= d <= T['holdout_to'])
        mde = power.mde(sd, n_hold, design_effect=deff)
        report['per_index'][u] = {
            'design': {'h2a': h2a(des), 'h2b': h2b(des[des.session_date >= dt.date(2025, 1, 1)], cuts)},
            'validation': {'h2a': h2a(val), 'h2b': h2b(val, cuts)},
            'h2b_cut_points': None if cuts is None else [float(c) for c in cuts],
            'power': {'design_sd_u': sd, 'design_effect': deff, 'holdout_sessions': n_hold, 'mde_u': mde,
                      'plausible_effect_u': 0.10 * sd, 'registrable': mde <= 0.10 * sd},
            'rank2_design_mean_u': float(split(panel[(panel.expiry_rank == 2) & (panel.symbol == u)],
                                               T['design_from'], T['design_to']).u.mean()),
        }
    if not holdout:
        pw = report['per_index']
        mde_max = max(pw[u]['power']['mde_u'] for u in SYMS)
        sd_max = max(pw[u]['power']['design_sd_u'] for u in SYMS)
        n_min = min(pw[u]['power']['holdout_sessions'] for u in SYMS)
        reg = all(pw[u]['power']['registrable'] for u in SYMS)
        registry.update_power(conn, T['id'], n_min, sd_max, mde_max, 0.10 * sd_max,
                              None if reg else 'DESCRIPTIVE_ONLY')
        keep = panel[panel.session_date <= T['validation_to']]
    else:
        a, b2 = registry.open_holdout(conn, T['id'])
        verdict = {}
        for u in SYMS:
            x = r1[r1.symbol == u]
            hold = split(x, a, b2)
            cuts = report['per_index'][u]['h2b_cut_points']
            ra, rb = h2a(hold), h2b(hold, None if cuts is None else np.array(cuts))
            report['per_index'][u]['holdout'] = {'h2a': ra, 'h2b': rb}
            h2a_ok = ra.get('mean_u_net', -1) > 0 and ra.get('p_mean_le_0', 1) < 0.05
            h2b_ok = (rb.get('top', {}).get('mean', -1) > 0 and rb.get('top', {}).get('p_mean_le_0', 1) < 0.05
                      and rb.get('top_minus_bottom', {}).get('mean', -1) > 0
                      and rb.get('top_minus_bottom', {}).get('p_le_0', 1) < 0.05)
            verdict[u] = {'H2a': h2a_ok, 'H2b': h2b_ok}
        report['verdict'] = verdict
        with conn.cursor() as cur:
            cur.execute('select status from research.trial where id = %s', (T['id'],))
            prior = cur.fetchone()[0]
        any_ok = any(v['H2a'] or v['H2b'] for v in verdict.values())
        status = 'PASS' if any_ok and prior != 'DESCRIPTIVE_ONLY' else ('INCONCLUSIVE' if any_ok else 'FAIL')
        report['status'] = status
        registry.record_result(conn, T['id'], status, report)
        keep = panel
    cols = ['session_date', 'symbol', 'expiry_rank', 'expiry', 'sessions_to_expiry', 'strike', 'forward', 'straddle', 'iv',
            'vega_1pt', 'delta', 'next_date', 'next_straddle', 'next_forward', 'hedged_pnl_short', 'rv_next',
            'iv_var_day', 'lot_size', 'cost_points']
    with conn.cursor() as cur:
        cur.execute('delete from research.vrp_day')
        with cur.copy(f"copy research.vrp_day ({', '.join(cols)}) from stdin") as cp:
            for r in keep[cols].itertuples(index=False):
                cp.write_row([None if (isinstance(v, float) and math.isnan(v)) else v for v in r])
    conn.commit()
    name = '/out/a867-holdout.json' if holdout else '/out/a867-design-validation.json'
    json.dump(report, open(name, 'w'), indent=1, default=str)
    keep.to_csv(name.replace('.json', '-panel.csv'), index=False)
    for u in SYMS:
        for p in ('design', 'validation', 'holdout'):
            v = report['per_index'][u].get(p)
            if not v or 'mean_u_net' not in v['h2a']:
                continue
            a2 = v['h2a']
            print(f"{u:6s} {p:10s} n={a2['n']:3d} exp={a2['expiries']:3d} net {a2['mean_u_net']*100:+.2f}%/day "
                  f"CI [{a2['ci95'][0]*100:+.2f}, {a2['ci95'][1]*100:+.2f}] p={a2['p_mean_le_0']:.3f} | gross "
                  f"{a2['mean_u_gross']*100:+.2f}% x2cost {a2['mean_u_cost2']*100:+.2f}% | Rs/lot/day "
                  f"{a2['mean_rs_per_lot_day']:+.0f} | IVvar {a2['iv_var_day_mean']:.2e} RVnext {a2['rv_next_mean']:.2e}")
            hb = v['h2b']
            if 'quintile_mean_u' in hb:
                print('       H2b quintiles', {k: round(m * 100, 2) for k, m in hb['quintile_mean_u'].items()},
                      'top-bottom', round(hb.get('top_minus_bottom', {}).get('mean', float('nan')) * 100, 2))
        print('       power', {k: (round(x, 5) if isinstance(x, float) else x)
                               for k, x in report['per_index'][u]['power'].items()})
    print('written', name, report.get('status', ''))


if __name__ == '__main__':
    main()
