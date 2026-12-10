#!/usr/bin/env python3
"""research_cache.py - the research Parquet set (user, 5 Dec 2026: "go ahead with 1 and 2").

Copies the auto-trade market data out of autotrade-postgres into Parquet files that DuckDB (or pandas) reads in
seconds, so ideas can be screened on every day without replays and without loading Postgres. Read-only on Postgres.

Runs inside the autotrade-research image (python + duckdb + postgres extension) on the autotrade_default network:
  ~/.autotrade-sync/bin/research-cache.sh [days|all] [--bars] [--force]
Layout (under /out = /Volumes/T7/autotrade-research), one file per session day, sorted by underlying, time:
  ticks/{option,future,index,constituent}/YYYY-MM-DD.parquet   every tick (options/futures: best bid/ask only)
  min1/{option,future,index,constituent}/YYYY-MM-DD.parquet    1-minute bars built from those ticks (recv_ts)
  ref/instrument/YYYY-MM-DD.parquet, ref/index_candle.parquet
  bars/hist_candle/YYYY-MM.parquet                             hist.candle (Upstox 1-min bars 2024-26)
  _manifest/YYYY-MM-DD.json, _manifest/bars-YYYY-MM.json       row counts checked against Postgres
A day is rebuilt only when its Postgres counts differ from its manifest (or with --force).
"""
import datetime as dt, json, os, sys, time
import duckdb

OUT = "/out"
PG = "host=postgres port=5432 dbname=autotrade user=autotrade password=" + os.environ.get("PGPASSWORD", "autotrade")

def log(msg):
    print(time.strftime("%H:%M:%S"), msg, flush=True)

con = duckdb.connect()
con.execute("LOAD postgres")
con.execute(f"ATTACH '{PG}' AS pg (TYPE postgres, READ_ONLY)")
con.execute("SET TimeZone='Asia/Kolkata'")
con.execute("SET memory_limit='6GB'")
con.execute("SET preserve_insertion_order=false")

def pgq(sql):
    """SQL run inside Postgres (keeps TimescaleDB chunk exclusion); returns a DuckDB relation expression."""
    return "postgres_query('pg', " + "'" + sql.replace("'", "''") + "'" + ")"

def day_filter(day):
    # session_date alone scans every chunk; the recv_ts range lets TimescaleDB skip all other days' chunks
    return (f"session_date = '{day}' and recv_ts >= '{day}'::timestamptz - interval '1 day' "
            f"and recv_ts < '{day}'::timestamptz + interval '2 day'")

TICKS = {
    "option": """session_date, underlying, recv_ts, exch_ts, src_seq, instrument_token, symbol, expiry, strike,
                 option_type, lot_size, ltp, volume, oi, total_buy_qty, total_sell_qty, bid_px[1] as bid,
                 bid_qty[1] as bid_qty, ask_px[1] as ask, ask_qty[1] as ask_qty, iv, delta, gamma, theta, vega,
                 analytics_ts, depth_complete""",
    "future": """session_date, underlying, recv_ts, exch_ts, src_seq, instrument_token, symbol, expiry, price, volume,
                 oi, session_vwap, total_buy_qty, total_sell_qty, bid_px[1] as bid, bid_qty[1] as bid_qty,
                 ask_px[1] as ask, ask_qty[1] as ask_qty""",
    "index": "session_date, underlying, recv_ts, exch_ts, src_seq, price, prev_close, atm_strike",
    "constituent": """session_date, underlying, recv_ts, exch_ts, src_seq, instrument_token, symbol, price, prev_close,
                      cum_volume, session_vwap, weight_pct""",
}

