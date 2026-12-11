import { type ReactNode, useEffect, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { Link } from "react-router";
import {
  get, parseSide, post, rupees, type Equity, type LastDecisionRow, type MarketState, type RejectionRow,
  type PositionRow, type SessionRow, type Status, type StrategyView, type TradePositionRow, isPrimaryLive } from "../api";
import { ErrorNote, Loading, Panel, Pnl, Stat } from "../components/ui";
import { groupTrades, TradesTable } from "../components/TradesTable";
import { MarketCard } from "../components/MarketCard";
import { splitDecisionKey, storedScores, StrategyMatrix, type MatrixCell } from "../components/strategies";
import { AlertBanner } from "../components/AlertBanner";
import { LiveBooks, PaperPositions } from "../components/LiveBookPanel";
import { ManualTradePanel } from "../components/ManualTradePanel";
import { CuesPanel } from "../components/CuesPanel";
import { MarketRead } from "../components/MarketRead";
import { ReplayControls } from "../components/TradeInspector";
import { EquityCurvePanel, EventStream, IndexCards, KpiRow, StrategyTable, SystemBar, BooksTable } from "../components/OverviewParts";

/** canAct false (signed in without the operator role): the same page without the kill, exit-all and stop controls. */
export function LivePage({ canAct = true }: { canAct?: boolean }) {
  const queryClient = useQueryClient();
  const status = useQuery({ queryKey: ["status"], queryFn: () => get<Status>("/api/status"), refetchInterval: 2000 });
  const equity = useQuery({ queryKey: ["equity"], queryFn: () => get<Equity>("/api/equity"), refetchInterval: 60_000 });
  // the session starting or ending changes what equity is (today's P&L in it or booked): read it again at once rather than
  // up to a minute later (review 2 Dec 2026: equity dropped by the day's P&L at 15:30 until the next poll)
  const sessionState = status.data ? `${status.data.session}|${status.data.status}` : null;
  useEffect(() => { if (sessionState) void queryClient.invalidateQueries({ queryKey: ["equity"] }); }, [sessionState, queryClient]);
  const action = useMutation({
    mutationFn: (path: string) => post<Status>(path),
    onSuccess: (data) => queryClient.setQueryData(["status"], data),
  });

  if (status.isLoading) return <Loading what="live status" />;
  if (status.error) return <ErrorNote error={status.error} />;
  const s = status.data!;
  if (s.status === "NO_SESSION" || s.session == null) {
    const next = s.schedule?.nextStart;
    return (
      <div className="space-y-4">
      <AlertBanner />
      <LiveBooks />
      <ManualTradePanel />
      <EquityCurvePanel />
      <CuesPanel />
      <Panel title={s.schedule?.mode === "auto" ? "Waiting for the next trading session" : "No trading session running"}>
        {s.schedule?.mode === "auto" && next ? (
          <p className="text-sm">
            The live PAPER session starts automatically at{" "}
            <span className="num font-semibold">{formatStart(next)}</span> IST ({s.schedule.dailyWindow} on trading days).
          </p>
        ) : (
          <p className="text-sm text-muted">
            This service is not scheduling sessions (mode {s.schedule?.mode ?? "?"}). Run it with{" "}
            <code className="num">--mode=auto</code> to start sessions automatically.
          </p>
        )}
        <p className="mt-2 text-sm text-muted">
          {canAct ? <>Every past session is under <Link to="/sessions" className="text-accent underline">Sessions</Link>; the
          most recent one is below.</> : <>The most recent session is below.</>}
        </p>
      </Panel>
      <LastSession canAct={canAct} />
      </div>
    );
  }
  const killed = (s.killSwitches ?? []).length > 0;
  const istMinute = Math.floor(((Date.now() / 60_000) + 330) % 1440);
  const beforeOpen = istMinute < 9 * 60 + 15;

  /*
   * The command center (user 2 Dec 2026): the system bar; the numbers that matter; equity beside the indices; every book,
   * real money first, then each book's positions with their Exit; the strategies beside the event stream; the market
   * read, manual trade and the pre-open cues (first before 09:15) after.
   */
  return (
    <div className="space-y-4">
      <AlertBanner />
      <SystemBar s={s} canAct={canAct} onAction={(path) => action.mutate(path)} />
      {action.error && <ErrorNote error={action.error} />}
      {killed && !s.dailyLossOverriddenBy && (
        <p className="text-sm text-muted">
          Releasing the daily-loss switch overrides today's loss limit (₹{(s.dailyLossLimit ?? 0).toLocaleString("en-IN")})
          for the rest of the day: entries are no longer refused for the day's loss.
          {s.dailyLossAutoRelease && (s.dailyLossReleasesLeft ?? 0) > 0
            && <> The application may also release it itself for the first A-grade signal.</>}
        </p>
      )}
      {s.dailyLossOverriddenBy && (
        <p className="text-sm text-warn">
          Daily loss limit (₹{(s.dailyLossLimit ?? 0).toLocaleString("en-IN")}) overridden by {s.dailyLossOverriddenBy}
          {" "}for the rest of today; day so far ₹{(s.dayPnl ?? 0).toLocaleString("en-IN")}.
        </p>
      )}

      {canAct && <ReplayControls s={s} />}
      {beforeOpen && <CuesPanel />}

      <KpiRow s={s} equity={equity.data} />
      {/* real money first, right under the key numbers (user 11 Dec 2026, option A) */}
      <LiveBooks />
      <FoldedPaper account={s.account ?? "PAPER-1"} open={s.openPositions ?? []}>
        <PaperPositions account={s.account ?? "PAPER-1"} date={s.date ?? ""} openRows={s.openPositions ?? []}
          closedRows={s.closedPositions ?? []} />
      </FoldedPaper>
      <div className="flex flex-wrap items-start gap-4">
        <div className="min-w-0 flex-[999_1_40rem]"><EquityCurvePanel today={s} /></div>
        <div className="min-w-0 flex-[1_1_22rem] lg:max-w-[28rem]"><IndexCards s={s} /></div>
      </div>

      <BooksTable />

      <div className="flex flex-wrap items-start gap-4">
        <div className="min-w-0 flex-[999_1_40rem]"><StrategyTable s={s} /></div>
        <div className="min-w-0 flex-[1_1_22rem] lg:max-w-[28rem]"><EventStream s={s} /></div>
      </div>

      <LiveMarketRead date={s.date} views={s.strategy ?? {}} positions={s.openPositions ?? []} live={s.status === "RUNNING"} />
      <ManualTradePanel />
      {!beforeOpen && <CuesPanel />}
    </div>
  );
}

const ORDER = ["NIFTY", "SENSEX", "BANKNIFTY"];
const rank = (u: string) => (ORDER.includes(u) ? ORDER.indexOf(u) : ORDER.length);
const byOrder = (a: string, b: string) => rank(a) - rank(b) || a.localeCompare(b);

/** The market read of each index (what our data shows now; not a forecast), with its strategies' stages. */
function LiveMarketRead({ date, views, positions, live }: { date?: string; views: Record<string, StrategyView>; positions: Status["openPositions"]; live: boolean }) {
  const entries = Object.entries(views).map(([key, view]) => ({ ...splitDecisionKey(key), view }));
  const underlyings = [...new Set(entries.map((e) => e.underlying))].sort(byOrder);
  const cells: MatrixCell[] = entries.map((e) => ({ strategy: e.strategy, underlying: e.underlying, time: e.view.time,
    ce: parseSide(e.view.CE), pe: parseSide(e.view.PE) }));
  if (underlyings.length === 0) return null;
  return (
    <MarketRead date={date} live={live} positions={positions ?? []} items={underlyings.map((u) => ({
      underlying: u, view: entries.find((e) => e.underlying === u)!.view,
      strategies: cells.filter((c) => c.underlying === u).map((c) => ({ strategy: c.strategy, ce: c.ce, pe: c.pe })),
    }))} />
  );
}

function IndexTiles({ items, note }: { items: { underlying: string; spot: number | null; time: string; state: MarketState }[]; note?: string }) {
  return (
    <div className="grid gap-4 lg:grid-cols-2">
      {items.map((i) => (
        <MarketCard key={i.underlying} spot={i.spot} time={i.time} state={i.state}
          title={<Link to={`/index/${i.underlying}`} className="hover:underline">{i.underlying}{note && <span className="ml-2 text-xs font-normal text-muted">{note}</span>}</Link>}
          right={<span className="flex items-center gap-3 text-xs text-muted">
            <span>{i.time} IST · {i.state?.label ? i.state.label + " · " : ""}{i.state?.regime}</span>
            <Link to={`/index/${i.underlying}`} className="text-accent hover:underline">chart, surges →</Link>
          </span>} />
      ))}
    </div>
  );
}


const SESSION_KINDS = [
  { mode: "PAPER_LIVE", label: "Live" },
  { mode: "PAPER_REPLAY", label: "Replay" },
] as const;

/**
 * A finished session of the chosen kind (the most recent unless another is picked), read-only from the
 * database: how it ended (P&L, trades, the last stage of every index and strategy), never mistaken for
 * a running session.
 */
function LastSession({ canAct }: { canAct: boolean }) {
  const [mode, setMode] = useState<string>("PAPER_LIVE");
  const [picked, setPicked] = useState<number | null>(null);
  const sessions = useQuery({ queryKey: ["sessions"], queryFn: () => get<SessionRow[]>("/api/sessions") });
  const ofMode = (sessions.data ?? []).filter((row) => row.mode === mode && (mode !== "PAPER_LIVE" || isPrimaryLive(row)));
  const session = ofMode.find((row) => row.id === picked) ?? ofMode[0];
  const id = session?.id;
  const last = useQuery({
    queryKey: ["last-decisions", id], enabled: id != null,
    queryFn: () => get<LastDecisionRow[]>(`/api/sessions/${id}/last-decisions`),
  });
  const positions = useQuery({
    queryKey: ["positions", id], enabled: id != null,
    queryFn: () => get<TradePositionRow[]>(`/api/sessions/${id}/positions`),
  });
  const rejections = useQuery({
    queryKey: ["rejections", id], enabled: id != null,
    queryFn: () => get<RejectionRow[]>(`/api/sessions/${id}/rejections`),
  });

  const toggle = (
    <div className="flex min-w-0 flex-wrap gap-1 text-xs">   {/* wraps on a phone (mobile phase 0) */}
      {SESSION_KINDS.map((kind) => (
        <button key={kind.mode} type="button" onClick={() => { setMode(kind.mode); setPicked(null); }}
          className={`rounded border px-2 py-1 ${mode === kind.mode ? "border-accent bg-accent/10 font-semibold" : "border-line text-muted"}`}>
          {kind.label}
        </button>
      ))}
      {ofMode.length > 1 && (
        <select aria-label="Session" value={session?.id ?? ""} onChange={(e) => setPicked(Number(e.target.value))}
          className="num min-w-0 max-w-full rounded border border-line bg-panel px-1 py-1">
          {ofMode.slice(0, 60).map((row) => (
            <option key={row.id} value={row.id}>
              #{row.id} · {row.session_date} · {row.code_version}
            </option>
          ))}
        </select>
      )}
    </div>
  );
  if (sessions.isLoading) return <Loading what="last session" />;
  if (sessions.error) return <ErrorNote error={sessions.error} />;
  if (!session) {
    return (
      <Panel title="Last session" right={toggle}>
        <p className="text-sm text-muted">No {mode === "PAPER_LIVE" ? "live" : "replay"} session recorded yet.</p>
      </Panel>
    );
  }
  const strategies = session.strategy_id.split("+").filter(Boolean);
  const several = strategies.length > 1;
  const summary = session.summary ?? {};
  const statusTone = session.status === "DONE" ? "muted" : session.status === "RUNNING" ? "up" : "warn";
  const closed = positions.data ?? [];
  const trades = groupTrades(closed);

  return (
    <div className="space-y-4">
      <Panel
        title={<>{session.id === ofMode[0]?.id ? "Last" : "Earlier"} {mode === "PAPER_LIVE" ? "live" : "replay"} session · #{session.id} · {session.session_date}{" "}
          <span className="ml-1 rounded bg-panel-2 px-1.5 py-0.5 text-xs font-normal text-muted">finished · not live</span></>}
        right={toggle}
      >
        <div className="grid grid-cols-2 gap-4 sm:grid-cols-3 lg:grid-cols-6">
          <Stat label="Status" value={session.status} tone={statusTone} />
          <Stat label="Net P&L (after costs)" value={<Pnl value={summary.net ?? null} />} />
          {/* a straddle is one trade: count trades and wins over grouped legs, not positions */}
          <Stat label="Trades" value={trades.length} />
          <Stat label="Wins" value={positions.isLoading ? "–" : trades.filter((t) => t.net > 0).length} />
          <Stat label="Costs" value={rupees(summary.costs)} tone="muted" />
          <Stat label="Market events" value={summary.events != null ? summary.events.toLocaleString("en-IN") : "–"} tone="muted" />
        </div>
        <dl className="mt-4 grid gap-x-6 gap-y-1 text-xs sm:grid-cols-2">
          <div className="flex gap-2"><dt className="text-muted">Strategies</dt><dd className="num">{strategies.join(", ")}</dd></div>
          <div className="flex gap-2"><dt className="text-muted">Feed</dt><dd className="num">{session.feed}</dd></div>
          <div className="flex gap-2"><dt className="text-muted">Ran (IST)</dt>
            <dd className="num">{session.started_at?.slice(0, 16)} → {session.ended_at?.slice(11, 16) ?? "–"}</dd></div>
          <div className="flex gap-2"><dt className="text-muted">Code</dt><dd className="num">{session.code_version}</dd></div>
        </dl>
        {session.error && <p className="mt-3 text-xs text-warn">{session.error}</p>}
        {canAct && <p className="mt-3 text-xs">
          <Link to={`/sessions/${session.id}`} className="text-accent underline">Charts, every decision and orders →</Link>
        </p>}
      </Panel>

      {last.isLoading ? <Loading what="final stages" /> : last.error ? <ErrorNote error={last.error} /> : (
        (last.data ?? []).length === 0 ? (
          <Panel title="How each index ended"><p className="text-sm text-muted">No decisions were recorded.</p></Panel>
        ) : (() => {
          const rows = last.data!;
          const underlyings = [...new Set(rows.map((r) => r.underlying))].sort(byOrder);
          return (
            <>
              <IndexTiles note="at close" items={underlyings.map((u) => {
                const r = rows.find((x) => x.underlying === u)!;
                return { underlying: u, spot: r.spot, time: r.t, state: r.state };
              })} />
              <Panel title="How each strategy ended">
                <StrategyMatrix underlyings={underlyings} cells={rows.map((r) => ({ strategy: r.strategy_id, underlying: r.underlying,
                  time: r.t, ce: storedScores(r.ce_scores, r.ce_stage), pe: storedScores(r.pe_scores, r.pe_stage) }))} />
              </Panel>
            </>
          );
        })()
      )}

      <Panel title="Trades">
        <TradesTable rows={closed} showStrategy={several} empty="No trades in this session." />
      </Panel>
      {(rejections.data ?? []).length > 0 && (
        <Panel title={`Refusals (${rejections.data!.length})`}>
          <ul className="num max-h-48 space-y-1 overflow-y-auto text-xs">
            {rejections.data!.map((r, i) => (
              <li key={i}>{r.at.slice(11, 19)} {r.underlying}{several && r.strategy_id ? ` · ${r.strategy_id}` : ""} {r.intent}: {r.reason}</li>
            ))}
          </ul>
        </Panel>
      )}
    </div>
  );
}

/** "2026-09-28T09:00+05:30[Asia/Kolkata]" → "Mon 28 Sep 09:00". */
function formatStart(value: string): string {
  const m = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}:\d{2})/.exec(value);
  if (!m) return value;
  const date = new Date(Date.UTC(Number(m[1]), Number(m[2]) - 1, Number(m[3])));
  const day = date.toLocaleDateString("en-IN", { weekday: "short", day: "numeric", month: "short", timeZone: "UTC" });
  return `${day} ${m[4]}`;
}

