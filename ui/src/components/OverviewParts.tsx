import { useQueries, useQuery } from "@tanstack/react-query";
import { type ReactNode, useState } from "react";
import { Link } from "react-router";
import { get, parseSide, rupees, type Equity, type ExecutionAccount, type LiveBook, type PositionRow, type Status, type StrategyView } from "../api";
import { bookQuery } from "./LiveBookPanel";
import { filled, resultPct, tradeGroups } from "./LivePositions";
import { useDayContext } from "./DayContextPanels";
import { usePcr } from "./PcrPanel";
import { splitDecisionKey, STRATEGY_INFO } from "./strategies";
import { ConfirmButton, ErrorNote, Loading, Panel, Pnl, StageBadge } from "./ui";

/*
 * The Overview as a command center (user 2 Dec 2026: "redesign ... to look like best professional quant system", then
 * "build it into the real page"): is the machine healthy (the system bar), the numbers that matter (one row), equity
 * and its drawdown, the indices, every book (real money first), what each strategy is doing, and what happened in
 * order. Built from what the page already reads: /api/status, /api/equity, the execution accounts and their books.
 */

const nf = (v: number | null | undefined, d = 2) =>
  v == null || !Number.isFinite(v) ? "–" : v.toLocaleString("en-IN", { minimumFractionDigits: d, maximumFractionDigits: d });
const signedPct = (v: number | null | undefined, d = 1) =>
  v == null || !Number.isFinite(v) ? "–" : `${v >= 0 ? "+" : "−"}${Math.abs(v).toFixed(d)} %`;
const ORDER = ["NIFTY", "SENSEX", "BANKNIFTY"];
const byOrder = (a: string, b: string) => (ORDER.indexOf(a) < 0 ? 9 : ORDER.indexOf(a)) - (ORDER.indexOf(b) < 0 ? 9 : ORDER.indexOf(b)) || a.localeCompare(b);
const stratId = (s: string | undefined) => (s ?? "").split("@")[0];
/** Java prints a whole minute without its seconds ("10:05"): as HH:mm:ss, so times sort and line up (review 2 Dec 2026) */
const hms = (t: string) => (/^\d\d:\d\d$/.test(t) ? `${t}:00` : t);
/** "2026-10-07" → "7 Oct" */
const shortDate = (d: string) => new Date(`${d}T00:00:00Z`).toLocaleDateString("en-IN", { day: "numeric", month: "short", timeZone: "UTC" });
/** ₹ in lakhs or crores for an axis (₹19,50,000 → ₹19.5 L) */
const lakhs = (v: number) => (Math.abs(v) >= 1e7 ? `₹${(v / 1e7).toFixed(2)} Cr` : Math.abs(v) >= 1e5 ? `₹${(v / 1e5).toFixed(1)} L` : rupees(v));

/**
 * The live set's equity now (review 2 Dec 2026): what it started with plus what it realised, and today's P&L on its own
 * running day. An equity-mode risk file sizes with that (the session's capital); a fixed-capital one sizes with its fixed
 * capital, which is not its equity.
 */
export function equityNow(e: Equity, s: Status | undefined, own: boolean): number {
  const base = e.equityMode ? (own ? s?.capital ?? e.equity : e.equity) : e.startingCapital + e.realisedNet;
  return base + (own ? s?.dayPnl ?? 0 : 0);
}

/** A strategy's early / confirm / runner scores where it has them (ECR), beside its stages. */
function scoreText(id: string, v: StrategyView) {
  if (!STRATEGY_INFO[id]?.scores) return null;
  const f = (x: number) => (Number.isFinite(x) ? String(x) : "–");
  const c = parseSide(v.CE), p = parseSide(v.PE);
  return <span className="num text-[11px] text-muted" title="early / confirm / runner scores, CE and PE">{f(c.early)}/{f(c.confirm)}/{f(c.runner)} · {f(p.early)}/{f(p.confirm)}/{f(p.runner)}</span>;
}

/**
 * Whether the running session is the live set's own day (review 2 Dec 2026): a paced replay is RUNNING too, and its
 * capital and P&L are the replay's, never the live set's equity.
 */
export const liveSetDay = (s: Status | undefined, equity?: Equity) =>
  !!s && s.status === "RUNNING" && s.mode !== "PAPER_REPLAY" && (!equity || s.account == null || s.account === equity.account);

