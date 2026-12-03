import { useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { get, postJson } from "../api";
import { ErrorNote } from "./ui";

/** How long a BUY card's price may be shown before a confirm is refused (review 16 Nov 2026). */
const QUOTE_FRESH_MS = 30_000;

/**
 * Manual trading (user, 9 Nov 2026: "buy PE or buy CE buttons so that application should immediately buy the best ATM
 * PE CE ... and when I click EXIT it should exit the order in LIVE/PAPER"). One follower account and one index at a time:
 * BUY CE / BUY PE (from 2 Dec 2026, user: "I just click on buy ce / pe - you just have to decide") buy the strike of
 * ATM +- 2 whose delta is nearest 0.55 (nearest expiry), as many lots as keep the loss at the stop within 2 % of the
 * account's equity (the small-account pool's own cap below it), through the account's normal order path (risk checks, kill switches, LiveGuard, the 25 % broker stop); EXIT cancels a
 * buy not sent yet and sells the index's manual position. Every action is confirmed first, showing the account, its
 * mode, the contract and the quantity; a LIVE account's confirmation is red and says real money.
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
const btn = "rounded-md border px-4 py-2 text-sm font-semibold disabled:cursor-not-allowed disabled:opacity-40";
/** A buy not run to its end yet: not taken by its turn, or its broker orders waiting for a session. */
const working = (o: ManualOrderRow) => o.state === "CREATED";

function modeBadge(mode: string) {
  const cls = mode === "LIVE" ? "bg-rose-600 text-white" : mode === "DRY_RUN" ? "bg-warn/15 text-warn"
    : "bg-panel-2 text-muted";
  return <span className={`rounded px-1.5 py-0.5 text-xs font-bold ${cls}`}>{mode === "LIVE" ? "LIVE · real money" : mode}</span>;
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

/**
 * {@code index} fixes the index and makes the panel compact (the index page, 2 Dec 2026: buttons and the confirmation
 * only, no order table, and nothing at all when the accounts cannot be read, so the chart page never shows an error for
 * it); without it the panel has a NIFTY / SENSEX switch and today's order table (the live page).
 */
export function ManualTradePanel({ index: fixed }: { index?: string } = {}) {
  const { accounts, usable } = useManualAccounts();
  const [picked, setPicked] = useState<number | null>(null);
  const [index, setIndex] = useState<(typeof INDICES)[number]>("NIFTY");
  if (accounts.error) return fixed ? null : <ErrorNote error={accounts.error} />;
  if (usable.length === 0) return null;
  const accountId = usable.some((a) => a.id === picked) ? picked! : usable[0].id;
  const shown = fixed ?? index;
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

function ManualAccountView({ accountId, index, compact }: { accountId: number; index: string; compact: boolean }) {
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
    onSettled: refresh,
  });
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

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center gap-2 text-sm">
        <b>{a.name}</b> <span className="text-muted">{a.broker}</span> {modeBadge(a.mode)}
        <span className="text-muted">· you pick CE or PE; the strike (delta ≈ 0.55, nearest expiry) and the lots (risk ≤ 2 % of capital) are chosen for you · 25 % broker stop · you exit</span>
      </div>
      <div className="flex flex-wrap items-center gap-2">
        <button className={`${btn} border-emerald-600 bg-emerald-600 text-white hover:bg-emerald-700`} disabled={busy || !!buyBlocked}
          onClick={() => { setNote(null); buy.reset(); quote.mutate({ side: "CE", mode: a.mode }); }}>BUY {index} CE</button>
        <button className={`${btn} border-rose-600 bg-rose-600 text-white hover:bg-rose-700`} disabled={busy || !!buyBlocked}
          onClick={() => { setNote(null); buy.reset(); quote.mutate({ side: "PE", mode: a.mode }); }}>BUY {index} PE</button>
        <button className={`${btn} border-line bg-bg text-text hover:bg-panel-2`}
          disabled={busy || !a.canExit || (openHere.length === 0 && !pending)}
          onClick={() => { setNote(null); exit.reset(); setConfirm({ kind: "EXIT" }); }}>EXIT {index}</button>
        {quote.isPending && <span className="text-sm text-muted">Choosing the strike and size…</span>}
        {buyBlocked && <span className="text-xs text-muted">{buyBlocked}</span>}
      </div>
      {quote.error && <p className="text-sm text-down">No contract to buy: {(quote.error as Error).message}</p>}

      {confirm?.kind === "BUY" && confirm.mode !== a.mode && (
        // review 16 Nov 2026: the card keeps the mode it opened with; one changed since is never shown as this card
        <p className="text-sm text-down">{a.name} changed from {confirm.mode} to {a.mode} since the card opened: click BUY again.</p>
      )}
      {confirm?.kind === "BUY" && confirm.mode === a.mode && (
        <div className={`space-y-2 rounded-md border px-3 py-2 text-sm ${live ? "border-down/60 bg-down/10" : "border-line bg-panel-2"}`}>
          <AutoChoice q={confirm.quote} account={a.name} mode={a.mode} broker={a.broker} live={live} />
          <div className="flex flex-wrap gap-2">
            <button className={`${btn} ${live ? "border-rose-700 bg-rose-700" : "border-accent bg-accent"} text-white`} disabled={buy.isPending}
              onClick={() => {
                if (confirm.mode !== a.mode) {
                  setConfirm(null);
                  setNote(`Not bought: ${a.name} changed from ${confirm.mode} to ${a.mode} since the card opened. Click BUY again.`);
                } else if (Date.now() - confirm.at > QUOTE_FRESH_MS) {
                  setConfirm(null);
                  setNote(`Not bought: the price shown was over ${QUOTE_FRESH_MS / 1000} s old. Click BUY again for a fresh one.`);
                } else {
                  buy.mutate({ underlying: confirm.quote.underlying, side: confirm.side, symbol: confirm.quote.symbol,
                    lots: confirm.quote.lots, asked: confirm.quote.quantity, live: confirm.mode === "LIVE" });
                }
              }}>
              {buy.isPending ? "Sending…" : `Confirm BUY ${confirm.quote.lots} lot${confirm.quote.lots === 1 ? "" : "s"} ${confirm.quote.symbol}${confirm.mode === "LIVE" ? " LIVE" : ""}`}</button>
            <button className={`${btn} border-line bg-bg text-text`} disabled={buy.isPending} onClick={() => setConfirm(null)}>Cancel</button>
          </div>
          {buy.error && <p className="text-down">Not bought: {(buy.error as Error).message}</p>}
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

      {compact && openHere.length > 0 && (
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
function AutoChoice({ q, account, mode, broker, live }: { q: ManualQuote; account: string; mode: string; broker: string; live: boolean }) {
  const pct = (v: number | null) => (v == null ? "–" : `${(v * 100).toFixed(1)} %`);
  return (
    <div className="space-y-2">
      <div>
        {live && <b className="text-down">REAL ORDER at {broker}. </b>}
        Buy <b>{q.lots} lot{q.lots === 1 ? "" : "s"} · {q.quantity} qty</b> of <b>{q.symbol}</b> on <b>{account}</b> ({mode})
        {" "}at about ₹{px(q.ask)} — <b>{rupees(q.cost)}</b> premium.
      </div>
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
