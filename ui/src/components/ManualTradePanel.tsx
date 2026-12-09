import { type KeyboardEvent, type ReactNode, useEffect, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { get, postJson } from "../api";
import { ErrorNote } from "./ui";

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
  open: { id: number; underlying: string; side: string; symbol: string; quantity: number; entry: number }[];
}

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
const HOW = "you pick CE or PE; the strike (delta ≈ 0.55, nearest expiry) and the lots (about 2 % of capital at the stop, at least one lot) are chosen for you · 25 % broker stop · you exit";

/**
 * {@code index} fixes the index and makes the panel compact (the index page, 2 Dec 2026: buttons and the confirmation
 * only, no order table, and nothing at all when the accounts cannot be read, so the chart page never shows an error for
 * it); without it the panel has a NIFTY / SENSEX switch and today's order table (the live page). {@code line} (with an
 * index) is the index page's single line right above the chart (user 7 Dec 2026: "Move Manual trade to the single line
 * above the chart"): label, account, mode and the three buttons in one row; a confirmation opens under it.
 */
export function ManualTradePanel({ index: fixed, line = false }: { index?: string; line?: boolean } = {}) {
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
        {usable.map((a) => <option key={a.id} value={a.id}>{a.name} · {a.broker} · {a.mode}</option>)}
      </select>
    );
    return (
      <section aria-label={`Manual trade · ${fixed}`} data-manual-line className="mb-2 min-w-0 rounded-lg border border-line bg-panel px-3 py-2">
        <ManualAccountView key={`${accountId}:${shown}`} accountId={accountId} index={shown} compact picker={picker} />
      </section>
    );
  }
  return (
    <section className="min-w-0 rounded-lg border border-line bg-panel">
      <header className="flex flex-wrap items-center justify-between gap-2 border-b border-line px-4 py-2.5">
        <h2 className="text-sm font-semibold tracking-wide">Manual trade{fixed ? ` · ${fixed}` : ""}</h2>
        <div className="flex min-w-0 max-w-full flex-wrap items-center gap-2 text-sm">
          <label className="flex min-w-0 max-w-full items-center gap-1.5 text-xs text-muted">Account
            <select value={accountId} onChange={(e) => setPicked(Number(e.target.value))}
              className="min-w-0 max-w-full rounded border border-line bg-bg px-2 py-1 text-sm text-text">
              {usable.map((a) => <option key={a.id} value={a.id}>{a.name} · {a.broker} · {a.mode}</option>)}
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
      <div className="p-4"><ManualAccountView key={`${accountId}:${shown}`} accountId={accountId} index={shown} compact={!!fixed} /></div>
    </section>
  );
}