# 1-minute bars from the day's tick file (minute = the minute the tick was received; empty minutes have no row)
MIN1 = {
    "option": """
      with m as (
        select session_date, underlying, instrument_token, any_value(symbol) as symbol, any_value(expiry) as expiry,
               any_value(strike) as strike, any_value(option_type) as option_type, any_value(lot_size) as lot_size,
               date_trunc('minute', recv_ts) as bar_start,
               arg_min(ltp, recv_ts) as open, max(ltp) as high, min(ltp) as low, arg_max(ltp, recv_ts) as close,
               arg_max(bid, recv_ts) as bid, arg_max(ask, recv_ts) as ask,
               min(bid) filter (where bid > 0) as bid_low, max(bid) as bid_high,
               min(ask) filter (where ask > 0) as ask_low, max(ask) as ask_high,
               max(volume) as vol_cum, arg_max(oi, recv_ts) as oi, arg_max(iv, recv_ts) as iv, arg_max(delta, recv_ts) as delta,
               count(*) as ticks
        from read_parquet('{src}') group by session_date, underlying, instrument_token, bar_start)
      select *, strftime(bar_start, '%H:%M') as ist,
             vol_cum - lag(vol_cum) over (partition by instrument_token order by bar_start) as volume,
             oi - lag(oi) over (partition by instrument_token order by bar_start) as oi_chg
      from m order by underlying, bar_start, expiry, strike, option_type""",
    "future": """
      with m as (
        select session_date, underlying, instrument_token, any_value(symbol) as symbol, any_value(expiry) as expiry,
               date_trunc('minute', recv_ts) as bar_start,
               arg_min(price, recv_ts) as open, max(price) as high, min(price) as low, arg_max(price, recv_ts) as close,
               arg_max(bid, recv_ts) as bid, arg_max(ask, recv_ts) as ask, max(volume) as vol_cum, arg_max(oi, recv_ts) as oi,
               arg_max(session_vwap, recv_ts) as vwap, count(*) as ticks
        from read_parquet('{src}') group by session_date, underlying, instrument_token, bar_start)
      select *, strftime(bar_start, '%H:%M') as ist,
             vol_cum - lag(vol_cum) over (partition by instrument_token order by bar_start) as volume,
             oi - lag(oi) over (partition by instrument_token order by bar_start) as oi_chg
      from m order by underlying, bar_start, expiry""",
    "index": """
      select session_date, underlying, date_trunc('minute', recv_ts) as bar_start, strftime(date_trunc('minute', recv_ts), '%H:%M') as ist,
             arg_min(price, recv_ts) as open, max(price) as high, min(price) as low, arg_max(price, recv_ts) as close,
             any_value(prev_close) as prev_close, count(*) as ticks
      from read_parquet('{src}') group by session_date, underlying, bar_start order by underlying, bar_start""",
    "constituent": """
      with m as (
        select session_date, underlying, instrument_token, any_value(symbol) as symbol, date_trunc('minute', recv_ts) as bar_start,
               arg_min(price, recv_ts) as open, max(price) as high, min(price) as low, arg_max(price, recv_ts) as close,
               any_value(prev_close) as prev_close, max(cum_volume) as vol_cum, arg_max(session_vwap, recv_ts) as vwap,
               arg_max(weight_pct, recv_ts) as weight_pct, count(*) as ticks
        from read_parquet('{src}') group by session_date, underlying, instrument_token, bar_start)
      select *, strftime(bar_start, '%H:%M') as ist,
             vol_cum - lag(vol_cum) over (partition by underlying, instrument_token order by bar_start) as volume
      from m order by underlying, bar_start, symbol""",
}

def write(sql, path):
    """COPY a query to path atomically (tmp + rename); returns rows written."""
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    con.execute(f"COPY ({sql}) TO '{tmp}' (FORMAT parquet, COMPRESSION zstd, ROW_GROUP_SIZE 250000)")
    n = con.execute(f"select count(*) from read_parquet('{tmp}')").fetchone()[0]
    os.replace(tmp, path)
    return n

def pg_count(sql):
    return con.execute(f"select * from {pgq(sql)}").fetchone()[0]

def source_counts(day):
    c = {t: pg_count(f"select count(*) from md.{t}_tick where {day_filter(day)}") for t in TICKS}
    c["instrument"] = pg_count(f"select count(*) from ref.instrument i join ref.instrument_snapshot s on s.id = i.snapshot_id "
                               f"where s.snapshot_date = '{day}'")
    return c

