"""A-848 PAPER iron fly on real bid/ask (rules frozen = A-847 S3_fly_w2.0_E2). Registered before any number.

Reads only the research Parquet copy of our own capture (min1/option, min1/index) and, for the fill-realism check (b),
the Upstox bar Parquet. No engine, no orders, no database writes.

usage: python3 ironfly.py            # all captured days; writes $A848_OUT/cycles.csv + report.txt
env:   A848_OUT (default: this folder), A848_RESEARCH (default /Volumes/T7/autotrade-research),
       A848_CAL (exchange file with the holiday list),
       A848_OFFICIAL (und,date,close daily closes = settlement before 7 Dec 2026; default a848-official-close.csv here),
       A848_FSP (und,expiry,price exchange settlement prices from 7 Dec 2026; default fsp.csv here, fetch-fsp.py fills it)
"""
import csv
import datetime as dt
import glob
import os
import re
import sys

import duckdb

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.environ.get('A848_OUT', HERE)
RS = os.environ.get('A848_RESEARCH', '/Volumes/T7/autotrade-research')
CAL = os.environ.get('A848_CAL', '/Users/satyasiripuram/Desktop/Dev/Code/auto-trade-baseline/config/exchange/'
                                 'nse-bse-sessions.v4.yaml')
FORWARD_FROM = dt.date(2026, 12, 9)          # cycles entering after this date are the forward record
READ_AT = 30
STEP = {'NIFTY': 50, 'SENSEX': 100}
W_PCT, TP, SL = 2.0, 0.5, 2.0
STT_SELL, STT_EX = 0.0015, 0.0015            # every captured day is after 1 Apr 2026
EXCH = {'NIFTY': 0.0003553, 'SENSEX': 0.000325}
os.makedirs(OUT, exist_ok=True)

holidays = {dt.date.fromisoformat(m) for m in re.findall(r'(?m)^  - "(\d{4}-\d{2}-\d{2})"', open(CAL).read())}


def is_session(d):
    return d.weekday() < 5 and d not in holidays


def sessions_before(E, n):
    d, k = E, 0
    while k < n:
        d -= dt.timedelta(days=1)
        if is_session(d):
            k += 1
    return d


con = duckdb.connect()
con.execute("SET threads=2")
opt_files = {dt.date.fromisoformat(os.path.basename(f)[:10]): f for f in glob.glob(f'{RS}/min1/option/*.parquet')}
idx_files = {dt.date.fromisoformat(os.path.basename(f)[:10]): f for f in glob.glob(f'{RS}/min1/index/*.parquet')}
days = sorted(opt_files)


def series_quotes(d, u, E, strikes):
    """{(strike, type): [(ist, bid, ask)]} for one day."""
    if d not in opt_files:
        return None
    ks = ','.join(str(k) for k in strikes)
    rows = con.execute(f"""select strike, option_type, ist, bid, ask from read_parquet('{opt_files[d]}')
        where underlying='{u}' and expiry='{E}' and strike in ({ks}) and bid > 0 and ask >= bid
        order by ist""").fetchall()
    out = {}
    for k, ot, ist, b, a in rows:
        out.setdefault((k, ot), []).append((ist, b, a))
    return out


def has_series(d, u, E):
    if d not in opt_files:
        return False
    return con.execute(f"select count(*) from read_parquet('{opt_files[d]}') where underlying='{u}' and expiry='{E}'"
                       ).fetchone()[0] > 0



import csv as _csv
OFFICIAL = {}
OFFICIAL_FILE = os.environ.get('A848_OFFICIAL', os.path.join(HERE, 'a848-official-close.csv'))   # und,date,close
for _r in _csv.DictReader(open(OFFICIAL_FILE)):
    OFFICIAL[(_r['und'], dt.date.fromisoformat(_r['date']))] = float(_r['close'])
CAS2 = dt.date(2026, 12, 7)


FSP_FILE = os.environ.get('A848_FSP', os.path.join(HERE, 'fsp.csv'))   # und,expiry,price from the F&O bhavcopy
FSP = {}
if os.path.exists(FSP_FILE):
    for _r in _csv.DictReader(open(FSP_FILE)):
        FSP[(_r['und'], dt.date.fromisoformat(_r['expiry']))] = float(_r['price'])


def official_settle(u, E):
    """Settlement (10 Dec 2026 correction, ledger A-848 re-settlement): before 7 Dec 2026 the official close (daily
    candle; the exchange's settlement then); from 7 Dec (CAS 2.0) only an FSP entered in fsp.csv (the daily close is
    not the settlement any more), else None, and the caller falls back to a PROVISIONAL proxy labelled as such."""
    return OFFICIAL.get((u, E)) if E < CAS2 else FSP.get((u, E))


