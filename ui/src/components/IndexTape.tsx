import { type ReactNode } from "react";
import { useDayContext } from "./DayContextPanels";
import { useCloseAuction, useLevels } from "./levels";
import { usePcr } from "./PcrPanel";
import { Pnl } from "./ui";
import { chartDayEnd } from "./chartView";

/*
 * The index tape (2 Dec 2026, user: "Give me the best UI for this page"): one line at the top of an index page with what
 * an option buyer reads before the chart: price and change, where it sits in the day's range (open, opening range), the
 * expiry, ATM IV, VIX, PCR, futures volume and the day's P&L. It stays on screen while the page scrolls (from md up).
 * Everything comes from what the page already reads (status, day context, levels, PCR); a replay never shows its future.
 */

const nf = (v: number | null | undefined, d = 2) =>
  v == null || !Number.isFinite(v) ? "–" : v.toLocaleString("en-IN", { minimumFractionDigits: d, maximumFractionDigits: d });
const num = (v: number | string | undefined) => (v == null || v === "" ? undefined : typeof v === "number" ? v : Number(v));

/**
 * obc-v31's gamma veto (config/strategy/oi-burst-cross.v31.yaml setup.gex_veto_pe / gex_veto_ce, scope entry_from /
 * last_new_entry; A-471/A-472): no PE (CE) entry while gexShare is above the limit. Copied, not read: a new obc version
 * with other limits must change it too.
 */
const OBC_GEX_VETO = { pe: 0.06, ce: 0.25, from: "09:21", until: "11:01" } as const;

/** The sides obc-v31's veto would skip at this time ("" when none, or outside its entry window). */
const gexVeto = (gex: number, time?: string) => {
  const t = time?.slice(0, 5);
  if (!t || t < OBC_GEX_VETO.from || t >= OBC_GEX_VETO.until) return "";
  return gex > OBC_GEX_VETO.ce ? "CE+PE" : gex > OBC_GEX_VETO.pe ? "PE" : "";
};

/** The IV trend as an arrow (the word is in the chip's title; UNKNOWN shows nothing). */
const IV_ARROW: Record<string, string> = { RISING: "↑", FALLING: "↓", FLAT: "→" };

const signed = (v: number, d: number) => `${v >= 0 ? "+" : "−"}${nf(Math.abs(v), d)}`;

/** The GEX chip's explanation: what the number is, the convention it assumes, what A-862 found, and obc-v31's veto. */
const GEX_TITLE = (v: number, veto: string) => [
  `dealer-gamma proxy ${signed(v, 3)} (−1 to +1): over the ATM ± 10 strikes of the nearest expiry,`,
  "(Σ call OI × γ − Σ put OI × γ) ÷ (the two added), once a minute; γ from the feed (rounded) or the model.",
  "+ = call gamma dominates. It reads as dealers long (+) or short (−) gamma only under the US convention",
  "(dealers long calls, short puts); on NSE that is uncertain.",
  "A-862 (98 tick index-days): the sign did not change how far the index moved, gamma walls held no better",
  "than other strikes, and the expiry close was no nearer the max-gamma strike; A-864: nor which way it went",
  "(30-min return toward a CE / PE lean −1.2 bp, hit 46 %). Context only: no side to buy.",
  `obc-v31 skips a PE burst above ${signed(OBC_GEX_VETO.pe, 2)} and a CE burst above ${signed(OBC_GEX_VETO.ce, 2)}, 09:21–11:00 (A-471/A-472).`,
  ...(veto ? [`Now: obc-v31 would skip a ${veto} burst.`] : []),
].join("\n");

function Chip({ label, children, title, tone }: { label: string; children: ReactNode; title?: string; tone?: string }) {
  return (
    <div className="flex min-w-0 items-baseline gap-1 whitespace-nowrap rounded-md border border-line px-1.5 py-1" title={title}>
      <span className="text-[10.5px] uppercase tracking-wide text-muted">{label}</span>
      <span className={`num text-sm font-semibold ${tone ?? ""}`}>{children}</span>
    </div>
  );
}