/** The day's views by index: the first strategy view of each carries the index's spot, time, state and volatility. */
export function indexViews(views: Record<string, StrategyView>) {
  const entries = Object.entries(views).map(([key, view]) => ({ ...splitDecisionKey(key), view }));
  const underlyings = [...new Set(entries.map((e) => e.underlying))].sort(byOrder);
  return { entries, underlyings, view: (u: string) => entries.find((e) => e.underlying === u)?.view };
}

// ------------------------------------------------------------------------------------------------ system bar

/** Is the machine healthy, and the three big buttons (each still asks to be confirmed). */
export function SystemBar({ s, canAct, onAction }: { s: Status; canAct: boolean; onAction: (path: string) => void }) {
  const killed = (s.killSwitches ?? []).length > 0;
  const lag = s.feedLagSeconds;
  const running = s.status === "RUNNING";
  return (
    <section aria-label="System" className="z-[11] rounded-lg border border-line bg-panel/95 px-3 py-2 backdrop-blur md:sticky md:top-[calc(3.6rem+env(safe-area-inset-top))]">
      <div className="flex flex-wrap items-center gap-x-5 gap-y-2 text-sm">
        <span className="flex items-center gap-1.5 font-semibold">
          <i className={`inline-block h-2.5 w-2.5 rounded-full ${killed ? "bg-down" : running ? "bg-up" : "bg-warn"}`} />{s.status}
        </span>
        <span className="text-muted">session <b className="num text-text">{s.session}</b> · <span className="text-warn">{s.mode}</span> · {s.date}</span>
        <span className="text-muted">feed <b className="text-text">{s.feed ?? "–"}</b>{" "}
          · lag <b className={`num ${lag != null && lag > 5 ? "text-down" : "text-text"}`}>{lag != null ? `${lag.toFixed(1)} s` : running ? "replay" : "closed"}</b></span>
        <span className="text-muted">last event <b className="num text-text">{s.lastEvent?.slice(0, 8) ?? "–"}</b></span>
        <span className="text-muted">kill switches <b className={killed ? "text-down" : "text-up"}>{killed ? s.killSwitches!.join(", ") : "none"}</b></span>
        {canAct && (
          <div className="ml-auto flex flex-wrap gap-2">
            {killed
              ? <ConfirmButton tone="neutral" label="Release kill switch" confirmLabel="Confirm release" onConfirm={() => onAction("/api/kill/release?scope=ALL")} />
              : <ConfirmButton label="Kill switch" confirmLabel="Block new entries?" onConfirm={() => onAction("/api/kill?scope=GLOBAL&reason=operator%20UI")} />}
            <ConfirmButton label="Exit all" confirmLabel="Close every position?" onConfirm={() => onAction("/api/exit-all")} />
            <ConfirmButton label="Stop session" confirmLabel="Exit all and stop?" onConfirm={() => onAction("/api/stop")} />
          </div>
        )}
      </div>
    </section>
  );
}

// ------------------------------------------------------------------------------------------------ key numbers

function Kpi({ label, value, sub, bar, barTone = "bg-accent", tone }: { label: string; value: ReactNode; sub?: ReactNode; bar?: number | null;
  barTone?: string; tone?: string }) {
  return (
    <div className="flex min-w-0 flex-col gap-1 rounded-lg border border-line bg-panel px-3.5 py-3">
      <div className="text-xs text-muted">{label}</div>
      <div className={`num truncate text-xl font-semibold ${tone ?? ""}`}>{value}</div>
      {sub != null && <div className="text-xs leading-snug text-muted">{sub}</div>}
      {bar != null && (
        <div className="mt-0.5 h-1.5 rounded bg-panel-2"><div className={`h-1.5 rounded ${barTone}`} style={{ width: `${Math.max(0, Math.min(100, bar))}%` }} /></div>
      )}
    </div>
  );
}

/** Real-money accounts and their books today (shared with the book panels: the same queries). */
export function useLiveBooks() {
  const accounts = useQuery({ queryKey: ["exec-accounts"], queryFn: () => get<ExecutionAccount[]>("/api/execution/accounts"), refetchInterval: 30_000 });
  // every LIVE account, as the book panels below list them (a LIVE account disabled mid-day can still hold positions), and
  // one switched out of LIVE today that traded real money before (review 2 Dec 2026: its real P&L dropped out)
  const live = (accounts.data ?? []).filter((a) => a.mode === "LIVE" || (a.today?.liveTrades ?? 0) + (a.today?.liveOpen ?? 0) > 0);
  const books = useQueries({ queries: live.map((a) => bookQuery(a.id)) });
  return { accounts, live, books: live.map((a, i) => ({ account: a, book: books[i]?.data })) };
}