function ManualAccountView({ accountId, index, compact, picker }: { accountId: number; index: string; compact: boolean;
  /** set: the single line above the chart, with this account picker in it */
  picker?: ReactNode }) {
  const client = useQueryClient();
  const detail = useQuery({ queryKey: ["manual", accountId],
    queryFn: () => get<ManualDetail>(`/api/execution/accounts/${accountId}/manual`),
    refetchInterval: (q) => ((q.state.data?.orders ?? []).some(working) ? 1_000 : 5_000) });
  // review 16 Nov 2026: the card keeps the account's mode and the quote's time from when it opened; a mode changed since
  // (another tab switched the account LIVE) or a quote over QUOTE_FRESH_MS old needs a new BUY click, never this card
  const [confirm, setConfirm] = useState<{ kind: "BUY"; side: "CE" | "PE"; quote: ManualQuote; mode: string; at: number }
    | { kind: "EXIT" } | null>(null);
  const [note, setNote] = useState<string | null>(null);
  const refresh = () => {
    client.invalidateQueries({ queryKey: ["manual", accountId] });
    client.invalidateQueries({ queryKey: ["live-book", accountId] });
    client.invalidateQueries({ queryKey: ["manual-accounts"] });
  };
  const quote = useMutation({
    mutationFn: (v: { side: "CE" | "PE"; mode: string }) => get<ManualQuote>(
      `/api/execution/accounts/${accountId}/manual/auto-quote?underlying=${index}&side=${v.side}`),
    onSuccess: (q, v) => setConfirm({ kind: "BUY", side: v.side, quote: q, mode: v.mode, at: Date.now() }),
  });
  const buy = useMutation({
    mutationFn: (v: { underlying: string; side: string; symbol: string; lots: number; asked: number; live: boolean }) => postJson<{ intentId: number;
      symbol: string; quantity: number }>(`/api/execution/accounts/${accountId}/manual/buy`,
      { underlying: v.underlying, side: v.side, symbol: v.symbol, lots: v.lots, confirm: v.live ? "BUY LIVE" : "BUY" }),
    onSuccess: (r, v) => {
      const asked = v.asked;
      setNote(`Buy of ${r.quantity} ${r.symbol} sent to the account's order path`
        + (r.quantity < asked ? ` (fewer than the ${asked} shown: the risk now allows less)` : "")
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
    : pending ? "a buy is still working" : null;
  const busy = quote.isPending || buy.isPending || exit.isPending;

  const line = picker !== undefined;
  const b = line ? lineBtn : btn;
  const holding = openHere.map((p) => `${p.quantity} ${p.symbol} @ ${px(p.entry)}`).join(", ");
  // on a phone the line's buttons drop the index from what they show (it is the page's own index); their names keep it
  const idx = line ? <span className="sr-only sm:not-sr-only">{index} </span> : <>{index} </>;
  // a phone's line (review 7 Dec 2026): the badge and the three buttons on the first row, the rest under them
  const first = line ? "order-1 sm:order-none" : "";
  // the card this side's button would buy now (user 8 Dec 2026: a second click on the same button places it)
  const armed = (side: "CE" | "PE") => (confirm?.kind === "BUY" && confirm.side === side ? confirm : null);
  const tap = (side: "CE" | "PE") => {
    const c = armed(side);
    if (!c) {                                                     // first click (or the other side): show what it buys
      setNote(null);
      setConfirm(null);                                           // never leave the other side's card armed
      buy.reset();
      quote.mutate({ side, mode: a.mode });
      return;
    }
    const age = Date.now() - c.at;
    if (age < SECOND_CLICK_MIN_MS) return;                       // a double-click is one click
    if (c.mode !== a.mode) {
      setNote(`Not bought: ${a.name} changed from ${c.mode} to ${a.mode} since the card opened. Here is a fresh one: click again to buy.`);
      setConfirm(null);
      buy.reset();
      quote.mutate({ side, mode: a.mode });
    } else if (age > QUOTE_FRESH_MS) {
      setNote(`Not bought: the price shown was over ${QUOTE_FRESH_MS / 1000} s old. Here is a fresh one: click again to buy.`);
      setConfirm(null);
      buy.reset();
      quote.mutate({ side, mode: a.mode });
    } else {
      setNote(null);
      buy.mutate({ underlying: c.quote.underlying, side: c.side, symbol: c.quote.symbol, lots: c.quote.lots,
        asked: c.quote.quantity, live: c.mode === "LIVE" });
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
  // review 8 Dec 2026: a held Enter repeats clicks; a repeat must never be the second click of a LIVE order
  const noRepeat = (e: KeyboardEvent) => { if (e.repeat) e.preventDefault(); };
  const ring = (side: "CE" | "PE") => (armedHere(side) ? " ring-2 ring-amber-400 ring-offset-1 ring-offset-bg" : "");
  const buttons = (
    <>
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
          <div className="flex flex-wrap items-center gap-2 text-sm">
            <b>{a.name}</b> <span className="text-muted">{a.broker}</span> {modeBadge(a.mode)}
            <span className="text-muted">· {HOW}</span>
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
          <AutoChoice q={confirm.quote} account={a.name} mode={a.mode} broker={a.broker} live={live} how={line ? HOW : undefined} />
          {(confirm.quote.warnings ?? []).length > 0 && (
            // user 9 Dec 2026: what the account's own checks would refuse, said before the second click, not after it
            <ul role="alert" className="space-y-1 rounded border border-down/60 bg-down/10 px-2 py-1 text-xs text-down">
              {(confirm.quote.warnings ?? []).map((w) => <li key={w}>{w}</li>)}
            </ul>
          )}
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
        <p className="text-xs text-muted">Holding {openHere.map((p) => `${p.quantity} ${p.symbol} @ ${px(p.entry)}`).join(", ")}</p>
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
    </div>
  );
}

/** What was chosen and why: the contract, its Greeks, the size and the strikes looked at (1 Dec 2026). */
function AutoChoice({ q, account, mode, broker, live, how }: { q: ManualQuote; account: string; mode: string; broker: string;
  live: boolean;
  /** the line's card (review 7 Dec 2026): how the strike and size were chosen, since the line's label tooltip never shows on touch */
  how?: string }) {
  const pct = (v: number | null) => (v == null ? "–" : `${(v * 100).toFixed(1)} %`);
  return (
    <div className="space-y-2">
      <div>
        {live && <b className="text-down">REAL ORDER at {broker}. </b>}
        Buy <b>{q.lots} lot{q.lots === 1 ? "" : "s"} · {q.quantity} qty</b> of <b>{q.symbol}</b> on <b>{account}</b> ({mode})
        {" "}at about ₹{px(q.ask)} — <b>{rupees(q.cost)}</b> premium.
      </div>
      {how && <p className="text-xs text-muted">How it was chosen: {how}.</p>}
      <div className="grid grid-cols-2 gap-x-4 gap-y-1 text-xs sm:grid-cols-4">
        <span><span className="text-muted">Spot</span> {q.spot.toLocaleString("en-IN")}</span>
        <span><span className="text-muted">Expiry</span> {q.expiry}{q.zeroDte && <b className="text-warn"> · expires today</b>}</span>
        <span><span className="text-muted">Delta</span> {q.delta == null ? "–" : Math.abs(q.delta).toFixed(2)} <span className="text-muted">(aim {q.targetDelta})</span></span>
        <span><span className="text-muted">IV</span> {pct(q.iv)}</span>
        <span><span className="text-muted">Gamma</span> {q.gamma == null ? "–" : q.gamma.toFixed(4)}</span>
        <span><span className="text-muted">Time decay</span> {q.thetaPerLotPerDay == null ? "–" : `${rupees(q.thetaPerLotPerDay)} a lot a day`}</span>
        <span><span className="text-muted">Bid / ask</span> {px(q.bid)} / {px(q.ask)} ({q.spreadPct == null ? "–" : q.spreadPct.toFixed(1)} %)</span>
        <span><span className="text-muted">Stop</span> {q.stopPct} % below entry at the broker</span>
      </div>
      <div className="text-xs">
        <span className="text-muted">Size:</span> {q.sizing}. Loss at the stop about <b>{rupees(q.risk)}</b>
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
