// The trader's Overview (user 10 Dec 2026: "should we show the Overview page for trader with LIVE and PAPER trades, right
// now trader user doesn't have anything like this"): every trading account the person sees, real money first. Per account:
// the money now, the risk now (the day's worst case if every open stop is hit, against the loss limit), today's trades
// (the strategies' and the trader's own apart), each signal that reached the account and what became of it, and the last
// 30 days. Read-only except the exit buttons every position already has; LIVE and PAPER are never added together.
// 11 Dec 2026: each one-click exit is logged at the foot of the page with its answer and its fill, also after its row has
// gone (a 100 % sale closes it), reached from the "Today" panel's title line (nothing appears above the positions).
import { useQuery } from "@tanstack/react-query";
import { type ReactNode, useState } from "react";
import { Link } from "react-router";
import { get, type LiveClosedPosition, type LiveOpenPosition } from "../api";
import { ADMIN_DEFAULT_REASON } from "../components/LiveBookPanel";
import { type ExitClick, ExitLog, ExitLogLink, QuickExitButtons, useExitLog } from "../components/QuickExit";
import { ErrorNote, Loading, Panel, Pnl, Stat, Table } from "../components/ui";

export interface OverviewBook {
  mode: "LIVE" | "PAPER";
  open: (LiveOpenPosition & { atStop: number; exitable: boolean; yours: boolean })[];
  closed: (LiveClosedPosition & { yours: boolean })[];
  botNet: number;
  handNet: number;
  realised: number;
  bookedOnOpen: number;
  openPnl: number;
  worstCase: number;
}

export interface OverviewSignal {
  intentId: number;
  at: string;
  strategy: string;
  underlying: string;
  side: string;
  symbol: string;
  mode: string;
  outcome: "TAKEN" | "REFUSED" | "WORKING" | "NOT_TAKEN" | "UNKNOWN";
  signalEntry: number | null;
  signalExit: number | null;
  signalExitAt: string | null;
  signalPoints: number | null;
  signalPerLot: number | null;
  positionId?: number;
  quantity?: number;
  entry?: number;
  exit?: number | null;
  exitReason?: string | null;
  open?: boolean;
  yourNet?: number;
  yourGross?: number;
  yourOpen?: number | null;
  signalAtYourSize?: number;
  difference?: number;
  adds?: boolean;
  code?: string | null;
  reason?: string | null;
}

export type HistoryDay = { day: string; live?: number; paper?: number; liveTrades?: number; paperTrades?: number };

export interface OverviewAccount {
  id: number;
  name: string;
  broker: string;
  mode: string;
  /** set when the account could not be read: the card says so, the others still show */
  error?: string;
  /** the workspace's name, when the person sees several (the platform admin) */
  workspace?: string;
  enabled?: boolean;
  mirror?: boolean;
  capital?: number;
  lossLimit?: number | null;
  lossLimitFrom?: string | null;
  /** from follower-risk v11: reaching the limit sells the open positions too, not only stops entries */
  limitSellsOpen?: boolean;
  funds?: { available: number; at: string } | null;
  books?: OverviewBook[];
  killSwitches?: { id: number; text: string; releasable: boolean }[];
  canExit?: boolean;
  reasonRequired?: boolean;
  today?: { realised: number; bookedOnOpen: number; open: number; net: number; worstCase: number; room: number | null;
    unprotected: number; unpriced: number };
  signals?: OverviewSignal[];
  history?: HistoryDay[];
}

export interface OverviewWorkspace {
  tenantId: number;
  name: string;
  lossLimit: number;
  liveDay: number;
  worstCase: number;
  room: number;
}

export interface TraderOverview {
  day: string;
  days: number;
  workspaces: OverviewWorkspace[];
  accounts: OverviewAccount[];
}