export function KpiRow({ s, equity }: { s: Status; equity?: Equity }) {
  const { live, books } = useLiveBooks();
  const positions = [...(s.openPositions ?? []), ...(s.closedPositions ?? [])];
  const byIndex = ORDER.map((u) => ({ u, net: positions.filter((p) => p.underlying === u).reduce((a, p) => a + p.net, 0) }))
    .filter((x) => positions.some((p) => p.underlying === x.u));
  // trades as the index pages count them: a straddle's two legs are one trade
  // an entry that never filled is no trade (review 2 Dec 2026: it counted as a loss); a flat one is neither won nor lost
  const closedTrades = tradeGroups((s.closedPositions ?? []).filter(filled)), openTrades = tradeGroups(s.openPositions ?? []);
  const won = closedTrades.filter((t) => t.net > 0).length, lost = closedTrades.filter((t) => t.net < 0).length;
  const flat = closedTrades.length - won - lost;
  const own = liveSetDay(s, equity);
  const replay = s.mode === "PAPER_REPLAY";
  // a replay (or another account's session) never moves the live set's equity
  const now = equity ? equityNow(equity, s, own) : null;
  const high = equity ? Math.max(equity.startingCapital, ...(equity.days ?? []).map((d) => d.equityAfter), now ?? 0) : null;
  const fromStart = equity && now != null ? (now / equity.startingCapital - 1) * 100 : null;
  const fromHigh = high && now != null ? (now / high - 1) * 100 : null;
  // real money only: a LIVE account's book; for one switched out of LIVE today, the part it entered with a LIVE intent
  // (closed) and its book's open positions while it still holds LIVE ones
  const realPart = (a: ExecutionAccount, b: LiveBook["summary"]) => a.mode === "LIVE" ? b.realisedToday + b.openPnl
    : (a.today?.liveNet ?? 0) + ((a.today?.liveOpen ?? 0) > 0 ? b.openPnl : 0);
  const holdsReal = (a: ExecutionAccount) => a.mode === "LIVE" || (a.today?.liveOpen ?? 0) > 0;
  const realToday = books.reduce((a, b) => a + (b.book ? realPart(b.account, b.book.summary) : 0), 0);
  const realKnown = books.length > 0 && books.every((b) => b.book);
  const realRisk = books.reduce((a, b) => a + (b.book && holdsReal(b.account) ? b.book.summary.atRisk : 0), 0);
  const realOpen = books.reduce((a, b) => a + (b.book && holdsReal(b.account) ? b.book.open.length : 0), 0);
  const limit = s.dailyLossLimit ?? equity?.dailyLossLimit;
  const used = limit ? (Math.max(0, -(s.dayPnl ?? 0)) / limit) * 100 : null;
  return (
    <section aria-label="Key numbers" className="grid grid-cols-2 gap-2.5 sm:grid-cols-3 xl:grid-cols-6">
      <Kpi label={`Equity · ${equity?.account ?? "live set"}`} value={now != null ? rupees(now) : "–"}
        sub={<><span className={fromStart == null ? "" : fromStart < 0 ? "text-down" : "text-up"}>{signedPct(fromStart)}</span>{equity?.equityFrom ? ` since ${shortDate(equity.equityFrom)}` : ""}
          {" · "}from its high <span className={fromHigh != null && fromHigh < -0.05 ? "text-down" : ""}>{signedPct(fromHigh)}</span></>} />
      <Kpi label={own ? "Day P&L · live set (net)" : `Day P&L · ${s.mode === "PAPER_REPLAY" ? "replay" : s.account ?? "session"} (net)`} value={<Pnl value={s.dayPnl ?? 0} />}
        sub={byIndex.length ? byIndex.map((x) => `${x.u} ${x.net >= 0 ? "+" : "−"}${rupees(Math.abs(x.net)).slice(1)}`).join(" · ") : "no trades yet"} />
      <Kpi label={`Real money today · ${live.length} LIVE`} value={live.length === 0 ? "–" : realKnown ? <Pnl value={realToday} /> : "…"}
        sub={live.length ? live.map((a) => a.name).join(" · ") : "no LIVE account"} />
      <Kpi label="Open risk · real money (to the stops)" value={live.length === 0 ? "–" : rupees(realRisk)}
        sub={`${realOpen} real position${realOpen === 1 ? "" : "s"} · ${openTrades.length} open in the ${replay ? "replay" : "session"}`} />
      {/* a replay's own figures say so (review 2 Dec 2026: they sat unlabelled beside the live set's equity) */}
      <Kpi label={`Daily loss limit used${replay ? " · replay" : ""}`} value={used != null ? `${used.toFixed(0)} %` : "–"} bar={used} barTone={used != null && used >= 75 ? "bg-down" : "bg-warn"}
        sub={limit ? `of ${rupees(limit)}${(s.dayPnl ?? 0) < 0 ? ` · lost ${rupees(-(s.dayPnl ?? 0))}` : ""}` : undefined} />
      <Kpi label={replay ? "Trades · replay" : "Trades today"} value={`${closedTrades.length + openTrades.length}`}
        sub={closedTrades.length ? `${won} won · ${lost} lost${flat ? ` · ${flat} flat` : ""} · ${openTrades.length} open` : `${openTrades.length} open`}
        bar={closedTrades.length ? (won / closedTrades.length) * 100 : null} barTone="bg-up" />
    </section>
  );
}

