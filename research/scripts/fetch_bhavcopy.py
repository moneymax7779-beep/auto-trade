"""Downloads the exchange F&O bhavcopy (UDiFF) for every weekday in a range (plus EXTRA_DAYS) and keeps the original file.

R2 / R3 backfill (10 Dec 2026, account holder: "Now do R1-R3 with the backfill"). NSE (NIFTY) and BSE (SENSEX) publish
one UDiFF file per session with every strike and expiry: close (ClsPric), last trade, settlement, underlying, OI,
volume, lot size. Both archives hold UDiFF from 1 Jan 2024 (checked 10 Dec 2026: NSE 2023 files are only in the old
format, which this does not read).

Each day and exchange ends in one manifest row: LOADED (file kept, sha256), NO_SESSION (404: holiday or weekend) or
ERROR (retried on the next run). A day already LOADED or NO_SESSION is not downloaded again, so the script can be
stopped and restarted. Polite: one request at a time with a pause; it stops after repeated refusals (403) instead of
hammering the archive. Public exchange files only; nothing personal is sent.

usage: python3 fetch_bhavcopy.py OUT_DIR FROM TO [NSE,BSE]
"""
import csv
import datetime as dt
import hashlib
import os
import random
import sys
import time
import urllib.error
import urllib.request

UA = {'User-Agent': 'Mozilla/5.0 (research data download)', 'Accept': '*/*'}
SOURCES = {
    'NSE': ('https://nsearchives.nseindia.com/content/fo/BhavCopy_NSE_FO_0_0_0_{d:%Y%m%d}_F_0000.csv.zip',
            'https://www.nseindia.com/', 'csv.zip'),
    'BSE': ('https://www.bseindia.com/download/BhavCopy/Derivative/BhavCopy_BSE_FO_0_0_0_{d:%Y%m%d}_F_0000.CSV',
            'https://www.bseindia.com/', 'csv'),
}
MANIFEST_COLS = ['trade_date', 'exchange', 'status', 'bytes', 'sha256', 'path', 'url', 'fetched_at', 'note']


def load_manifest(path):
    done = {}
    if os.path.exists(path):
        for r in csv.DictReader(open(path)):
            done[(r['trade_date'], r['exchange'])] = r['status']
    return done


def append(path, row):
    new = not os.path.exists(path)
    with open(path, 'a', newline='') as f:
        w = csv.DictWriter(f, MANIFEST_COLS)
        if new:
            w.writeheader()
        w.writerow(row)


def get(url, referer):
    req = urllib.request.Request(url, headers={**UA, 'Referer': referer})
    with urllib.request.urlopen(req, timeout=90) as r:
        return r.read()


def valid(body, ext):
    if ext == 'csv.zip':
        return body[:2] == b'PK'
    return body[:6] == b'TradDt'


def main():
    out, d0, d1 = sys.argv[1], dt.date.fromisoformat(sys.argv[2]), dt.date.fromisoformat(sys.argv[3])
    exchanges = sys.argv[4].split(',') if len(sys.argv) > 4 else ['NSE', 'BSE']
    # weekend special sessions (Budget days, etc.) are fetched only when named: EXTRA_DAYS=2025-02-01,2026-02-01
    extra = {dt.date.fromisoformat(x) for x in os.environ.get('EXTRA_DAYS', '').split(',') if x}
    manifest = os.path.join(out, 'manifest.csv')
    os.makedirs(out, exist_ok=True)
    done = load_manifest(manifest)
    refusals = 0
    d = d0
    while d <= d1:
        if d.weekday() < 5 or d in extra:
            for ex in exchanges:
                if done.get((d.isoformat(), ex)) in ('LOADED', 'NO_SESSION'):
                    continue
                tmpl, ref, ext = SOURCES[ex]
                url = tmpl.format(d=d)
                row = {'trade_date': d.isoformat(), 'exchange': ex, 'url': url,
                       'fetched_at': dt.datetime.now().isoformat(timespec='seconds'), 'bytes': '', 'sha256': '',
                       'path': '', 'note': ''}
                try:
                    body = get(url, ref)
                    if not valid(body, ext) and ex == 'BSE':     # BSE serves an HTML page on holidays
                        row.update(status='NO_SESSION', note='not a bhavcopy (HTML page): no session; '
                                                             'load_bhavcopy checks it against NSE')
                    elif not valid(body, ext):
                        row.update(status='ERROR', note='not a bhavcopy (HTML page) on NSE: retried')
                        refusals += 1
                    else:
                        rel = os.path.join(ex, f'{d:%Y}', f'BhavCopy_{ex}_FO_{d:%Y%m%d}.{ext}')
                        os.makedirs(os.path.join(out, os.path.dirname(rel)), exist_ok=True)
                        tmp = os.path.join(out, rel + '.tmp')
                        with open(tmp, 'wb') as f:
                            f.write(body)
                        os.replace(tmp, os.path.join(out, rel))
                        row.update(status='LOADED', bytes=len(body), sha256=hashlib.sha256(body).hexdigest(), path=rel)
                    if row['status'] != 'ERROR':
                        refusals = 0
                except urllib.error.HTTPError as e:
                    if e.code == 404:
                        row.update(status='NO_SESSION', note='404')
                    else:
                        row.update(status='ERROR', note=f'HTTP {e.code}')
                        refusals += 1
                except Exception as e:                        # timeouts, resets: retried on the next run
                    row.update(status='ERROR', note=repr(e)[:200])
                    refusals += 1
                append(manifest, row)
                print(d, ex, row['status'], row['note'], flush=True)
                if refusals >= 5:
                    print('five refusals or errors in a row: stopping; run again later', flush=True)
                    sys.exit(3)
                time.sleep(1.2 + random.random() * 1.3)
        d += dt.timedelta(days=1)


if __name__ == '__main__':
    main()