const rupees = (v: number) => `₹${Math.round(Math.abs(v)).toLocaleString("en-IN")}`;
const hhmm = (iso: string | null | undefined) => (iso ? iso.slice(11, 16) : "–");
const price = (v: number | null | undefined) => (v == null ? "–" : v.toFixed(2));
/** Engine reject codes in the trader's words (the engine's own reason is shown beside it). */
const CODES: Record<string, string> = {
  DAILY_LOSS: "daily loss limit", DAILY_LOSS_STOP: "daily loss limit", STRATEGY_DAILY_LOSS: "strategy's daily loss",
  KILL_SWITCH: "kill switch", RECONCILIATION: "broker book differs (reconciliation)", CAPITAL: "not enough capital",
  BROKER_FUNDS: "not enough broker funds", SIZE: "under one lot", STOP_RISK: "stop risk over the room left",
  MAX_POSITIONS: "too many open positions", MAX_LOTS: "lot cap", LATE_ENTRY: "too late in the day",
  STALE_SIGNAL: "signal too old", STRATEGY_OFF: "strategy switched off", INDEX_OFF: "index switched off",
  LIQUIDITY_SHARE: "not enough on the offer", POOL_MAX_OPEN: "pool full", NOT_FILLED: "order not filled",
  RECONCILIATION_REQUIRED: "order outcome unknown: check the broker", SKIPPED: "skipped", FAILED: "failed", CANCELLED: "cancelled",
  EXECUTED: "order not filled",
};
const codeText = (c: string | null | undefined) => (c ? CODES[c] ?? c.toLowerCase().replaceAll("_", " ") : "");

/** Logs one click of a position's exit buttons (the page's {@link useExitLog}). */
type OnLog = (what: { account: string; symbol: string; mode: string }, c: ExitClick) => void;

export function TraderOverviewPage() {
  const { log, onLog, clear } = useExitLog();
  const q = useQuery({
    queryKey: ["trader-overview"],
    queryFn: () => get<TraderOverview>("/api/execution/overview?days=30"),
    // real money moves every second: 5 s while a LIVE position is open, 15 s otherwise
    refetchInterval: (query) => ((query.state.data?.accounts ?? []).some((a) => (a.books ?? [])
      .some((b) => b.mode === "LIVE" && b.open.length > 0)) ? 5_000 : 15_000),
  });
  if (q.error) return <ErrorNote error={q.error} />;
  if (!q.data) return <Loading what="your accounts" />;
  const { accounts, workspaces } = q.data;
  if (accounts.length === 0) {
    return (
      <Panel title="Overview">
        <p className="text-sm text-muted">No trading account yet. <Link className="underline" to="/brokers">Add a broker</Link> to
          start, then pick it for today on <Link className="underline" to="/today">Today</Link>.</p>
      </Panel>
    );
  }
  return (
    <div className="space-y-4" data-testid="trader-overview">
      <Totals accounts={accounts} right={<ExitLogLink log={log} />} />
      {(workspaces ?? []).map((w) => <WorkspaceLimit key={w.tenantId} w={w} />)}
      {accounts.map((a) => a.error
        ? <section key={a.id} aria-label={`Account ${a.name}`} data-testid={`account-${a.id}`}>
            <Panel title={<span className="flex items-center gap-2">{a.name} <ModeBadge mode={a.mode} /></span>}>
              <p className="text-sm text-warn">{a.name} {a.error}.</p></Panel></section>
        : <AccountCard key={a.id} a={a} days={q.data.days} onLog={onLog} />)}
      <ExitLog log={log} onClear={clear} />
      <p className="text-xs text-muted">
        A signal's result is on the strategy's own reference prices (what it saw when it decided), not a fill: it shows where
        the hand or the fill differed. The worst case counts each open position at its working broker stop's trigger (a
        stop-limit can fill a little below it, and a stop the price already fell through counts at the bid) and one without
        a working stop at its whole premium. The account's day counts trades closed today in every mode plus what is
        still open, as the engine does against the loss limit; a partial sale of an open position counts once it closes.
      </p>
    </div>
  );
}

