#!/usr/bin/env python3
"""A-512 weekly NIFTY iron condor, with and without an IV/RV gate. Rules fixed in docs/EXPERIMENT-LEDGER.md before running."""
import csv, io, json, math, random, statistics, subprocess, sys
from collections import defaultdict

IST = "at time zone 'Asia/Kolkata'"
LOT, ENTRY_PX, WING, WING_MIN, TAKE = 65, 30.0, 200.0, 150.0, 0.5
HELD_OUT = {"2026-09-22", "2026-09-23", "2026-09-24", "2026-09-25"}

def q(sql):
    out = subprocess.run(["docker", "exec", "autotrade-postgres", "psql", "-U", "autotrade", "-d", "autotrade", "-Atc",
                          f"copy ({sql}) to stdout with csv"], capture_output=True, text=True, check=True).stdout
    return list(csv.reader(io.StringIO(out)))
def mn(t): h, m = t.split(":")[:2]; return int(h) * 60 + int(m)
def cost(px): return max(0.01 * px, 0.05) * LOT

# index: daily close (last regular minute) and the 09:50 close
IDXROWS = q(f"select (bar_start {IST})::date::text d, to_char(bar_start {IST},'HH24:MI') t, close from hist.candle "
            f"where underlying='NIFTY' and kind='INDEX' and source='upstox-v3' and bar_start >= '2024-01-01' "
            f"and to_char(bar_start {IST},'HH24:MI') between '09:15' and '15:29' order by bar_start")
DCLOSE, SPOT950 = {}, {}
for d, t, c in IDXROWS:
    DCLOSE[d] = float(c)
    if t <= "09:50": SPOT950[d] = float(c)
DAYS = sorted(DCLOSE)
EXPIRIES = [r[0] for r in q("select distinct expiry::text from hist.candle where underlying='NIFTY' and kind='OPTION' "
                            "and expiry between '2024-10-01' and '2026-09-30' order by 1")]
EXPIRIES = [e for e in EXPIRIES if e in DCLOSE]

def load(e, start):
    rows = q(f"select strike, option_type, (bar_start {IST})::date::text, to_char(bar_start {IST},'HH24:MI'), close from hist.candle "
             f"where underlying='NIFTY' and kind='OPTION' and expiry='{e}' and bar_start >= ('{start} 09:15+05:30')::timestamptz "
             f"and bar_start <= ('{e} 15:29+05:30')::timestamptz")
    px = defaultdict(dict)
    for k, ty, d, t, c in rows:
        if c and float(c) > 0: px[(d, mn(t))][(float(k), ty)] = float(c)
    return px

def rv20(start):
    i = DAYS.index(start); cl = [DCLOSE[d] for d in DAYS[i - 21:i]]
    r = [math.log(cl[j + 1] / cl[j]) for j in range(len(cl) - 1)]
    return statistics.stdev(r) * math.sqrt(252)