def index_at(d, u, ist_lo, ist_hi):
    if d not in idx_files:
        return []
    return [c for (c,) in con.execute(f"""select close from read_parquet('{idx_files[d]}')
        where underlying='{u}' and ist between '{ist_lo}' and '{ist_hi}' order by ist""").fetchall()]


def leg_cost(px, qty, sell):
    turn = px * qty
    brok, exch, sebi = 30.0, EXCH[U] * turn, 1e-6 * turn
    return brok + exch + sebi + 0.18 * (brok + exch + sebi) + (STT_SELL * turn if sell else 0.00003 * turn)


# expiries seen per underlying, with the days their series is captured
expiries = {}
for d in days:
    for u, e in con.execute(f"""select distinct underlying, expiry from read_parquet('{opt_files[d]}')
            where underlying in ('NIFTY','SENSEX')""").fetchall():
        expiries.setdefault((u, e), []).append(d)

cycles = []
skipped = []
for (U, E), cap_days in sorted(expiries.items(), key=lambda x: (x[0][1], x[0][0])):
    D0 = sessions_before(E, 4)
    if D0 not in cap_days:
        skipped.append((U, E, D0, 'entry day not in this series capture (holiday week or capture gap)'))
        continue
    pre = index_at(D0, U, '09:50', '09:59')
    if not pre:
        skipped.append((U, E, D0, 'no index at 10:00'))
        continue
    spot = pre[-1]
    st = STEP[U]
    atm = round(spot / st) * st
    W = max(st, round(spot * W_PCT / 100 / st) * st)
    legs = [(atm, 'CE', -1), (atm, 'PE', -1), (atm + W, 'CE', +1), (atm - W, 'PE', +1)]
    strikes = sorted({k for k, _, _ in legs})
    legkeys = {(float(k), ot) for k, ot, _ in legs}
    q0 = series_quotes(D0, U, E, strikes) or {}
    ent = {}
    for k, ot, sg in legs:
        qs = [x for x in q0.get((k, ot), []) if '09:50' <= x[0] <= '09:59']
        if not qs:
            break
        ent[(k, ot)] = qs[-1][2] if sg > 0 else qs[-1][1]          # buy at ask, sell at bid
    if len(ent) < 4:
        skipped.append((U, E, D0, 'a leg has no quote 09:50-10:00'))
        continue
    lot = con.execute(f"select max(lot_size) from read_parquet('{opt_files[D0]}') where underlying='{U}'").fetchone()[0]
    credit = sum(-sg * ent[(k, ot)] for k, ot, sg in legs)
    costs = sum(leg_cost(ent[(k, ot)], lot, sg < 0) for k, ot, sg in legs)
    # walk minutes from 10:00 on D0 to expiry
    last, last_ist, exit_, mark_last = {}, {}, None, {}
    gaps = []
    d = D0
    max_stale = 0
    while d <= E and exit_ is None:
        if is_session(d):
            qd = series_quotes(d, U, E, strikes) if d in cap_days else None
            if qd is None:
                if d <= days[-1]:
                    gaps.append(d)
                d += dt.timedelta(days=1)
                continue
            last, last_ist = {}, {}                          # an exit uses only quotes from this session
            events = sorted((ist, key, b, a) for key, rows in qd.items() if (float(key[0]), key[1]) in legkeys
                            for (ist, b, a) in rows)
            for ist, key, b, a in events:
                if d == D0 and ist < '10:00':
                    continue
                last[key] = (b, a)
                last_ist[key] = (d, ist)
                mark_last[key] = (b, a)
                if len(last) < 4 or ist > '15:29':
                    continue
                val = sum((last[(k, ot)][1] if sg < 0 else -last[(k, ot)][0]) for k, ot, sg in legs)
                if val <= TP * credit or val >= SL * credit:
                    mins = lambda s: int(s[:2]) * 60 + int(s[3:5])
                    stale = (max(mins(ist) - mins(v[1]) for v in last_ist.values())
                             if all(v[0] == d for v in last_ist.values()) else 999)
                    exit_ = dict(day=d, ist=ist, why='TP' if val <= TP * credit else 'SL', val=val,
                                 px={key: last[key] for key in last}, stale_min=stale)
                    break
        d += dt.timedelta(days=1)
    status = 'CLOSED'
    if exit_ is not None:
        close_val = exit_['val']
        for k, ot, sg in legs:
            b, a = exit_['px'][(k, ot)]
            costs += leg_cost(a if sg < 0 else b, lot, sg > 0)
        why, xday, xist, stale = exit_['why'], exit_['day'], exit_['ist'], exit_['stale_min']
    elif E in cap_days and E <= days[-1]:
        sp = index_at(E, U, '15:00', '15:29')
        settle = official_settle(U, E)
        settle_src = 'official close' if E < CAS2 else 'exchange FSP'
        if settle is None:                                   # CAS 2.0 expiry: FSP not in our data; provisional proxy
            settle = sum(sp) / len(sp)
            settle_src = 'PROVISIONAL proxy (FSP not loaded)'
        intr = {(k, ot): max(0.0, (settle - k) if ot == 'CE' else (k - settle)) for k, ot, sg in legs}
        close_val = sum(-sg * intr[(k, ot)] for k, ot, sg in legs)
        for k, ot, sg in legs:
            if sg > 0 and intr[(k, ot)] > 0:
                costs += STT_EX * intr[(k, ot)] * lot
        why, xday, xist, stale = 'EXPIRY', E, f'settle {settle:.2f} {settle_src}', 0
    else:
        status = 'OPEN'
        mark = sum((mark_last[(k, ot)][1] if sg < 0 else -mark_last[(k, ot)][0]) for k, ot, sg in legs) if len(mark_last) == 4 else None
        close_val = mark if mark is not None else credit
        why, xday, xist, stale = 'OPEN (marked to close at last quotes)', max(v[0] for v in last_ist.values()) if last_ist else D0, '', 0
    gross = (credit - close_val) * lot
    cycles.append(dict(und=U, expiry=E, entry=D0, spot=round(spot, 2), atm=atm, W=W, lot=lot,
                       credit_pts=round(credit, 2), credit_rs=round(credit * lot), max_loss_rs=round((W - credit) * lot),
                       exit=why, exit_day=xday, exit_ist=xist, stale_min=stale, gap_days=len(gaps),
                       gross=round(gross), costs=round(costs), net=round(gross - costs), status=status,
                       forward='YES' if D0 > FORWARD_FROM else 'no'))

