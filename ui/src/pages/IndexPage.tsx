import { useQuery } from "@tanstack/react-query";
import { type ReactNode, useState } from "react";
import { Link, NavLink, useParams, useSearchParams } from "react-router";
import { get, parseSide, type LastDecisionRow, type PositionRow, type SessionRow, type Status, type TradePositionRow, isPrimaryLive } from "../api";
import { AlertBanner } from "../components/AlertBanner";
import { DayContextCard } from "../components/DayContextPanels";
import { LiveBooks } from "../components/LiveBookPanel";
import { filled, LivePositions, LiveTradeList, tradeGroups } from "../components/LivePositions";
import { FactPanel, hasRead, MarketRead } from "../components/MarketCard";
import { splitDecisionKey, storedScores, StrategyList, strategyShort } from "../components/strategies";
import { IndexTape } from "../components/IndexTape";
import { chartDayEnd } from "../components/chartView";
import { SurgePanel, useChartExpanded, type ChartDrawing, type DayNav } from "../components/SurgePanel";
import { chartTrades, TradesTable } from "../components/TradesTable";
import { PcrPanel } from "../components/PcrPanel";
import { OiTapePanel, type TapeTrade } from "../components/OiTapePanel";
import { FloatingTools, FloatingWindows, oiWindows, tradeWindows, type FloatWindow, type UnavailableWindow } from "../components/FloatingOi";
import { ErrorNote, Loading, Panel } from "../components/ui";
import { ReplayControls } from "../components/TradeInspector";
import { ChartOrdersPanel, useChartDesk } from "../components/ChartOrdersPanel";
import { PhoneFold } from "../components/PhoneFold";
import { ManualTradePanel, useManualLines, useManualTradeShown } from "../components/ManualTradePanel";

export const INDICES = ["NIFTY", "SENSEX", "BANKNIFTY"] as const;
/** Indices recorded for context only (charts, volume, PCR); no strategy trades them. */
const CONTEXT_ONLY = new Set(["BANKNIFTY"]);

/**
 * One index's dashboard: its market state, the surge chart (levels, premium, volume) and table, every
 * strategy's stage on it, and its positions. {@code ?date=} shows an earlier live day the same way (read
 * from the database). The chart's time window is shared with the other index.
 */
/** The indices a manual buy is offered on (the manual order path's own list). */
const MANUAL_INDICES = new Set(["NIFTY", "SENSEX"]);