def run_cycle(e, start):
    px = load(e, start); days = [d for d in DAYS if start <= d <= e]; last = {}
    book, out = None, None
    for d in days:
        for m in range(mn("09:15"), mn("15:29") + 1):
            last.update(px.get((d, m), {}))
            if book is None and d == start and m == mn("09:50"):
                legs = {}
                for side in ("PE", "CE"):
                    c = [(abs(v - ENTRY_PX), k) for (k, ty), v in last.items() if ty == side]
                    if not c: return {"skip": f"no {side} price"}
                    legs["S" + side] = min(c)[1]
                ks = {}
                for side, sgn in (("CE", 1), ("PE", -1)):
                    sk = legs["S" + side]; tgt = sk + sgn * WING
                    c = [(abs(k - tgt), k) for (k, ty) in last if ty == side and sgn * (k - sk) >= WING_MIN]
                    if not c: return {"skip": f"no {side} wing"}
                    legs["W" + side] = min(c)[1]
                sp = SPOT950[d]; K = round(sp / 50) * 50
                if (K, "CE") not in last or (K, "PE") not in last: return {"skip": "no ATM straddle"}
                strad = last[(K, "CE")] + last[(K, "PE")]
                T = ((mn("15:30") - m) / 375 + (len(days) - 1)) / 252
                iv = strad / (0.8 * sp * math.sqrt(T)); rv = rv20(start)
                ent = {k: last[(v, k[1:])] for k, v in legs.items()}
                credit = ent["SCE"] + ent["SPE"] - ent["WCE"] - ent["WPE"]
                c0 = sum(cost(p) for p in ent.values())
                book = dict(legs=legs, ent=ent, credit=credit, c0=c0, iv=iv, rv=rv, spot=sp, strad=strad,
                            width=max(legs["WCE"] - legs["SCE"], legs["SPE"] - legs["WPE"]))
                # descriptive tracks: naked (shorts only, 50 % on short credit) and IC hold to expiry
                book["naked_done"] = None
                continue
            if book is None: continue
            cur = {k: last[(v, k[1:])] for k, v in book["legs"].items()}
            mark = cur["SCE"] + cur["SPE"] - cur["WCE"] - cur["WPE"]
            when = f"{d} {m // 60:02d}:{m % 60:02d}"
            if book["naked_done"] is None and cur["SCE"] + cur["SPE"] <= TAKE * (book["ent"]["SCE"] + book["ent"]["SPE"]):
                book["naked_done"] = (when, cur["SCE"] + cur["SPE"], cost(cur["SCE"]) + cost(cur["SPE"]))
            if out is None and mark <= TAKE * book["credit"]:
                out = dict(kind="TAKE", when=when, mark=mark, c1=sum(cost(p) for p in cur.values()), cur=cur)
            if d == e and m == mn("15:29"):
                fin = dict(kind="EXPIRY", when=when, mark=mark, c1=sum(cost(p) for p in cur.values()), cur=cur)
                if out is None: out = fin
                b = book; pts = lambda o: b["credit"] - o["mark"]
                res = dict(expiry=e, start=start, legs=b["legs"], ent=b["ent"], credit=b["credit"], width=b["width"],
                           iv=b["iv"], rv=b["rv"], spot=b["spot"], strad=b["strad"], exit=out["kind"], exit_when=out["when"],
                           exit_cur=out["cur"], pts=pts(out), inr=pts(out) * LOT - b["c0"] - out["c1"],
                           hold_inr=pts(fin) * LOT - b["c0"] - fin["c1"], expiry_cur=fin["cur"])
                sc = b["ent"]["SCE"] + b["ent"]["SPE"]
                if b["naked_done"]:
                    nw, nm, nc = b["naked_done"]; res["naked_inr"] = (sc - nm) * LOT - cost(b["ent"]["SCE"]) - cost(b["ent"]["SPE"]) - nc
                else:
                    res["naked_inr"] = (sc - fin["cur"]["SCE"] - fin["cur"]["SPE"]) * LOT - cost(b["ent"]["SCE"]) - cost(b["ent"]["SPE"]) \
                                       - cost(fin["cur"]["SCE"]) - cost(fin["cur"]["SPE"])
                res["maxloss_inr"] = (b["width"] - b["credit"]) * LOT
                return res
    return {"skip": "ran out of bars"}

