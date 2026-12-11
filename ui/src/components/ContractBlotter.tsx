import { type ReactNode, useEffect, useRef, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { type ExitClick, type ExitView, exitKey, followExit, QuickExitButtons, sendExit, shortWord } from "./QuickExit";
import { ModeBadge, signed, tone } from "../mobile/common";

/**
 * The owner's view of open positions (user 11 Dec 2026: "as a owner I can see and understand quickly"; chosen: by
 * contract, on Open positions, and the same on the Overview). One row per contract across every account (worst P&L
 * first), ▸ opens the accounts holding it; the parent row's 25 / 50 / 75 / 100 % sell that share of each reachable
 * account's lots at once (whole lots, rounded down: an account under one lot of the share keeps its position), each
 * account's row sells its own. Everything that is not an exit (Lots…, first target, the account's other actions) is
 * behind ⋯ on the account's row. Above it, {@link RiskStrip}: the day in real money, the day if every stop fills, the
 * direction in rupees per index point, and the account nearest its daily loss limit; {@link RiskAlerts} only when an
 * account needs the owner (a broker logged out with lots open, an account at 75 % of its limit).
 *
 * Rows never move under the finger: a click's answer is one word of fixed width in its row (the full text in the page's
 * exit log), nothing appears above the table, and ▸ / ⋯ only open space under the row that was clicked.
 */

const PHONE = "(max-width: 767px)";
/** Phone widths (the phone shell, below md), following a rotation or a resize: 44 px touch targets, cards for rows. */
export function usePhone() {
  const [phone, setPhone] = useState(() => typeof window !== "undefined" && !!window.matchMedia?.(PHONE).matches);
  useEffect(() => {
    const m = window.matchMedia?.(PHONE);
    if (!m) return;
    const on = () => setPhone(m.matches);
    m.addEventListener("change", on);
    return () => m.removeEventListener("change", on);
  }, []);
  return phone;
}

/** One open position, as the blotter needs it (from the desk or an account's book). */
export interface BlotterRow {
  key: string;
  accountId: number; positionId: number;
  account: string;
  /** whose account (the workspace), when the page holds several */
  who?: string | null;
  /** the entry's book: LIVE or PAPER */
  mode: string;
  symbol: string; underlying: string | null; strategy: string;
  quantity: number; lotSize: number | null;
  entry: number; bid: number | null; pnl: number | null;
  stop: number | null; stopWorking: boolean;
  /** the P&L if its stop fills (never better than the bid); without a working stop, the whole premium lost */
  atStop: number;
  /** rupees per index point (delta x quantity), signed; null without a quote's delta */
  perPoint: number | null;
  /** an active first target's price */
  target: number | null;
  /** IST wall time, ISO local date-time */
  opened: string | null;
  /** the broker's login (null: a paper account) */
  loggedIn: boolean | null;
  /** why its exit buttons cannot send (shown instead of them), or null when they may */
  blocked: string | null;
  /** the reason its exits are sent with (a member's account from outside), or null for none */
  reason: string | null;
  /** a warning the owner must see on the row itself (its strategy exited and nothing else will close it; a late join) */
  flag?: string | null;
}

/** An account's day, for the strip: its trades closed today and its daily loss limit. */
export interface DayAccount {
  accountId: number; account: string; who?: string | null;
  closedToday: number | null; lossLimit: number | null;
}

/** "NIFTY 25600 CE" and "16 Dec" from "NIFTY 25600 CE 16 DEC 26". */
export function contract(symbol: string) {
  const m = /^(\S+ \S+ (?:CE\+PE|CE|PE)) (\d{1,2}) ([A-Za-z]{3})/.exec(symbol);
  return m ? { name: m[1], expiry: `${Number(m[2])} ${m[3].charAt(0)}${m[3].slice(1).toLowerCase()}` } : { name: symbol, expiry: "" };
}

const lotsOf = (r: BlotterRow) => (r.lotSize ? Math.max(1, Math.round(r.quantity / r.lotSize)) : null);
const px = (v: number | null | undefined) => (v == null ? "–" : v.toFixed(2));
const pct = (v: number | null) => (v == null ? "" : `${v >= 0 ? "+" : "−"}${Math.abs(v).toFixed(1)} %`);
/** Index points from the bid to the stop (premium gap / delta): how far the market must go to fill it. */
function ptsToStop(r: { bid: number | null; stop: number | null; stopWorking: boolean; perPoint: number | null; quantity: number }) {
  if (!r.stopWorking || r.stop == null || r.bid == null || !r.perPoint || r.quantity <= 0) return null;
  const delta = Math.abs(r.perPoint / r.quantity);
  return delta > 0.01 ? Math.max(0, Math.round((r.bid - r.stop) / delta)) : null;
}
function heldFor(from: string | null) {
  if (!from) return "–";
  const a = new Date(from).getTime();
  const b = Date.now() + (330 + new Date().getTimezoneOffset()) * 60_000;     // "now" on the same IST wall clock
  const min = Math.max(0, Math.round((b - a) / 60_000));
  return min < 60 ? `${min}m` : `${Math.floor(min / 60)}h ${String(min % 60).padStart(2, "0")}m`;
}
/** Whole lots of a share of one position; null: all of it; 0: under one lot (it stays open). */
function shareLots(r: BlotterRow, p: number): number | null {
  if (p >= 100) return null;
  const held = lotsOf(r);
  if (!held) return 0;                                   // lot size unknown: only all of it
  const n = Math.floor(held * p / 100);
  return n >= held ? null : n;
}

interface Group {
  symbol: string; rows: BlotterRow[]; lots: number; qty: number; entry: number; bid: number | null; pnl: number;
  pnlPct: number | null; opened: string | null; atStop: number;
}
function groups(rows: BlotterRow[]): Group[] {
  const m = new Map<string, BlotterRow[]>();
  rows.forEach((r) => m.set(r.symbol, [...(m.get(r.symbol) ?? []), r]));
  return [...m.entries()].map(([symbol, rs]) => {
    const sorted = [...rs].sort((a, b) => (a.pnl ?? 0) - (b.pnl ?? 0));
    const qty = rs.reduce((t, r) => t + r.quantity, 0);
    const entry = qty > 0 ? rs.reduce((t, r) => t + r.entry * r.quantity, 0) / qty : 0;
    const bid = rs.find((r) => r.bid != null)?.bid ?? null;
    const opened = rs.map((r) => r.opened).filter((o): o is string => o != null).sort()[0] ?? null;
    return { symbol, rows: sorted, qty, entry, bid, opened, lots: rs.reduce((t, r) => t + (lotsOf(r) ?? 0), 0),
      pnl: rs.reduce((t, r) => t + (r.pnl ?? 0), 0), atStop: rs.reduce((t, r) => t + r.atStop, 0),
      pnlPct: bid != null && entry > 0 ? (bid - entry) / entry * 100 : null };
  }).sort((a, b) => a.pnl - b.pnl);
}

// ------------------------------------------------------------------------------------------------------------ the strip

/** The day the strip and the alerts add up: closed today plus each open position at the bid, and at its stop. */
function accountDays(rows: BlotterRow[], accounts: DayAccount[]) {
  return accounts.map((a) => {
    const mine = rows.filter((r) => r.accountId === a.accountId);
    const open = mine.reduce((t, r) => t + (r.pnl ?? 0), 0);
    const closed = a.closedToday ?? 0;
    const day = closed + open, ifStops = closed + mine.reduce((t, r) => t + r.atStop, 0);
    const limit = a.lossLimit != null && a.lossLimit > 0 ? a.lossLimit : null;
    return { ...a, rows: mine, open, day, ifStops, limit,
      used: limit ? Math.max(0, -day) / limit : null, usedIfStops: limit ? Math.max(0, -ifStops) / limit : null,
      lots: mine.reduce((t, r) => t + (lotsOf(r) ?? 0), 0) };
  });
}

const barTone = (u: number) => (u >= 0.75 ? "bg-down" : u >= 0.4 ? "bg-warn" : "bg-up");

/** A limit bar: today's use, and a mark where it lands if every stop fills. */
function LimitBar({ used, ifStops, className = "" }: { used: number; ifStops: number | null; className?: string }) {
  return (
    <span className={`relative inline-block h-1.5 overflow-hidden rounded bg-panel-2 align-middle ${className}`}>
      <i className={`absolute inset-y-0 left-0 rounded ${barTone(used)}`} style={{ width: `${Math.min(100, used * 100)}%` }} />
      {ifStops != null && <i className="absolute inset-y-0 border-l-2 border-dashed border-red-900"
        style={{ left: `${Math.min(99, ifStops * 100)}%` }} title="if every stop fills" />}
    </span>
  );
}

/**
 * Five numbers over the positions: the day (closed today + open at the bid), the day if every stop fills (and how many
 * positions have no working stop, counted at their whole premium), rupees per index point by index, what is open, and the
 * account nearest its daily loss limit. {@code label}: "Real money" or "Paper".
 */
export function RiskStrip({ rows, accounts, label }: { rows: BlotterRow[]; accounts: DayAccount[]; label: string }) {
  const days = accountDays(rows, accounts);
  const closed = days.reduce((t, a) => t + (a.closedToday ?? 0), 0);
  const open = rows.reduce((t, r) => t + (r.pnl ?? 0), 0);
  const ifStops = closed + rows.reduce((t, r) => t + r.atStop, 0);
  const noStop = rows.filter((r) => !r.stopWorking).length;
  const perPoint = new Map<string, number>();
  rows.forEach((r) => { if (r.perPoint != null && r.underlying) perPoint.set(r.underlying, (perPoint.get(r.underlying) ?? 0) + r.perPoint); });
  const dir = [...perPoint.entries()].sort((a, b) => Math.abs(b[1]) - Math.abs(a[1]));
  const nearest = days.filter((a) => a.used != null).sort((a, b) => (b.used! - a.used!) || ((b.usedIfStops ?? 0) - (a.usedIfStops ?? 0)))[0];
  const contracts = new Set(rows.map((r) => r.symbol)).size;
  const cell = "border-b border-line px-3 py-2 last:border-b-0 sm:border-b-0 sm:border-r sm:last:border-r-0";
  const lbl = "text-[11px] uppercase tracking-wide text-muted";
  return (
    <section aria-label={`${label}: the day and its risk`} data-testid="risk-strip"
      className="grid grid-cols-2 overflow-hidden rounded-lg border border-line bg-panel sm:grid-cols-[1.1fr_1.1fr_1.2fr_0.8fr_1.3fr]">
      <div className={cell}>
        <div className={lbl}>{label} today</div>
        <div className={`num text-xl font-bold ${tone(closed + open)}`} data-testid="strip-day">{signed(closed + open)}</div>
        <div className="num text-xs text-muted"><span className="whitespace-nowrap">booked {signed(closed)}</span> · <span className="whitespace-nowrap">open {signed(open)}</span></div>
      </div>
      <div className={cell}>
        <div className={lbl}>If every stop fills</div>
        <div className={`num text-xl font-bold ${tone(ifStops)}`} data-testid="strip-if-stops">{signed(ifStops)}</div>
        <div className="text-xs text-muted">{rows.length === 0 ? "nothing open" : noStop > 0
          ? <><b className="text-warn">{noStop} without a working stop</b> (counted at the whole premium)</> : "every position has a working stop"}</div>
      </div>
      <div className={cell}>
        <div className={lbl}>Direction · ₹ per index point</div>
        {dir.length === 0 ? <div className="text-sm text-muted">no delta in the quotes</div> : <>
          <div className="num text-xl font-bold">{dir[0][0]} <span className={tone(dir[0][1])}>{signed(dir[0][1])}</span></div>
          <div className="num text-xs text-muted">≈ {dir[0][0]} −50 pts: <span className={tone(-50 * dir[0][1])}>{signed(-50 * dir[0][1])}</span>
            {dir.slice(1).map(([u, v]) => <span key={u}> · {u} {signed(v)}/pt</span>)}</div></>}
      </div>
      <div className={cell}>
        <div className={lbl}>Open</div>
        <div className="num text-xl font-bold">{rows.length}</div>
        <div className="text-xs text-muted">{contracts} contract{contracts === 1 ? "" : "s"} · {rows.reduce((t, r) => t + (lotsOf(r) ?? 0), 0)} lots
          · {new Set(rows.map((r) => r.accountId)).size} account{new Set(rows.map((r) => r.accountId)).size === 1 ? "" : "s"}</div>
      </div>
      <div className={`col-span-2 sm:col-span-1 ${cell}`}>
        <div className={lbl}>Nearest daily loss limit</div>
        {!nearest ? <div className="text-sm text-muted">no limit known</div> : <>
          <div className="text-sm font-bold">{nearest.account}{nearest.who ? <span className="font-normal text-muted"> · {nearest.who}</span> : null}{" "}
            <span className={`num ${nearest.used! >= 0.75 ? "text-down" : "text-muted"}`}>{Math.round(nearest.used! * 100)} % used</span></div>
          <LimitBar used={nearest.used!} ifStops={nearest.usedIfStops} className="my-1 w-full" />
          <div className="num text-xs text-muted">day {signed(nearest.day)} of −₹{Math.round(nearest.limit!).toLocaleString("en-IN")}
            {nearest.usedIfStops != null ? ` · if stops fill ${Math.round(nearest.usedIfStops * 100)} %` : ""}</div></>}
      </div>
    </section>
  );
}

/** Only when an account needs the owner: a broker logged out with lots open; an account at 75 % of its daily loss limit. */
export function RiskAlerts({ rows, accounts }: { rows: BlotterRow[]; accounts: DayAccount[] }) {
  const out = [...new Set(rows.filter((r) => r.loggedIn === false).map((r) => r.accountId))].map((id) => {
    const mine = rows.filter((r) => r.accountId === id);
    return { id, account: mine[0].account, who: mine[0].who, lots: mine.reduce((t, r) => t + (lotsOf(r) ?? 0), 0),
      symbols: [...new Set(mine.map((r) => contract(r.symbol).name))] };
  });
  const near = accountDays(rows, accounts).filter((a) => a.used != null && a.used >= 0.75);
  if (out.length === 0 && near.length === 0) return null;
  return (
    <div className="flex flex-col gap-2" role="alert">
      {out.map((o) => (
        <p key={o.id} className="rounded-lg border border-down/50 bg-down/10 px-3 py-2 text-sm text-down">
          <b>{o.account}{o.who ? ` · ${o.who}` : ""}: broker logged out with {o.lots} lot{o.lots === 1 ? "" : "s"} open</b>{" "}
          ({o.symbols.join(", ")}). An exit from here may be refused until the account logs in again; its contract&apos;s
          buttons for every account leave it out.</p>
      ))}
      {near.map((a) => (
        <p key={a.accountId} className="rounded-lg border border-warn/60 bg-warn/10 px-3 py-2 text-sm text-warn">
          <b>{a.account}{a.who ? ` · ${a.who}` : ""} is at {Math.round(a.used! * 100)} % of its daily loss limit</b>{" "}
          ({signed(a.day)} of −₹{Math.round(a.limit!).toLocaleString("en-IN")}).</p>
      ))}
    </div>
  );
}

// ---------------------------------------------------------------------------------------------------------- the table

function Rail({ r }: { r: { entry: number; bid: number | null; stop: number | null; stopWorking: boolean; target: number | null } }) {
  if (r.bid == null) return null;
  const pts = [r.entry, r.bid, ...(r.stopWorking && r.stop != null ? [r.stop] : []), ...(r.target != null ? [r.target] : [])];
  const lo = Math.min(...pts) * 0.985, hi = Math.max(...pts) * 1.015;
  const x = (v: number) => `${((v - lo) / (hi - lo)) * 100}%`;
  const up = r.bid >= r.entry;
  return (
    <span className="relative inline-block h-4 w-20 align-middle" aria-hidden="true"
      title={`stop ${px(r.stopWorking ? r.stop : null)} · entry ${px(r.entry)} · now ${px(r.bid)}${r.target != null ? ` · target ${px(r.target)}` : ""}`}>
      <span className="absolute inset-x-0 top-[7px] h-[3px] rounded bg-panel-2" />
      <span className={`absolute top-[6px] h-[5px] rounded ${up ? "bg-up/50" : "bg-down/40"}`}
        style={{ left: x(Math.min(r.entry, r.bid)), width: `${(Math.abs(r.bid - r.entry) / (hi - lo)) * 100}%` }} />
      {r.stopWorking && r.stop != null && <span className="absolute top-0.5 h-3 w-0.5 bg-down" style={{ left: x(r.stop) }} />}
      <span className="absolute top-0.5 h-3 w-0.5 bg-slate-600" style={{ left: x(r.entry) }} />
      {r.target != null && <span className="absolute top-0.5 h-3 w-0.5 bg-accent" style={{ left: x(r.target) }} />}
      <span className={`absolute top-[3px] -ml-[5px] h-2.5 w-2.5 rounded-full border-2 border-white ${up ? "bg-up" : "bg-down"}`}
        style={{ left: x(r.bid) }} />
    </span>
  );
}

function StopCell({ rows }: { rows: BlotterRow[] }) {
  const working = rows.filter((r) => r.stopWorking && r.stop != null);
  // a stop on record that is not resting at the broker (rejected, cancelled, not sent yet) is not "no stop": it says so
  const broken = rows.filter((r) => !r.stopWorking && r.stop != null).length;
  const none = rows.length - working.length - broken;
  const stops = [...new Set(working.map((r) => r.stop!.toFixed(2)))];
  const pts = working.length > 0 ? ptsToStop(working[0]) : null;
  return (
    <span className="num">
      {stops.length === 1 ? <>{stops[0]}{pts != null && <span className="text-xs text-muted"> ≈ {pts} pts</span>}</>
        : stops.length > 1 ? <span className="text-xs">{stops.length} stops</span> : null}
      {broken > 0 && <span className="ml-1 rounded border border-down/50 bg-down/10 px-1 text-[11px] font-semibold text-down"
        title="a stop is on record but not resting at the broker">{broken === rows.length ? "stop not working" : `${broken} stop not working`}</span>}
      {none > 0 && <span className="ml-1 rounded border border-warn/60 bg-warn/10 px-1 text-[11px] font-semibold text-warn">
        {none === rows.length ? "no stop" : `${none} no stop`}</span>}
    </span>
  );
}

export interface BlotterProps {
  rows: BlotterRow[];
  phone: boolean;
  /** each click's progress, for the page's exit log (it outlives the row) */
  onLog: (r: BlotterRow, c: ExitClick) => void;
  /** what ⋯ opens under an account's row (Lots…, first target, its other actions) */
  detail?: (r: BlotterRow) => ReactNode;
  /** the batch selection (a checkbox per account row) */
  selection?: { has: (r: BlotterRow) => boolean; toggle: (r: BlotterRow) => void };
  /** say whose account it is (several workspaces on the page) */
  showWho?: boolean;
}

/** Open positions by contract. */
export function ContractBlotter({ rows, phone, onLog, detail, selection, showWho }: BlotterProps) {
  const [open, setOpen] = useState<Set<string>>(new Set());
  const [more, setMore] = useState<Set<string>>(new Set());
  const flip = (set: (f: (s: Set<string>) => Set<string>) => void, k: string) => set((s) => {
    const n = new Set(s);
    if (n.has(k)) n.delete(k); else n.add(k);
    return n;
  });
  const gs = groups(rows);
  if (rows.length === 0) return <p className="px-3 py-2 text-sm text-muted">Nothing open.</p>;
  const ctx = { phone, onLog, detail, selection, showWho: showWho ?? false, more, toggleMore: (k: string) => flip(setMore, k) };
  if (phone) {
    return <div className="flex flex-col gap-2" data-testid="blotter">{gs.map((g) => <PhoneCard key={g.symbol} g={g} ctx={ctx}
      open={open.has(g.symbol)} onOpen={() => flip(setOpen, g.symbol)} />)}</div>;
  }
  const th = "whitespace-nowrap border-b border-line bg-panel-2/60 px-1.5 py-1.5 text-left text-[11px] font-semibold uppercase tracking-wide text-muted";
  return (
    <div className="overflow-x-auto">
      <table className="w-full border-collapse text-[13px]" data-testid="blotter">
        <thead><tr>
          {selection && <th className={th}><span className="sr-only">select</span></th>}
          <th className={th}>Contract</th><th className={`${th} hidden xl:table-cell`}>Strategy</th><th className={th}>{showWho ? "Who" : "Account"}</th>
          <th className={`${th} text-right`}>Lots</th><th className={`${th} text-right`}>Entry → bid</th>
          <th className={`${th} text-right`}>P&amp;L</th><th className={th} title="the stop, and about how many index points from the bid">Stop · pts away</th>
          <th className={`${th} hidden min-[1700px]:table-cell`}><span className="sr-only">stop, entry, now</span></th><th className={`${th} text-right`}>Held</th>
          <th className={`${th} text-right`}>Exit now · one click</th>
        </tr></thead>
        <tbody>
          {gs.map((g) => g.rows.length === 1
            ? <AccountRow key={g.symbol} r={g.rows[0]} ctx={ctx} top />
            : <GroupRows key={g.symbol} g={g} ctx={ctx} open={open.has(g.symbol)} onOpen={() => flip(setOpen, g.symbol)} />)}
        </tbody>
      </table>
    </div>
  );
}

interface Ctx {
  phone: boolean; onLog: BlotterProps["onLog"]; detail?: BlotterProps["detail"]; selection?: BlotterProps["selection"];
  showWho: boolean; more: Set<string>; toggleMore: (k: string) => void;
}
const td = "whitespace-nowrap border-b border-line/70 px-1.5 py-1.5 align-middle";
const cols = (ctx: Ctx) => (ctx.selection ? 11 : 10);
const whoOf = (r: BlotterRow, ctx: Ctx) => `${r.account}${ctx.showWho && r.who ? ` · ${r.who}` : ""}`;

function GroupRows({ g, ctx, open, onOpen }: { g: Group; ctx: Ctx; open: boolean; onOpen: () => void }) {
  const c = contract(g.symbol);
  const strategies = [...new Set(g.rows.map((r) => r.strategy))];
  return (
    <>
      <tr className={`bg-panel ${g.pnl < 0 ? "shadow-[inset_3px_0_0_var(--color-down)]" : "shadow-[inset_3px_0_0_var(--color-up)]"}`}
        data-testid={`blotter-group-${g.symbol}`}>
        {ctx.selection && <td className={td} />}
        <td className={td}>
          <button type="button" onClick={onOpen} aria-expanded={open} className="flex items-center gap-1 font-bold"
            aria-label={`${open ? "Hide" : "Show"} the ${g.rows.length} accounts holding ${c.name}`}>
            <span className="w-3 text-muted">{open ? "▾" : "▸"}</span>{c.name} <span className="text-xs font-normal text-muted">{c.expiry}</span>
          </button>
          {g.rows.some((r) => r.flag) && <Flag text={g.rows.find((r) => r.flag)!.flag!} count={g.rows.filter((r) => r.flag).length} />}
        </td>
        <td className={`${td} hidden xl:table-cell`}><Strategy s={strategies.length === 1 ? strategies[0] : `${strategies.length} strategies`} /></td>
        <td className={td}><b>{g.rows.length} accounts</b>
          {g.rows.some((r) => r.loggedIn === false) && <span className="ml-1 text-xs font-semibold text-down"
            title="broker logged out: left out of this row's buttons">● {g.rows.filter((r) => r.loggedIn === false).length} out</span>}</td>
        <td className={`${td} num text-right`}>{g.lots}</td>
        <td className={`${td} num text-right`}>{px(g.entry)} → <b>{px(g.bid)}</b></td>
        <td className={`${td} num text-right`}><b className={tone(g.pnl)}>{signed(g.pnl)}</b> <span className={`text-xs ${tone(g.pnl)}`}>{pct(g.pnlPct)}</span></td>
        <td className={td}><StopCell rows={g.rows} /></td>
        <td className={`${td} hidden min-[1700px]:table-cell`}><Rail r={{ entry: g.entry, bid: g.bid, stop: g.rows[0].stop, stopWorking: g.rows.every((r) => r.stopWorking && r.stop === g.rows[0].stop), target: null }} /></td>
        <td className={`${td} num text-right text-muted`}>{heldFor(g.opened)}</td>
        <td className={`${td} text-right`}><GroupExit g={g} ctx={ctx} /></td>
      </tr>
      {open && g.rows.map((r) => <AccountRow key={r.key} r={r} ctx={ctx} />)}
    </>
  );
}

function AccountRow({ r, ctx, top }: { r: BlotterRow; ctx: Ctx; top?: boolean }) {
  const c = contract(r.symbol);
  const pnlPct = r.bid != null && r.entry > 0 ? (r.bid - r.entry) / r.entry * 100 : null;
  const shown = ctx.more.has(r.key);
  const edge = top ? ((r.pnl ?? 0) < 0 ? "shadow-[inset_3px_0_0_var(--color-down)]" : "shadow-[inset_3px_0_0_var(--color-up)]") : "";
  return (
    <>
      <tr className={top ? `bg-panel ${edge}` : "bg-panel-2/40"} data-testid={`blotter-row-${r.positionId}`}>
        {ctx.selection && <td className={td}><input type="checkbox" checked={ctx.selection.has(r)} onChange={() => ctx.selection!.toggle(r)}
          aria-label={`select ${r.symbol} in ${r.account}`} className="h-4 w-4" /></td>}
        <td className={td}>{top
          ? <span className="font-bold"><span className="inline-block w-4" />{c.name} <span className="text-xs font-normal text-muted">{c.expiry}</span></span>
          : <span className="pl-5">{whoOf(r, ctx)}{r.mode !== "LIVE" && <> <ModeBadge mode={r.mode} /></>}</span>}
          {r.flag && <Flag text={r.flag} />}</td>
        <td className={`${td} hidden xl:table-cell`}>{top && <Strategy s={r.strategy} />}</td>
        <td className={td}>{top && <>{whoOf(r, ctx)}{r.mode !== "LIVE" && <> <ModeBadge mode={r.mode} /></>}</>}
          {r.loggedIn === false && <span className="ml-1 text-xs font-semibold text-down">● logged out</span>}</td>
        <td className={`${td} num text-right`}>{lotsOf(r) ?? `${r.quantity} qty`}</td>
        <td className={`${td} num text-right`}>{px(r.entry)} → {top ? <b>{px(r.bid)}</b> : px(r.bid)}</td>
        <td className={`${td} num text-right`}><span className={`${top ? "font-bold" : ""} ${tone(r.pnl)}`}>{signed(r.pnl)}</span> <span className={`text-xs ${tone(r.pnl)}`}>{pct(pnlPct)}</span></td>
        <td className={td}><StopCell rows={[r]} />{r.target != null && <span className="ml-1 rounded border border-accent/50 px-1 text-[11px] text-sky-700">target {px(r.target)}</span>}</td>
        <td className={`${td} hidden min-[1700px]:table-cell`}>{top && <Rail r={r} />}</td>
        <td className={`${td} num text-right text-muted`}>{top ? heldFor(r.opened) : ""}</td>
        <td className={`${td} text-right`}><span className="inline-flex items-center justify-end gap-1">
          <RowExit r={r} ctx={ctx} />
          {ctx.detail && <button type="button" onClick={() => ctx.toggleMore(r.key)} aria-expanded={shown}
            aria-label={`More for ${r.symbol} in ${r.account}`} title="Lots…, first target, the account's other actions"
            className="rounded-md border border-line px-2 py-0.5 text-sm text-muted hover:bg-panel-2">⋯</button>}
        </span></td>
      </tr>
      {shown && ctx.detail && <tr><td colSpan={cols(ctx)} className="border-b border-line bg-panel-2/30 px-3 py-2">{ctx.detail(r)}</td></tr>}
    </>
  );
}

/** A row's warning, short on the row (its full text on hover and, on a phone, under the card's title). */
function Flag({ text, count }: { text: string; count?: number }) {
  const short = /not managed/i.test(text) ? "strategy exited" : /late join/i.test(text) ? "late join" : "check";
  return <span className="ml-1.5 rounded border border-warn/60 bg-warn/10 px-1 text-[11px] font-semibold text-warn" title={text}>
    ⚠ {count && count > 1 ? `${count} × ` : ""}{short}</span>;
}

function Strategy({ s }: { s: string }) {
  return <span className="rounded border border-sky-200 bg-sky-50 px-1.5 text-[11px] text-sky-800">{s}</span>;
}

/** One account's own exit: its % buttons, or why they cannot send. */
function RowExit({ r, ctx }: { r: BlotterRow; ctx: Ctx }) {
  if (r.blocked) {
    return <span className="max-w-56 truncate rounded border border-warn/60 bg-warn/10 px-1.5 text-[11px] font-semibold text-warn"
      title={r.blocked}>{r.blocked}</span>;
  }
  return <QuickExitButtons accountId={r.accountId} positionId={r.positionId} symbol={r.symbol} quantity={r.quantity}
    lotSize={r.lotSize} reasonDefault={r.reason} phone={ctx.phone} quiet onView={(c) => ctx.onLog(r, c)} />;
}

/**
 * A contract's exits in every account at once: each share is that share of each reachable account's lots (whole lots,
 * rounded down: an account under one lot of it keeps its position); an account whose buttons cannot send, or whose broker
 * is logged out, is left out (its own row says why). Each account's sale is its own exit, sent at once on its own lane,
 * with its own key and its own line in the page's log.
 */
function GroupExit({ g, ctx }: { g: Group; ctx: Ctx }) {
  const client = useQueryClient();
  const [busy, setBusy] = useState<number | null>(null);
  const [state, setState] = useState<ExitView["phase"] | null>(null);
  const sending = useRef(false);
  const reach = g.rows.filter((r) => !r.blocked && r.loggedIn !== false);
  const totalOf = (p: number) => reach.reduce((t, r) => { const n = shareLots(r, p); return t + (n == null ? (lotsOf(r) ?? 0) : n); }, 0);
  const all = totalOf(100);
  const shares = [25, 50, 75].map((p) => ({ p, lots: totalOf(p) })).filter((s, i, a) => s.lots > 0 && s.lots < all
    && a.findIndex((x) => x.lots === s.lots) === i);
  const name = contract(g.symbol).name;
  const fire = async (p: number) => {
    if (sending.current) return;
    sending.current = true;
    setBusy(p);
    setState("sending");
    // one word for all, kept current to each sale's end (review 11 Dec 2026: it said "sent ✓" for good, even when a
    // follow later answered NOT SOLD or no final answer): the worst latest answer among the accounts
    const latest = new Map<string, ExitView["phase"]>();
    const word = () => { const v = [...latest.values()];
      setState(v.includes("unknown") ? "unknown" : v.includes("refused") ? "refused" : v.includes("sending") ? "sending"
        : v.includes("queued") ? "queued" : v.includes("sent") ? "sent" : "done"); };
    const refresh = () => ["admin-open-positions", "live-book", "trader-overview"].forEach((k) => client.invalidateQueries({ queryKey: [k] }));
    const targets = reach.filter((r) => shareLots(r, p) !== 0);
    targets.forEach((r) => latest.set(r.key, "sending"));
    await Promise.all(targets.map(async (r) => {
      const n = shareLots(r, p);
      const key = exitKey(), lots = n ?? lotsOf(r) ?? 0;
      const log = (view: ExitView) => { ctx.onLog(r, { key, pct: p, lots, view }); latest.set(r.key, view.phase); };
      log({ phase: "sending", text: `sending ${p} %…` });
      const { answer, view } = await sendExit(r.accountId, r.positionId, n == null ? null : n * (r.lotSize ?? 0), r.reason);
      log(view);
      if (answer?.exitId && (answer.state === "SENT" || answer.state === "QUEUED")) {
        void followExit(answer.exitId, (v) => { log(v); word(); refresh(); }, () => false);
      }
    }));
    sending.current = false;
    setBusy(null);
    word();
    refresh();
  };
  const btn = ctx.phone ? "min-h-11 flex-1 rounded-lg border px-2 text-sm font-semibold disabled:opacity-50"
    : "rounded-md border px-1.5 py-1 text-xs font-semibold disabled:opacity-50";
  const left = g.lots - all;
  return (
    <span className={ctx.phone ? "flex flex-col gap-1" : "inline-flex flex-wrap items-center justify-end gap-1"}>
      {left > 0 && <span className="basis-full text-right text-[11px] text-muted" title="accounts left out: their own rows say why">{all} of {g.lots} lots reachable</span>}
      <span className={ctx.phone ? "flex gap-1.5" : "contents"} role="group" aria-label={`Exit ${name} in every account now`}>
        {[...shares, { p: 100, lots: all }].map((s) => (
          <button key={s.p} type="button" disabled={busy != null || s.lots === 0}
            aria-label={`Exit ${s.p} % of ${name} in every account now (${s.lots} lot${s.lots === 1 ? "" : "s"})`}
            title={`sells ${s.p} % of each account's lots now (${s.lots} in all)`}
            className={`${btn} ${s.p === 100 ? "border-rose-600 bg-rose-600 text-white hover:bg-rose-700" : "border-rose-400 bg-white text-rose-700 hover:bg-rose-50"}`}
            onClick={() => void fire(s.p)}>
            {busy === s.p ? "…" : `${s.p} %`}
            <span className={`font-normal ${ctx.phone ? "block text-xs" : "ml-1 text-[10px]"}`}>{s.lots}L</span>
          </button>))}
      </span>
      {state && <span role="status" className={`w-14 shrink-0 truncate text-left text-xs ${state === "refused" || state === "unknown" ? "font-semibold text-down"
        : state === "sending" || state === "queued" ? "text-muted" : "font-semibold text-up"}`} title="each account's answer is in the log below">{shortWord(state)}</span>}
    </span>
  );
}

// ----------------------------------------------------------------------------------------------------------- the phone

function PhoneCard({ g, ctx, open, onOpen }: { g: Group; ctx: Ctx; open: boolean; onOpen: () => void }) {
  const c = contract(g.symbol);
  const one = g.rows.length === 1 ? g.rows[0] : null;
  const strategies = [...new Set(g.rows.map((r) => r.strategy))];
  return (
    <div className={`rounded-lg border border-line bg-panel p-2.5 ${g.pnl < 0 ? "border-l-4 border-l-down" : "border-l-4 border-l-up"}`}
      data-testid={`blotter-group-${g.symbol}`}>
      <div className="flex items-baseline justify-between gap-2">
        <span className="font-bold">{c.name} <span className="text-xs font-normal text-muted">{c.expiry}</span></span>
        <span className={`num text-lg font-bold ${tone(g.pnl)}`}>{signed(g.pnl)}</span>
      </div>
      <div className="flex flex-wrap items-center gap-x-1.5 text-xs text-muted">
        <Strategy s={strategies.length === 1 ? strategies[0] : `${strategies.length} strategies`} />
        {one ? <span>{whoOf(one, ctx)}</span> : <button type="button" onClick={onOpen} aria-expanded={open}
          className="min-h-8 font-semibold text-text">{g.rows.length} accounts {open ? "▾" : "▸"}</button>}
        <span>· {g.lots} lots · {heldFor(g.opened)}</span>
        <span className={`num ml-auto ${tone(g.pnl)}`}>{pct(g.pnlPct)}</span>
      </div>
      <div className="num mt-1 flex items-center justify-between text-xs">
        <span>{px(g.entry)} → <b>{px(g.bid)}</b></span><span>stop <StopCell rows={g.rows} /></span>
      </div>
      {[...new Set(g.rows.map((r) => r.flag).filter((f): f is string => !!f))].map((f) => (
        <p key={f} className="mt-1 rounded border border-warn/60 bg-warn/10 px-2 py-1 text-xs text-warn">⚠ {f}</p>))}
      {one ? <div className="flex items-start gap-1.5"><div className="flex-1"><RowExit r={one} ctx={ctx} /></div>
        {ctx.detail && <MoreButton r={one} ctx={ctx} />}</div> : <div className="mt-2"><GroupExit g={g} ctx={ctx} /></div>}
      {one && ctx.more.has(one.key) && ctx.detail && <div className="mt-2 border-t border-dashed border-line pt-2">{ctx.detail(one)}</div>}
      {!one && open && (
        <ul className="mt-2 flex flex-col gap-2 border-t border-dashed border-line pt-2">
          {g.rows.map((r) => (
            <li key={r.key} data-testid={`blotter-row-${r.positionId}`}>
              <div className="flex items-baseline justify-between gap-2 text-sm">
                <span className="min-w-0">{ctx.selection && <input type="checkbox" checked={ctx.selection.has(r)} onChange={() => ctx.selection!.toggle(r)}
                  aria-label={`select ${r.symbol} in ${r.account}`} className="mr-1.5 h-5 w-5 align-middle" />}
                  {whoOf(r, ctx)} · {lotsOf(r) ?? r.quantity}L @ {px(r.entry)}
                  {r.loggedIn === false && <span className="block text-xs font-semibold text-down">● broker logged out</span>}</span>
                <span className={`num shrink-0 whitespace-nowrap font-semibold ${tone(r.pnl)}`}>{signed(r.pnl)}</span>
              </div>
              <div className="flex items-start gap-1.5"><div className="flex-1"><RowExit r={r} ctx={ctx} /></div>
                {ctx.detail && <MoreButton r={r} ctx={ctx} />}</div>
              {ctx.more.has(r.key) && ctx.detail && <div className="mt-2">{ctx.detail(r)}</div>}
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}

function MoreButton({ r, ctx }: { r: BlotterRow; ctx: Ctx }) {
  return <button type="button" onClick={() => ctx.toggleMore(r.key)} aria-expanded={ctx.more.has(r.key)}
    aria-label={`More for ${r.symbol} in ${r.account}`}
    className="mt-2 min-h-11 w-11 shrink-0 rounded-lg border border-line text-lg text-muted">⋯</button>;
}