export function IndexPage() {
  const underlying = (useParams().underlying ?? "NIFTY").toUpperCase();
  const [params, setParams] = useSearchParams();
  const picked = params.get("date");
  const status = useQuery({ queryKey: ["status"], queryFn: () => get<Status>("/api/status"), refetchInterval: 2000 });
  const sessions = useQuery({ queryKey: ["sessions"], queryFn: () => get<SessionRow[]>("/api/sessions") });
  // the days the own capture holds: a day can be shown (charts, OI tape, PCR) without a live session record of it
  const captured = useQuery({ queryKey: ["oi-tape-days"], queryFn: () => get<string[]>("/api/oi-tape/days") });
  // a session's trade data, minute inspector and replay controls are the operator's (the API refuses anyone else)
  const me = useQuery({ queryKey: ["me"], queryFn: () => get<{ mode: string; operator: boolean; fullView?: boolean }>("/api/me"), staleTime: 60_000 });
  // off until /api/me answers (a viewer never sees operator controls, even for a moment or when the call fails)
  const inspect = !!me.data && (me.data.mode !== "oidc" || me.data.operator);
  // what the owner reads: the owner, and a member while the owner's switch is on (user 28 Nov 2026); read-only for them
  const read = inspect || me.data?.fullView === true;
  const member = !!me.data && me.data.mode === "oidc" && !me.data.operator;
  if (me.isLoading) return <Loading what="sign-in" />;
  // everyone but the owner (operator role) sees the chart and the trades only (user, 10 Nov 2026: "Other than Owner, all
  // other accounts, Follower Demo and whoever it is should only see the chart and trades, nothing more"), unless the owner
  // lets the members see everything (28 Nov 2026)
  const plain = !read;
  if (status.isLoading) return <Loading what="live status" />;
  if (status.error) return <ErrorNote error={status.error} />;
  const s = status.data!;
  const running = s.status !== "NO_SESSION" && s.session != null;
  // every day with a live session or the own capture, newest first (the dates the charts can show)
  const liveSessions = (sessions.data ?? []).filter(isPrimaryLive);
  const days = [...new Set([...liveSessions.map((r) => r.session_date), ...(captured.data ?? [])])].sort().reverse();
  const showLive = running && (!picked || picked === s.date);
  const day = showLive ? s.date! : picked ?? days[0];
  const go = (d: string | null) => setParams(d && !(running && d === s.date) ? { date: d } : {});
  const i = day ? days.indexOf(day) : -1;
  // the chart's own ‹ › steps: every live day, today's running session first
  const chartDays = running && !days.includes(s.date!) ? [s.date!, ...days] : days;
  const ci = day ? chartDays.indexOf(day) : -1;
  const nav: DayNav = { prev: ci >= 0 ? chartDays[ci + 1] : undefined, next: ci > 0 ? chartDays[ci - 1] : undefined, go };
  const sessionOf = (d: string) => liveSessions.filter((r) => r.session_date === d).map((r) => r.id).sort((a, b) => b - a)[0];

  return (
    <div className="space-y-4">
      {inspect && <AlertBanner />}
      <div className="flex flex-wrap items-center gap-2">
        {INDICES.map((u) => (
          <NavLink key={u} to={`/index/${u}${picked ? `?date=${picked}` : ""}`}
            className={({ isActive }) => `rounded border px-3 py-1 text-sm ${isActive ? "border-accent bg-accent/10 font-semibold" : "border-line text-muted hover:text-text"}`}>
            {u}
          </NavLink>
        ))}
        <div className="ml-2 flex items-center gap-1 text-sm" role="group" aria-label="Day">
          <button type="button" className="rounded px-2 py-1 text-muted hover:text-text disabled:opacity-30" aria-label="Earlier day"
            disabled={i < 0 || i >= days.length - 1} onClick={() => go(days[i + 1])}>‹</button>
          <select aria-label="Day" value={day ?? ""} onChange={(e) => go(e.target.value)}
            className="num rounded border border-line bg-panel px-2 py-1">
            {running && !days.includes(s.date!) && <option value={s.date}>{s.date} · live</option>}
            {days.map((d) => <option key={d} value={d}>{d}{running && d === s.date ? " · live" : ""}</option>)}
          </select>
          <button type="button" className="rounded px-2 py-1 text-muted hover:text-text disabled:opacity-30" aria-label="Later day"
            disabled={i <= 0} onClick={() => go(days[i - 1])}>›</button>
          {running && !showLive && (
            <button type="button" className="ml-1 rounded border border-accent px-2 py-0.5 text-xs text-accent" onClick={() => go(null)}>live</button>
          )}
        </div>
        {inspect && <Link to="/live" className="ml-auto text-xs text-accent hover:underline">← overview</Link>}
      </div>
      {/* a member's own LIVE accounts (open and closed positions, Exit, booking a hand exit): on the Overview until
          10 Nov 2026, which is the owner's now; their real-money trades must stay in reach */}
      {(plain || member) && <LiveBooks />}
      {CONTEXT_ONLY.has(underlying) && (
        <p className="text-xs text-muted">{plain ? `${underlying} is shown for context; no strategy trades it.`
          : `${underlying} is recorded for context (chart, futures volume, PCR, levels); no strategy trades it.`}</p>
      )}

      {/* a replay desk before its session starts (user 29 Nov 2026: "add some relevant message"): it is reading the day's
          history and features, which takes a few minutes; the controls and the replayed chart appear when it starts */}
      {!running && s.schedule?.mode === "replay" && (
        <p className="rounded border border-accent/40 bg-accent/5 px-3 py-2 text-sm">
          The replay is starting: it is reading the day's history and features (a few minutes on this Mac). The replay
          controls and the day's chart appear here when it starts; no reload needed. Until then this page shows the last
          recorded day. If nothing changes after about 10 minutes, look at the terminal running bin/replay-desk.
        </p>
      )}
      {showLive ? (plain ? <PlainLiveDay underlying={underlying} s={s} nav={nav} />
        // keyed (review 16 Nov 2026): a draft drawn on NIFTY, or in one session (a replay, a restarted replay), never
        // carries over to SENSEX or another session
        : <LiveDay key={`${underlying}-${s.session}`} underlying={underlying} s={s}
            nav={nav} inspect={inspect} read={read} member={member} />) : day
        ? (plain ? <PlainPastDay key={day} underlying={underlying} day={day} nav={nav} sessionId={sessionOf(day)} />
          : <PastDay key={day} underlying={underlying} day={day} nav={nav} read={read} inspect={inspect} member={member} sessionId={sessionOf(day)} />)
        : <p className="text-sm text-muted">No live session recorded yet.</p>}
    </div>
  );
}

