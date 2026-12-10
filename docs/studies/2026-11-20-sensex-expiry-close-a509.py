"""A-509: 19 Nov 2026 SENSEX expiry, 15:15-15:40 second by second (own capture). Descriptive.

Inputs (cached by the extraction queries in the study doc): .local/a509/{options,futures,index,auction}.csv.
Writes .local/a509/second-by-second.csv and prints the summary used in the study doc.
"""
import bisect
import csv
from collections import defaultdict
from datetime import datetime, timedelta, timezone

IST = timezone(timedelta(hours=5, minutes=30))
D = "2026-11-19"
STEP = 100
LOT = 20
DIR = ".local/a509"
CAS_STOP = "15:29:39.320"          # md.session_phase_event UPSTOX_CAS_STOP


def ms(hhmmss):
    return int(datetime.fromisoformat(f"{D} {hhmmss}").replace(tzinfo=IST).timestamp() * 1000)


def hms(t):
    return datetime.fromtimestamp(t / 1000, IST).strftime("%H:%M:%S")


def fl(x):
    return float(x) if x not in ("", None) else None


# ---------------------------------------------------------------- load
opt = defaultdict(list)            # (strike, side) -> [(t, ltp, bid, ask, vol, oi)]
for r in csv.reader(open(f"{DIR}/options.csv")):
    opt[(float(r[1]), r[2])].append((int(r[0]), fl(r[3]), fl(r[4]), fl(r[5]), fl(r[6]), fl(r[7])))
otimes = {k: [x[0] for x in v] for k, v in opt.items()}
strikes = sorted({k for k, _ in opt})
fut = [(int(r[0]), float(r[3])) for r in csv.reader(open(f"{DIR}/futures.csv"))]
futt = [x[0] for x in fut]
idx = [(int(r[0]), float(r[1])) for r in csv.reader(open(f"{DIR}/index.csv"))]
idxt = [x[0] for x in idx]
# weights by symbol from the day's own constituent capture (the reference file is keyed by BSE scrip code)
weights = {r["symbol"]: float(r["weight_pct"]) for r in csv.DictReader(open(f"{DIR}/weights.csv"))}
auction = defaultdict(list)        # symbol -> [(t, iep, ref, eq, imb)]
for r in csv.reader(open(f"{DIR}/auction.csv")):
    auction[r[1]].append((int(r[0]), fl(r[2]), fl(r[3]), fl(r[4]), fl(r[5])))
atimes = {k: [x[0] for x in v] for k, v in auction.items()}


def last(series, times, t):
    i = bisect.bisect_right(times, t) - 1
    return series[i] if i >= 0 else None


def quote(k, side, t):
    """(ltp, bid, ask, oi, age_ms) of the last tick at or before t."""
    key = (k, side)
    if key not in opt:
        return None
    r = last(opt[key], otimes[key], t)
    return None if r is None else (r[1], r[2], r[3], r[5], t - r[0])


def mid(k, side, t):
    q = quote(k, side, t)
    if not q or q[1] is None or q[2] is None or q[1] <= 0 or q[2] <= 0 or q[2] < q[1] or q[4] > 30_000:
        return None
    return (q[1] + q[2]) / 2


def synthetic(t):
    """K + C - P at the strike where |C - P| is smallest (put-call parity on the expiring series)."""
    best = None
    for k in strikes:
        c, p = mid(k, "CE", t), mid(k, "PE", t)
        if c is None or p is None:
            continue
        if best is None or abs(c - p) < best[0]:
            best = (abs(c - p), k + c - p, k)
    return (best[1], best[2]) if best else (None, None)


def auction_pressure(t):
    """Index-weighted IEP return vs each stock's CAS reference price (%), and weight covered (%)."""
    num = cov = 0.0
    for sym, w in weights.items():
        if sym not in auction:
            continue
        r = last(auction[sym], atimes[sym], t)
        if not r or not r[1] or not r[2] or t - r[0] > 120_000:
            continue
        num += w * (r[1] / r[2] - 1)
        cov += w
    return (100 * num / cov if cov else None), cov


# ---------------------------------------------------------------- per-second table
t20 = ms("15:20:00")
spot20, _ = synthetic(t20)
ATM = round(spot20 / STEP) * STEP
band = [ATM + i * STEP for i in range(-5, 6)]
rows = []
t = ms("15:15:00")
while t <= ms("15:40:00"):
    s, k = synthetic(t)
    ix = last(idx, idxt, t)
    fu = last(fut, futt, t)
    ap, cov = auction_pressure(t)
    row = {"time": hms(t), "index_feed": ix[1] if ix else None, "synthetic_spot": round(s, 2) if s else None,
           "synthetic_strike": k, "futures": fu[1] if fu else None,
           "auction_iep_vs_ref_pct": round(ap, 4) if ap is not None else None, "auction_weight_pct": round(cov, 1)}
    for kk in band:
        for side in ("CE", "PE"):
            q = quote(kk, side, t)
            for i, name in enumerate(("ltp", "bid", "ask", "oi")):
                row[f"{int(kk)}{side}_{name}"] = q[i] if q else None
    rows.append(row)
    t += 1000
