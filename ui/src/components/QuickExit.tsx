import { type ReactNode, useCallback, useEffect, useRef, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { get, postJson } from "../api";
import { Card, ModeBadge } from "../mobile/common";

/**
 * One-click percentage exits (user 6 Dec 2026: "in open positions, the exit has to be in percentages for quick exit ... the
 * exit button should immediately trigger the broker exit; today still observed on Friday that it is very slow"). Each of
 * 25 / 50 / 75 / 100 % of the lots (whole lots, rounded down) sends the sale on the click: no sheet, no preview, no typed
 * word, an optional reason; its own idempotency key per click. The server answers when the broker accepted the sell
 * order (SENT), so the button shows that at once; the fill follows from the exit's state.
 */

/** The server's answer to an Exit (user 6 Dec 2026: SENT at the broker's acceptance, DONE at the exit's end). */
export interface ExitAnswer {
  account?: string;
  result: string[];
  state?: "SENT" | "QUEUED" | "DONE" | "FAILED";
  exitId?: string;
  repeat?: boolean;
  tookMs?: number;
}

/** What one exit click shows: sending, then the broker's answer, then the fill. */
export interface ExitView {
  phase: "sending" | "sent" | "queued" | "done" | "refused" | "unknown";
  text: string;
}

export const exitKey = () => (typeof crypto !== "undefined" && "randomUUID" in crypto ? crypto.randomUUID()
  : `${Date.now()}-${Math.random()}`);

/** 25/50/75 % of a position in whole lots (rounded down): only shares of at least 1 lot and less than all, each once. */
export function lotShares(allLots: number): { pct: number; lots: number }[] {
  const out: { pct: number; lots: number }[] = [];
  for (const pct of [25, 50, 75]) {
    const lots = Math.floor(allLots * pct / 100);
    if (lots >= 1 && lots < allLots && !out.some((o) => o.lots === lots)) out.push({ pct, lots });
  }
  return out;
}

/** The quick shares of a position: the partial ones and 100 % (quantity null: everything that is open). */
export function quickShares(quantity: number, lotSize: number | null): { pct: number; lots: number; quantity: number | null }[] {
  const allLots = lotSize ? Math.max(1, Math.round(quantity / lotSize)) : 1;
  return [...(lotSize ? lotShares(allLots).map((s) => ({ ...s, quantity: s.lots * lotSize })) : []),
    { pct: 100, lots: allLots, quantity: null }];
}

/** Sends one exit now (its own key) and says what came back; a refusal (4xx) sold nothing, anything else may have sold. */
export async function sendExit(accountId: number, positionId: number, quantity: number | null, reason: string | null):
  Promise<{ answer?: ExitAnswer; view: ExitView }> {
  try {
    const answer = await postJson<ExitAnswer>(`/api/execution/accounts/${accountId}/positions/${positionId}/exit`,
      { confirm: "EXIT", quantity, key: exitKey(), reason });
    return { answer, view: viewOf(answer) };
  } catch (e) {
    const m = (e as Error).message;
    return /^4\d\d:/.test(m) ? { view: { phase: "refused", text: `NOT SOLD (${m})` } }
      : { view: { phase: "unknown", text: `UNKNOWN, check the position before retrying (${m})` } };
  }
}

export function viewOf(a: ExitAnswer): ExitView {
  const lines = a.result.join(" · ");
  const repeat = a.repeat ? "already sent: " : "";
  switch (a.state) {
    case "SENT": return { phase: "sent", text: `${repeat}sent to the broker ✓ ${lines}` };
    case "QUEUED": return { phase: "queued", text: `${repeat}${lines}` };
    case "FAILED": return { phase: "unknown", text: lines };
    default: return { phase: "done", text: `${repeat}${lines}` };
  }
}

/**
 * How long an exit answered SENT or QUEUED is followed (review 6 Dec 2026): a queued exit can wait up to 120 s for the
 * account's lane and its chase takes up to ~20 s more, so a minute left a queued exit saying "queued…" for good.
 */
export const FOLLOW_EXIT_MS = 150_000;

/** What the line says when the exit's end is not known after {@link FOLLOW_EXIT_MS} (or its state cannot be read). */
export const NO_FINAL_ANSWER = "no final answer yet: check the position before doing anything else";

/** Follows an exit answered SENT or QUEUED until its fill is known (every second, at most {@link FOLLOW_EXIT_MS}). */
export async function followExit(exitId: string, onView: (v: ExitView) => void, stopped: () => boolean,
  pollMs = 1_000, forMs = FOLLOW_EXIT_MS) {
  const until = Date.now() + forMs;
  let failures = 0;
  while (!stopped() && Date.now() < until) {
    await new Promise((r) => setTimeout(r, pollMs));
    if (stopped()) return;
    try {
      const a = await get<ExitAnswer>(`/api/execution/exits/${exitId}`);
      failures = 0;
      if (a.state === "DONE" || a.state === "FAILED") {
        onView(viewOf(a));
        return;
      }
      if (a.state === "SENT") onView(viewOf(a));
    } catch {
      if (++failures >= 3) break;                          // e.g. the worker restarted: its answers are gone
    }
  }
  if (!stopped()) onView({ phase: "unknown", text: NO_FINAL_ANSWER });
}

/** One word for a click's state, where a row has no room for the answer (its full text: on hover, and in the log). */
export const shortWord = (p: ExitView["phase"]) => p === "sending" ? "sending…" : p === "sent" ? "sent ✓" : p === "queued"
  ? "queued…" : p === "done" ? "done ✓" : p === "refused" ? "NOT SOLD" : "CHECK";

const phaseTone = (p: ExitView["phase"]) => p === "refused" || p === "unknown" ? "text-down font-semibold"
  : p === "sent" || p === "done" ? "text-up font-semibold" : "text-muted";

/** One click's progress, for a log that outlives the row (the Open positions page, 11 Dec 2026). */
export interface ExitClick { key: string; pct: number; lots: number; view: ExitView }

/**
 * A position's one-click exits. {@code reasonDefault}: sent when no reason is typed (an admin exiting a member's
 * position: the member is told it); {@code phone}: big touch targets. {@code onView}: every step of each click (sending,
 * the broker's answer, the fill), also after this row is gone (a 100 % sale closes it): the exit is followed to its end
 * for whoever passed it. {@code after}: another control placed right after the buttons, before the reason and the answer
 * (so it never moves when the answer appears). {@code quiet}: a table row (the owner's blotter, 11 Dec 2026): the
 * answer is one short word of fixed width (its full text on hover and in the page's log), so the row neither widens nor
 * grows and the rows below never move; the buttons are compact.
 */
export function QuickExitButtons({ accountId, positionId, symbol, quantity, lotSize, reasonDefault, askReason, phone, onView, after, quiet }: {
  accountId: number; positionId: number; symbol: string; quantity: number; lotSize: number | null;
  reasonDefault?: string | null; askReason?: boolean; phone?: boolean; onView?: (c: ExitClick) => void; after?: ReactNode;
  quiet?: boolean }) {
  const client = useQueryClient();
  const onViewRef = useRef(onView);
  onViewRef.current = onView;
  const [busy, setBusy] = useState<number | null>(null);
  const [view, setView] = useState<ExitView | null>(null);
  const [reason, setReason] = useState("");
  const sending = useRef(false);                           // a second click before React re-renders the buttons disabled
  const alive = useRef(true);
  useEffect(() => { alive.current = true; return () => { alive.current = false; }; }, []);
  const shares = quickShares(quantity, lotSize);
  const fire = async (pct: number, lots: number, qty: number | null) => {
    if (sending.current) return;
    sending.current = true;
    const click = exitKey();
    const report = onViewRef.current;                     // the log of this click, kept to its end
    const show = (next: ExitView) => { if (alive.current) setView(next); report?.({ key: click, pct, lots, view: next }); };
    setBusy(pct);
    show({ phase: "sending", text: `sending ${pct} %…` });
    const { answer, view: v } = await sendExit(accountId, positionId, qty, reason.trim() || reasonDefault || null);
    sending.current = false;
    if (alive.current) setBusy(null);
    show(v);
    if (!alive.current && !report) return;
    client.invalidateQueries({ queryKey: ["live-book", accountId] });
    client.invalidateQueries({ queryKey: ["trader-overview"] });
    client.invalidateQueries({ queryKey: ["admin-open-positions"] });   // the Open positions page (11 Dec 2026)
    if (answer?.exitId && (answer.state === "SENT" || answer.state === "QUEUED")) {
      void followExit(answer.exitId, (next) => {
        if (!alive.current && !report) return;
        show(next);
        client.invalidateQueries({ queryKey: ["live-book", accountId] });
        client.invalidateQueries({ queryKey: ["trader-overview"] });
        client.invalidateQueries({ queryKey: ["admin-open-positions"] });
      }, () => !alive.current && !report);
    }
  };
  const btn = phone ? "min-h-11 flex-1 rounded-lg border px-2 text-sm font-semibold disabled:opacity-50"
    : quiet ? "rounded-md border px-1.5 py-1 text-xs font-semibold disabled:opacity-50"
    : "rounded-md border px-3 py-1.5 text-sm font-semibold disabled:opacity-50";
  const name = symbol.replace(/ \d{1,2} [A-Za-z]{3} \d{2}$/, "");
  return (
    <div className={phone ? "mt-2 flex flex-col gap-1.5" : quiet ? "inline-flex items-center gap-1" : "flex flex-wrap items-center gap-2"}
      data-testid={`quick-exit-${positionId}`}>
      <div className={phone ? "flex gap-1.5" : "contents"} role="group" aria-label={`Exit ${name} now`}>
        {shares.map((s) => (
          <button key={s.pct} type="button" disabled={busy != null}
            aria-label={`Exit ${s.pct} % of ${name} now (${s.pct === 100 ? "all " : ""}${s.lots} lot${s.lots === 1 ? "" : "s"})`}
            title={s.pct === 100 ? "sells everything that is open, now" : `sells ${s.lots} lot${s.lots === 1 ? "" : "s"} now`}
            className={`${btn} ${s.pct === 100 ? "border-rose-600 bg-rose-600 text-white hover:bg-rose-700" : "border-rose-400 bg-white text-rose-700 hover:bg-rose-50"}`}
            onClick={() => void fire(s.pct, s.lots, s.quantity)}>
            {busy === s.pct ? (quiet ? "…" : "Sending…") : `${s.pct === 100 && !quiet ? "Exit 100 %" : `${s.pct} %`}`}
            <span className={`font-normal ${quiet && phone ? "block text-xs" : quiet ? "ml-1 text-[10px]" : "ml-1 text-xs"}`}>{s.lots}L</span>
          </button>))}
      </div>
      {after}
      {askReason && (
        <input value={reason} maxLength={300} onChange={(e) => setReason(e.target.value)} aria-label="Reason for this exit (optional)"
          placeholder={`reason, optional${reasonDefault ? ` (empty: "${reasonDefault}")` : ""}`}
          className={phone ? "min-h-11 rounded-lg border border-line bg-bg px-3 text-base" : "w-64 rounded border border-rose-300 bg-white px-2 py-1 text-sm"} />
      )}
      {/* quiet on a phone: the answer's line is kept from the start, so the card never grows under the finger */}
      {quiet && phone ? <span role={view ? "status" : undefined} title={view?.text} className={`min-h-5 text-sm ${view ? phaseTone(view.phase) : ""}`}>
        {view ? shortWord(view.phase) : ""}</span>
        : view && (quiet
        ? <span role="status" title={view.text} className={`w-14 shrink-0 truncate text-xs ${phaseTone(view.phase)}`}>{shortWord(view.phase)}</span>
        : <span role="status" className={`text-sm ${phaseTone(view.phase)}`}>{view.text}</span>)}
    </div>
  );
}

/**
 * The one-click exits sent from a page (11 Dec 2026), each with its latest answer, kept after its row has gone (a 100 %
 * sale closes it and the row's own answer goes with it). Shown at the foot of the page, reached by {@link ExitLogLink}
 * from a line that is always there: a card appearing above the positions would move them under the finger, and a tap
 * meant for one position's exit could land on another's.
 */
export interface LoggedExit { key: string; at: number; account: string; symbol: string; mode: string; pct: number; lots: number;
  view: ExitView }

/** The click's end is known (the fill, a refusal, or an outcome to check): "Clear finished" may forget it. */
export const exitSettled = (v: ExitView) => v.phase === "done" || v.phase === "refused" || v.phase === "unknown";

/** A page's exit log: {@code onLog} for each position's {@link QuickExitButtons} (as {@code onView}), newest first. */
export function useExitLog(max = 20) {
  const [log, setLog] = useState<LoggedExit[]>([]);
  const onLog = useCallback((what: { account: string; symbol: string; mode: string }, c: ExitClick) => setLog((l) => {
    const i = l.findIndex((x) => x.key === c.key);
    if (i >= 0) return l.map((x, j) => (j === i ? { ...x, view: c.view } : x));
    return [{ key: c.key, at: Date.now(), account: what.account, symbol: what.symbol, mode: what.mode, pct: c.pct, lots: c.lots,
      view: c.view }, ...l].slice(0, max);
  }), [max]);
  const clear = useCallback(() => setLog((l) => l.filter((x) => !exitSettled(x.view))), []);
  return { log, onLog, clear };
}

const trouble = (v: ExitView) => v.phase === "refused" || v.phase === "unknown";

/** "N one-click exits ↓" to the log; red while one was refused or needs checking. Nothing until the first click. */
export function ExitLogLink({ log }: { log: LoggedExit[] }) {
  if (log.length === 0) return null;
  return <a href="#exit-log" className={`text-xs font-semibold underline ${log.some((x) => trouble(x.view)) ? "text-down" : "text-muted"}`}>
    {log.length} one-click exit{log.length === 1 ? "" : "s"} ↓</a>;
}

/** The log itself, for the foot of the page. */
export function ExitLog({ log, onClear }: { log: LoggedExit[]; onClear: () => void }) {
  if (log.length === 0) return null;
  const tint = (v: ExitView) => trouble(v) ? "font-semibold text-down" : v.phase === "sent" || v.phase === "done" ? "text-up"
    : "text-muted";
  return (
    <Card>
      <div id="exit-log" className="mb-1 flex scroll-mt-16 items-baseline justify-between gap-2">
        <h2 className="text-sm font-semibold">One-click exits from this page</h2>
        {log.some((x) => exitSettled(x.view)) && <button type="button" onClick={onClear}
          className="min-h-9 rounded-lg px-2 text-xs font-semibold text-muted underline">Clear finished</button>}
      </div>
      <ul className="flex flex-col gap-1 text-sm" aria-live="polite" data-testid="exit-log">
        {log.map((x) => (
          <li key={x.key} className="flex flex-wrap items-baseline gap-x-2">
            <span className="num text-xs text-muted">{new Date(x.at).toLocaleTimeString("en-IN", { hour12: false,
              timeZone: "Asia/Kolkata" })}</span>
            <ModeBadge mode={x.mode} />
            <span className="font-semibold">{x.account}</span>
            <span className="text-muted">· {x.symbol} · {x.pct} % ({x.lots} lot{x.lots === 1 ? "" : "s"})</span>
            <span className={tint(x.view)}>{x.view.text}</span>
          </li>
        ))}
      </ul>
    </Card>
  );
}