/**
 * The running session on this index. inspect: the operator's controls (replay, chart orders); read: the session's trade
 * data and minute inspector (the owner, and a member while the owner's switch is on).
 */
function LiveDay({ underlying, s, nav, inspect, read, member }: { underlying: string; s: Status; nav: DayNav; inspect: boolean;
  read: boolean; member: boolean }) {
  const entries = Object.entries(s.strategy ?? {}).map(([key, view]) => ({ ...splitDecisionKey(key), view }))
    .filter((e) => e.underlying === underlying);
  const market = entries[0]?.view;
  // the market read: the first strategy that reads the market (chart-line's state is empty)
  const reader = entries.find((e) => hasRead(e.view.state))?.view;
  const mine = <T extends { underlying: string }>(rows: T[] | undefined) => (rows ?? []).filter((r) => r.underlying === underlying);
  const open = mine(s.openPositions), closed = mine(s.closedPositions);
  const pnl = [...open, ...closed].reduce((sum, p) => sum + p.net, 0);   // net of costs, as the day P&L
  // a replay runs on its own clock: its day's charts are cut at its last event, so they move as it runs
  // "HH:mm:ss" (a whole minute comes from the server as "HH:mm")
  const until = replayClock(s);
  // chart orders (14 Nov 2026): lines drawn on this chart for a PAPER account, live days of NIFTY and SENSEX only;
  // in a paced replay (15 Nov 2026) on the replay's own paper account, at the replay's clock and prices
  // the operator's only: a member with the full view reads the page, never places orders through it
  const tradable = !CONTEXT_ONLY.has(underlying) && inspect;
  const desk = useChartDesk(underlying, tradable, s.mode === "PAPER_REPLAY");
  // a replay's controls sit right above the chart, with the chart orders (user 29 Nov 2026: "bring this just above the
  // chart"); ReplayControls renders nothing outside a replay
  const controls = inspect && s.mode === "PAPER_REPLAY" ? <div className="mb-2"><ReplayControls s={s} /></div> : null;
  // what the empty chart says (user 29 Nov 2026: "add some relevant message")
  const waiting = s.mode === "PAPER_REPLAY"
    ? `Replay ${s.date} is reading the day's ticks from the capture (${(s.events ?? 0).toLocaleString("en-IN")} events so far). `
      + "On this Mac that takes a few minutes; the chart, OI tape and PCR fill in by themselves, no reload needed."
    : "No index data yet: the chart starts with the first index tick (from 09:15).";
  const cells = entries.map((e) => ({ strategy: e.strategy, underlying, time: e.view.time, ce: parseSide(e.view.CE), pe: parseSide(e.view.PE) }));
  const tapeTrades = [...open, ...closed].filter((p) => p.opened).map((p): TapeTrade => ({ label: `${p.strategy ?? ""} ${p.side}`, opened: p.opened!, closed: p.closed, net: p.net }));
  // the desk right above the chart: a replay's controls and the chart orders (line strategy)
  const deskNode = controls || tradable ? <>{controls}{tradable && <ChartOrdersPanel desk={desk} embedded />}</> : null;
  // the manual buy, as in the side column (NIFTY and SENSEX, not in a replay; nothing when no account may act)
  const manualShown = useManualTradeShown();
  const manualOn = MANUAL_INDICES.has(underlying) && s.mode !== "PAPER_REPLAY";
  // the manual buy as one line right above the chart (user 7 Dec 2026: "Move Manual trade to the single line above the
  // chart"), under the line orders; it renders nothing for someone who may not act on an account
  // while the chart is expanded the floating buy window is the manual buy; the line steps aside (review 7 Dec 2026)
  const expanded = useChartExpanded(underlying);
  const lineOn = manualOn && !expanded;
  // user 10 Dec 2026: a drawn (unarmed) line ticket's stop and target are the manual buy's index lines; the open manual
  // positions' stop and target are drawn on the chart and move when dragged
  const manualDraft = desk.draft ? { side: desk.draft.side, stop: desk.draft.stop, target: desk.draft.target } : null;
  const manualLines = useManualLines(underlying, manualOn && manualShown);
  const linesNote = manualLines.note ? (
    <p className="mb-2 text-xs text-muted" role="status">{manualLines.note}{" "}
      <button type="button" className="underline" onClick={manualLines.clearNote}>ok</button></p>) : null;
  const aboveChart = deskNode || lineOn || linesNote
    ? <>{deskNode}{lineOn && <ManualTradePanel index={underlying} line draft={manualDraft} />}{linesNote}</> : null;
  const drawing: ChartDrawing | undefined = tradable
    ? { ...desk.drawing, lines: [...desk.drawing.lines, ...manualLines.lines],
        onDrag: (key, price) => { if (!manualLines.onDrag(key, price)) desk.drawing.onDrag(key, price); } }
    : manualLines.lines.length > 0
      ? { lines: manualLines.lines, placing: null, onPlace: () => {}, onDrag: (key, price) => { manualLines.onDrag(key, price); } }
      : undefined;
  // expanded, these float over the chart (3 Dec 2026): the OI tape and strikes, the line orders and the manual buy
  const windows: FloatWindow[] = s.date ? [...oiWindows({ underlying, date: s.date, live: true, until, trades: tapeTrades }),
    ...tradeWindows(underlying, deskNode, manualOn && manualShown ? <ManualTradePanel index={underlying} draft={manualDraft} /> : null, s.mode === "PAPER_REPLAY")] : [];
  // a replay has no manual buy: its button stays in the toolbar, greyed, saying so
  const unavailable: UnavailableWindow[] = s.mode === "PAPER_REPLAY" && MANUAL_INDICES.has(underlying) && manualShown
    ? [{ label: "buy", why: "not in a replay" }] : [];
  // the closing auction comes forward in its own window (15:00 to the auction's end: 15:31 to 4 Dec 2026, 15:46 from
  // 7 Dec with CAS 2.0; the cas fields are there only while it runs); the rest of the day it waits under Details
  const auctionNow = !!market?.cas && (market.cas.indicative !== undefined || market.cas.iepPressurePct !== undefined)
    && market.time.slice(0, 5) >= "15:00" && market.time.slice(0, 5) <= "15:46";
  /*
   * The index cockpit (user 2 Dec 2026: "Give me the best UI for this page"), no side column (user 3 Dec 2026: "I don't
   * want right panel ... make it full size on the screen"): the tape; the day's context ("keep the day context at the
   * top"; on a phone folded, the chart first); the manual buy as one line right above the chart (7 Dec 2026); the chart
   * across the whole width; the OI tape with the strike ladder; the position and the closing auction while it runs
   * ("Position - after the OI ladder", 7 Dec 2026); what each strategy is doing ("session and
   * How each strategy also should come later after OI tape and OI ladder"); at the bottom the market read and the
   * details (volatility regime, auction, PCR) ("2 others marked in red to the bottom").
   */
  return (
    <>
      {s.date && <IndexTape underlying={underlying} date={s.date} live until={until} spot={market?.spot} time={market?.time}
        volatility={market?.volatility} status={s.status} pnl={member ? undefined : { net: Math.round(pnl), open: tradeGroups(open).length, closed: tradeGroups(closed.filter(filled)).length }} />}
      <div className="space-y-4">
        {/* the day's context on top, the market read and PCR at the bottom (user 3 Dec 2026, marked on a screenshot) */}
        {s.date && <DayContextPanel date={s.date} underlying={underlying} live until={until} />}
        <SurgePanel live date={s.date} underlying={underlying} nav={nav} until={until} sessionId={read ? s.session : undefined} percent={member} waiting={waiting}
          drawing={drawing} desk={aboveChart ?? undefined}
          floating={windows.length ? { tools: <FloatingTools windows={windows} unavailable={unavailable} />, panels: <FloatingWindows windows={windows} /> } : undefined}
          trades={chartTrades([...open, ...closed].filter((p) => p.opened).map((p) => liveAsStored(p, s.date!)), underlying, null, strategyShort, noSpot)} />
        <PhoneFold label="OI tape and strikes">
          {s.date && <OiTapePanel underlying={underlying} date={s.date} live until={until} trades={tapeTrades} />}
        </PhoneFold>
        {/* the position after the OI tape and ladder (user 7 Dec 2026: "Position - after the OI ladder") */}
        <aside aria-label={`${underlying}: position`} className="grid items-start gap-4 lg:grid-cols-2">
          {/* the model account's rupees are the owner's; every trade reads as % of premium here (23 Nov 2026) */}
          <Panel title="Position" right={<span className="text-xs text-muted">session {s.session}</span>}>
            <LiveTradeList rows={open} closed={false} empty="Flat." percentOnly />
            {closed.length > 0 && (
              <>
                <div className="mt-3 text-xs font-semibold text-muted">Closed today</div>
                <LiveTradeList rows={closed} closed empty="" percentOnly />
              </>
            )}
            <p className="mt-2 text-xs text-muted">{SIGNAL_NOTE}</p>
          </Panel>
          {auctionNow && <div className="[&>div]:mt-0 [&>div]:rounded-lg [&>div]:bg-panel"><FactPanel title="Closing auction · now" facts={market!.cas} /></div>}
        </aside>
        {/* after the OI tape and ladder (user 3 Dec 2026: "session and How each strategy also should come later") */}
        {cells.length > 0 && <Panel title={`Strategies on ${underlying}`}><StrategyList cells={cells} positions={open} underlying={underlying} percentOnly={member} /></Panel>}
        <section aria-label={`${underlying}: market read and PCR`} className="grid items-start gap-4 lg:grid-cols-2">
          <MarketRead wide state={reader?.state} time={reader?.time ?? market?.time} />
          <Details>
            <FactPanel title="Volatility regime" facts={market?.volatility} />
            {!auctionNow && market?.cas && (market.cas.indicative !== undefined || market.cas.iepPressurePct !== undefined)
              && <FactPanel title="Closing auction" facts={market.cas} />}
            {/* a replay's own day (review 2 Dec 2026: the panel showed today's PCR beside the replay) */}
            <div className="mt-4"><PcrPanel underlying={underlying} date={until ? s.date : undefined} until={until} live /></div>
          </Details>
        </section>
      </div>
    </>
  );
}