# ---- (b) fill realism: the same cycles priced the A-847 bar way, where option bars exist
BARS = f'{RS}/bars/hist_candle'
BUCKET_HALF = [(10, 0.0086), (30, 0.00245), (80, 0.0016), (200, 0.00135), (1e12, 0.00165)]


def half_spread(px):
    for lim, h in BUCKET_HALF:
        if px < lim:
            return px * h + 0.05


con.execute("SET TimeZone='Asia/Kolkata'")
for c in cycles:
    U, E, D0 = c['und'], c['expiry'], c['entry']
    if E > dt.date(2026, 11, 3):
        c['bar_net'] = ''
        continue
    files = sorted({f"'{BARS}/{d:%Y-%m}.parquet'" for d in (D0, E)})
    legs = [(c['atm'], 'CE', -1), (c['atm'], 'PE', -1), (c['atm'] + c['W'], 'CE', +1), (c['atm'] - c['W'], 'PE', +1)]
    rows = con.execute(f"""select strike, option_type, strftime(bar_start,'%Y-%m-%d'), strftime(bar_start,'%H:%M'), close
        from read_parquet([{','.join(files)}]) where kind='OPTION' and underlying='{U}' and expiry='{E}'
        and strike in ({','.join(str(k) for k, _, _ in legs)}) and bar_start >= '{D0}' and bar_start < '{E + dt.timedelta(days=1)}'
        and strftime(bar_start,'%H:%M') between '09:15' and '15:29' order by 3,4""").fetchall()
    ser = {}
    lk = {(float(k), ot) for k, ot, _ in legs}
    for k, ot, d, hm, cl in rows:
        if (float(k), ot) in lk:
            ser.setdefault((k, ot), []).append((d, hm, cl))
    ent = {}
    for k, ot, sg in legs:
        xs = [x for x in ser.get((k, ot), []) if x[0] == str(D0) and '09:50' <= x[1] < '10:00']
        if xs:
            ent[(k, ot)] = xs[-1][2]
    if len(ent) < 4:
        c['bar_net'] = 'no bars'
        continue
    lot = c['lot']
    cr = sum(-sg * ent[(k, ot)] for k, ot, sg in legs)
    cost = sum(half_spread(ent[(k, ot)]) * lot + leg_cost(ent[(k, ot)], lot, sg < 0) for k, ot, sg in legs)
    ev = sorted((d, hm, (k, ot), cl) for (k, ot), xs in ser.items() for (d, hm, cl) in xs if (d, hm) >= (str(D0), '10:00'))
    last, val = {}, None
    for d, hm, key, cl in ev:
        last[key] = cl
        if len(last) == 4:
            v = sum(-sg * last[(k, ot)] for k, ot, sg in legs)
            if v <= TP * cr or v >= SL * cr:
                val = v
                cost += sum(half_spread(last[(k, ot)]) * lot + leg_cost(last[(k, ot)], lot, sg > 0) for k, ot, sg in legs)
                break
    if val is None:
        sp = index_at(E, U, '15:00', '15:29')
        s = official_settle(U, E)
        if s is None:
            if not sp:
                c['bar_net'] = 'no settle'
                continue
            s = sum(sp) / len(sp)
        val = sum(-sg * max(0.0, (s - k) if ot == 'CE' else (k - s)) for k, ot, sg in legs)
    c['bar_net'] = round((cr - val) * lot - cost)

