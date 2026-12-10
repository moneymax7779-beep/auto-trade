"""Loads the downloaded bhavcopy files (fetch_bhavcopy.py's manifest) into ref.fo_bhavcopy / ref.bhavcopy_file.

Keeps the index options and futures of NIFTY (NSE file) and SENSEX (BSE file). A file already in ref.bhavcopy_file with
the same sha256 is skipped. Each file is checked before it is written: the expected header, at least one option row,
no duplicate key, and on an expiry day one settlement price across all expiring rows (else the day is loaded but the
expiry is reported, and atr.settle returns None for it).

usage (in autotrade-research:2): python load_bhavcopy.py /data/research/bhavcopy
"""
import csv
import io
import os
import sys
import zipfile

sys.path.insert(0, '/work')
from atr import db, settle  # noqa: E402

KEEP = {'NSE': {'NIFTY'}, 'BSE': {'SENSEX'}}


def num(x, cast=float):
    x = (x or '').strip()
    if x in ('', '-'):
        return None
    return cast(float(x)) if cast is int else cast(x)


def read(path):
    with open(path, 'rb') as f:
        body = f.read()
    if body[:2] == b'PK':
        z = zipfile.ZipFile(io.BytesIO(body))
        body = z.read(z.namelist()[0])
    text = body.decode('utf-8', 'replace').lstrip('﻿')
    if not text.startswith('TradDt'):
        raise ValueError(f'{path}: not a UDiFF bhavcopy')
    return csv.DictReader(io.StringIO(text))


def rows_of(path, exchange):
    out, seen, expiring = [], set(), {}
    for r in read(path):
        und = r['TckrSymb'].strip()
        tp = r['FinInstrmTp'].strip()
        if und not in KEEP[exchange] or tp not in ('IDO', 'IDF'):
            continue
        trade = r['TradDt'].strip()
        expiry = (r.get('FininstrmActlXpryDt') or '').strip() or r['XpryDt'].strip()
        strike = (num(r['StrkPric']) or 0.0) if tp == 'IDO' else 0.0
        cp = r['OptnTp'].strip() if tp == 'IDO' else 'FUT'
        key = (trade, und, expiry, round(strike, 2), cp)
        if key in seen:
            raise ValueError(f'{path}: duplicate row {key}')
        seen.add(key)
        s = num(r['SttlmPric'])
        if expiry == trade:
            expiring.setdefault(und, []).append(s)
        out.append((trade, exchange, und, tp, expiry, strike, cp, num(r['OpnPric']), num(r['HghPric']), num(r['LwPric']),
                    num(r['ClsPric']), num(r['LastPric']), num(r['PrvsClsgPric']), num(r['UndrlygPric']), s,
                    num(r['OpnIntrst'], int), num(r['ChngInOpnIntrst'], int), num(r['TtlTradgVol'], int),
                    num(r['TtlTrfVal']), num(r['TtlNbOfTxsExctd'], int), num(r['NewBrdLotQty'], int)))
    if not any(x[3] == 'IDO' for x in out):
        raise ValueError(f'{path}: no {KEEP[exchange]} option rows')
    problems = [f'{u} expiry {out[0][0]}: settlement prices differ' for u, v in expiring.items()
                if settle.from_rows(v) is None]
    return out, problems


def main():
    root = sys.argv[1]
    manifest = list(csv.DictReader(open(os.path.join(root, 'manifest.csv'))))
    conn = db.connect()
    with conn.cursor() as cur:
        cur.execute('select trade_date::text, exchange, sha256 from ref.bhavcopy_file')
        have = {(a, b): c for a, b, c in cur.fetchall()}
    latest = {}
    for m in manifest:                         # the last manifest row of a day wins (an ERROR retried later)
        latest[(m['trade_date'], m['exchange'])] = m
    loaded = skipped = 0
    for (d, ex), m in sorted(latest.items()):
        if m['status'] == 'NO_SESSION':
            if (d, ex) not in have:
                with conn.cursor() as cur:
                    cur.execute("insert into ref.bhavcopy_file (trade_date, exchange, status, url) values (%s, %s, "
                                "'NO_SESSION', %s) on conflict do nothing", (d, ex, m['url']))
            continue
        if m['status'] != 'LOADED' or have.get((d, ex)) == m['sha256']:
            skipped += 1
            continue
        rows, problems = rows_of(os.path.join(root, m['path']), ex)
        with conn.cursor() as cur:
            cur.execute('delete from ref.fo_bhavcopy where trade_date = %s and exchange = %s', (d, ex))
            with cur.copy('copy ref.fo_bhavcopy (trade_date, exchange, underlying, instrument, expiry, strike, '
                          'option_type, open, high, low, close, last, prev_close, underlying_price, settle, oi, '
                          'oi_change, volume, turnover, trades, lot_size) from stdin') as cp:
                for r in rows:
                    cp.write_row(r)
            cur.execute("insert into ref.bhavcopy_file (trade_date, exchange, status, rows_kept, sha256, url) values "
                        "(%s, %s, 'LOADED', %s, %s, %s) on conflict (trade_date, exchange) do update set "
                        "status = excluded.status, rows_kept = excluded.rows_kept, sha256 = excluded.sha256, "
                        "loaded_at = now()", (d, ex, len(rows), m['sha256'], m['url']))
        conn.commit()
        loaded += 1
        for p in problems:
            print('WARN', p, flush=True)
    conn.commit()
    print(f'loaded {loaded} files, {skipped} unchanged or not downloaded', flush=True)
    # BSE answers a holiday with an HTML page, not a 404, so a BSE NO_SESSION is only trusted when NSE agrees
    with conn.cursor() as cur:
        cur.execute("select a.trade_date, a.exchange, a.status, b.status from ref.bhavcopy_file a join ref.bhavcopy_file b "
                    "on a.trade_date = b.trade_date and a.exchange < b.exchange where a.status <> b.status")
        bad = cur.fetchall()
    for d, ex, sa, sb in bad:
        print(f'ERROR calendar: {d} is {sa} on {ex} but {sb} on the other exchange (re-fetch it)', flush=True)
    if bad:
        sys.exit(2)


if __name__ == '__main__':
    main()