const istToday = () => new Date(Date.now() + 330 * 60_000).toISOString().slice(0, 10);
const istMinutes = () => { const d = new Date(Date.now() + 330 * 60_000); return d.getUTCHours() * 60 + d.getUTCMinutes(); };

/** The day's context (expiry, gap, VIX, expected move, straddle, FII, shape) as one row of tiles, at the top of the page. */
function DayContextPanel({ date, underlying, live, until }: { date: string; underlying: string; live?: boolean; until?: string }) {
  return (
    // a phone keeps the chart first (mobile phase 3): there the context is a one-line button until tapped
    <PhoneFold label="Day context">
      <div role="region" aria-label={`Day context · ${underlying}`}>
        <Panel title={`Day context · ${underlying}`}>
          <div className="[&>[data-day-context]]:mb-0"><DayContextCard date={date} underlying={underlying} live={live} until={until} /></div>
        </Panel>
      </div>
    </PhoneFold>
  );
}

/** A folded panel (the volatility regime, the closing auction and the PCR), shut until asked for. */
function Details({ children, title = "Volatility regime · closing auction · PCR" }: { children: ReactNode; title?: string }) {
  const [open, setOpen] = useState(false);
  return (
    <details className="group rounded-lg border border-line bg-panel" onToggle={(e) => setOpen((e.target as HTMLDetailsElement).open)}>
      <summary className="flex min-h-11 cursor-pointer list-none items-center justify-between gap-2 px-4 text-sm font-semibold">
        <span>{title}</span>
        <span className="text-xs font-normal text-muted group-open:hidden">show</span>
        <span className="hidden text-xs font-normal text-muted group-open:inline">hide</span>
      </summary>
      {open && <div className="px-4 pb-4">{children}</div>}
    </details>
  );
}