# ---- write
cols = list(cycles[0].keys()) if cycles else []
with open(f'{OUT}/cycles.csv', 'w', newline='') as f:
    w = csv.DictWriter(f, fieldnames=cols)
    w.writeheader()
    w.writerows(cycles)


def block(name, cs):
    closed = [c for c in cs if c['status'] == 'CLOSED']
    nets = [c['net'] for c in closed]
    win = sum(x for x in nets if x > 0)
    loss = -sum(x for x in nets if x < 0)
    pf = win / loss if loss else float('inf')
    s = (f"{name}: {len(closed)} closed (+{len(cs) - len(closed)} open), net ₹{sum(nets):,}, PF {pf:.2f}, "
         f"won {sum(x > 0 for x in nets)}, worst ₹{min(nets) if nets else 0:,}, best ₹{max(nets) if nets else 0:,}")
    return s, closed, nets, pf


lines = [f'A-848 PAPER iron fly (A-847 S3_fly_w2.0_E2 frozen) on own-capture bid/ask. Data to {days[-1]}. '
         f'Generated {dt.datetime.now():%Y-%m-%d %H:%M}.', '']
hdr = (f"{'und':<7}{'expiry':<11}{'entry':<11}{'spot':>10}{'atm':>8}{'W':>6}{'lot':>4}{'credit':>8}{'maxloss':>8}"
       f"{'exit':>8}{'exit day':>12}{'time':>16}{'stale':>6}{'gap':>4}{'gross':>9}{'costs':>7}{'net':>9}{'bar net':>9}  fwd")
lines.append(hdr)
for c in cycles:
    lines.append(f"{c['und']:<7}{str(c['expiry']):<11}{str(c['entry']):<11}{c['spot']:>10.2f}{c['atm']:>8.0f}{c['W']:>6.0f}"
                 f"{c['lot']:>4}{c['credit_rs']:>8,}{c['max_loss_rs']:>8,}{c['exit'][:8]:>8}{str(c['exit_day']):>12}"
                 f"{c['exit_ist']:>16}{c['stale_min']:>6}{c['gap_days']:>4}{c['gross']:>9,}{c['costs']:>7,}{c['net']:>9,}"
                 f"{str(c.get('bar_net', '')):>9}  {c['forward']}")
lines.append('')
s, _, _, _ = block('(a) tick check, all captured cycles (DESCRIPTIVE)', [c for c in cycles if c['forward'] == 'no'])
lines.append(s)
pairs = [c for c in cycles if isinstance(c.get('bar_net'), int)]
if pairs:
    lines.append(f"(b) fill realism on {len(pairs)} cycles with bars: tick ₹{sum(c['net'] for c in pairs):,} vs bar model "
                 f"₹{sum(c['bar_net'] for c in pairs):,} (tick − bar ₹{sum(c['net'] - c['bar_net'] for c in pairs):,})")
fw = [c for c in cycles if c['forward'] == 'YES']
s, closed, nets, pf = block(f'(c) FORWARD record (entries after {FORWARD_FROM}), read once at {READ_AT}', fw)
lines.append(s)
if len(closed) >= READ_AT:
    ok = (sum(nets) > 0 and pf >= 1.2 and max(nets) <= 0.4 * sum(nets) and min(nets) >= -25000)
    lines.append(f"    READ DUE: {READ_AT} cycles reached -> forward {'PASS' if ok else 'FAIL'} by the registered rule "
                 f"(net > 0, PF >= 1.2, no cycle > 40 % of net, worst >= -25,000)")
lines.append('')
lines.append('skipped: ' + '; '.join(f'{u} {e} (entry {d}): {why}' for u, e, d, why in skipped))
lines.append('Settlement = official close before 7 Dec 2026; from 7 Dec the FSP in fsp.csv, else a PROVISIONAL mean of 15:00-15:29 index closes (re-settled 10 Dec). stale = minutes since '
             'the oldest leg quote at an E2 exit (999 = a leg quote from an earlier day). gap = sessions in the cycle '
             'with no capture.')
open(f'{OUT}/report.txt', 'w').write('\n'.join(lines) + '\n')
print('\n'.join(lines))
fwd_line = lines[[i for i, l in enumerate(lines) if l.startswith('(c)')][0]]
print('SUMMARY ' + fwd_line)