/** Today across the accounts: LIVE and PAPER apart, never one figure. */
function Totals({ accounts, right }: { accounts: OverviewAccount[]; right?: ReactNode }) {
  const books = accounts.flatMap((a) => a.books ?? []);
  const sum = (mode: "LIVE" | "PAPER") => books.filter((b) => b.mode === mode)
    .reduce((t, b) => ({ realised: t.realised + b.realised + b.bookedOnOpen, open: t.open + b.openPnl,
      n: t.n + b.open.length }), { realised: 0, open: 0, n: 0 });
  const live = sum("LIVE"), paper = sum("PAPER");
  const hasLive = books.some((b) => b.mode === "LIVE");
  const hasPaper = books.some((b) => b.mode === "PAPER");
  return (
    <Panel title="Today" right={right}>
      <div className="grid grid-cols-2 gap-4 sm:grid-cols-4">
        {hasLive && <Stat label="LIVE (real money) today" value={<Pnl value={live.realised + live.open} />} />}
        {hasLive && <Stat label="LIVE open positions" value={live.n} />}
        {hasPaper && <Stat label="PAPER today" value={<Pnl value={paper.realised + paper.open} />} />}
        {hasPaper && <Stat label="PAPER open positions" value={paper.n} />}
      </div>
    </Panel>
  );
}

function ModeBadge({ mode }: { mode: string }) {
  const tone = mode === "LIVE" ? "bg-down text-white" : mode === "PAPER" ? "bg-warn/20 text-warn" : "bg-panel-2 text-muted";
  return <span className={`rounded px-2 py-0.5 text-xs font-bold tracking-wider ${tone}`}>{mode}</span>;
}

/** A DAILY_SWITCH workspace's own LIVE loss limit (set on Today): every broker's LIVE day together, as the engine counts it. */
function WorkspaceLimit({ w }: { w: OverviewWorkspace }) {
  const tone = w.room <= 0 ? "down" : w.room < w.lossLimit * 0.25 ? "warn" : undefined;
  return (
    <section aria-label={`Workspace limit ${w.name}`}>
      <Panel title={`Your LIVE loss limit, all brokers${w.name ? ` · ${w.name}` : ""}`}>
        <div className="grid grid-cols-2 gap-4 sm:grid-cols-4">
          <Stat label="LIVE day so far" value={<Pnl value={w.liveDay} />} />
          <Stat label="If every LIVE stop hits" value={<Pnl value={w.worstCase} />} tone={w.worstCase < 0 ? "down" : undefined} />
          <Stat label="Loss limit (set on Today)" value={rupees(w.lossLimit)} />
          <Stat label="Room left" value={(w.room < 0 ? "−" : "") + rupees(w.room)} tone={tone} />
        </div>
      </Panel>
    </section>
  );
}