/**
 * The engine's paper session (PAPER-1), folded for the owner (user 11 Dec 2026, option A: real money first): one line with
 * what is open and its P&amp;L; a click opens the same panel as before. The choice lasts for this browser.
 */
function FoldedPaper({ account, open, children }: { account: string; open: PositionRow[]; children: ReactNode }) {
  const [shown, setShown] = useState(() => { try { return window.localStorage.getItem("overview-paper-open") === "1"; } catch { return false; } });
  const flip = () => setShown((v) => { try { window.localStorage.setItem("overview-paper-open", v ? "0" : "1"); } catch { /* none */ } return !v; });
  const live = open.filter((p) => p.quantity > 0);
  const pnl = live.reduce((t, p) => t + (p.unrealised ?? (p.bid != null ? (p.bid - p.averageCost) * p.quantity : 0)), 0);
  return (
    <div className="space-y-2">
      <button type="button" onClick={flip} aria-expanded={shown}
        className="flex w-full flex-wrap items-center justify-between gap-2 rounded-lg border border-line bg-panel px-4 py-2.5 text-left text-sm shadow-sm">
        <span className="flex items-center gap-2"><span className="w-3 text-muted">{shown ? "▾" : "▸"}</span>
          <span className="rounded-full border border-amber-300 bg-amber-50 px-2 py-0.5 text-[11px] font-bold text-amber-700">PAPER</span>
          <b className="whitespace-nowrap">{account}</b> <span className="text-muted">· the live set&apos;s own paper · {live.length} open</span>
          {live.length > 0 && <span className={`num font-semibold ${pnl > 0 ? "text-up" : pnl < 0 ? "text-down" : ""}`}>
            {pnl > 0 ? "+" : pnl < 0 ? "−" : ""}₹{Math.abs(Math.round(pnl)).toLocaleString("en-IN")}</span>}</span>
        <span className="text-xs text-muted">{shown ? "hide" : "show its positions and trades"}</span>
      </button>
      {shown && children}
    </div>
  );
}

