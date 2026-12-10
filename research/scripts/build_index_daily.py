"""ref.index_daily from 1-minute bars: NIFTY, SENSEX and INDIA_VIX, one row a session.

Sources (the research Parquet set, read-only): bars/hist_candle (Upstox 1-minute bars, Jan 2024 - Oct 2026) and
min1/index (own capture, from 28 Sep 2026). Per day the Upstox day is used when it is complete (>= 370 bars of
09:15-15:29), else the own-capture day when it has >= 300 bars, else the larger of the two (flagged by n_bars).
rv_intraday = log(c0/o0)^2 + sum of squared log returns between consecutive bars 09:15-15:29.
overnight_ret = log(open_t / close_{t-1}) over the previous session in this table.

usage (in autotrade-research:2): python build_index_daily.py /data/research
"""
import math
import sys

import duckdb
import numpy as np
import pandas as pd

sys.path.insert(0, '/work')
from atr import db  # noqa: E402

SYMBOLS = {'NIFTY': ('NIFTY', 'INDEX'), 'SENSEX': ('SENSEX', 'INDEX'), 'INDIA_VIX': ('INDIA_VIX', 'VIX')}


def bars(con, root):
    con.execute("SET TimeZone='Asia/Kolkata'")
    hist = con.execute(f"""
        select underlying as symbol, (bar_start at time zone 'Asia/Kolkata')::date as d,
               strftime(bar_start at time zone 'Asia/Kolkata', '%H:%M') as hm, open, high, low, close, 'UPSTOX_1MIN' as src
        from read_parquet('{root}/bars/hist_candle/*.parquet')
        where (underlying in ('NIFTY', 'SENSEX') and kind = 'INDEX') or (underlying = 'INDIA_VIX' and kind = 'VIX')""").df()
    own = con.execute(f"""
        select underlying as symbol, session_date as d, ist as hm, open, high, low, close, 'OWN_CAPTURE_1MIN' as src
        from read_parquet('{root}/min1/index/*.parquet') where underlying in ('NIFTY', 'SENSEX', 'INDIA_VIX')""").df()
    b = pd.concat([hist, own], ignore_index=True)
    b = b[(b.hm >= '09:15') & (b.hm <= '15:29')]
    return b


def day_stats(g):
    g = g.sort_values('hm').drop_duplicates('hm', keep='last')
    c = g.close.to_numpy(dtype=float)
    o0 = float(g.open.iloc[0])
    r = np.diff(np.log(c))
    rv = math.log(c[0] / o0) ** 2 + float((r * r).sum())
    return pd.Series({'open': o0, 'high': float(g.high.max()), 'low': float(g.low.min()), 'close': float(c[-1]),
                      'rv_intraday': rv, 'n_bars': int(len(g))})


def main():
    root = sys.argv[1]
    con = duckdb.connect()
    b = bars(con, root)
    per = b.groupby(['symbol', 'd', 'src']).apply(day_stats).reset_index()
    rows = []
    for (sym, d), g in per.groupby(['symbol', 'd']):
        up = g[g.src == 'UPSTOX_1MIN']
        own = g[g.src == 'OWN_CAPTURE_1MIN']
        if len(up) and up.n_bars.iloc[0] >= 370:
            pick = up.iloc[0]
        elif len(own) and own.n_bars.iloc[0] >= 300:
            pick = own.iloc[0]
        else:
            pick = g.sort_values('n_bars').iloc[-1]
        rows.append(pick)
    daily = pd.DataFrame(rows).sort_values(['symbol', 'd']).reset_index(drop=True)
    daily['overnight_ret'] = np.log(daily.open / daily.groupby('symbol').close.shift(1))
    conn = db.connect()
    with conn.cursor() as cur:
        cur.execute('delete from ref.index_daily')
        with cur.copy('copy ref.index_daily (session_date, symbol, open, high, low, close, rv_intraday, overnight_ret, '
                      'n_bars, source) from stdin') as cp:
            for r in daily.itertuples():
                cp.write_row((r.d, r.symbol, r.open, r.high, r.low, r.close, r.rv_intraday,
                              None if pd.isna(r.overnight_ret) else float(r.overnight_ret), int(r.n_bars), r.src))
    conn.commit()
    summary = daily.groupby(['symbol', 'src']).agg(days=('d', 'count'), first=('d', 'min'), last=('d', 'max'),
                                                   short_days=('n_bars', lambda s: int((s < 370).sum())))
    print(summary.to_string())


if __name__ == '__main__':
    main()