// ------------------------------------------------------------------------------------------------ equity

/** Equity session by session since the risk file's start, its drawdown below; the day-by-day table on request. */
export function EquityCurvePanel({ today }: { today?: Status }) {
  const q = useQuery({ queryKey: ["equity"], queryFn: () => get<Equity>("/api/equity"), refetchInterval: 60_000 });
  const [table, setTable] = useState(false);
  if (q.isLoading) return <Loading what="equity" />;
  if (q.error) return <ErrorNote error={q.error} />;
  const e = { ...q.data!, days: q.data?.days ?? [] };
  const own = liveSetDay(today, e);
  // the sizing line's capital (a fixed-capital risk file's is fixed); the curve is the equity (review 2 Dec 2026)
  const capital = own ? today?.capital ?? e.equity : e.equity;
  const points = [{ date: e.equityFrom ?? "start", v: e.startingCapital }, ...e.days.map((d) => ({ date: d.date, v: d.equityAfter }))];
  // the live set's running day only (a replay's capital and P&L are its own)
  if (own && today?.date) points.push({ date: `${today.date} now`, v: equityNow(e, today, own) });
  let peak = -Infinity;
  const dd = points.map((p) => { peak = Math.max(peak, p.v); return peak > 0 ? (p.v / peak - 1) * 100 : 0; });
  const maxDd = Math.min(0, ...dd), maxAt = points[dd.indexOf(maxDd)]?.date;
  const W = 1000, H = 300, L = 12, R = 990, T = 12, B = 220, DT = 236, DB = 290;
  const lo = Math.min(...points.map((p) => p.v)), hi = Math.max(...points.map((p) => p.v));
  const pad = (hi - lo) * 0.08 || hi * 0.05 || 1;
  const X = (i: number) => L + (points.length > 1 ? i / (points.length - 1) : 0.5) * (R - L);
  const Y = (v: number) => T + ((hi + pad - v) / (hi - lo + 2 * pad)) * (B - T);
  const ddLo = Math.min(-1, maxDd * 1.1);
  const DY = (v: number) => DT + (v / ddLo) * (DB - DT);
  const line = points.map((p, i) => `${X(i).toFixed(1)},${Y(p.v).toFixed(1)}`).join(" ");
  const ddArea = `M${L} ${DT} ${dd.map((d, i) => `L${X(i).toFixed(1)} ${DY(d).toFixed(1)}`).join(" ")} L${X(points.length - 1).toFixed(1)} ${DT} Z`;
  const ticks = [lo, (lo + hi) / 2, hi];
  const nets = e.days.map((d) => d.net);
  const best = nets.length ? Math.max(...nets) : null, worst = nets.length ? Math.min(...nets) : null;
  const wins = nets.filter((n) => n > 0).length;
  return (
    <Panel title={<>Equity · {e.account}{e.riskVersion ? <span className="ml-1 text-xs font-normal text-muted">{e.riskVersion}</span> : null}</>}
      right={<button type="button" className="text-xs text-accent hover:underline" onClick={() => setTable(!table)}>{table ? "hide" : "show"} day by day ({e.days.length})</button>}>
      {points.length < 2 ? (
        <p className="text-sm text-muted">No finished session since {e.equityFrom ?? "the start"} yet: equity {rupees(e.equity)}. The curve starts with the first one.</p>
      ) : (
      <div className="relative w-full" style={{ aspectRatio: `${W} / ${H}` }}>
        <svg viewBox={`0 0 ${W} ${H}`} preserveAspectRatio="none" role="img" aria-label={`Equity by session; largest drawdown ${maxDd.toFixed(1)} %`} className="absolute inset-0 h-full w-full">
          {ticks.map((v, i) => <line key={i} x1={L} x2={R} y1={Y(v)} y2={Y(v)} stroke="var(--color-line)" />)}
          <path d={ddArea} fill="#fecaca" opacity={0.7} />
          <line x1={L} x2={R} y1={DT} y2={DT} stroke="var(--color-line)" />
          <polyline points={line} fill="none" stroke="var(--color-accent)" strokeWidth={2.2} />
          {points.length <= 60 && points.map((p, i) => <circle key={i} cx={X(i)} cy={Y(p.v)} r={2.2} fill="var(--color-accent)" />)}
        </svg>
        {/* each gridline's value sits on its line, inside the plot (review 2 Dec 2026: a left gutter in % of the width
            was narrower than "₹19,50,000" on a phone and the labels ran into the curve) */}
        {ticks.map((v, i) => (
          <div key={i} className="num absolute -translate-y-full rounded bg-panel/80 px-1 text-[11px] leading-tight text-muted" style={{ left: `${(L / W) * 100}%`, top: `${(Y(v) / H) * 100}%` }}>{lakhs(v)}</div>
        ))}
        <div className="absolute text-[11px] text-down" style={{ left: `${(L / W) * 100}%`, top: `${(DT / H) * 100 + 1}%` }}>{maxDd < 0 ? <>drawdown · largest {maxDd.toFixed(1)} %{maxAt ? ` (${maxAt})` : ""}</> : "no drawdown"}</div>
        {/* the first and last sessions' dates under the curve (points are sessions, not calendar days) */}
        <div className="num absolute bottom-0 text-[11px] text-muted" style={{ left: `${(L / W) * 100}%` }}>{points[0].date}</div>
        <div className="num absolute bottom-0 -translate-x-full whitespace-nowrap text-[11px] text-muted" style={{ left: `${(R / W) * 100}%` }}>{points.at(-1)!.date}</div>
      </div>
      )}
      <div className="mt-1 flex flex-wrap gap-x-4 gap-y-1 text-xs text-muted">
        <span>start {rupees(e.startingCapital)}{e.equityFrom ? ` on ${e.equityFrom}` : ""}</span>
        <span>realised <Pnl value={e.realisedNet} /></span>
        {best != null && <span>best session <Pnl value={best} /> · worst <Pnl value={worst} /></span>}
        {nets.length > 0 && <span>{wins} of {nets.length} sessions won</span>}
        <span>{own ? "capital this session" : "capital next session"} {rupees(capital)} · size {((own ? today?.budgetScale : undefined) ?? e.budgetScale).toFixed(2)}× · loss limit {rupees((own ? today?.dailyLossLimit : undefined) ?? e.dailyLossLimit)}</span>
        {!e.equityMode && <span>fixed capital: profits are not added to the size</span>}
      </div>
      {table && (
        <div className="mt-3 overflow-x-auto">
          <table className="w-full whitespace-nowrap text-sm">
            <thead><tr className="text-left text-muted"><th className="py-1">Session</th><th className="text-right">Equity before</th><th className="text-right">Net</th><th className="text-right">Equity after</th></tr></thead>
            <tbody>
              {[...e.days].reverse().map((d) => (
                <tr key={d.date} className="border-t border-line">
                  <td className="num py-1">{d.date}</td><td className="num text-right">{rupees(d.equityBefore)}</td>
                  <td className="text-right"><Pnl value={d.net} /></td><td className="num text-right">{rupees(d.equityAfter)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </Panel>
  );
}

// ------------------------------------------------------------------------------------------------ indices

function IndexCard({ u, view, date, live, pnl, traded, until }: { u: string; view?: StrategyView; date?: string; live: boolean; pnl: number | null;
  traded: boolean;
  /** a replay's clock: its own day's PCR up to it; never the replayed day's close */
  until?: string }) {
  const ctx = useDayContext(date, u, live).data;
  const pcr = usePcr(u, until ? date : undefined, live).data;
  const prev = ctx?.index?.prevClose ?? null, spot = view?.spot ?? (until ? null : ctx?.index?.last ?? null);
  const chg = spot != null && prev ? spot - prev : null;
  const iv = view?.volatility?.atmIvPct;
  const pcrNow = (until ? pcr?.series.filter((r) => `${r[0].slice(0, 5)}:59` < until) : pcr?.series)?.at(-1)?.[1];
  return (
    <Link to={`/index/${u}`} className="block rounded-lg border border-line bg-panel px-3 py-2.5 hover:border-accent">
      <div className="flex flex-wrap items-baseline gap-x-2">
        <b className="text-sm">{u}</b>
        <span className="num text-lg font-semibold">{nf(spot)}</span>
        {chg != null && <span className={`num whitespace-nowrap text-xs font-semibold ${chg >= 0 ? "text-up" : "text-down"}`}>{chg >= 0 ? "+" : "−"}{nf(Math.abs(chg))} ({signedPct((chg / prev!) * 100, 2)})</span>}
        <span className="ml-auto text-xs text-accent">cockpit →</span>
      </div>
      <div className="num mt-1.5 flex flex-wrap gap-x-3 gap-y-1 text-[11.5px] text-muted">
        {view?.state?.regime && <span className="rounded bg-panel-2 px-1.5 font-sans font-semibold text-text">{view.state.label ? `${view.state.label} · ` : ""}{view.state.regime}</span>}
        {ctx?.expiry && <span>{ctx.expiry.expiryDay ? "EXPIRY DAY" : `${ctx.expiry.expiry.slice(5)} · ${ctx.expiry.calendarDays} d`}</span>}
        {iv != null && <span>IV {nf(Number(iv), 1)} %</span>}
        {pcrNow != null && <span>PCR {nf(pcrNow)}</span>}
        <span>{traded ? <>{until ? "replay " : ""}P&L <Pnl value={pnl} /></> : "no trades"}</span>
      </div>
    </Link>
  );
}

export function IndexCards({ s }: { s: Status }) {
  const { underlyings, view } = indexViews(s.strategy ?? {});
  const positions = [...(s.openPositions ?? []), ...(s.closedPositions ?? [])];
  const list = underlyings.length ? underlyings : ORDER;
  return (
    <section aria-label="Indices" className="flex flex-col gap-2.5">
      {list.map((u) => {
        const mine = positions.filter((p) => p.underlying === u);
        const until = s.mode === "PAPER_REPLAY" ? (s.lastEvent ? s.lastEvent.slice(0, 8).padEnd(8, ":00").slice(0, 8) : "09:00:00") : undefined;
        return <IndexCard key={u} u={u} view={view(u)} date={s.date} live={s.status === "RUNNING"} traded={mine.some(filled)} until={until}
          pnl={mine.length ? mine.reduce((a, p) => a + p.net, 0) : 0} />;
      })}
    </section>
  );
}

// ------------------------------------------------------------------------------------------------ books

/** Every account in one table, real money first: mode, connection, today, open, open risk, kill switches. */
export function BooksTable() {
  const { accounts, books } = useLiveBooks();
  if (accounts.isLoading) return <Loading what="accounts" />;
  if (accounts.error) return <ErrorNote error={accounts.error} />;
  const book = new Map(books.map((b) => [b.account.id, b.book]));
  const rows = (accounts.data ?? []).filter((a) => a.enabled || a.mode === "LIVE")
    .sort((a, b) => Number(b.mode === "LIVE") - Number(a.mode === "LIVE") || a.name.localeCompare(b.name));
  if (rows.length === 0) return null;
  return (
    <Panel title="Books · real money first" right={<span className="text-xs text-muted">open risk = what the stops would cost now</span>}>
      <div className="overflow-x-auto">
        <table className="w-full min-w-[46rem] text-sm">
          <thead className="text-left text-[11px] uppercase tracking-wide text-muted">
            <tr><th className="py-1.5 font-normal">Account</th><th className="font-normal">Mode</th><th className="font-normal">Connection</th>
              <th className="text-right font-normal">Realised today</th><th className="text-right font-normal">Open P&L</th><th className="text-right font-normal">Open</th><th className="text-right font-normal">Open risk</th>
              <th className="text-right font-normal">Kill switches</th></tr>
          </thead>
          <tbody>
            {rows.map((a) => {
              const b = book.get(a.id);
              // the same measures on every row: closed today (after charges), and the open positions at the bid (LIVE books)
              const realised = b ? b.summary.realisedToday : a.today?.net;
              const open = b ? b.open.length : a.today?.open;
              const kills = b?.killSwitches.length ?? 0;
              return (
                <tr key={a.id} className="border-t border-line">
                  <td className="py-2"><Link to="/accounts" className="font-semibold hover:underline">{a.name}</Link><div className="text-xs text-muted">{a.broker}{a.mirrorOf ? ` · mirrors ${a.mirrorOf}` : ""}</div></td>
                  <td><span className={`rounded px-1.5 py-0.5 text-[11px] font-bold ${a.mode === "LIVE" ? "bg-down/10 text-down" : "bg-accent/10 text-accent"}`}>{a.mode}</span>
                    {!a.enabled && <span className="ml-1 text-[11px] text-muted">disabled</span>}</td>
                  <td className="text-xs text-muted">{a.connection ?? "–"}</td>
                  <td className="text-right"><Pnl value={realised} />
                    {/* switched out of LIVE today: the real-money part of its day, never added to paper unsaid (review 2 Dec 2026) */}
                    {a.mode !== "LIVE" && (a.today?.liveTrades ?? 0) + (a.today?.liveOpen ?? 0) > 0
                      && <div className="text-[11px] text-down">of which LIVE <Pnl value={a.today!.liveNet} /></div>}</td>
                  <td className="text-right">{b ? <Pnl value={b.summary.openPnl} /> : <span className="text-muted">–</span>}</td>
                  <td className="num text-right">{open ?? "–"}</td>
                  <td className="num text-right">{b ? rupees(b.summary.atRisk) : "–"}</td>
                  <td className={`text-right text-xs ${kills ? "font-semibold text-down" : "text-muted"}`}>{b ? (kills ? `${kills} engaged` : "none") : "–"}</td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      <p className="mt-2 text-xs text-muted">Each real-money book, with its Exit, is right below.</p>
    </Panel>
  );
}

// ------------------------------------------------------------------------------------------------ strategies

const QUIET_STAGES = new Set(["WATCH", "IDLE", "DONE", "?"]);

/** The live set by strategy: each side's stage on each index, its trades and P&L today; active first. */
export function StrategyTable({ s }: { s: Status }) {
  const { entries, underlyings } = indexViews(s.strategy ?? {});
  const ids = [...new Set(entries.map((e) => e.strategy))];
  const positions = [...(s.openPositions ?? []), ...(s.closedPositions ?? [])];
  const rows = ids.map((id) => {
    const mine = positions.filter((p) => stratId(p.strategy) === id);
    const cells = underlyings.map((u) => entries.find((e) => e.strategy === id && e.underlying === u)?.view);
    const active = cells.some((v) => v && (!QUIET_STAGES.has(parseSide(v.CE).stage) || !QUIET_STAGES.has(parseSide(v.PE).stage)));
    const openOnes = mine.filter((p) => p.quantity > 0);
    return { id, cells, trades: tradeGroups(mine.filter(filled)).length, net: mine.reduce((a, p) => a + p.net, 0), active, open: openOnes.length > 0,
      openText: openOnes.map((p) => `${p.symbol.split(" ").slice(0, 3).join(" ")}${p.premiumPaid ? ` on ${rupees(p.premiumPaid)}` : ""}`).join(" + "),
      time: cells.find((v) => v)?.time };
  }).sort((a, b) => Number(b.open) - Number(a.open) || Number(b.active) - Number(a.active) || b.trades - a.trades || a.id.localeCompare(b.id));
  if (rows.length === 0) return <Panel title="Strategies"><p className="text-sm text-muted">No decisions yet.</p></Panel>;
  return (
    <Panel title="Strategies" right={<span className="text-xs text-muted">stage per side{rows[0]?.time ? ` · as of ${rows[0].time}` : ""} · active first</span>}>
      <div className="overflow-x-auto">
        <table className="w-full min-w-[36rem] text-sm">
          <thead className="text-left text-[11px] uppercase tracking-wide text-muted">
            <tr><th className="py-1.5 font-normal">Strategy</th>
              {underlyings.map((u) => <th key={u} className="font-normal"><Link to={`/index/${u}`} className="hover:underline">{u} CE / PE</Link></th>)}
              <th className="text-right font-normal">Trades</th><th className="text-right font-normal">Today</th></tr>
          </thead>
          <tbody>
            {rows.map((r) => (
              <tr key={r.id} className="border-t border-line align-top">
                <td className="py-1.5"><span className="font-semibold" title={STRATEGY_INFO[r.id]?.what}>{STRATEGY_INFO[r.id]?.short ?? r.id}</span>
                  {STRATEGY_INFO[r.id] && <div className="text-xs text-muted">{STRATEGY_INFO[r.id].when}</div>}
                  {r.openText && <div className="num text-xs">open: {r.openText}</div>}</td>
                {r.cells.map((v, i) => (
                  <td key={underlyings[i]} className="py-1.5">{v ? <span className="flex flex-wrap items-center gap-1" title={`as of ${v.time}`}><StageBadge stage={parseSide(v.CE).stage} /><StageBadge stage={parseSide(v.PE).stage} />{scoreText(r.id, v)}</span>
                    : <span className="text-xs text-muted">–</span>}</td>
                ))}
                <td className="num py-1.5 text-right">{r.trades}</td>
                <td className="py-1.5 text-right">{r.trades ? <Pnl value={r.net} /> : <span className="text-muted">–</span>}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </Panel>
  );
}

// ------------------------------------------------------------------------------------------------ event stream

interface Event { t: string; kind: "buy" | "exit" | "refusal"; what: string; detail: string }

/** The session's entries, exits and refusals, newest first. */
export function EventStream({ s }: { s: Status }) {
  const [show, setShow] = useState({ buy: true, exit: true, refusal: true });
  const all: Event[] = [];
  const pos: PositionRow[] = [...(s.openPositions ?? []), ...(s.closedPositions ?? [])];
  // an entry that never filled bought nothing: no BUY and no EXIT (review 2 Dec 2026)
  for (const p of pos.filter(filled)) {
    const name = p.symbol.split(" ").slice(0, 3).join(" ");
    const short = p.direction === "SHORT";
    if (p.opened) all.push({ t: hms(p.opened.slice(-8)), kind: "buy", what: `${short ? "SELL" : "BUY"} ${name}`, detail: `${STRATEGY_INFO[stratId(p.strategy)]?.short ?? p.strategy ?? ""} · ${nf(p.averageCost)}` });
    if (p.closed) {
      const pct = p.exitPrice != null ? resultPct({ value: p.exitPrice, paid: p.averageCost, short }) : null;
      all.push({ t: hms(p.closed.slice(-8)), kind: "exit", what: `${short ? "COVER" : "EXIT"} ${name}`,
        detail: `${STRATEGY_INFO[stratId(p.strategy)]?.short ?? p.strategy ?? ""} · ${nf(p.exitPrice)} · ${(p.exitReason ?? "").toLowerCase().replace(/_/g, " ")}${pct != null ? ` · ${signedPct(pct)}` : ""}` });
    }
  }
  for (const r of s.recentRejections ?? []) {
    // the server stamps HH:mm:ss, or HH:mm on a whole minute (Java's LocalTime)
    const m = /^(\d\d:\d\d(?::\d\d)?)\s+(.*)$/.exec(r);
    all.push({ t: m ? hms(m[1]) : "", kind: "refusal", what: "Refused", detail: m ? m[2] : r });
  }
  // every refusal the server keeps (its last 20) and the day's fills: nothing is cut but the oldest fills past 100
  const shown = all.filter((e) => show[e.kind]).sort((a, b) => b.t.localeCompare(a.t)).slice(0, 100);
  const dot = { buy: "bg-accent", exit: "bg-up", refusal: "bg-warn" };
  const chip = (k: keyof typeof show, label: string) => (
    <button type="button" aria-pressed={show[k]} onClick={() => setShow({ ...show, [k]: !show[k] })}
      className={`rounded-full border px-2 py-0.5 ${show[k] ? "border-accent/50 bg-accent/10 text-accent" : "border-line text-muted"}`}>{label}</button>
  );
  return (
    <Panel title="Event stream" right={<span className="flex gap-1 text-xs">{chip("buy", "entries")}{chip("exit", "exits")}{chip("refusal", "refusals")}</span>}>
      {shown.length === 0 ? <p className="text-sm text-muted">Nothing yet today.</p> : (
        <ol className="max-h-[26rem] divide-y divide-line overflow-y-auto">
          {shown.map((e, i) => (
            <li key={`${e.t}-${i}`} className="grid grid-cols-[4.2rem_0.6rem_minmax(0,1fr)] items-start gap-2 py-1.5 text-sm">
              <span className="num text-xs text-muted">{e.t}</span>
              <i className={`mt-1.5 inline-block h-2 w-2 rounded-full ${dot[e.kind]}`} />
              <span className="min-w-0"><b>{e.what}</b> <span className="text-muted">{e.detail}</span></span>
            </li>
          ))}
        </ol>
      )}
    </Panel>
  );
}