function AccountCard({ a, days, onLog }: { a: OverviewAccount; days: number; onLog: OnLog }) {
  const t = a.today;
  const books = a.books ?? [];
  const lossLimit = a.lossLimit ?? null;
  // the room left against the loss limit: warn under a quarter of it, red once gone
  const roomTone = t?.room == null || lossLimit == null ? undefined
    : t.room <= 0 ? "down" : t.room < lossLimit * 0.25 ? "warn" : undefined;
  const several = books.length > 1;
  return (
    <section aria-label={`Account ${a.name}`} data-testid={`account-${a.id}`}>
    <Panel title={<span className="flex flex-wrap items-center gap-2">{a.name} <ModeBadge mode={a.mode} />
      <span className="text-xs font-normal text-muted">{a.broker === "PAPER" ? "paper" : a.broker.toLowerCase()}
        {a.workspace ? ` · ${a.workspace}` : ""}{a.enabled === false ? " · disabled" : ""}</span></span>}
      right={t ? <span className="text-sm">day <Pnl value={t.net} /></span> : undefined}>
      {(a.killSwitches ?? []).length > 0 && (
        <div role="alert" className="mb-3 rounded border border-down/40 bg-down/10 px-3 py-2 text-sm text-down">
          New entries stopped: {(a.killSwitches ?? []).map((k) => k.text).join("; ")}.{" "}
          <Link className="underline" to="/today">Today</Link> shows the switch.
        </div>
      )}
      {a.mirror ? (
        <p className="text-sm text-muted">A mirror of an engine session: its trades are below; its open positions and limits
          are the session's own.</p>
      ) : t && (
        <>
          <div className="grid grid-cols-2 gap-4 sm:grid-cols-4 lg:grid-cols-7">
            <Stat label={several ? "Realised today (all books)" : "Realised today"} value={<Pnl value={t.realised} />} />
            <Stat label="Open P&L (bid)" value={<Pnl value={t.open} />} />
            <Stat label="If every stop hits" value={<Pnl value={t.worstCase} />} tone={t.worstCase < 0 ? "down" : undefined} />
            <Stat label={`Loss limit${a.lossLimitFrom ? ` (${a.lossLimitFrom === "account" ? "set on the account" : a.lossLimitFrom})` : ""}`}
              value={lossLimit == null ? "–" : rupees(lossLimit)} />
            <Stat label="Room left" value={t.room == null ? "–" : (t.room < 0 ? "−" : "") + rupees(t.room)} tone={roomTone} />
            <Stat label="Capital" value={a.capital == null ? "–" : rupees(a.capital)} />
            {a.broker !== "PAPER" && <Stat label="Broker free funds"
              value={a.funds ? <span title={`read ${hhmm(a.funds.at)} IST`}>{rupees(a.funds.available)}</span> : "–"} />}
          </div>
          {lossLimit != null && <p className="mt-2 text-xs text-muted">At the loss limit new entries stop
            {a.limitSellsOpen ? " and the open positions are sold" : ""}.
            {several ? " The account's day counts every book, as the engine does." : ""}
            {t.bookedOnOpen !== 0 ? <> Booked from positions still open: <Pnl value={t.bookedOnOpen} /> (counted when they close).</> : null}</p>}
          {t.unprotected > 0 && (
            <p className="mt-2 text-sm text-warn">
              {t.unprotected} open position{t.unprotected === 1 ? "" : "s"} without a working broker stop: counted at the
              whole premium in "If every stop hits"{books.some((b) => b.mode === "PAPER" && b.open.length > 0)
                ? " (PAPER exits follow the strategy, not a broker stop)" : ""}.
            </p>
          )}
          {t.unpriced > 0 && <p className="mt-1 text-sm text-warn">{t.unpriced} open position{t.unpriced === 1 ? " has" : "s have"} no
            current quote: its P&L is not in the figures.</p>}
        </>
      )}

      {books.map((b) => (
        <div key={b.mode} className="mt-4 space-y-3">
          {several && (
            <h3 className="flex flex-wrap items-center gap-x-3 gap-y-1 text-sm font-semibold">
              <ModeBadge mode={b.mode} /> entries
              <span className="text-xs font-normal">realised <Pnl value={b.realised} /> · open <Pnl value={b.openPnl} />
                {" "}· if every stop hits <Pnl value={b.worstCase} /></span>
            </h3>
          )}
          <OpenTable a={a} b={b} onLog={onLog} />
          <ClosedTable b={b} />
        </div>
      ))}
      {!a.mirror && <SignalsTable signals={a.signals ?? []} />}
      {!a.mirror && <History rows={a.history ?? []} days={days} />}
    </Panel>
    </section>
  );
}

function OpenTable({ a, b, onLog }: { a: OverviewAccount; b: OverviewBook; onLog: OnLog }) {
  if (b.open.length === 0) return <p className="text-sm text-muted">No open position{(a.books ?? []).length > 1 ? ` (${b.mode})` : ""}.</p>;
  return (
    <div>
      <h4 className="mb-1 text-xs font-semibold uppercase tracking-wide text-muted">Open now</h4>
      <Rows rows={b.open} rowKey={(p) => p.id} columns={[
        { key: "s", label: "Position", render: (p) => <span>{p.symbol} <span className="text-muted">· {who(p.strategy)}</span></span> },
        { key: "q", label: "Qty", align: "right", render: (p) => p.quantity },
        { key: "e", label: "Entry", align: "right", render: (p) => price(p.entry) },
        { key: "b", label: "Bid", align: "right", render: (p) => price(p.bid) },
        { key: "p", label: "P&L", align: "right", render: (p) => <Pnl value={p.pnl} /> },
        { key: "st", label: "Broker stop", align: "right", render: (p) => p.stop == null ? <span className="text-warn">none</span>
          : <span className={p.stopWorking ? "" : "text-warn"} title={p.stopStatus ?? undefined}>{price(p.stop)}{p.stopWorking ? "" : " (not working)"}</span> },
        { key: "at", label: "At the stop", align: "right", render: (p) => <Pnl value={p.atStop} /> },
        { key: "x", label: "", render: (p) => <ExitCell a={a} b={b} p={p} onLog={onLog} /> },
      ]} />
    </div>
  );
}