/** An earlier live day on this index, from the database: how it closed, the chart, every strategy's end state, the trades. */
function PastDay({ underlying, day, sessionId, nav, read, inspect, member }: { underlying: string; day: string; sessionId?: number;
  nav: DayNav; read: boolean; inspect: boolean; member: boolean }) {
  const last = useQuery({
    queryKey: ["last-decisions", sessionId], enabled: sessionId != null,
    queryFn: () => get<LastDecisionRow[]>(`/api/sessions/${sessionId}/last-decisions`),
  });
  const positions = useQuery({
    queryKey: ["positions", sessionId], enabled: sessionId != null,
    queryFn: () => get<TradePositionRow[]>(`/api/sessions/${sessionId}/positions`),
  });
  const rows = (last.data ?? []).filter((r) => r.underlying === underlying);
  const trades = (positions.data ?? []).filter((p) => p.underlying === underlying);
  const r = rows[0];
  // the market read: the first strategy that read the market (chart-line's state is empty)
  const reader = rows.find((x) => hasRead(x.state));
  const tapeTrades = trades.map((p): TapeTrade => ({ label: `${p.strategy_id ?? ""} ${p.option_side}`, opened: p.opened_at, closed: p.closed_at, net: p.net }));
  // expanded, the OI tape and strikes float over the chart (an earlier day has no line orders or manual buy)
  const windows = oiWindows({ underlying, date: day, trades: tapeTrades });
  // the line orders and the manual buy exist only while a session runs: on a past day their buttons stay in the
  // expanded toolbar, greyed, saying so (user 3 Dec 2026) - for whoever would have them on a live day
  const manualShown = useManualTradeShown();
  const idle = "live session only";
  const unavailable: UnavailableWindow[] = [
    ...(inspect && !CONTEXT_ONLY.has(underlying) ? [{ label: "lines", why: idle }] : []),
    ...(MANUAL_INDICES.has(underlying) && manualShown ? [{ label: "buy", why: idle }] : []),
  ];
  return (
    <>
      {/* today with no session: live (refreshing) while the market is open and its closing auction runs (to 15:31 until
          4 Dec 2026, 15:41 from 7 Dec: chartDayEnd), so the official close is read when it prints; after it, the close */}
      <IndexTape underlying={underlying} date={day} live={day === istToday() && istMinutes() < chartDayEnd(day) + 1} />
      <div className="space-y-4">
        <DayContextPanel date={day} underlying={underlying} />
        <SurgePanel date={day} underlying={underlying} nav={nav} sessionId={read ? sessionId : undefined} percent={member} trades={chartTrades(trades, underlying, null, strategyShort, noSpot)}
          floating={{ tools: <FloatingTools windows={windows} unavailable={unavailable} />, panels: <FloatingWindows windows={windows} /> }} />
        <PhoneFold label="OI tape and strikes"><OiTapePanel underlying={underlying} date={day} trades={tapeTrades} /></PhoneFold>
        {/* after the OI tape and ladder (user 3 Dec 2026: "session and How each strategy also should come later") */}
        {(r || rows.length > 0) && (
          <aside aria-label={`${underlying}: how the day ended`} className="grid items-start gap-4 lg:grid-cols-2 2xl:grid-cols-3">
            {r && (
              <Panel title="Session" right={<span className="text-xs text-muted">{day} at close</span>}>
                <p className="text-sm">{inspect ? <Link to={`/sessions/${sessionId}`} className="text-accent hover:underline">session #{sessionId}</Link>
                  : <>session #{sessionId}</>} · {trades.length} trade{trades.length === 1 ? "" : "s"} on {underlying}</p>
              </Panel>
            )}
            {rows.length > 0 && (
              <Panel title={`How each strategy ended on ${underlying}`}>
                <StrategyList underlying={underlying} cells={rows.map((x) => ({ strategy: x.strategy_id, underlying, time: x.t,
                  ce: storedScores(x.ce_scores, x.ce_stage), pe: storedScores(x.pe_scores, x.pe_stage) }))} />
              </Panel>
            )}
          </aside>
        )}
        <Panel title={`Trades on ${underlying} · ${day}`}>
          {member && <p className="mb-2 text-xs text-muted">{SIGNAL_NOTE}</p>}
          <TradesTable rows={trades} showStrategy percentOnly={member} empty={sessionId == null ? "No live session of this day is recorded on this server (its market data is)."
            : positions.isLoading ? "Loading…" : "No trades on this index that day."} />
        </Panel>
        <section aria-label={`${underlying}: market read and PCR`} className="grid items-start gap-4 lg:grid-cols-2">
          <MarketRead wide state={reader?.state} time={reader?.t} />
          <Details title="PCR through the day"><PcrPanel underlying={underlying} date={day} /></Details>
        </section>
      </div>
    </>
  );
}

/** A member's view of the running session on this index: the chart and the trades, nothing more (user, 10 Nov 2026). */
function PlainLiveDay({ underlying, s, nav }: { underlying: string; s: Status; nav: DayNav }) {
  const expanded = useChartExpanded(underlying);
  const mine = <T extends { underlying: string }>(rows: T[] | undefined) => (rows ?? []).filter((r) => r.underlying === underlying);
  const open = mine(s.openPositions), closed = mine(s.closedPositions);
  const until = replayClock(s);
  return (
    <>
      {/* the manual buy as one line right above the chart, as on the full page (user 7 Dec 2026) */}
      <SurgePanel plain live date={s.date} underlying={underlying} nav={nav} until={until}
        desk={MANUAL_INDICES.has(underlying) && s.mode !== "PAPER_REPLAY" && !expanded ? <ManualTradePanel index={underlying} line /> : undefined}
        trades={chartTrades([...open, ...closed].filter((p) => p.opened).map((p) => liveAsStored(p, s.date!)), underlying, null, strategyShort, noSpot)} />
      {/* one above the other (11 Nov 2026): side by side each 11-column table scrolled sideways in half the width */}
      <div className="grid gap-4">
        {/* % of premium only, as everywhere a member reads the model account's trades (review 2 Dec 2026) */}
        <Panel title="Open positions"><LivePositions rows={open} closed={false} empty="Flat." percentOnly /></Panel>
        <Panel title="Closed today"><LivePositions rows={closed} closed empty="No closed positions yet." percentOnly /></Panel>
      </div>
    </>
  );
}

/** A member's view of an earlier day on this index: the chart and the trades, nothing more (user, 10 Nov 2026). */
function PlainPastDay({ underlying, day, sessionId, nav }: { underlying: string; day: string; sessionId?: number; nav: DayNav }) {
  const positions = useQuery({
    queryKey: ["positions", sessionId], enabled: sessionId != null,
    queryFn: () => get<TradePositionRow[]>(`/api/sessions/${sessionId}/positions`),
  });
  const trades = (positions.data ?? []).filter((p) => p.underlying === underlying);
  return (
    <>
      <SurgePanel plain date={day} underlying={underlying} nav={nav} trades={chartTrades(trades, underlying, null, strategyShort, noSpot)} />
      <Panel title={`Trades on ${underlying} · ${day}`}>
        <p className="mb-2 text-xs text-muted">{SIGNAL_NOTE}</p>
        <TradesTable rows={trades} showStrategy percentOnly empty={sessionId == null ? "No trades recorded for this day."
          : positions.isLoading ? "Loading…" : "No trades on this index that day."} />
      </Panel>
    </>
  );
}

/**
 * What a member's chart and tables show (user 23 Nov 2026): the live set's own trades, sized on its ₹5 L model account,
 * so as % of premium; the member's own fills and rupees are on the Today page.
 */
const SIGNAL_NOTE = "These are the live set's trades, shown as % of the premium paid (its rupees are for a ₹5 L model "
  + "account, not yours). What your own accounts traded, in rupees, is on the Today page.";

const noSpot = () => null;                                // the surge chart places a trade on its own index line

/** A live position as a stored one, for the chart's trade list (live times are "HH:MM:SS": the day is added). */
function liveAsStored(p: PositionRow, date: string): TradePositionRow {
  const stamp = (t: string | null) => (t == null ? null : t.length <= 8 ? `${date} ${t}` : t);
  return {
    strategy_id: p.strategy ?? null, underlying: p.underlying, option_side: p.leg ? p.leg : p.side, symbol: p.symbol,
    opened_at: stamp(p.opened)!, closed_at: stamp(p.closed), stages: p.stages, exit_reason: p.exitReason,
    realised: p.realised ?? 0, costs: p.costs ?? 0, net: p.net, quantity: p.quantity, lot_size: p.lotSize ?? null,
    average_cost: p.averageCost, average_exit: p.exitPrice ?? null, direction: p.direction ?? null,
  };
}

/**
 * A replay's clock "HH:mm:ss" (its charts are cut there, so they move as it runs; a whole minute comes from the server as
 * "HH:mm"); before its first event 09:00 (15 Nov 2026: with no event yet the chart showed the whole replayed day,
 * the future included). Undefined for a live session.
 */
function replayClock(s: Status): string | undefined {
  if (s.mode !== "PAPER_REPLAY") return undefined;
  return s.lastEvent ? s.lastEvent.slice(0, 8).padEnd(8, ":00").slice(0, 8) : "09:00:00";
}