with open(f"{DIR}/second-by-second.csv", "w", newline="") as f:
    w = csv.DictWriter(f, fieldnames=list(rows[0]))
    w.writeheader()
    w.writerows(rows)
by = {r["time"]: r for r in rows}

# ---------------------------------------------------------------- summary
print(f"ATM (synthetic at 15:20 = {spot20:.2f}) = {ATM}")
print("time      index_feed  synthetic  futures  auction%  ATM CE bid/ask   ATM PE bid/ask")
for hh in ["15:15:00", "15:16:00", "15:17:00", "15:18:00", "15:20:00", "15:21:00", "15:22:00", "15:23:00", "15:24:00", "15:25:00", "15:26:00",
           "15:27:00", "15:28:00", "15:28:30", "15:29:00", "15:29:10", "15:29:20", "15:29:30", "15:29:35", "15:29:38", "15:29:40", "15:29:45", "15:30:00", "15:32:00", "15:35:00",
           "15:39:59"]:
    r = by[hh]
    a = ATM
    print(f"{hh}  {r['index_feed']}  {r['synthetic_spot']}  {r['futures']}  {r['auction_iep_vs_ref_pct']}  "
          f"{r[f'{a}CE_bid']}/{r[f'{a}CE_ask']}  {r[f'{a}PE_bid']}/{r[f'{a}PE_ask']}")

win = [r for r in rows if "15:20:00" <= r["time"] <= "15:30:00" and r["synthetic_spot"]]
hi = max(win, key=lambda r: r["synthetic_spot"])
lo = min(win, key=lambda r: r["synthetic_spot"])
print(f"\nsynthetic 15:20-15:30: high {hi['synthetic_spot']} at {hi['time']}, low {lo['synthetic_spot']} at {lo['time']}")
print(f"index feed changes after 15:15: {sorted({(r['time'], r['index_feed']) for r in rows if r['time'] > '15:15:05'}, key=lambda x: x[0])[:1]} ... "
      f"distinct values {len({r['index_feed'] for r in rows if '15:15:05' < r['time'] < '15:29:30'})} between 15:15:05 and 15:29:30")
for side in ("CE", "PE"):
    vals = [(r["time"], r[f"{ATM}{side}_bid"], r[f"{ATM}{side}_ask"]) for r in win if r[f"{ATM}{side}_ask"]]
    lowask = min(vals, key=lambda x: x[2])
    hibid = max((v for v in vals if v[0] >= lowask[0]), key=lambda x: x[1] or 0)
    print(f"ATM {ATM}{side}: lowest ask {lowask[2]} at {lowask[0]}; best bid after it {hibid[1]} at {hibid[0]}; "
          f"15:20 {by['15:20:00'][f'{ATM}{side}_bid']}/{by['15:20:00'][f'{ATM}{side}_ask']}, "
          f"15:30 {by['15:30:00'][f'{ATM}{side}_bid']}/{by['15:30:00'][f'{ATM}{side}_ask']}")

# biggest 10-second premium moves of the ATM pair
for side in ("CE", "PE"):
    best = (0, None)
    for i in range(len(win) - 10):
        a, b = win[i][f"{ATM}{side}_ltp"], win[i + 10][f"{ATM}{side}_ltp"]
        if a and b and a > 0:
            ch = (b / a - 1) * 100
            if abs(ch) > abs(best[0]):
                best = (ch, win[i]["time"])
    print(f"biggest 10 s ATM {side} ltp move: {best[0]:+.0f} % from {best[1]}")


# ---------------------------------------------------------------- A-194's three frozen rules on this day
def costs(buy, sell, qty):
    b, s = buy * qty, sell * qty
    exch = (b + s) * 0.000325
    sebi = (b + s) * 0.000001
    brokerage = 60.0               # Upstox Plus: Rs 30 per order, two orders
    return brokerage + s * 0.001 + exch + sebi + (brokerage + exch + sebi) * 0.18 + b * 0.00003


def fill(k, side, t, buy):
    """First tick at or after t (+250 ms latency): ask for a buy, bid for a sell."""
    key = (k, side)
    i = bisect.bisect_left(otimes[key], t + 250)
    while i < len(opt[key]):
        r = opt[key][i]
        px = r[3] if buy else r[2]
        if px and px > 0:
            return px, r[0]
        i += 1
    return None, None


print("\nA-194 rules on 19 Nov (one day, descriptive; 1 lot = 20):")
# (1) A-191 T100: synthetic >= 0.10 % in 60 s between 15:24:00 and 15:28:00, first trigger; buy first OTM that way;
#     sell at +100 % on the bid, else 15:29:30; no stop.
trig = None
for r in rows:
    if "15:24:00" <= r["time"] <= "15:28:00" and r["synthetic_spot"]:
        prev = by.get(hms(ms(r["time"]) - 60_000))
        if prev and prev["synthetic_spot"]:
            ch = r["synthetic_spot"] / prev["synthetic_spot"] - 1
            if abs(ch) >= 0.001:
                trig = (r["time"], ch, r["synthetic_spot"])
                break