export function IndexTape({ underlying, date, live = false, until, spot: given, time: givenTime, volatility, pnl, status }: {
  underlying: string; date: string; live?: boolean;
  /** a replay's clock: the day's later range, close and PCR stay hidden */
  until?: string;
  spot?: number | null; time?: string;
  /** the latest snapshot's volatility facts (atmIvPct, ivTrend, vix, vixPercentile252d, futuresRvol, gexShare) */
  volatility?: Record<string, number | string>;
  /** this index's P&L today (the owner's view); absent for a member */
  pnl?: { net: number; open: number; closed: number };
  /** the session's status (a stopped session is not "live") */
  status?: string;
}) {
  const ctx = useDayContext(date, underlying, live).data;
  const levels = useLevels(date, underlying, live).data;
  // the PCR panel reads today's without a date; an earlier day (or a replay) with it
  const pcr = usePcr(underlying, live && !until ? undefined : date, live).data;
  // a replay's clock before its day's chart end (15:30; 15:41 from 7 Dec 2026, when PCR and the day's range run on through
  // the closing auction): what comes after it stays hidden
  const replaying = until != null && Number(until.slice(0, 2)) * 60 + Number(until.slice(3, 5)) < chartDayEnd(date);
  const known = (t: string) => !replaying || `${t.slice(0, 5)}:59` < until!;
  const pcrRows = (pcr?.series ?? []).filter((r) => known(r[0]));
  const pcrNow = pcrRows.at(-1)?.[1], pcrOpen = pcrRows[0]?.[1];

  // the official close once it has printed (/api/close-auction, the query the chart's auction lines share): from 7 Dec
  // 2026 (CAS 2.0) it comes from the auction at ~15:38-15:40, after the index's last continuous print at 15:30, and can
  // be far from it (NIFTY 7 Dec: 25,845.45 at 15:30, close 25,921.20). Never in a replay (its future).
  const auction = useCloseAuction(date, underlying, live, !until, until);
  const official = !until && auction.data?.close != null && auction.data.closeAt
    ? { v: auction.data.close, at: auction.data.closeAt.slice(0, 5) } : null;
  // else the session's snapshot, else (a day with only the capture) the day's last index price; never in a replay
  const spot = official?.v ?? given ?? (until ? null : ctx?.index?.last ?? null);
  const time = official?.at ?? givenTime ?? (until ? undefined : ctx?.index?.lastAt?.slice(0, 5));
  const prev = ctx?.index?.prevClose ?? null;
  const chg = spot != null && prev != null ? spot - prev : null;
  const chgPct = chg != null && prev ? (chg / prev) * 100 : null;
  const tone = chg == null ? "" : chg >= 0 ? "text-up" : "text-down";
  const lo = ctx?.index?.low, hi = ctx?.index?.high, open = ctx?.index?.open;
  const orl = levels?.levels.find((l) => l.name === "ORL")?.price, orh = levels?.levels.find((l) => l.name === "ORH")?.price;
  const at = (v: number | undefined | null) => (v == null || lo == null || hi == null || hi <= lo ? null : Math.max(0, Math.min(100, ((v - lo) / (hi - lo)) * 100)));
  const showRange = !replaying && lo != null && hi != null && hi > lo;
  const range = showRange ? hi! - lo! : null;
  const expected = ctx?.expectedMoveVix ?? null;

  // VIX: the snapshot's; else the day's series up to the replay's clock (never the replayed day's close), or its last
  const vixKnown = (ctx?.vix ?? []).filter(([t]) => known(t)).at(-1)?.[1];
  const iv = num(volatility?.atmIvPct), vix = num(volatility?.vix) ?? (replaying ? vixKnown : ctx?.vixDay.last ?? vixKnown),
    vixPct = num(volatility?.vixPercentile252d);
  const rvol = num(volatility?.futuresRvol);
  const ivTrend = volatility?.ivTrend != null ? String(volatility.ivTrend) : undefined;
  // the dealer-gamma proxy (A-471, 10 Dec 2026 user: "add the GEX chip", "show it all day"): context, no side
  const gexRaw = num(volatility?.gexShare), gex = gexRaw != null && Number.isFinite(gexRaw) ? gexRaw : undefined;
  const gexOff = gex != null ? gexVeto(gex, time) : "";
  const phase = until ? `replay · ${until.slice(0, 5)}` : official ? `close · ${official.at}` : !live ? "at the close"
    : status && status !== "RUNNING" ? `${status.toLowerCase()}${time ? ` · ${time}` : ""}`
    : time && time >= "15:30" ? `closed · ${time}` : time ? `live · ${time}` : "live";

  return (
    <section aria-label={`${underlying} now`}
      className="z-[11] -mx-1 rounded-lg border border-line bg-panel/95 px-3 py-2 backdrop-blur md:sticky md:top-[calc(3.6rem+env(safe-area-inset-top))]">
      {/* gaps and chips a little tighter since the all-day GEX chip (10 Dec 2026): the tape stays one row at 1536 px */}
      <div className="flex flex-wrap items-center gap-x-2 gap-y-2">
        <div className="flex flex-wrap items-baseline gap-x-2.5 gap-y-1">
          <span className="text-sm font-semibold text-muted">{underlying}</span>
          <span className="num text-2xl font-semibold tracking-tight">{nf(spot)}</span>
          {chg != null && <span className={`num whitespace-nowrap text-sm font-semibold ${tone}`}>{chg >= 0 ? "+" : "−"}{nf(Math.abs(chg))} ({chg >= 0 ? "+" : "−"}{nf(Math.abs(chgPct!))} %)</span>}
          <span className="whitespace-nowrap rounded-full bg-panel-2 px-2 py-0.5 text-[11px] text-muted">{phase}</span>
          {/* the day's P&L beside the price (one line: the tape stays short while it follows the page) */}
          {pnl && (
            <span className="num whitespace-nowrap text-sm" title={`${underlying} today: ${pnl.open} open, ${pnl.closed} closed`}>
              <span className="text-xs text-muted">P&L </span><Pnl value={pnl.net} />
              <span className="ml-1 text-xs text-muted">{pnl.open > 0 ? `${pnl.open} open` : "flat"}</span>
            </span>
          )}
        </div>

        {showRange && (
          <div className="flex min-w-[13rem] max-w-[15rem] flex-1 flex-col gap-1" title="the day's range: open, opening range and the price now">
            <div className="num flex justify-between gap-2 whitespace-nowrap text-[11px] text-muted">
              <span>L {nf(lo, 0)}</span>
              <span title={`the day's range ${nf(range, 0)} pts${expected ? `, ${nf(range! / expected, 2)} × the ±${nf(expected, 0)} VIX expected at the open` : ""}`}>{range != null ? `${nf(range, 0)} pts${expected ? ` · ${nf(range / expected, 2)}×` : ""}` : ""}</span>
              <span>H {nf(hi, 0)}</span>
            </div>
            <div className="relative h-2.5 rounded-full bg-panel-2">
              {at(orl) != null && <div className="absolute -top-0.5 h-3.5 w-0.5 bg-teal-600" style={{ left: `${at(orl)}%` }} title={`ORL ${nf(orl, 0)}`} />}
              {at(orh) != null && <div className="absolute -top-0.5 h-3.5 w-0.5 bg-teal-600" style={{ left: `${at(orh)}%` }} title={`ORH ${nf(orh, 0)}`} />}
              {at(open) != null && <div className="absolute -top-0.5 h-3.5 w-0.5 bg-muted" style={{ left: `${at(open)}%` }} title={`open ${nf(open, 0)}`} />}
              {at(spot) != null && <div className="absolute -top-1 h-[1.125rem] w-2.5 -translate-x-1/2 rounded-sm border-2 border-panel bg-accent shadow" style={{ left: `${at(spot)}%` }} title={`${official ? "close" : "now"} ${nf(spot)}`} />}
            </div>
            <div className="flex gap-x-3 overflow-hidden whitespace-nowrap text-[11px] text-muted"
              title={prev != null ? `prev close ${nf(prev, 0)}${ctx?.index?.gapPct != null ? `, gap ${nf(ctx.index.gapPct)} %` : ""}` : undefined}>
              {(orl != null || orh != null) && <span><i className="mr-1 inline-block h-0.5 w-2 bg-teal-600 align-middle" />OR {nf(orl, 0)}–{nf(orh, 0)}</span>}
              {open != null && <span><i className="mr-1 inline-block h-0.5 w-2 bg-muted align-middle" />open {nf(open, 0)}</span>}
            </div>
          </div>
        )}

        {/* each chip wraps on its own (a group wrapped whole onto a second row though most of it fitted) */}
        <>
          {ctx?.expiry && <Chip label="Exp" title="nearest option expiry, days to it" tone={ctx.expiry.expiryDay ? "text-warn" : ""}>{ctx.expiry.expiryDay ? "EXPIRY DAY" : `${ctx.expiry.expiry.slice(5)} · ${ctx.expiry.calendarDays} d`}</Chip>}
          {iv != null && <Chip label="IV" title={`ATM implied volatility${ivTrend ? `, ${ivTrend.toLowerCase()} over 5 minutes` : ""}`}>{nf(iv, 1)} %{ivTrend && IV_ARROW[ivTrend] ? <span className="ml-1 font-normal text-muted">{IV_ARROW[ivTrend]}</span> : null}</Chip>}
          {vix != null && <Chip label="VIX" title={`India VIX${vixPct != null ? `; above ${nf(vixPct, 0)} % of the last 252 days` : ""}`}>{nf(vix)}{vixPct != null ? <span className="ml-1 font-normal text-muted">p{nf(vixPct, 0)}</span> : null}</Chip>}
          {pcrNow != null && <Chip label="PCR" title={`put OI ÷ call OI around the money: now${pcrOpen != null ? ` / at the open ${nf(pcrOpen)}` : ""}`} tone={pcrNow < 0.8 ? "text-down" : pcrNow > 1.2 ? "text-up" : ""}>{nf(pcrNow)}{pcrOpen != null ? <span className="ml-1 font-normal text-muted">/ {nf(pcrOpen)}</span> : null}</Chip>}
          {rvol != null && <Chip label="RVOL" title="futures volume against its normal for the time of day">{nf(rvol)} ×</Chip>}
          {/* all day (user 10 Dec 2026: "show it all day"); no side and no colour for the sign (A-862: no move size, A-864: no
              direction on our tick days); amber with "obc PE off" only while obc-v31's gamma veto is on; last, so on a full tape it is the one that wraps */}
          {gex != null && <Chip label="GEX" title={GEX_TITLE(gex, gexOff)} tone={gexOff ? "text-warn" : ""}>{signed(gex, 2)}{gexOff ? <span className="ml-1 font-normal">obc {gexOff} off</span> : null}</Chip>}
        </>

      </div>
    </section>
  );
}