def main():
    res, skips = [], []
    start = DAYS[DAYS.index(EXPIRIES[0]) + 1]
    for e in EXPIRIES[1:]:
        if start > e: continue
        span = [d for d in DAYS if start <= d <= e]
        nxt = DAYS[DAYS.index(e) + 1] if DAYS.index(e) + 1 < len(DAYS) else None
        if HELD_OUT & set(span):
            start = nxt; continue
        print(f"\rcycle {e} from {start}   ", end="", file=sys.stderr)
        r = run_cycle(e, start)
        if "skip" in r: skips.append((e, start, r["skip"]))
        else: res.append(r)
        start = nxt
        if start is None: break
    print(file=sys.stderr)
    # expanding-median gate
    ratios = []
    for r in res:
        r["ratio"] = r["iv"] / r["rv"]
        r["gate_ok"] = len(ratios) >= 8
        r["gate"] = r["gate_ok"] and r["ratio"] > statistics.median(ratios)
        ratios.append(r["ratio"])
        r["per"] = "design" if r["expiry"] <= "2025-09-30" else "valid"
    json.dump(dict(res=res, skips=skips), open("cycles.json", "w"), indent=1)
    L = [f"A-512: {len(res)} cycles, {len(skips)} skipped: {skips}"]
    def stats(rs, key="inr"):
        v = [r[key] for r in rs]
        if not v: return "n=0"
        cum, peak, dd = 0, 0, 0
        for x in v: cum += x; peak = max(peak, cum); dd = min(dd, cum - peak)
        w = min(rs, key=lambda r: r[key])
        return (f"n={len(v):3d} total {sum(v):+11,.0f}  mean {statistics.mean(v):+8,.0f}  wins {sum(1 for x in v if x > 0):3d}  "
                f"worst {w[key]:+9,.0f} ({w['expiry']})  best {max(v):+9,.0f}  maxDD {dd:+10,.0f}")
    def boot(v, n=10000):
        random.seed(512); ms = sorted(statistics.mean(random.choices(v, k=len(v))) for _ in range(n))
        return ms[int(0.025 * n)], ms[int(0.975 * n) - 1]
    verdict = {}
    for arm, sel in (("IC-all", lambda r: True), ("IC-gate", lambda r: r["gate"])):
        L.append(f"\n{arm} (Rs per cycle, 1 lot of {LOT})")
        ok = True
        for p in ("design", "valid"):
            rs = [r for r in res if r["per"] == p and sel(r)]
            v = [r["inr"] for r in rs]; L.append(f"  {p:6s} {stats(rs)}")
            if rs:
                lo, hi = boot(v); L.append(f"         CI of mean [{lo:+,.0f}, {hi:+,.0f}]   exits " +
                    str({k: sum(1 for r in rs if r['exit'] == k) for k in ('TAKE', 'EXPIRY')}))
                tot = sum(v); worst = min(v)
                c1 = tot > 0; c3 = abs(worst) < tot if worst < 0 else True
                ok = ok and c1 and c3 and (lo > 0 if p == "valid" else True)
                L.append(f"         (1) total>0 {c1}  (3) worst<total {c3}" + (f"  (2) CI>0 {lo > 0}" if p == "valid" else ""))
            else: ok = False
        verdict[arm] = ok
    L.append("\nGate vs all on the same cycles (>= 8 prior cycles), mean Rs per cycle:")
    gate_wins = True
    for p in ("design", "valid"):
        base = [r for r in res if r["per"] == p and r["gate_ok"]]; g = [r for r in base if r["gate"]]; ng = [r for r in base if not r["gate"]]
        mb = statistics.mean(r["inr"] for r in base); mg = statistics.mean(r["inr"] for r in g) if g else float("nan")
        mng = statistics.mean(r["inr"] for r in ng) if ng else float("nan")
        L.append(f"  {p}: all n={len(base)} mean {mb:+,.0f} | gate on n={len(g)} mean {mg:+,.0f} | gate off n={len(ng)} mean {mng:+,.0f}")
        gate_wins = gate_wins and g and mg > mb
    L.append("\nDescriptive (not judged), all cycles:")
    for key, nm in (("hold_inr", "IC hold to expiry"), ("naked_inr", "naked strangle same picks, 50 % take")):
        for p in ("design", "valid"):
            L.append(f"  {nm:38s} {p:6s} {stats([r for r in res if r['per'] == p], key)}")
    cr = [r["credit"] for r in res]; ml = [r["maxloss_inr"] for r in res]; wc = [r["ent"]["WCE"] + r["ent"]["WPE"] for r in res]
    sc = [r["ent"]["SCE"] + r["ent"]["SPE"] for r in res]; rat = [r["ratio"] for r in res]
    L.append(f"  credit pts median {statistics.median(cr):.1f} (shorts {statistics.median(sc):.1f}, wings {statistics.median(wc):.1f}); "
             f"max loss per book median Rs {statistics.median(ml):,.0f}, max Rs {max(ml):,.0f}; width median {statistics.median([r['width'] for r in res]):.0f}")
    L.append(f"  IV/RV median {statistics.median(rat):.2f} (min {min(rat):.2f}, max {max(rat):.2f}); IV median {statistics.median([r['iv'] for r in res]):.3f}, RV median {statistics.median([r['rv'] for r in res]):.3f}")
    worst5 = sorted(res, key=lambda r: r["inr"])[:5]
    L.append("  worst 5: " + "; ".join(f"{r['expiry']} {r['inr']:+,.0f} ({r['exit']}, IV/RV {r['ratio']:.2f}, gate {r['gate']})" for r in worst5))
    L.append(f"\nVERDICT: IC-all {'PASS' if verdict['IC-all'] else 'FAIL'}; IC-gate {'PASS' if verdict['IC-gate'] else 'FAIL'}; "
             f"gate beats all in both periods: {bool(gate_wins)}")
    print("\n".join(L)); open("result.txt", "w").write("\n".join(L) + "\n")

main()