def build_day(day, force):
    mpath = f"{OUT}/_manifest/{day}.json"
    want = source_counts(day)
    if not force and os.path.exists(mpath):
        old = json.load(open(mpath))
        if old.get("source") == want and old.get("ok"):
            log(f"{day}: unchanged, skipped")
            return True
    t0, got, ok = time.time(), {}, True
    for t, cols in TICKS.items():
        if want[t] == 0:
            got[t] = 0
            continue
        tick = f"{OUT}/ticks/{t}/{day}.parquet"
        got[t] = write(f"select * from {pgq(f'select {cols} from md.{t}_tick where {day_filter(day)}')} "
                       f"order by underlying, recv_ts, src_seq", tick)
        got["min1_" + t] = write(MIN1[t].format(src=tick), f"{OUT}/min1/{t}/{day}.parquet")
        if got[t] != want[t]:
            ok = False
            log(f"{day}: {t} MISMATCH parquet {got[t]} vs postgres {want[t]}")
    if want["instrument"]:
        got["instrument"] = write(
            f"select * from {pgq(f'''select s.snapshot_date, i.* from ref.instrument i join ref.instrument_snapshot s
                                     on s.id = i.snapshot_id where s.snapshot_date = '{day}' ''')} "
            f"order by underlying, type, expiry, strike", f"{OUT}/ref/instrument/{day}.parquet")
        ok = ok and got["instrument"] == want["instrument"]
    os.makedirs(os.path.dirname(mpath), exist_ok=True)
    json.dump({"day": day, "ok": ok, "source": want, "written": got,
               "built_at": dt.datetime.now().isoformat(timespec="seconds")}, open(mpath, "w"), indent=1)
    log(f"{day}: {'VERIFIED' if ok else 'FAILED'} " + " ".join(f"{k}={v}" for k, v in got.items())
        + f" ({time.time() - t0:.0f} s)")
    return ok

def build_ref():
    n = write(f"select * from {pgq('select * from ref.index_candle')} order by symbol, timeframe, bar_start",
              f"{OUT}/ref/index_candle.parquet")
    log(f"ref.index_candle: {n} rows")

def build_bars(force):
    # one pass over hist.candle for the month counts; each month is then read through the (underlying, bar_start) index
    rows = con.execute(f"select * from {pgq('''select to_char(date_trunc('month', bar_start at time zone 'Asia/Kolkata'), 'YYYY-MM') m,
                          underlying, count(*) from hist.candle group by 1, 2 order by 1, 2''')}").fetchall()
    months = {}
    for m, u, n in rows:
        months.setdefault(m, [[], 0])
        months[m][0].append(u)
        months[m][1] += n
    ok = True
    for m, (unders, n) in months.items():
        mpath = f"{OUT}/_manifest/bars-{m}.json"
        if not force and os.path.exists(mpath) and json.load(open(mpath)).get("rows") == n:
            continue
        t0 = time.time()
        lo = f"{m}-01"
        hi = (dt.date.fromisoformat(lo) + dt.timedelta(days=32)).replace(day=1).isoformat()
        named = ", ".join(f"'{u}'" for u in unders if u is not None) or "''"
        rng = (f"(underlying in ({named})" + (" or underlying is null" if None in unders else "") + ") and "
               f"bar_start >= '{lo}'::timestamp at time zone 'Asia/Kolkata' "
               f"and bar_start < '{hi}'::timestamp at time zone 'Asia/Kolkata'")
        got = write(f"select * from {pgq(f'select * from hist.candle where {rng}')} "
                    f"order by kind, underlying, instrument_key, bar_start", f"{OUT}/bars/hist_candle/{m}.parquet")
        good = got == n
        ok = ok and good
        json.dump({"month": m, "rows": n if good else None, "written": got}, open(mpath, "w"))
        log(f"bars {m}: {'VERIFIED' if good else 'FAILED'} {got} of {n} rows ({time.time() - t0:.0f} s)")
    return ok

def main(argv):
    force = "--force" in argv
    args = [a for a in argv if not a.startswith("--")]
    if args and args[0] != "all":
        days = [d for a in args for d in a.split(",")]
    else:
        days = [r[0].isoformat() for r in con.execute(
            f"select * from {pgq('select distinct session_date from md.index_tick order by 1')}").fetchall()]
    ok = True
    for d in days:
        ok = build_day(d, force) and ok
    build_ref()
    if "--bars" in argv:
        ok = build_bars(force) and ok
    log("ALL VERIFIED" if ok else "SOMETHING FAILED")
    return 0 if ok else 1

if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
