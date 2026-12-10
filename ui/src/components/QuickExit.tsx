import { useEffect, useRef, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { get, postJson } from "../api";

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

const phaseTone = (p: ExitView["phase"]) => p === "refused" || p === "unknown" ? "text-down font-semibold"
  : p === "sent" || p === "done" ? "text-up font-semibold" : "text-muted";

/**
 * A position's one-click exits. {@code reasonDefault}: sent when no reason is typed (an admin exiting a member's
 * position: the member is told it); {@code phone}: big touch targets.
 */
export function QuickExitButtons({ accountId, positionId, symbol, quantity, lotSize, reasonDefault, askReason, phone }: {
  accountId: number; positionId: number; symbol: string; quantity: number; lotSize: number | null;
  reasonDefault?: string | null; askReason?: boolean; phone?: boolean }) {
  const client = useQueryClient();
  const [busy, setBusy] = useState<number | null>(null);
  const [view, setView] = useState<ExitView | null>(null);
  const [reason, setReason] = useState("");
  const sending = useRef(false);                           // a second click before React re-renders the buttons disabled
  const alive = useRef(true);
  useEffect(() => { alive.current = true; return () => { alive.current = false; }; }, []);
  const shares = quickShares(quantity, lotSize);
  const fire = async (pct: number, qty: number | null) => {
    if (sending.current) return;
    sending.current = true;
    setBusy(pct);
    setView({ phase: "sending", text: `sending ${pct} %…` });
    const { answer, view: v } = await sendExit(accountId, positionId, qty, reason.trim() || reasonDefault || null);
    sending.current = false;
    if (!alive.current) return;
    setBusy(null);
    setView(v);
    client.invalidateQueries({ queryKey: ["live-book", accountId] });
    client.invalidateQueries({ queryKey: ["trader-overview"] });
    if (answer?.exitId && (answer.state === "SENT" || answer.state === "QUEUED")) {
      void followExit(answer.exitId, (next) => {
        if (!alive.current) return;
        setView(next);
        client.invalidateQueries({ queryKey: ["live-book", accountId] });
        client.invalidateQueries({ queryKey: ["trader-overview"] });
      }, () => !alive.current);
    }
  };
  const btn = phone ? "min-h-11 flex-1 rounded-lg border px-2 text-sm font-semibold disabled:opacity-50"
    : "rounded-md border px-3 py-1.5 text-sm font-semibold disabled:opacity-50";
  const name = symbol.replace(/ \d{1,2} [A-Za-z]{3} \d{2}$/, "");
  return (
    <div className={phone ? "mt-2 flex flex-col gap-1.5" : "flex flex-wrap items-center gap-2"} data-testid={`quick-exit-${positionId}`}>
      <div className={phone ? "flex gap-1.5" : "contents"} role="group" aria-label={`Exit ${name} now`}>
        {shares.map((s) => (
          <button key={s.pct} type="button" disabled={busy != null}
            aria-label={`Exit ${s.pct} % of ${name} now (${s.pct === 100 ? "all " : ""}${s.lots} lot${s.lots === 1 ? "" : "s"})`}
            title={s.pct === 100 ? "sells everything that is open, now" : `sells ${s.lots} lot${s.lots === 1 ? "" : "s"} now`}
            className={`${btn} ${s.pct === 100 ? "border-rose-600 bg-rose-600 text-white hover:bg-rose-700" : "border-rose-400 bg-white text-rose-700 hover:bg-rose-50"}`}
            onClick={() => void fire(s.pct, s.quantity)}>
            {busy === s.pct ? "Sending…" : `${s.pct === 100 ? "Exit 100 %" : `${s.pct} %`}`}
            <span className="ml-1 text-xs font-normal">{s.lots}L</span>
          </button>))}
      </div>
      {askReason && (
        <input value={reason} maxLength={300} onChange={(e) => setReason(e.target.value)} aria-label="Reason for this exit (optional)"
          placeholder={`reason, optional${reasonDefault ? ` (empty: "${reasonDefault}")` : ""}`}
          className={phone ? "min-h-11 rounded-lg border border-line bg-bg px-3 text-base" : "w-64 rounded border border-rose-300 bg-white px-2 py-1 text-sm"} />
      )}
      {view && <span role="status" className={`text-sm ${phaseTone(view.phase)}`}>{view.text}</span>}
    </div>
  );
}