if trig is None:
    print("  A-191 T100: no trigger (synthetic never moved >= 0.10 % in 60 s between 15:24 and 15:28)")
else:
    side = "CE" if trig[1] > 0 else "PE"
    k = (int(trig[2] // STEP) + 1) * STEP if side == "CE" else int(trig[2] // STEP) * STEP
    if side == "PE" and k == trig[2]:
        k -= STEP
    entry, te = fill(k, side, ms(trig[0]), True)
    exitpx, tx, why = None, None, "15:29:30"
    key = (k, side)
    for r in opt[key][bisect.bisect_left(otimes[key], te + 1):]:
        if r[0] > ms("15:29:30"):
            break
        if r[2] and r[2] >= 2 * entry:
            exitpx, tx, why = r[2], r[0], "+100 %"
            break
    if exitpx is None:
        exitpx, tx = fill(k, side, ms("15:29:30"), False)
    net = (exitpx - entry) * LOT - costs(entry, exitpx, LOT)
    print(f"  A-191 T100: trigger {trig[0]} ({trig[1] * 100:+.3f} % in 60 s) -> buy {k}{side} at {entry} ({hms(te)}), "
          f"sell {exitpx} ({hms(tx)}, {why}); net Rs {net:,.0f} per lot")

# (2) A-192 / (3) A-193: first OTM call + put at 15:24:00 (OTM vs the synthetic spot then)
s24, _ = synthetic(ms("15:24:00"))
kc = (int(s24 // STEP) + 1) * STEP
kp = int(s24 // STEP) * STEP
c_ask, tc = fill(kc, "CE", ms("15:24:00"), True)
p_ask, tp = fill(kp, "PE", ms("15:24:00"), True)
cost = c_ask + p_ask
out = None
t = ms("15:24:01")
while t <= ms("15:29:30"):
    cb, pb = quote(kc, "CE", t), quote(kp, "PE", t)
    if cb and pb and cb[1] and pb[1] and cb[1] + pb[1] >= 1.2 * cost:
        out = (cb[1], pb[1], hms(t), "+20 %")
        break
    t += 1000
if out is None:
    cb, _ = fill(kc, "CE", ms("15:29:30"), False)
    pb, _ = fill(kp, "PE", ms("15:29:30"), False)
    out = (cb, pb, "15:29:30", "time")
net = (out[0] - c_ask) * LOT - costs(c_ask, out[0], LOT) + (out[1] - p_ask) * LOT - costs(p_ask, out[1], LOT)
print(f"  A-192 strangle buy: synthetic 15:24 {s24:.2f}; buy {kc}CE {c_ask} + {kp}PE {p_ask} = {cost:.2f}; "
      f"sell {out[0]} + {out[1]} at {out[2]} ({out[3]}); net Rs {net:,.0f} per lot each")

c_bid, _ = fill(kc, "CE", ms("15:24:00"), False)
p_bid, _ = fill(kp, "PE", ms("15:24:00"), False)
credit = c_bid + p_bid
back = None
t = ms("15:24:01")
while t <= ms("15:29:30"):
    ca, pa = quote(kc, "CE", t), quote(kp, "PE", t)
    if ca and pa and ca[2] and pa[2] and ca[2] + pa[2] >= 2 * credit:
        back = (ca[2], pa[2], hms(t), "2x stop")
        break
    t += 1000
if back is None:
    ca, _ = fill(kc, "CE", ms("15:29:30"), True)
    pa, _ = fill(kp, "PE", ms("15:29:30"), True)
    back = (ca, pa, "15:29:30", "time")
net = ((credit - back[0] - back[1]) * LOT - costs(back[0], c_bid, LOT) - costs(back[1], p_bid, LOT))
print(f"  A-193 S2 strangle sell: sell {kc}CE {c_bid} + {kp}PE {p_bid} = {credit:.2f}; buy back {back[0]} + {back[1]} "
      f"at {back[2]} ({back[3]}); net Rs {net:,.0f} per lot each (margin not modelled)")


# ---------------------------------------------------------------- auction vs options: did the auction show the close?
print("\nAuction (weighted IEP vs ref) vs synthetic and the close 83,021.75 (index frozen at 82,960.86 from 15:15):")
for hh in ["15:20:00", "15:22:00", "15:24:00", "15:25:00", "15:26:00", "15:27:00", "15:28:00", "15:28:30", "15:29:00",
           "15:29:20", "15:29:30", "15:29:38"]:
    r = by[hh]
    ap = r["auction_iep_vs_ref_pct"]
    implied = 82960.86 * (1 + ap / 100) if ap is not None else None
    print(f"  {hh}  auction {ap} % (weight {r['auction_weight_pct']} %)  -> frozen x (1+auction) {implied and round(implied, 1)}"
          f"   synthetic {r['synthetic_spot']}")