/**
 * The exit buttons, only where they can sell: the person may exit, the account's turn routes this book now (an entry made
 * PAPER on an account trading LIVE is refused at exit) and the broker still holds it (one sold by hand outside the app is
 * booked on Today, never sold again).
 */
function ExitCell({ a, b, p, onLog }: { a: OverviewAccount; b: OverviewBook; p: OverviewBook["open"][number]; onLog: OnLog }) {
  if (!a.canExit) return null;
  if (p.notAtBroker) {
    return <span className="text-xs text-warn">Not at the broker (sold outside the app): book it on{" "}
      <Link className="underline" to="/today">Today</Link>.</span>;
  }
  if (!p.exitable) {
    return <span className="text-xs text-muted">A {b.mode} entry while the account trades {a.mode}: exit it on{" "}
      <Link className="underline" to="/today">Today</Link>.</span>;
  }
  return <QuickExitButtons accountId={a.id} positionId={p.id} symbol={p.symbol} quantity={p.quantity} lotSize={p.lotSize}
    askReason={a.reasonRequired} reasonDefault={a.reasonRequired ? ADMIN_DEFAULT_REASON : null}
    onView={(c) => onLog({ account: a.name, symbol: p.symbol, mode: b.mode }, c)} />;
}

type Col<T> = { key: string; label: string; render: (row: T) => ReactNode; align?: "right" };

/**
 * A table from the sm width up; on a phone each row is a card (its first column the title, the rest label: value, an
 * action column full width), so nothing is cut off or squeezed to one word a line.
 */
function Rows<T>({ rows, columns, rowKey }: { rows: T[]; columns: Col<T>[]; rowKey: (row: T) => string | number }) {
  const [first, ...rest] = columns;
  return (
    <>
      <div className="hidden sm:block"><Table rows={rows} columns={columns} rowKey={rowKey} /></div>
      <ul className="space-y-2 sm:hidden">
        {rows.map((r) => (
          <li key={rowKey(r)} className="rounded border border-line/70 px-3 py-2 text-sm">
            <div className="mb-1 font-medium">{first.render(r)}</div>
            <dl className="grid grid-cols-2 gap-x-3 gap-y-1">
              {rest.map((c) => c.label === "" ? (
                <dd key={c.key} className="col-span-2 mt-1">{c.render(r)}</dd>
              ) : (
                <div key={c.key} className="min-w-0">
                  <dt className="text-xs text-muted">{c.label}</dt>
                  <dd className="num break-words">{c.render(r)}</dd>
                </div>
              ))}
            </dl>
          </li>
        ))}
      </ul>
    </>
  );
}

const who = (strategy: string) => (strategy === "manual" ? "your buy" : strategy === "chart-line" ? "your chart line"
  : strategy === "desk" ? "desk" : strategy);

