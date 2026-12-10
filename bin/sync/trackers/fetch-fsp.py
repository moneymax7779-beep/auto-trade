"""Exchange final settlement prices (FSP) for NIFTY and SENSEX weekly expiries from CAS 2.0 (7 Dec 2026) onward.

Since 7 Dec 2026 an expiring index option settles on an exchange-computed price (15:00-15:30 constituent VWAP), not the
index close. Our capture does not have it; the exchange F&O bhavcopy does: on its expiry day every expiring index option
row carries the FSP in SttlmPric (checked 10 Dec: NIFTY 8 Dec = 25,930.51 on all 268 rows; pre-CAS 2.0 the same column
equals the official close, e.g. SENSEX 3 Dec 83,367.37).

For each weekday from 7 Dec 2026 (or the last LOOKBACK days) to today, downloads that day's bhavcopy (NSE for NIFTY, BSE
for SENSEX) unless the day is already settled or known to carry no expiry, and appends `und,expiry,price,source` to
fsp.csv. A day whose file is not published yet (404 / holiday) is retried on the next run. Days without an expiry are
remembered in fsp-checked.csv so they are not downloaded again. Every price must be identical across all expiring
rows, else nothing is written for that day.

usage: python3 fetch-fsp.py [YYYY-MM-DD ...]      # no dates: every weekday from 7 Dec 2026 (max LOOKBACK days) to today
env:   A848_FSP (default fsp.csv beside this script)
Public exchange files only; no account, no orders, nothing personal is sent.
"""
import csv
import datetime as dt
import io
import os
import sys
import urllib.error
import urllib.request
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
FSP_FILE = os.environ.get('A848_FSP', os.path.join(HERE, 'fsp.csv'))
CHECKED_FILE = os.path.join(os.path.dirname(FSP_FILE), 'fsp-checked.csv')
CAS2 = dt.date(2026, 12, 7)
LOOKBACK = 21
UA = {'User-Agent': 'Mozilla/5.0', 'Accept': '*/*'}
SOURCES = {
    'NIFTY': ('NSE', 'https://nsearchives.nseindia.com/content/fo/BhavCopy_NSE_FO_0_0_0_{d:%Y%m%d}_F_0000.csv.zip',
              {'Referer': 'https://www.nseindia.com/'}),
    'SENSEX': ('BSE', 'https://www.bseindia.com/download/BhavCopy/Derivative/BhavCopy_BSE_FO_0_0_0_{d:%Y%m%d}_F_0000.CSV',
               {'Referer': 'https://www.bseindia.com/'}),
}


def read_csv(path, cols):
    if not os.path.exists(path):
        return []
    return list(csv.DictReader(open(path)))


def append(path, cols, row):
    new = not os.path.exists(path)
    with open(path, 'a', newline='') as f:
        w = csv.writer(f)
        if new:
            w.writerow(cols)
        w.writerow(row)


def fetch(url, extra):
    req = urllib.request.Request(url, headers={**UA, **extra})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            body = r.read()
    except urllib.error.HTTPError as e:
        if e.code in (403, 404):
            return None                      # not published yet, or no session that day
        raise
    if body[:2] == b'PK':
        z = zipfile.ZipFile(io.BytesIO(body))
        body = z.read(z.namelist()[0])
    text = body.decode('utf-8', 'replace')
    if not text.startswith('TradDt'):
        return None                          # an HTML error page, not a bhavcopy
    return text


def settle_from(text, und, d):
    prices = {r['SttlmPric'] for r in csv.DictReader(io.StringIO(text))
              if r['TckrSymb'] == und and r['FinInstrmTp'] in ('IDO', 'IDF') and r['XpryDt'] == d.isoformat()}
    if not prices:
        return 'none'
    if len(prices) != 1:
        raise ValueError(f'{und} {d}: settlement prices differ across expiring rows: {sorted(prices)[:5]}')
    p = float(prices.pop())
    if p <= 0:
        raise ValueError(f'{und} {d}: settlement price {p}')
    return p


def main(argv):
    today = dt.date.today()
    if argv:
        days = [dt.date.fromisoformat(a) for a in argv]
    else:
        start = max(CAS2, today - dt.timedelta(days=LOOKBACK))
        days = [start + dt.timedelta(days=i) for i in range((today - start).days + 1)]
        days = [d for d in days if d.weekday() < 5]
    have = {(r['und'], r['expiry']) for r in read_csv(FSP_FILE, None)}
    checked = {(r['und'], r['date']) for r in read_csv(CHECKED_FILE, None)}
    wrote, pending, errors = [], [], []
    for d in days:
        for und, (exch, url, extra) in SOURCES.items():
            key = (und, d.isoformat())
            if key in have or key in checked:
                continue
            try:
                text = fetch(url.format(d=d), extra)
                if text is None:
                    pending.append(f'{und} {d}')
                    continue
                p = settle_from(text, und, d)
            except Exception as e:           # network or format trouble: report, keep going, retry next run
                errors.append(f'{und} {d}: {e}')
                continue
            if p == 'none':
                append(CHECKED_FILE, ['und', 'date', 'result'], [und, d.isoformat(), 'no expiry'])
            else:
                append(FSP_FILE, ['und', 'expiry', 'price', 'source'], [und, d.isoformat(), f'{p:.2f}', f'{exch} bhavcopy SttlmPric'])
                wrote.append(f'{und} {d} {p:.2f}')
    print('FSP added: ' + (', '.join(wrote) if wrote else 'none')
          + (f'; not published yet: {", ".join(pending)}' if pending else '')
          + (f'; ERRORS: {"; ".join(errors)}' if errors else ''))
    return 1 if errors else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv[1:]))
