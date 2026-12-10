import { type KeyboardEvent, type ReactNode, useEffect, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { get, postJson } from "../api";
import { ErrorNote } from "./ui";
import type { DrawnLine } from "./SurgePanel";

/** How long a BUY card's price may be shown before a second click buys a fresh one instead (review 16 Nov 2026). */
const QUOTE_FRESH_MS = 30_000;
/** A second click sooner than this after the card opened is the same click (a double-click buys nothing). */
const SECOND_CLICK_MIN_MS = 500;

/**
 * Manual trading (user, 9 Nov 2026: "buy PE or buy CE buttons so that application should immediately buy the best ATM
 * PE CE ... and when I click EXIT it should exit the order in LIVE/PAPER"). One follower account and one index at a time:
 * BUY CE / BUY PE (from 2 Dec 2026, user: "I just click on buy ce / pe - you just have to decide") buy the strike of
 * ATM +- 2 whose delta is nearest 0.55 (nearest expiry), as many lots as keep the loss at the stop within 2 % of the
 * account's equity (the small-account pool's own cap below it), through the account's normal order path (risk checks, kill switches, LiveGuard, the 25 % broker stop); EXIT cancels a
 * buy not sent yet and sells the index's manual position. BUY (user 8 Dec 2026: "no need to ask for confirmation, it
 * can still show the data and strike it selected ... one more time click on the same BUY CE/PE should place the
 * order"): the first click shows the account, its mode, the contract, the quantity and why that strike; the button then
 * names that order, and a second click on it places exactly that (a LIVE card is red and says real money). A price over
 * {@link QUOTE_FRESH_MS} old or a mode changed since the card opened is never bought: the click shows a fresh card.
 * EXIT is confirmed on its card.
 */

interface ManualAccount {
  id: number;
  name: string;
  broker: string;
  mode: "PAPER" | "DRY_RUN" | "LIVE" | string;
  liveSwitch: boolean;
  canBuy: boolean;
  canExit: boolean;
  liveBlocked: string | null;
  /** a daily-switch workspace account that does not take entries now (why) */
  blocked?: string | null;
  lots: number;
  /** with the index stop and target at work on each (a buy placed with index lines, 10 Dec 2026) */
  open: { id: number; underlying: string; side: string; symbol: string; quantity: number; entry: number;
    indexStop?: number | null; indexTarget?: number | null }[];
}

/**
 * How the quote's stop works (10 Dec 2026): PREMIUM, the broker stop {@code brokerStopPct} % below the price paid; INDEX,
 * the trader's index stop (and target) lines, the broker stop a safety net under them. Rupees for the whole buy.
 */
interface ManualPlan { mode: "PREMIUM" | "INDEX"; brokerStopPct: number; indexStop: number | null; indexTarget: number | null;
  stopPoints: number; targetPoints: number | null; lossPerLot: number; loss: number; worstPerLot: number; worst: number;
  rewardPerLot: number | null; reward: number | null; rewardRisk: number | null }

/** The trader's index lines for a buy: the stop (required for lines) and the target (optional). */
export interface ManualLines { stop: number; target: number | null }

interface Candidate { symbol: string; strike: number; bid: number; ask: number; spreadPct: number | null; refusal: string | null }

/** One strike the automatic choice looked at (1 Dec 2026). */
interface AutoStrike { symbol: string; strike: number; ask: number; spreadPct: number | null; delta: number | null;
  iv: number | null; refusal: string | null; chosen: boolean }

interface ManualQuote {
  underlying: string;
  side: string;
  spot: number;
  symbol: string;
  strike: number;
  expiry: string;
  lotSize: number;
  bid: number;
  ask: number;
  spreadPct: number | null;
  candidates: Candidate[];
  // the automatic choice (user 1 Dec 2026: "I just click on buy ce / pe - you just have to decide and trade based on
  // the best"): the strike nearest the target delta among ATM±2, the lots from the risk budget
  lots: number;
  /** user 10 Dec 2026: the automatic size, beside the trader's own lots when {@code ownLots} */
  autoLots?: number;
  ownLots?: boolean;
  maxLots?: number;
  quantity: number;
  cost: number;
  riskPerLot: number;
  risk: number;
  riskBudget: number;
  riskPct: number;
  capital: number;
  sizing: string;
  /** user 9 Dec 2026: why the account's own checks would refuse this buy as things stand (shown before the click) */
  warnings?: string[];
  stopPct: number;
  targetDelta: number;
  delta: number | null;
  gamma: number | null;
  iv: number | null;
  thetaPerLotPerDay: number | null;
  zeroDte: boolean;
  strikes: AutoStrike[];
  /** 10 Dec 2026: the stop plan, the time decay of the whole buy an hour, the day's stop-risk room left */
  plan?: ManualPlan;
  thetaPerHour?: number | null;
  lossRoom?: number | null;
}

interface ManualOrderRow {
  intentId: number;
  underlying: string;
  side: string;
  symbol: string;
  quantity: number;
  mode: string;
  state: string;
  rejectCode: string | null;
  rejectReason: string | null;
  requested: string;
  orders: { role: string; side: string; status: string; requested: number; filled: number; limit: number | null;
    trigger: number | null; average: number | null; error: string | null; at: string }[];
  position?: { id: number; open: number; entry: number; status: string; exitReason: string | null; gross: number | null;
    charges: number | null };
}

interface ManualDetail extends ManualAccount {
  killSwitch: string | null;
  orders: ManualOrderRow[];
}

const INDICES = ["NIFTY", "SENSEX"] as const;
/**
 * The trader's own lots as typed (user 10 Dec 2026): null = the automatic size (empty), NaN = not a size. No fixed
 * ceiling ("maximum lots should be on the capital"): the quote cuts what the account's capital cannot pay for.
 */
const parseLots = (t: string) => {
  if (!t.trim()) return null;
  const n = Number(t);
  return Number.isInteger(n) && n >= 1 ? n : NaN;
};

/** Where a card's index lines came from: the chart's drawn ticket, typed on the card, or none (the 25 % stop). */
type LinesFrom = "chart" | "typed" | null;
const linesQuery = (l: ManualLines | null) =>
  (l ? `&stop=${encodeURIComponent(l.stop)}${l.target != null ? `&target=${encodeURIComponent(l.target)}` : ""}` : "");
/** An open manual position as the line says it, with its index stop and target when it has them. */
const held = (p: ManualAccount["open"][number]) => `${p.quantity} ${p.symbol} @ ${px(p.entry)}`
  + (p.indexStop != null ? ` · stop ${p.indexStop}` : "") + (p.indexTarget != null ? ` · target ${p.indexTarget}` : "");
/** Rupees in thousands past ₹1,000 ("₹6.2 K"), signed when asked. */
const kRupees = (v: number | null | undefined, sign = "") => (v == null || !Number.isFinite(v) ? "–"
  : Math.abs(v) >= 1000 ? `${sign}₹${(Math.abs(v) / 1000).toFixed(1)} K` : `${sign}₹${Math.round(Math.abs(v))}`);

const rupees = (v: number | null | undefined) => (v == null || !Number.isFinite(v) ? "–" : `₹${Math.round(v).toLocaleString("en-IN")}`);
const px = (v: number | null | undefined) => (v == null || !Number.isFinite(v) ? "–" : v.toFixed(2));
const hhmmss = (iso: string | null | undefined) => (iso ? iso.slice(11, 19) : "–");
/** What an armed BUY button says: the order its second click places (user 8 Dec 2026). */
const armedText = (c: { side: string; quote: ManualQuote; mode: string }) =>
  `BUY ${c.quote.lots} lot${c.quote.lots === 1 ? "" : "s"} ${c.quote.strike} ${c.side}${c.mode === "LIVE" ? " LIVE" : ""}`;
const btn = "rounded-md border px-4 py-2 text-sm font-semibold disabled:cursor-not-allowed disabled:opacity-40";
/** the single line's buttons: the same, lower, so the row stays one line on a desktop */
const lineBtn = "shrink-0 whitespace-nowrap rounded-md border px-3 py-1 text-sm font-semibold disabled:cursor-not-allowed disabled:opacity-40";
/** A buy not run to its end yet: not taken by its turn, or its broker orders waiting for a session. */
const working = (o: ManualOrderRow) => o.state === "CREATED";

function modeBadge(mode: string, short = false) {
  const cls = mode === "LIVE" ? "bg-rose-600 text-white" : mode === "DRY_RUN" ? "bg-warn/15 text-warn"
    : "bg-panel-2 text-muted";
  // short (the line above the chart, review 7 Dec 2026): a phone shows "LIVE", a wider screen the whole warning
  const live = short ? <><span className="sm:hidden">LIVE</span><span className="hidden sm:inline">LIVE · real money</span></>
    : "LIVE · real money";
  return <span className={`shrink-0 whitespace-nowrap rounded px-1.5 py-0.5 text-xs font-bold ${cls}`}>{mode === "LIVE" ? live : mode}</span>;
}

function stateTone(state: string) {
  return state === "EXECUTED" ? "text-up" : ["REJECTED", "FAILED", "RECONCILIATION_REQUIRED"].includes(state) ? "text-down"
    : state === "CANCELLED" || state === "SKIPPED" ? "text-muted" : "text-warn";
}

function useManualAccounts() {
  const accounts = useQuery({ queryKey: ["manual-accounts"],
    queryFn: () => get<ManualAccount[]>("/api/execution/manual/accounts"), refetchInterval: 15_000 });
  return { accounts, usable: (accounts.data ?? []).filter((a) => a.canBuy || a.canExit) };
}

/**
 * Whether the compact (index page) panel shows anything: some account this user may buy or exit on, read without an
 * error. The expanded chart's floating Manual buy window exists only then (an empty window would be a trap).
 */
export function useManualTradeShown() {
  const { accounts, usable } = useManualAccounts();
  return !accounts.error && usable.length > 0;
}

/** What the buttons do, said once (the line keeps it in the label's tooltip). */
const HOW = "you pick CE or PE; the strike (delta ≈ 0.55, nearest expiry) and the lots are chosen for you, or type your own "
  + "lots in Lots (up to what the account's capital pays for). With an index "
  + "stop line (drawn on the chart or typed on the card) the position is sold when the index reaches it and the size "
  + "keeps the loss there within about 2 % of capital, with a wider broker stop under it; without one, a 25 % broker stop. You exit";

/**
 * {@code index} fixes the index and makes the panel compact (the index page, 2 Dec 2026: buttons and the confirmation
 * only, no order table, and nothing at all when the accounts cannot be read, so the chart page never shows an error for
 * it); without it the panel has a NIFTY / SENSEX switch and today's order table (the live page). {@code line} (with an
 * index) is the index page's single line right above the chart (user 7 Dec 2026: "Move Manual trade to the single line
 * above the chart"): label, account, mode and the three buttons in one row; a confirmation opens under it.
 */
export function ManualTradePanel({ index: fixed, line = false, draft = null }: { index?: string; line?: boolean;
  /** the chart's drawn (unarmed) line ticket on this index: its stop and target become the card's lines (10 Dec 2026) */
  draft?: { side: "CE" | "PE"; stop: number; target: number } | null } = {}) {
  const { accounts, usable } = useManualAccounts();
  const [picked, setPicked] = useState<number | null>(null);
  const [index, setIndex] = useState<(typeof INDICES)[number]>("NIFTY");
  if (accounts.error) return fixed ? null : <ErrorNote error={accounts.error} />;
  if (usable.length === 0) return null;
  const accountId = usable.some((a) => a.id === picked) ? picked! : usable[0].id;
  const shown = fixed ?? index;
  if (line && fixed) {
    const picker = (
      <select aria-label="Account" value={accountId} onChange={(e) => setPicked(Number(e.target.value))}
        className="w-full min-w-0 rounded border border-line bg-bg px-2 py-1 text-sm text-text sm:w-auto sm:max-w-[18rem]">
        {usable.map((a) => <option key={a.id} value={a.id} title={`${a.name} · ${a.broker} · ${a.mode}`}>{a.name} · {a.mode}</option>)}
      </select>
    );
    return (
      <section aria-label={`Manual trade · ${fixed}`} data-manual-line className="mb-2 min-w-0 rounded-lg border border-line bg-panel px-3 py-2">
        <ManualAccountView key={`${accountId}:${shown}`} accountId={accountId} index={shown} compact picker={picker} draft={draft} />
      </section>
    );
  }
  return (
    <section className="min-w-0 rounded-lg border border-line bg-panel">
      <header className="flex flex-wrap items-center justify-between gap-2 border-b border-line px-4 py-2.5">
        <h2 className="text-sm font-semibold tracking-wide" title={HOW}>Manual trade{fixed ? ` · ${fixed}` : ""}</h2>
        <div className="flex min-w-0 max-w-full flex-wrap items-center gap-2 text-sm">
          {/* 10 Dec 2026: the option says name and mode (the broker in its tooltip), so a narrow window shows it whole */}
          <label className="flex min-w-0 max-w-full items-center gap-1.5 text-xs text-muted">Account
            <select value={accountId} onChange={(e) => setPicked(Number(e.target.value))}
              className="min-w-0 max-w-full rounded border border-line bg-bg px-2 py-1 text-sm text-text">
              {usable.map((a) => <option key={a.id} value={a.id} title={`${a.name} · ${a.broker} · ${a.mode}`}>{a.name} · {a.mode}</option>)}
            </select></label>
          {!fixed && <div className="flex overflow-hidden rounded border border-line">
            {INDICES.map((u) => (
              <button key={u} onClick={() => setIndex(u)}
                className={`px-3 py-1 text-xs font-semibold ${index === u ? "bg-accent text-white" : "bg-bg text-muted"}`}>{u}</button>
            ))}
          </div>}
        </div>
      </header>
      {/* keyed by account and index: a confirmation never outlives a switch of either */}
      <div className="p-4"><ManualAccountView key={`${accountId}:${shown}`} accountId={accountId} index={shown} compact={!!fixed} draft={draft} /></div>
    </section>
  );
}

function ManualAccountView({ accountId, index, compact, picker, draft = null }: { accountId: number; index: string; compact: boolean;
  /** set: the single line above the chart, with this account picker in it */
  picker?: ReactNode;
  draft?: { side: "CE" | "PE"; stop: number; target: number } | null }) {
  const client = useQueryClient();
  const detail = useQuery({ queryKey: ["manual", accountId],
    queryFn: () => get<ManualDetail>(`/api/execution/accounts/${accountId}/manual`),
    refetchInterval: (q) => ((q.state.data?.orders ?? []).some(working) ? 1_000 : 5_000) });
  // review 16 Nov 2026: the card keeps the account's mode and the quote's time from when it opened; a mode changed since
  // (another tab switched the account LIVE) or a quote over QUOTE_FRESH_MS old needs a new BUY click, never this card
  const [confirm, setConfirm] = useState<{ kind: "BUY"; side: "CE" | "PE"; quote: ManualQuote; mode: string; at: number;
    lines: ManualLines | null; from: LinesFrom; want: number | null } | { kind: "EXIT" } | null>(null);
  // the trader's own lots (user 10 Dec 2026: "allow me to enter or select number of lots"); empty = the automatic size
  const [lotsIn, setLotsIn] = useState("");
  const want = parseLots(lotsIn);
  // the card's index-line inputs (10 Dec 2026), filled from its lines when it opens
  const [stopIn, setStopIn] = useState("");
  const [targetIn, setTargetIn] = useState("");
  const [note, setNote] = useState<string | null>(null);
  const refresh = () => {
    client.invalidateQueries({ queryKey: ["manual", accountId] });
    client.invalidateQueries({ queryKey: ["live-book", accountId] });
    client.invalidateQueries({ queryKey: ["manual-accounts"] });
  };
  const quote = useMutation({
    mutationFn: (v: { side: "CE" | "PE"; mode: string; lines: ManualLines | null; from: LinesFrom; want: number | null }) =>
      get<ManualQuote>(`/api/execution/accounts/${accountId}/manual/auto-quote?underlying=${index}&side=${v.side}`
        + `${linesQuery(v.lines)}${v.want != null ? `&lots=${v.want}` : ""}`),
    onSuccess: (q, v) => {
      setConfirm({ kind: "BUY", side: v.side, quote: q, mode: v.mode, at: Date.now(), lines: v.lines, from: v.from, want: v.want });
      setStopIn(v.lines ? String(v.lines.stop) : "");
      setTargetIn(v.lines?.target != null ? String(v.lines.target) : "");
    },
  });
  const buy = useMutation({
    mutationFn: (v: { underlying: string; side: string; symbol: string; lots: number; asked: number; live: boolean;
      lines: ManualLines | null; own: boolean }) => postJson<{ intentId: number;
      symbol: string; quantity: number }>(`/api/execution/accounts/${accountId}/manual/buy`,
      { underlying: v.underlying, side: v.side, symbol: v.symbol, lots: v.lots, ...(v.own ? { ownLots: true } : {}), confirm: v.live ? "BUY LIVE" : "BUY",
        ...(v.lines ? { stop: v.lines.stop, ...(v.lines.target != null ? { target: v.lines.target } : {}) } : {}) }),
    onSuccess: (r, v) => {
      const asked = v.asked;
      setNote(`Buy of ${r.quantity} ${r.symbol} sent to the account's order path`
        + (r.quantity < asked ? ` (fewer than the ${asked} shown: ${v.own ? "the cash, the book or the loss room now allow less" : "the risk now allows less"})` : "")
        + ". The account's own checks may still cut it to fit its stop-risk room.");
      setConfirm(null);
    },
    // review 8 Dec 2026: a refused or failed buy disarms the card, so the next click shows a fresh price and never
    // re-sends the refused one (the server refuses a second manual buy while one works or is held: refuseIfBusy)
    onError: (e) => {
      setConfirm(null);
      setNote(`Not bought: ${(e as Error).message}. Click BUY again for a fresh price.`);
    },
    onSettled: refresh,
  });
  // an armed card goes back to a plain BUY when its price is QUOTE_FRESH_MS old, so the button never names an order its
  // click would not place (the click's own age check stays: a background tab's timers run late)
  const armedAt = confirm?.kind === "BUY" ? confirm.at : null;
  useEffect(() => {
    if (armedAt === null) return;
    const t = setTimeout(() => {
      setConfirm((c) => (c?.kind === "BUY" && c.at === armedAt ? null : c));
      setNote(`The price shown expired after ${QUOTE_FRESH_MS / 1000} s: nothing was bought. Click BUY again for a fresh one.`);
    }, Math.max(0, armedAt + QUOTE_FRESH_MS - Date.now()));
    return () => clearTimeout(t);
  }, [armedAt]);
  // the Lots box changed while a BUY card is open (user 10 Dec 2026): a fresh quote with them after a short pause; until it
  // comes the card's button is not armed (armed() compares the card's lots with the box), so it never buys the old size
  const openSide = confirm?.kind === "BUY" ? confirm.side : null;
  useEffect(() => {
    if (confirm?.kind !== "BUY" || confirm.want === want || (want != null && Number.isNaN(want))) return;
    const c = confirm;
    const t = setTimeout(() => quote.mutate({ side: c.side, mode: c.mode, lines: c.lines, from: c.from, want }), 350);
    return () => clearTimeout(t);
  }, [want, openSide]);
  const exit = useMutation({
    mutationFn: () => postJson<{ result: string[] }>(`/api/execution/accounts/${accountId}/manual/exit`,
      { underlying: index, confirm: "EXIT" }),
    onSuccess: (r) => { setNote(r.result.join(" · ")); setConfirm(null); },
    onSettled: refresh,
  });

  if (detail.error) return <ErrorNote error={detail.error} />;
  if (!detail.data) return <p className="text-sm text-muted">Loading…</p>;
  const a = detail.data;
  const live = a.mode === "LIVE";
  const openHere = a.open.filter((p) => p.underlying === index);
  const pending = a.orders.some((o) => o.underlying === index && working(o));
  const buyBlocked = !a.canBuy ? "your role cannot buy on this account" : a.blocked ? a.blocked : live && a.liveBlocked ? `LIVE buy blocked: ${a.liveBlocked}`
    : a.killSwitch ? `kill switch engaged: ${a.killSwitch}` : openHere.length > 0 ? `holds ${openHere[0].symbol}: EXIT it first`
    : pending ? "a buy is still working" : want != null && Number.isNaN(want) ? "lots: a whole number, 1 or more, or empty for the automatic size" : null;
  const busy = quote.isPending || buy.isPending || exit.isPending;

  const line = picker !== undefined;
  const b = line ? lineBtn : btn;
  const holding = openHere.map(held).join(", ");
  // on a phone the line's buttons drop the index from what they show (it is the page's own index); their names keep it
  const idx = line ? <span className="sr-only sm:not-sr-only">{index} </span> : <>{index} </>;
  // a phone's line (review 7 Dec 2026): the badge and the three buttons on the first row, the rest under them
  const first = line ? "order-1 sm:order-none" : "";
  // the card this side's button would buy now (user 8 Dec 2026: a second click on the same button places it)
  const armed = (side: "CE" | "PE") => (confirm?.kind === "BUY" && confirm.side === side && confirm.want === want ? confirm : null);
  const tap = (side: "CE" | "PE") => {
    const c = armed(side);
    if (!c) {                                                     // first click (or the other side): show what it buys
      setNote(null);
      setConfirm(null);                                           // never leave the other side's card armed
      buy.reset();
      // 10 Dec 2026: the chart's drawn ticket of this side gives the card its index stop and target
      const drawn = draft && draft.side === side && draft.stop > 0 ? { stop: draft.stop, target: draft.target > 0 ? draft.target : null } : null;
      quote.mutate({ side, mode: a.mode, lines: drawn, from: drawn ? "chart" : null, want });
      return;
    }
    const age = Date.now() - c.at;
    if (age < SECOND_CLICK_MIN_MS) return;                       // a double-click is one click
    if (c.mode !== a.mode) {
      setNote(`Not bought: ${a.name} changed from ${c.mode} to ${a.mode} since the card opened. Here is a fresh one: click again to buy.`);
      setConfirm(null);
      buy.reset();
      quote.mutate({ side, mode: a.mode, lines: c.lines, from: c.from, want: c.want });
    } else if (age > QUOTE_FRESH_MS) {
      setNote(`Not bought: the price shown was over ${QUOTE_FRESH_MS / 1000} s old. Here is a fresh one: click again to buy.`);
      setConfirm(null);
      buy.reset();
      quote.mutate({ side, mode: a.mode, lines: c.lines, from: c.from, want: c.want });
    } else {
      setNote(null);
      buy.mutate({ underlying: c.quote.underlying, side: c.side, symbol: c.quote.symbol, lots: c.quote.lots,
        asked: c.quote.quantity, live: c.mode === "LIVE", lines: c.lines, own: c.want != null });
    }
  };
  const buyLabel = (side: "CE" | "PE") => {
    const c = armed(side);
    if (!c || c.mode !== a.mode) return <>BUY {idx}{side}</>;
    if (buy.isPending) return <>Sending…</>;
    // a phone's line (review 8 Dec 2026: the full label pushed EXIT to a third row) shows the strike and side; the lots
    // and LIVE (its badge is beside it) stay in the button's name and in the card under it
    const hide = (t: string) => (line ? <span className="sr-only sm:not-sr-only">{t}</span> : t);
    return <>BUY {hide(`${c.quote.lots} lot${c.quote.lots === 1 ? "" : "s"} `)}{c.quote.strike} {c.side}{c.mode === "LIVE" ? hide(" LIVE") : null}</>;
  };
  const armedHere = (side: "CE" | "PE") => armed(side)?.mode === a.mode;
  // the card's lines typed or cleared (10 Dec 2026): a fresh quote with them, which the second click then buys
  const reprice = (clear: boolean) => {
    if (confirm?.kind !== "BUY") return;
    const st = Number(stopIn), tg = Number(targetIn);
    const lines = clear || !stopIn.trim() ? null
      : { stop: st, target: targetIn.trim() && Number.isFinite(tg) && tg > 0 ? tg : null };
    if (lines && !(Number.isFinite(lines.stop) && lines.stop > 0)) {
      setNote("Not re-priced: the index stop must be an index price.");
      return;
    }
    setNote(null);
    buy.reset();
    quote.mutate({ side: confirm.side, mode: a.mode, lines, from: lines ? "typed" : null, want });
  };
  // review 8 Dec 2026: a held Enter repeats clicks; a repeat must never be the second click of a LIVE order
  const noRepeat = (e: KeyboardEvent) => { if (e.repeat) e.preventDefault(); };
  const ring = (side: "CE" | "PE") => (armedHere(side) ? " ring-2 ring-amber-400 ring-offset-1 ring-offset-bg" : "");
  // the Lots box (user 10 Dec 2026): empty = the automatic size; the arrows step from 1, or type a number; the most is
  // what the account's capital pays for (the quote says it)
  const lotsBox = (
    // a phone's line puts it on the second row with the account (the first keeps the badge and the three buttons)
    <label className={`${line ? "order-3 sm:order-none" : ""} flex shrink-0 items-center gap-1 text-xs text-muted`}
      title="Lots to buy: 1 or more, up to what the account's capital pays for; or empty for the automatic size (the loss at the stop within about 2 % of capital)">
      Lots
      <input aria-label="Lots" type="number" inputMode="numeric" min={1} step={1} placeholder="auto"
        value={lotsIn} onChange={(e) => setLotsIn(e.target.value)} disabled={buy.isPending}
        className={`w-16 rounded border bg-bg px-1.5 py-0.5 text-sm text-text ${want != null && Number.isNaN(want) ? "border-down" : "border-line"}`} />
    </label>
  );
  const buttons = (
    <>
      {lotsBox}
      <button className={`${b} ${first} border-emerald-600 bg-emerald-600 text-white hover:bg-emerald-700${ring("CE")}`} disabled={busy || !!buyBlocked}
        data-armed={armedHere("CE") ? "" : undefined} onKeyDown={noRepeat} onClick={() => tap("CE")}>{buyLabel("CE")}</button>
      <button className={`${b} ${first} border-rose-600 bg-rose-600 text-white hover:bg-rose-700${ring("PE")}`} disabled={busy || !!buyBlocked}
        data-armed={armedHere("PE") ? "" : undefined} onKeyDown={noRepeat} onClick={() => tap("PE")}>{buyLabel("PE")}</button>
      <button className={`${b} ${first} border-line bg-bg text-text hover:bg-panel-2`}
        disabled={busy || !a.canExit || (openHere.length === 0 && !pending)}
        onClick={() => { setNote(null); exit.reset(); setConfirm({ kind: "EXIT" }); }}>EXIT{line ? <span className="sr-only sm:not-sr-only"> {index}</span> : ` ${index}`}</button>
      {quote.isPending && <span className={`${first} text-sm text-muted`}>Choosing…</span>}
    </>
  );

  return (
    <div className={line ? "space-y-2" : "space-y-3"}>
      {line ? (
        // one row on a desktop: what it is, the account, its mode, the buttons, then what holds or blocks it (cut, whole on
        // hover). A phone (review 7 Dec 2026: three rows pushed the chart down) gets two: the mode badge (only when LIVE)
        // and the three buttons, then the account and the reason; the label and its explanation are left to the confirm card
        <div className="flex flex-wrap items-center gap-x-2 gap-y-1 text-sm">
          <b className="hidden shrink-0 whitespace-nowrap sm:inline" title={HOW}>Manual trade</b>
          <span className="order-3 flex min-w-0 max-w-[50%] sm:order-none sm:max-w-none">{picker}</span>
          <span className={`order-1 sm:order-none ${a.mode === "LIVE" ? "" : "hidden sm:inline"}`}>{modeBadge(a.mode, true)}</span>
          {buttons}
          <span aria-hidden className="order-2 basis-full sm:hidden" />
          {openHere.length > 0 && <span className="order-3 min-w-0 flex-1 truncate text-xs text-muted sm:order-none sm:flex-none" title={`Holding ${holding}`}>Holding {holding}</span>}
          {buyBlocked && openHere.length === 0 && <span className="order-3 min-w-0 flex-1 truncate text-xs text-muted sm:order-none sm:basis-48" title={buyBlocked}>{buyBlocked}</span>}
        </div>
      ) : (
        <>
          <div className="flex flex-wrap items-center gap-2 text-sm" title={HOW}>
            <b className="break-all">{a.name}</b> <span className="text-muted">{a.broker}</span> {modeBadge(a.mode)}
            {!compact && <span className="text-muted">· {HOW}</span>}
          </div>
          <div className="flex flex-wrap items-center gap-2">
            {buttons}
            {buyBlocked && <span className="text-xs text-muted">{buyBlocked}</span>}
          </div>
        </>
      )}
      {quote.error && <p className="text-sm text-down">No contract to buy: {(quote.error as Error).message}</p>}

      {confirm?.kind === "BUY" && confirm.mode !== a.mode && (
        // review 16 Nov 2026: the card keeps the mode it opened with; one changed since is never shown as this card
        <p className="text-sm text-down">{a.name} changed from {confirm.mode} to {a.mode} since the card opened: click BUY again.</p>
      )}
      {confirm?.kind === "BUY" && confirm.mode === a.mode && (
        <div className={`space-y-2 rounded-md border px-3 py-2 text-sm ${live ? "border-down/60 bg-down/10" : "border-line bg-panel-2"}`}>
          <CardSummary q={confirm.quote} side={confirm.side} account={a.name} mode={a.mode} broker={a.broker} live={live} />
          <div className="flex flex-wrap items-center gap-x-2 gap-y-1 text-xs">
            <span className="text-muted">Index lines{confirm.from === "chart" ? " (from your drawn ticket)" : ""}:</span>
            <label className="flex items-center gap-1">stop
              <input aria-label="Index stop" inputMode="decimal" value={stopIn} onChange={(e) => setStopIn(e.target.value)}
                onKeyDown={(e) => { if (e.key === "Enter") reprice(false); }} placeholder="none: 25 % stop"
                className="w-28 rounded border border-line bg-bg px-1.5 py-0.5 text-text" /></label>
            <label className="flex items-center gap-1">target
              <input aria-label="Index target" inputMode="decimal" value={targetIn} onChange={(e) => setTargetIn(e.target.value)}
                onKeyDown={(e) => { if (e.key === "Enter") reprice(false); }} placeholder="optional"
                className="w-28 rounded border border-line bg-bg px-1.5 py-0.5 text-text" /></label>
            <button type="button" className="rounded border border-line px-2 py-0.5 hover:bg-panel" disabled={quote.isPending}
              onClick={() => reprice(false)}>Apply</button>
            {confirm.lines && <button type="button" className="text-muted underline hover:text-text" disabled={quote.isPending}
              onClick={() => reprice(true)}>no lines</button>}
          </div>
          {confirm.quote.plan?.rewardRisk != null && confirm.quote.plan.rewardRisk < 1 && (
            // a warning, never a block (the trader decides)
            <p className="text-xs text-warn">The target pays {confirm.quote.plan.rewardRisk.toFixed(2)} R: less than the loss at the stop.</p>
          )}
          {(confirm.quote.warnings ?? []).length > 0 && (
            // user 9 Dec 2026: what the account's own checks would refuse, said before the second click, not after it
            <ul role="alert" className="space-y-1 rounded border border-down/60 bg-down/10 px-2 py-1 text-xs text-down">
              {(confirm.quote.warnings ?? []).map((w) => <li key={w}>{w}</li>)}
            </ul>
          )}
          <details className="text-xs">
            <summary className="cursor-pointer text-muted">Why this strike and size</summary>
            <div className="mt-1"><AutoChoice q={confirm.quote} how={line ? HOW : undefined} /></div>
          </details>
          <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
            <span role="status" className={live ? "font-semibold text-down" : "font-semibold"}>
              {buy.isPending ? "Sending…" : <>Click <b>{armedText(confirm)}</b> again to {live ? "send this REAL order" : "buy it"}
                {" "}(within {QUOTE_FRESH_MS / 1000} s; then this price is dropped and nothing is bought).</>}</span>
            <button className="text-xs text-muted underline hover:text-text" disabled={buy.isPending}
              onClick={() => setConfirm(null)}>Close</button>
          </div>
        </div>
      )}

      {confirm?.kind === "EXIT" && (
        <div className={`space-y-2 rounded-md border px-3 py-2 text-sm ${live ? "border-down/60 bg-down/10" : "border-line bg-panel-2"}`}>
          <div>
            {live && <b className="text-down">REAL ORDER at {a.broker}. </b>}
            {openHere.length > 0
              ? <>Sell {openHere.map((p) => <b key={p.id}>{p.quantity} {p.symbol} </b>)}on <b>{a.name}</b> ({a.mode}) now? Its stop comes off first.</>
              : <>Cancel the {index} buy on <b>{a.name}</b> if it has not been sent; anything it bought is sold.</>}
          </div>
          <div className="flex flex-wrap gap-2">
            <button className={`${btn} border-rose-600 bg-rose-600 text-white`} disabled={exit.isPending}
              onClick={() => exit.mutate()}>{exit.isPending ? "Exiting…" : "Confirm EXIT"}</button>
            <button className={`${btn} border-line bg-bg text-text`} disabled={exit.isPending} onClick={() => setConfirm(null)}>Cancel</button>
          </div>
          {exit.error && <p className="text-down">Not exited: {(exit.error as Error).message}</p>}
        </div>
      )}
      {note && <p className={`text-sm ${note.startsWith("Not bought") ? "text-down" : "text-muted"}`}>{note}</p>}

      {compact && !line && openHere.length > 0 && (
        <p className="text-xs text-muted">Holding {openHere.map(held).join(", ")}</p>
      )}
      {!compact && a.orders.length > 0 && (
        <div className="overflow-x-auto">
          <table className="w-full text-left text-sm">
            <thead className="text-xs text-muted">
              <tr><th className="py-1 pr-3">Time</th><th className="pr-3">Contract</th><th className="pr-3">Qty</th>
                <th className="pr-3">Mode</th><th className="pr-3">State</th><th className="pr-3">Orders</th><th>Position</th></tr>
            </thead>
            <tbody>
              {a.orders.map((o) => (
                <tr key={o.intentId} className="border-t border-line align-top">
                  <td className="num py-1 pr-3">{hhmmss(o.requested)}</td>
                  <td className="pr-3">{o.symbol}</td>
                  <td className="num pr-3">{o.quantity}</td>
                  <td className="pr-3">{o.mode}</td>
                  <td className={`pr-3 font-semibold ${stateTone(o.state)}`}>{o.state}
                    {o.rejectCode && <div className="text-xs font-normal">{o.rejectCode}: {o.rejectReason}</div>}</td>
                  <td className="pr-3 text-xs">{o.orders.length === 0 ? "–" : o.orders.map((x, i) => (
                    <div key={i}>{x.role} {x.side} {x.status} {x.filled}/{x.requested}
                      {x.average != null ? ` @ ${px(x.average)}` : x.trigger ? ` trig ${px(x.trigger)}` : x.limit ? ` lmt ${px(x.limit)}` : ""}
                      {x.error ? <span className="text-down"> {x.error}</span> : null}</div>))}</td>
                  <td className="text-xs">{o.position == null ? "–" : o.position.status === "CLOSED"
                    ? <>closed ({o.position.exitReason}) · gross <span className={(o.position.gross ?? 0) >= 0 ? "text-up" : "text-down"}>
                        ₹{px(o.position.gross)}</span></>
                    : <>{o.position.open} open @ {px(o.position.entry)}</>}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {!compact && <JournalView accountId={accountId} />}
    </div>
  );
}

interface JournalRow { intentId: number; day: string; at: string; mode: string; underlying: string; side: string; symbol: string;
  lots: number; spot: number; ask: number; spreadPct: number | null; delta: number | null; stopMode: "PREMIUM" | "INDEX";
  indexStop: number | null; indexTarget: number | null; brokerStopPct: number; plannedLoss: number; plannedReward: number | null;
  prevDayRangePct: number | null; state: string | null; filled: number; entry?: number; slippage?: number;
  paidOverMid?: number | null; status?: string; exitReason?: string | null; heldMinutes?: number; bestIndexMove?: number;
  worstIndexMove?: number; bestPremium?: number; worstPremium?: number | null; net?: number; r?: number | null }
interface JournalStats { net: number; winRate: number | null; avgNet: number | null; profitFactor: number | null;
  avgR: number | null; slippage: number }
interface Journal { from: string; to: string; account: string; trades: JournalRow[];
  summary: JournalStats & { buys: number; closed: number; open: number; notFilled: number;
    byStopMode: Record<string, JournalStats & { closed: number }>; exits: Record<string, number> } }

const signed = (v: number | null | undefined) => (v == null ? "–" : `${v > 0 ? "+" : ""}${v.toLocaleString("en-IN")}`);
const tone = (v: number | null | undefined) => (v == null ? "" : v > 0 ? "text-up" : v < 0 ? "text-down" : "");

/**
 * The account's manual journal (user 10 Dec 2026, build 1): each buy with what was seen at the click and what happened
 * after it (the best and worst index move while held, the best and worst premium, the net and the net in R over the
 * planned loss at the stop), and the scorecard, split by premium stop and index lines. It measures the trader's own
 * trades; it is not a signal.
 */
function JournalView({ accountId }: { accountId: number }) {
  const [days, setDays] = useState(7);
  const j = useQuery({ queryKey: ["manual-journal", accountId, days], refetchInterval: 60_000,
    queryFn: () => get<Journal>(`/api/execution/accounts/${accountId}/manual/journal?days=${days}`) });
  if (j.error) return <ErrorNote error={j.error} />;
  if (!j.data) return null;
  const sm = j.data.summary;
  const stat = (x: JournalStats) => `net ${rupees(x.net)} · win ${x.winRate ?? "–"} % · PF ${x.profitFactor ?? "–"} · avg ${x.avgR ?? "–"} R`
    + ` · slippage ${rupees(x.slippage)}`;
  return (
    <details className="rounded border border-line" open={sm.buys > 0}>
      <summary className="cursor-pointer px-3 py-1.5 text-sm font-semibold">Journal
        <span className="ml-2 text-xs font-normal text-muted">{sm.buys} buys in {days} days · {sm.closed} closed
          {sm.closed > 0 ? ` · ${stat(sm)}` : ""}</span></summary>
      <div className="space-y-2 px-3 pb-3 text-xs">
        <div className="flex flex-wrap items-center gap-2">
          {[1, 7, 30, 90].map((d) => (
            <button key={d} type="button" onClick={() => setDays(d)}
              className={`rounded border px-2 py-0.5 ${d === days ? "border-accent bg-accent text-white" : "border-line"}`}>{d} d</button>))}
          {Object.entries(sm.byStopMode).map(([m, x]) => (
            <span key={m} className="text-muted"><b className="text-text">{m === "INDEX" ? "index lines" : "25 % stop"}</b> ({x.closed}): {stat(x)}</span>))}
          {Object.keys(sm.exits).length > 0 && <span className="text-muted">exits: {Object.entries(sm.exits).map(([k, v]) => `${k} ${v}`).join(", ")}</span>}
        </div>
        {j.data.trades.length > 0 && (
          <div className="overflow-x-auto">
            <table className="w-full text-left">
              <thead className="text-muted"><tr>
                <th className="py-1 pr-2">Day</th><th className="pr-2">Contract</th><th className="pr-2">Lots</th>
                <th className="pr-2">Stop plan</th><th className="pr-2">Planned</th><th className="pr-2">Fill / slip</th>
                <th className="pr-2" title="best / worst index move while held, points">Index ±</th>
                <th className="pr-2" title="best / worst bid while held vs the price paid, rupees">Premium ±</th>
                <th className="pr-2">Held</th><th className="pr-2">Exit</th><th className="pr-2">Net</th><th className="pr-2">R</th>
                <th title="the previous session's index range">Prev range</th></tr></thead>
              <tbody>
                {j.data.trades.map((t) => (
                  <tr key={t.intentId} className="border-t border-line align-top">
                    <td className="num whitespace-nowrap py-1 pr-2">{t.day.slice(5)} {t.at.slice(0, 5)}</td>
                    <td className="whitespace-nowrap pr-2">{t.symbol} {t.mode === "LIVE" ? <b className="text-down">LIVE</b> : null}
                      <div className="text-muted">spot {t.spot.toLocaleString("en-IN")} · Δ{t.delta == null ? "–" : Math.abs(t.delta).toFixed(2)}
                        {" "}· {t.spreadPct == null ? "–" : t.spreadPct.toFixed(1)} %</div></td>
                    <td className="num pr-2">{t.lots}</td>
                    <td className="whitespace-nowrap pr-2">{t.stopMode === "INDEX"
                      ? <>stop {t.indexStop}{t.indexTarget != null ? ` · tgt ${t.indexTarget}` : ""}<div className="text-muted">broker {t.brokerStopPct} %</div></>
                      : <>{t.brokerStopPct} % premium</>}</td>
                    <td className="num whitespace-nowrap pr-2">−{rupees(t.plannedLoss)}{t.plannedReward != null ? <div className="text-muted">+{rupees(t.plannedReward)}</div> : null}</td>
                    <td className="num whitespace-nowrap pr-2">{t.entry == null ? (t.state ?? "–") : <>{px(t.entry)} <span className={tone(-(t.slippage ?? 0))}>{signed(t.slippage)}</span></>}</td>
                    <td className="num whitespace-nowrap pr-2"><span className="text-up">{signed(t.bestIndexMove)}</span> / <span className="text-down">{signed(t.worstIndexMove)}</span></td>
                    <td className="num whitespace-nowrap pr-2"><span className="text-up">{signed(t.bestPremium)}</span> / <span className="text-down">{signed(t.worstPremium)}</span></td>
                    <td className="num pr-2">{t.heldMinutes == null ? "–" : `${t.heldMinutes} m`}</td>
                    <td className="pr-2">{t.status === "OPEN" ? "open" : t.exitReason ?? "–"}</td>
                    <td className={`num pr-2 font-semibold ${tone(t.net)}`}>{t.net == null ? "–" : signed(t.net)}</td>
                    <td className={`num pr-2 ${tone(t.r)}`}>{t.r == null ? "–" : t.r.toFixed(2)}</td>
                    <td className="num">{t.prevDayRangePct == null ? "–" : `${t.prevDayRangePct} %`}</td>
                  </tr>))}
              </tbody>
            </table>
          </div>
        )}
      </div>
    </details>
  );
}

/** What was chosen and why: the contract, its Greeks, the size and the strikes looked at (1 Dec 2026). */
function AutoChoice({ q, how }: { q: ManualQuote;
  /** the line's card (review 7 Dec 2026): how the strike and size were chosen, since the line's label tooltip never shows on touch */
  how?: string }) {
  const pct = (v: number | null) => (v == null ? "–" : `${(v * 100).toFixed(1)} %`);
  return (
    <div className="space-y-2">
      {how && <p className="text-xs text-muted">How it was chosen: {how}.</p>}
      <div className="grid grid-cols-2 gap-x-4 gap-y-1 text-xs sm:grid-cols-4">
        <span><span className="text-muted">Spot</span> {q.spot.toLocaleString("en-IN")}</span>
        <span><span className="text-muted">Expiry</span> {q.expiry}{q.zeroDte && <b className="text-warn"> · expires today</b>}</span>
        <span><span className="text-muted">Delta</span> {q.delta == null ? "–" : Math.abs(q.delta).toFixed(2)} <span className="text-muted">(aim {q.targetDelta})</span></span>
        <span><span className="text-muted">IV</span> {pct(q.iv)}</span>
        <span><span className="text-muted">Gamma</span> {q.gamma == null ? "–" : q.gamma.toFixed(4)}</span>
        <span><span className="text-muted">Time decay</span> {q.thetaPerLotPerDay == null ? "–" : `${rupees(q.thetaPerLotPerDay)} a lot a day`}</span>
        <span><span className="text-muted">Bid / ask</span> {px(q.bid)} / {px(q.ask)} ({q.spreadPct == null ? "–" : q.spreadPct.toFixed(1)} %)</span>
        <span><span className="text-muted">Broker stop</span> {q.stopPct} % below entry</span>
      </div>
      <div className="text-xs">
        <span className="text-muted">Size:</span> {q.sizing}. Planned loss at the stop about <b>{rupees(q.risk)}</b>
        {" "}({rupees(q.riskPerLot)} a lot; budget {rupees(q.riskBudget)} = {q.riskPct} % of {rupees(q.capital)}).
      </div>
      <div className="overflow-x-auto">
        <table className="text-left text-xs">
          <thead className="text-muted"><tr><th className="pr-3">Strike</th><th className="pr-3">Ask</th><th className="pr-3">Spread</th>
            <th className="pr-3">Delta</th><th className="pr-3">IV</th><th /></tr></thead>
          <tbody>
            {q.strikes.map((c) => (
              <tr key={c.symbol} className={c.chosen ? "font-semibold text-text" : "text-muted"}>
                <td className="num pr-3">{c.strike}</td><td className="num pr-3">{px(c.ask)}</td>
                <td className="num pr-3">{c.spreadPct == null ? "–" : `${c.spreadPct.toFixed(1)} %`}</td>
                <td className="num pr-3">{c.delta == null ? "–" : Math.abs(c.delta).toFixed(2)}</td><td className="num pr-3">{pct(c.iv)}</td>
                <td>{c.chosen ? "← chosen" : c.refusal ?? ""}</td>
              </tr>))}
          </tbody>
        </table>
      </div>
    </div>
  );
}

/**
 * The card's one line (user 10 Dec 2026: "a one-line summary"): contract · delta · lots · stop (planned loss, its
 * share of capital and of the day's loss room) · target (gain, R) · broker stop · spread · time decay an hour. Each part
 * wraps whole, nothing is cut.
 */
function CardSummary({ q, side, account, mode, broker, live }: { q: ManualQuote; side: string; account: string; mode: string;
  broker: string; live: boolean }) {
  const p = q.plan;
  const loss = p ? p.loss : q.risk;
  const parts: ReactNode[] = [
    <b key="c">{q.strike.toLocaleString("en-IN")} {side}</b>,
    <span key="d">Δ{q.delta == null ? "–" : Math.abs(q.delta).toFixed(2)}</span>,
    <b key="l">{q.lots} lot{q.lots === 1 ? "" : "s"}{q.ownLots
      ? <span className="font-normal text-muted"> (yours{q.autoLots != null && q.autoLots !== q.lots ? `; auto ${q.autoLots}` : ""}{q.maxLots != null ? `; capital pays for ${q.maxLots}` : ""})</span> : null}</b>,
    <span key="p">{rupees(q.cost)} @ {px(q.ask)}</span>,
  ];
  const share = [q.capital > 0 ? `${(100 * loss / q.capital).toFixed(1)} % of capital` : null,
    q.lossRoom != null && q.lossRoom > 0 ? `${Math.round(100 * loss / q.lossRoom)} % of the loss room` : null].filter(Boolean).join(", ");
  if (p?.mode === "INDEX") {
    parts.push(<span key="s" className="text-down">stop {p.indexStop?.toLocaleString("en-IN")} <span className="text-muted">({p.stopPoints} pts)</span>
      {" "}({kRupees(loss, "−")}{share ? `, ${share}` : ""})</span>);
    if (p.indexTarget != null) {
      parts.push(<span key="t" className="text-up">target {p.indexTarget.toLocaleString("en-IN")} ({kRupees(p.reward, "+")}
        {p.rewardRisk != null ? `, ${p.rewardRisk.toFixed(1)} R` : ""})</span>);
    }
    parts.push(<span key="b" className="text-muted">broker stop {p.brokerStopPct} %</span>);
  } else {
    parts.push(<span key="s" className="text-down">stop {q.stopPct} % of premium{p ? <span className="text-muted"> (≈ {p.stopPoints} pts)</span> : null}
      {" "}({kRupees(loss, "−")}{share ? `, ${share}` : ""})</span>);
  }
  parts.push(<span key="sp">spread {q.spreadPct == null ? "–" : `${q.spreadPct.toFixed(1)} %`}</span>);
  if (q.thetaPerHour != null) parts.push(<span key="th" className="text-muted">θ {kRupees(q.thetaPerHour, "−")}/h</span>);
  if (q.zeroDte) parts.push(<b key="z" className="text-warn">expires today</b>);
  return (
    <div className="space-y-1">
      <div className="text-xs">{live && <b className="text-down">REAL ORDER at {broker} · </b>}
        <span className="break-words">{account}</span> ({mode})</div>
      <div className="flex flex-wrap items-baseline gap-x-1.5 gap-y-0.5 text-sm">
        {parts.map((x, i) => <span key={i} className="whitespace-nowrap">{i > 0 && <span className="text-muted">· </span>}{x}</span>)}
      </div>
    </div>
  );
}

interface ManualLineRow { positionId: number; accountId: number; account: string; mode: string; symbol: string; side: string;
  quantity: number; entry: number; stop: number | null; stopStatus: string | null; target: number | null;
  targetStatus: string | null; canMove: boolean }

const MANUAL_LINE = "#f59e0b";
const MANUAL_STOP = "#ef4444";
const MANUAL_TARGET = "#22c55e";

/**
 * The open manual positions' index stop and target on the chart (user 10 Dec 2026: the drawn stop line is the exit):
 * dragged, the stop moves (POST .../manual/positions/{id}/index-stop) and the target moves (the spot exit,
 * POST .../positions/{id}/spot-target). {@code onDrag} answers whether the key was one of these.
 */
export function useManualLines(underlying: string, enabled: boolean) {
  const client = useQueryClient();
  const rows = useQuery({ queryKey: ["manual-lines", underlying], enabled,
    queryFn: () => get<ManualLineRow[]>(`/api/execution/manual/lines?underlying=${underlying}`), refetchInterval: 5_000 });
  const [moving, setMoving] = useState<{ key: string; price: number } | null>(null);
  const [note, setNote] = useState<string | null>(null);
  const move = useMutation({
    mutationFn: (v: { key: string; row: ManualLineRow; field: "stop" | "target"; price: number }) => postJson(v.field === "stop"
      ? `/api/execution/accounts/${v.row.accountId}/manual/positions/${v.row.positionId}/index-stop`
      : `/api/execution/accounts/${v.row.accountId}/positions/${v.row.positionId}/spot-target`, { level: v.price }),
    onSuccess: (_r, v) => setNote(`${v.row.symbol} (${v.row.account}): ${v.field} moved to ${v.price}`),
    onError: (e, v) => setNote(`${v.row.symbol}: ${v.field} not moved: ${(e as Error).message.replace(/^\d{3}:?\s*/, "")}`),
    onSettled: async () => {
      await client.invalidateQueries({ queryKey: ["manual-lines", underlying] });
      client.invalidateQueries({ queryKey: ["manual"] });
      setMoving(null);
    },
  });
  const lines: DrawnLine[] = [];
  for (const r of enabled ? rows.data ?? [] : []) {
    const tag = `manual ${r.side}${r.mode === "LIVE" ? " LIVE" : ""}`;
    const at = (key: string, price: number) => (moving?.key === key ? moving.price : price);
    if (r.stop != null) {
      const key = `manual:${r.positionId}:stop`;
      lines.push({ key, price: at(key, r.stop), color: MANUAL_LINE, accent: MANUAL_STOP, label: `${tag} stop`,
        draggable: r.canMove && r.stopStatus === "WAITING" });
    }
    if (r.target != null) {
      const key = `manual:${r.positionId}:target`;
      lines.push({ key, price: at(key, r.target), color: MANUAL_LINE, accent: MANUAL_TARGET, label: `${tag} target`,
        draggable: r.canMove && r.targetStatus === "WAITING" });
    }
  }
  const onDrag = (key: string, price: number): boolean => {
    const [kind, id, field] = key.split(":");
    if (kind !== "manual") return false;
    const row = (rows.data ?? []).find((r) => String(r.positionId) === id);
    if (row && (field === "stop" || field === "target")) {
      setMoving({ key, price });
      move.mutate({ key, row, field, price });
    }
    return true;
  };
  return { lines, onDrag, note, clearNote: () => setNote(null) };
}