function ClosedTable({ b }: { b: OverviewBook }) {
  if (b.closed.length === 0) return null;
  const hasBot = b.closed.some((c) => !c.yours), hasHand = b.closed.some((c) => c.yours);
  return (
    <div>
      <h4 className="mb-1 flex flex-wrap items-baseline gap-x-4 text-xs font-semibold uppercase tracking-wide text-muted">
        <span>Closed today</span>
        {hasBot && <span className="normal-case tracking-normal">strategies <Pnl value={b.botNet} /></span>}
        {hasHand && <span className="normal-case tracking-normal">your own trades <Pnl value={b.handNet} /></span>}
      </h4>
      <Rows rows={b.closed} rowKey={(c) => c.id} columns={[
        { key: "s", label: "Trade", render: (c) => <span>{c.symbol} <span className="text-muted">· {who(c.strategy)}</span></span> },
        { key: "t", label: "Closed", render: (c) => hhmm(c.closed) },
        { key: "q", label: "Qty", align: "right", render: (c) => c.quantity },
        { key: "e", label: "Entry → exit", align: "right", render: (c) => `${price(c.entry)} → ${price(c.exit)}` },
        { key: "r", label: "How", render: (c) => <span className="text-muted">{c.exitReason ?? ""}</span> },
        { key: "n", label: "Net", align: "right", render: (c) => <Pnl value={c.net} /> },
      ]} />
    </div>
  );
}

function Outcome({ s }: { s: OverviewSignal }) {
  const [tone, text] = s.outcome === "TAKEN" ? ["text-up", s.open ? "taken · open" : "taken"]
    : s.outcome === "REFUSED" ? ["text-down", "refused"] : s.outcome === "WORKING" ? ["text-warn", "working"]
    : s.outcome === "UNKNOWN" ? ["text-warn", "unknown"]
    : ["text-warn", "not taken"];
  return <span className={`text-xs font-semibold uppercase ${tone}`}>{text}</span>;
}

function SignalsTable({ signals }: { signals: OverviewSignal[] }) {
  if (signals.length === 0) {
    return <p className="mt-4 text-sm text-muted">No strategy signal reached this account today.</p>;
  }
  const taken = signals.filter((s) => s.outcome === "TAKEN" && s.difference != null);
  const left = taken.reduce((t, s) => t + (s.difference ?? 0), 0);
  return (
    <div className="mt-4">
      <h4 className="mb-1 flex flex-wrap items-baseline gap-x-4 text-xs font-semibold uppercase tracking-wide text-muted">
        <span>Signals today and what you did</span>
        {taken.length > 0 && <span className="normal-case tracking-normal">
          your closed trades vs the signals' own exits: <Pnl value={left} /> (gross)</span>}
      </h4>
      <Rows rows={signals} rowKey={(s) => s.intentId} columns={[
        { key: "s", label: "Strategy", render: (s) => <span>{s.strategy} <span className="text-muted">· {s.symbol}</span>
          {s.mode === "PAPER" ? <span className="text-muted"> · paper</span> : null}</span> },
        { key: "t", label: "Signal at", render: (s) => hhmm(s.at) },
        { key: "o", label: "What happened", render: (s) => <span className="flex flex-col"><Outcome s={s} />
          {s.outcome !== "TAKEN" && (s.code || s.reason)
            ? <span className="text-xs text-muted" title={s.reason ?? undefined}>{s.reason || codeText(s.code)}</span>
            : null}</span> },
        { key: "y", label: "You", align: "right", render: (s) => s.outcome !== "TAKEN" ? "–"
          : s.open ? <span title="open, at the bid"><Pnl value={s.yourOpen ?? null} /> open</span> : <Pnl value={s.yourNet} /> },
        { key: "sg", label: "Signal", align: "right", render: (s) => s.signalPoints == null
          ? <span className="text-muted">{s.signalEntry == null ? "–" : "still holding"}</span>
          : s.signalAtYourSize != null ? <span title={`${price(s.signalEntry)} → ${price(s.signalExit)} at your quantity`}>
            <Pnl value={s.signalAtYourSize} /></span>
          : <span title={`${price(s.signalEntry)} → ${price(s.signalExit)}, one lot`}><Pnl value={s.signalPerLot} /> a lot</span> },
        { key: "d", label: "You vs signal", align: "right", render: (s) => s.difference != null ? <Pnl value={s.difference} />
          : s.adds ? <span className="text-xs text-muted" title="you added to the position: compare the entry leg on the trade">with adds</span>
          : "–" },
      ]} />
    </div>
  );
}

/**
 * The last {@code days} of closed trades: one strip per book (LIVE, PAPER; never one scale for both), a bar a day from a
 * zero baseline, green up and red down, the day and figure on hover and in the table under "Days".
 */
function History({ rows, days }: { rows: HistoryDay[]; days: number }) {
  const [table, setTable] = useState(false);
  const strips = (["live", "paper"] as const).filter((k) => rows.some((r) => r[k] != null));
  if (strips.length === 0) return <p className="mt-4 text-sm text-muted">No closed trade in the last {days} days.</p>;
  return (
    <div className="mt-4">
      <h4 className="mb-1 flex items-baseline gap-3 text-xs font-semibold uppercase tracking-wide text-muted">
        <span>Last {days} days</span>
        <button type="button" className="normal-case tracking-normal underline" onClick={() => setTable(!table)}>
          {table ? "chart" : "days"}</button>
      </h4>
      {table ? (
        <Table rows={[...rows].reverse()} rowKey={(r) => r.day} columns={[
          { key: "d", label: "Day", render: (r) => r.day },
          ...strips.map((k) => ({ key: k, label: k === "live" ? "LIVE" : "PAPER", align: "right" as const,
            render: (r: HistoryDay) => r[k] == null ? "–"
              : <span><Pnl value={r[k]} /> <span className="text-muted">({k === "live" ? r.liveTrades : r.paperTrades})</span></span> })),
        ]} />
      ) : (
        <div className={`grid gap-4 ${strips.length > 1 ? "sm:grid-cols-2" : ""}`}>
          {strips.map((k) => <Strip key={k} label={k === "live" ? "LIVE" : "PAPER"}
            points={rows.filter((r) => r[k] != null).map((r) => ({ day: r.day, net: r[k] as number,
              n: (k === "live" ? r.liveTrades : r.paperTrades) ?? 0 }))} />)}
        </div>
      )}
    </div>
  );
}

function Strip({ label, points }: { label: string; points: { day: string; net: number; n: number }[] }) {
  const [hover, setHover] = useState<number | null>(null);
  const total = points.reduce((t, p) => t + p.net, 0);
  const wins = points.filter((p) => p.net > 0).length;
  const max = Math.max(1, ...points.map((p) => Math.abs(p.net)));
  const W = 300, H = 64, mid = H / 2, slot = W / Math.max(points.length, 1), bw = Math.max(2, Math.min(14, slot - 2));
  const shown = hover == null ? null : points[hover];
  return (
    <figure className="min-w-0">
      <figcaption className="mb-1 flex flex-wrap items-baseline gap-x-3 text-sm">
        <span className="font-semibold">{label}</span>
        <span><Pnl value={total} /> on {points.length} day{points.length === 1 ? "" : "s"}</span>
        <span className="text-muted">{wins} up · {points.length - wins} down</span>
        <span className="text-xs text-muted" aria-live="polite">{shown ? <>{shown.day}: <Pnl value={shown.net} /> ({shown.n} trade{shown.n === 1 ? "" : "s"})</> : null}</span>
      </figcaption>
      <svg viewBox={`0 0 ${W} ${H}`} preserveAspectRatio="none" className="h-16 w-full" role="img"
        aria-label={`${label} net per day: ${points.map((p) => `${p.day} ${Math.round(p.net)}`).join(", ")}`}
        onMouseLeave={() => setHover(null)}>
        <line x1={0} x2={W} y1={mid} y2={mid} className="stroke-line" strokeWidth={1} vectorEffect="non-scaling-stroke" />
        {points.map((p, i) => {
          const h = Math.max(1, (Math.abs(p.net) / max) * (mid - 2));
          const x = i * slot + (slot - bw) / 2;
          const up = p.net >= 0;
          return (
            <g key={p.day} onMouseEnter={() => setHover(i)}>
              {/* the hit target: the whole slot, taller than the bar */}
              <rect x={i * slot} y={0} width={slot} height={H} fill="transparent" />
              <rect x={x} y={up ? mid - h : mid} width={bw} height={h} rx={Math.min(2, bw / 2)}
                className={up ? "fill-up" : "fill-down"} opacity={hover == null || hover === i ? 1 : 0.45} />
            </g>
          );
        })}
      </svg>
    </figure>
  );
}
