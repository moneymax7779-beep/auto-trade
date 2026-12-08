import { Fragment, useEffect, useId, useMemo, useRef, useState, useSyncExternalStore, type KeyboardEvent as ReactKeyboardEvent, type PointerEvent, type ReactNode } from "react";
import { useQuery } from "@tanstack/react-query";
import { get, type SessionStructure } from "../api";
import { ErrorNote, Loading, Panel } from "./ui";
import {
  LEVEL_COLORS, LevelTogglesBar, auctionWindow, levelColor, mergeLevels, shiftTime, tagName, useCloseAuction, useLevels, useLevelToggles, useMaxPain, visibleLevels,
  visibleZones, NO_LEVELS, type LevelToggles, type LevelsData,
} from "./levels";
import { CHART_DAY_START, chartDayEnd, presetView, useChartView, useLinkedTime, type View, useMoment } from "./chartView";
import { tradeResult, type ChartTrade } from "./TimelineChart";
import { TradeDetail, useTradeContext, type TradeContext } from "./TradeInspector";
import { useLiveBars, withLiveCloses } from "./liveTicks";
import { strategyShort } from "./strategies";
import {
  EMA9_COLOR, EMA20_3M_COLOR, STOP_COLOR, StructureTogglesBar, TARGET_COLOR, useStructure, useStructureToggles, NO_STRUCTURE, type StructureToggles,
} from "./structure";
import { candleAt, candlesFor, minuteBars, TIMEFRAMES, useTimeframe } from "./chartCandles";
import { FLOAT_TOP_ATTR } from "./FloatingPanel";

/** One option side's flow around a surge: ATM ± 2 total OI change and the ATM mid before / after. */
interface SideFlow { oi: number; pct: number; mid0: number; mid1: number; bid: number; ask: number; label: string; score: number }
type Flow = "bullish" | "bearish" | "mixed";
interface Surge {
  t: string; vol: number; x: number; spot: number | null; atm?: number; flow: Flow;
  futures?: { oi: number; pct: number; px: number; label: string; score: number };
  CE?: SideFlow; PE?: SideFlow;
  /** Futures quantity in minute t bought at the ask / sold at the bid (estimate; boughtPct of the classified part). */
  aggressor?: { bought: number; sold: number; unclassified: number; boughtPct: number | null };
  /** Index points after the flow is known (from the close of t+1): +5 / +15 / +30 min, best / worst close within 15 min. */
  from?: string; move5?: number | null; move15: number | null; move30: number | null; best15?: number | null; worst15?: number | null;
}
interface UnderlyingSurges {
  underlying: string; index: [string, number][]; volume?: [string, number, number | null][]; surges: Surge[];
  historyAvailable: boolean; futuresExpiry: string | null; optionsExpiry: string | null;
}
interface SurgeReport { date: string | null; underlyings: UnderlyingSurges[] }

interface Filters { flows: Flow[]; minX: number }
const FILTER_KEY = "surge-panel-filters";
const DEFAULT_FILTERS: Filters = { flows: ["bullish", "bearish", "mixed"], minX: 5 };
const THRESHOLDS = [5, 10, 20];
const FLOWS: Flow[] = ["bullish", "bearish", "mixed"];

const nf = (n: number | null | undefined, d = 0) =>
  n == null ? "–" : n.toLocaleString("en-IN", { minimumFractionDigits: d, maximumFractionDigits: d });
const signed = (n: number | null | undefined, d = 1) =>
  n == null ? "–" : `${n > 0 ? "+" : n < 0 ? "−" : ""}${nf(Math.abs(n), d)}`;
const tone = (n: number | null | undefined) => (n == null || n === 0 ? "" : n > 0 ? "text-up" : "text-down");
const minutes = (t: string) => { const [h, m] = t.split(":").map(Number); return h * 60 + m; };
/** Seconds of an IST "HH:mm[:ss]" time. */
const secsOf = (t: string) => { const [h, m, s] = t.split(":").map(Number); return h * 3600 + m * 60 + (s || 0); };
const hhmm = (m: number) => `${String(Math.floor(m / 60)).padStart(2, "0")}:${String(m % 60).padStart(2, "0")}`;
const flowColor = (f: Flow) => (f === "bullish" ? "var(--color-up)" : f === "bearish" ? "var(--color-down)" : "var(--color-muted)");
/** Short labels so one minute fits one table row. */
const SHORT: Record<string, string> = {
  "short covering": "short cover", "long unwinding": "long unwind", "long build": "long build",
  "short build": "short build", writing: "writing", buying: "buying", flat: "flat",
};
const short = (label?: string) => (label ? SHORT[label] ?? label : "–");

function loadFilters(): Filters {
  try {
    const raw = localStorage.getItem(FILTER_KEY);
    if (raw) {
      const f = JSON.parse(raw) as Filters;
      if (Array.isArray(f.flows) && typeof f.minX === "number") return f;
    }
  } catch { /* private window or blocked storage: defaults */ }
  return DEFAULT_FILTERS;
}
function saveFilters(f: Filters) {
  try { localStorage.setItem(FILTER_KEY, JSON.stringify(f)); } catch { /* not persisted */ }
}

/** Consecutive surge minutes (gaps of at most 2 minutes) read as one burst. */
/** A change of direction inside a burst: one directional minute's flow, then the next directional minute's opposite. */
interface Flip { from: Flow; to: Flow; fromT: string; toT: string }
interface Burst { start: string; end: string; surges: Surge[]; peak: number; volume: number; flows: Record<Flow, number>; flips: Flip[] }
function bursts(surges: Surge[]): Burst[] {
  const out: Burst[] = [];
  for (const s of [...surges].sort((a, b) => minutes(a.t) - minutes(b.t))) {
    const last = out[out.length - 1];
    if (last && minutes(s.t) - minutes(last.end) <= 2) {
      last.end = s.t; last.surges.push(s); last.peak = Math.max(last.peak, s.x); last.volume += s.vol; last.flows[s.flow]++;
    } else {
      out.push({ start: s.t, end: s.t, surges: [s], peak: s.x, volume: s.vol, flips: [],
        flows: { bullish: s.flow === "bullish" ? 1 : 0, bearish: s.flow === "bearish" ? 1 : 0, mixed: s.flow === "mixed" ? 1 : 0 } });
    }
  }
  // consecutive minutes read with overlapping t-1 -> t+1 windows: a bearish minute then a bullish one is the turn
  // between them (e.g. put sellers covering into the low, then put holders selling out of it), not a contradiction
  for (const b of out) {
    let previous: Surge | undefined;
    for (const s of b.surges) {
      if (s.flow === "mixed") continue;
      if (previous && previous.flow !== s.flow) b.flips.push({ from: previous.flow, to: s.flow, fromT: previous.t, toT: s.t });
      previous = s;
    }
  }
  return out;
}
const dominant = (b: Burst): Flow =>
  b.flows.bullish > b.flows.bearish && b.flows.bullish >= b.flows.mixed ? "bullish"
    : b.flows.bearish > b.flows.bullish && b.flows.bearish >= b.flows.mixed ? "bearish" : "mixed";

/**
 * Futures-volume surges (≥ 5 × the same minute's normal) with futures and ATM ± 2 options OI flow, refreshed
 * while a session runs. Display only: no strategy uses it.
 */
/** Stepping between days from the chart: the neighbouring days with data, and how to open one. */
export interface DayNav { prev?: string; next?: string; go: (day: string) => void }
const shortDay = (d: string) => new Date(`${d}T00:00:00Z`).toLocaleDateString("en-IN", { day: "numeric", month: "short", timeZone: "UTC" });

/**
 * A replay's chart as of its own clock (user, 5 Nov 2026: "see the replay moving on the chart as well like live"): the
 * day's data cut at {@code until} ("HH:mm:ss", the replay's last event), so the chart grows as the replay runs. A minute
 * bar (price, volume, surge) shows once its minute has closed, as live: its close is not known before.
 */
function cutDay(u: UnderlyingSurges, until: string): UnderlyingSurges {
  const end = secsOf(until);
  const closed = (t: string) => secsOf(t) + 60 <= end;
  // a minute later than t, closed by the replay's clock
  const done = (t: string, minutes: number) => secsOf(t) + minutes * 60 + 60 <= end;
  return { ...u, index: u.index.filter(([t]) => closed(t)), volume: u.volume?.filter(([t]) => closed(t)),
    // as live: a surge shows once minute t + 1 has closed (its flow is read then), and each outcome once its horizon has
    // (code review 5 Nov 2026: the finished day's outcomes showed the moment the surge did)
    surges: u.surges.filter((s) => done(s.t, 1)).map((s) => (s.from ? {
      ...s, move5: done(s.from, 5) ? s.move5 : null, move15: done(s.from, 15) ? s.move15 : null,
      move30: done(s.from, 30) ? s.move30 : null, best15: done(s.from, 15) ? s.best15 : null, worst15: done(s.from, 15) ? s.worst15 : null,
    } : s)) };
}

/**
 * The day's levels known by {@code until}: a level or zone from the moment it is known ("from"), the VWAP / EMA20
 * lines up to the last closed minute.
 */
function cutLevels(l: LevelsData | undefined, until: string): LevelsData | undefined {
  if (!l) return l;
  const end = secsOf(until), known = (t: string) => secsOf(t) <= end, closed = (t: string) => secsOf(t) + 60 <= end;
  return { ...l, levels: l.levels.filter((x) => known(x.from)),
    // a zone as it stood by the clock: its band and touches after the last touch confirmed by then (a step's minute
    // has closed), not the day's final ones
    zones: l.zones.flatMap((z) => {
      if (!z.steps) return known(z.from) ? [z.until && !known(z.until) ? { ...z, until: null } : z] : [];
      const step = [...z.steps].reverse().find(([t]) => closed(t));
      if (!step) return [];
      return [{ ...z, lo: step[1], hi: step[2], touches: step[3], until: z.until && closed(z.until) ? z.until : null }];
    }),
    lines: { vwap: l.lines.vwap.filter(([t]) => closed(t)), ema20: l.lines.ema20.filter(([t]) => closed(t)) } };
}

/**
 * ma-cross's structure known by {@code until}: a 3-minute candle once it has closed, an EMA point at its bar's close (its
 * stamp), a trade from its entry minute and its exit only once reached.
 */
function cutStructure(s: SessionStructure | undefined, until: string): SessionStructure | undefined {
  if (!s) return s;
  const end = secsOf(until), known = (t: string) => secsOf(t) <= end;
  return { ...s, candles: s.candles.filter(([t]) => secsOf(t) + 180 <= end), minutes: s.minutes?.filter(([t]) => secsOf(t) + 60 <= end),
    ema9: s.ema9.filter(([t]) => known(t)),
    ema20: s.ema20.filter(([t]) => known(t)), swings: s.swings.filter((w) => known(w.at)),
    trades: s.trades.filter((tr) => known(tr.at)).map((tr) => (tr.exit && !known(tr.exit) ? { ...tr, exit: null } : tr)) };
}

export function SurgePanel({ live, date, underlying, nav, trades = NO_TRADES, until, sessionId, plain = false, percent = plain, drawing, desk, waiting, floating }: { live?: boolean; date?: string; underlying?: string; nav?: DayNav;
  /** windows floating over this index's chart while it is expanded (the OI tape and strikes), and their toolbar toggles */
  floating?: Floating;
  /** what the live chart says while it has no index data yet (a replay still reading its day, a session before 09:15) */
  waiting?: string;
  /** chart orders' lines on this index's price pane (its live day only) */
  drawing?: ChartDrawing;
  /** the chart-order desk (draw buttons, ticket, orders), shown right above this index's chart so it sits by the lines */
  desk?: ReactNode;
  /** the day's trades on this index, drawn on the price chart (entry arrow, exit square, the index from entry to exit) */
  trades?: ChartTrade[];
  /** a running replay's clock: the chart shows the day up to it */
  until?: string;
  /** the session whose trades are drawn: a trade's marker opens its entry / exit data, a pinned minute the session then */
  sessionId?: number;
  /**
   * A member's chart (user, 10 Nov 2026: everyone but the owner sees "the chart and trades, nothing more"): the index,
   * its futures volume and the trades; no surges, levels, lines, premium, structure, inspector or surge table.
   */
  plain?: boolean;
  /**
   * each trade's result as % of premium (a member's chart: the live set's rupees are its ₹5 L model account's, user
   * 23 Nov 2026); a member's plain chart, and their full view with the owner's switch on (28 Nov 2026)
   */
  percent?: boolean }) {
  const q = useQuery({
    queryKey: ["surges", date ?? "latest"],
    queryFn: () => get<SurgeReport>(`/api/surges${date ? `?date=${date}` : ""}`),
    refetchInterval: live ? 30_000 : false,
  });
  const [filters, setFilters] = useState<Filters>(loadFilters);
  const update = (f: Filters) => { setFilters(f); saveFilters(f); };
  // the desk (a replay's controls, the chart orders) stays on screen while the chart loads or fails: Pause, Restart and
  // Exit now must never depend on the surge report (review 29 Nov 2026)
  if (q.isLoading) return <>{desk}<Loading what="futures surges" /></>;
  if (q.error) return <>{desk}<ErrorNote error={q.error} /></>;
  const r = q.data!;
  if (!r.date) return desk ? <>{desk}</> : null;
  if (underlying && !r.underlyings.some((u) => u.underlying === underlying)) {
    return <Panel title={plain ? `${underlying} · ${r.date}` : `${underlying} · futures surges`}>{desk}<p className="text-sm text-muted">No {underlying} {plain ? "chart" : "surge"} data for {r.date}.</p></Panel>;
  }
  return (
    <div className="space-y-4">
      {r.underlyings.filter((u) => !underlying || u.underlying === underlying).map((u) => (
        <UnderlyingSurgesPanel key={u.underlying} date={r.date!} data={until ? cutDay(u, until) : u} live={live} until={until} sessionId={sessionId}
          filters={filters} onFilters={update} nav={nav} plain={plain} percent={percent}
          trades={u.underlying === underlying ? trades : NO_TRADES} drawing={u.underlying === underlying ? drawing : undefined}
          desk={u.underlying === underlying ? desk : undefined} waiting={waiting} floating={u.underlying === underlying ? floating : undefined} />
      ))}
    </div>
  );
}

function UnderlyingSurgesPanel({ date, data: polled, live, until, sessionId, filters, onFilters, nav, trades, plain, percent, drawing, desk, waiting, floating }:
  { date: string; data: UnderlyingSurges; live?: boolean; until?: string; sessionId?: number; filters: Filters; onFilters: (f: Filters) => void;
    nav?: DayNav; trades: ChartTrade[]; plain: boolean; percent: boolean; drawing?: ChartDrawing; desk?: ReactNode; waiting?: string; floating?: Floating }) {
  // the pushed price (live and paced replays): the last minute moves as the index does, between the 30-second refreshes
  const pushed = useLiveBars(polled.underlying, date, !!live);
  const data = useMemo(() => (pushed.bars ? { ...polled, index: withLiveCloses(polled.index, pushed.bars, until, date) } : polled),
    [polled, pushed.bars, pushed.version, until, date]);
  const [picked, setPicked] = useState<ChartTrade | null>(null);
  // the trades and finished chart orders can be hidden to read the chart (user 23 Nov 2026: "I should be able to hide the
  // trades taken"); a draft or working chart order's lines stay, they are what is being placed
  const [showTrades, setShowTrades] = useShowTrades();
  // one trade or finished chart order can be hidden on its own (user 23 Nov 2026: "I should be able to hide specific trade
  // from the chart"): its button beside the toggle; kept in the browser per day and index
  const [hidden, toggleHidden, showAll] = useHiddenTrades(`${date}|${polled.underlying}`);
  const shownTrades = showTrades ? trades.filter((t) => !hidden.has(tradeKey(t))) : NO_TRADES;
  const shownDrawing = !drawing?.boxes?.length ? drawing
    : { ...drawing, boxes: showTrades ? drawing.boxes.filter((bx) => !hidden.has(`box:${bx.key}`)) : [] };
  const tradesToggle = <TradesToggle on={showTrades} onChange={setShowTrades} count={trades.length + (drawing?.boxes?.length ?? 0)}
    trades={trades} boxes={drawing?.boxes ?? []} hidden={hidden} onToggle={toggleHidden} onShowAll={showAll} percent={percent} />;
  const contexts = useTradeContext(sessionId, !!live, picked != null);
  // a chart trade is the stored trade of the same strategy and side that opened in the same minute
  // the trade's row: same index, side and strategy, opened within a minute of the marker (an open trade's row carries the
  // decision's time, its marker the fill's, a second or two later and possibly in the next minute); the closest wins
  const pickedContext: TradeContext | undefined = picked ? (contexts.data ?? [])
    .filter((c) => c.underlying === data.underlying && (picked.side === "STRADDLE" || c.option_side === picked.side)
      && (!c.strategy_id || strategyShort(c.strategy_id) === picked.who)
      && Math.abs(secsOf(c.opened_at.slice(11, 19)) - secsOf(picked.from)) <= 90)
    .sort((x, y) => Math.abs(secsOf(x.opened_at.slice(11, 19)) - secsOf(picked.from)) - Math.abs(secsOf(y.opened_at.slice(11, 19)) - secsOf(picked.from)))[0]
    : undefined;
  const shown = useMemo(
    () => data.surges.filter((s) => filters.flows.includes(s.flow) && s.x >= filters.minX),
    [data.surges, filters],
  );
  const groups = useMemo(() => bursts(shown), [shown]);
  const [selected, setSelected] = useState<string | null>(null);
  const [tableOpen, setTableOpenState] = useState(() => { try { return localStorage.getItem(TABLE_KEY) === "open"; } catch { return false; } });
  const setTableOpen = (open: boolean) => {
    setTableOpenState(open);
    if (!open) setSelected(null);                         // a selected surge keeps the table open
    try { localStorage.setItem(TABLE_KEY, open ? "open" : "closed"); } catch { /* not kept */ }
  };
  const fetched = useLevels(date, data.underlying, live, !plain);
  const levels = { ...fetched, data: until ? cutLevels(fetched.data, until) : fetched.data };
  const [toggles, setToggles] = useLevelToggles();
  // ma-cross's view (6 Nov 2026, as on the session page): the session's structure with its trades' stops for the operator,
  // the day's alone otherwise
  const [structureToggles, setStructureToggles] = useStructureToggles();
  const structureQuery = useStructure(date, data.underlying, sessionId, live, !plain);
  const structure = until ? cutStructure(structureQuery.data, until) : structureQuery.data;
  const count = (f: Flow) => data.surges.filter((s) => s.flow === f).length;
  if (plain) {
    return (
      <Panel title={<>{data.underlying} · {date}
        {live && <span className="ml-2 text-xs font-normal text-muted">
          {pushed.streaming ? <><span className="mr-1 inline-block h-1.5 w-1.5 rounded-full bg-up align-middle" />live</> : "updates every 30 s"}
        </span>}</>}>
        <div className="mb-2 flex flex-wrap items-center gap-1 text-xs">{tradesToggle}</div>
        {/* a member's manual buy line (7 Dec 2026), right above the chart as on the full page */}
        {desk}
        <SurgeChart date={date} live={live} until={until} nav={nav} waiting={waiting} data={data} shown={NO_SURGES} groups={NO_BURSTS} selected={null}
          onSelect={() => {}} levels={undefined} toggles={NO_LEVELS} trades={shownTrades} structure={undefined}
          structureToggles={NO_STRUCTURE} plain />
      </Panel>
    );
  }
  return (
    <Panel
      title={<>{data.underlying} · futures surges and OI flow · {date}
        {live && <span className="ml-2 text-xs font-normal text-muted">
          {pushed.streaming
            ? <><span className="mr-1 inline-block h-1.5 w-1.5 rounded-full bg-up align-middle" />price live (pushed); volume and surges every 30 s</>
            : "updates every 30 s; a surge shows once the next minute closes"}</span>}</>}
      right={<span className="text-xs text-muted num">{data.surges.length} surges · {count("bullish")} bullish · {count("bearish")} bearish · {count("mixed")} mixed</span>}
    >
      {!data.historyAvailable && <p className="mb-2 text-xs text-warn">No futures volume history for the previous sessions (zt-tiger-v2 or own capture), so surges cannot be ranked.</p>}
      {/* the chart's settings (trades, surge filters, levels, ma-cross layers, the hit rate) close to one line and open again
          (user 2 Dec 2026: "is it possible to minimize like close and expand"); the choice is kept in the browser and the
          settings themselves stay as set while closed */}
      <SettingsFold summary={<>
        <span>trades {showTrades ? `shown (${trades.length + (drawing?.boxes?.length ?? 0)})` : "hidden"}</span>
        <span>surges {filters.flows.length === 3 ? "all" : filters.flows.join(" + ")} ≥ {filters.minX}×</span>
        <span>levels {levelsOn(toggles)} on</span>
        <span>ma-cross {[structureToggles.emas && "EMAs", sessionId != null && structureToggles.stops && "stops"].filter(Boolean).join(" + ") || "off"}</span>
      </>}>
        <div className="mb-2 flex flex-wrap items-center gap-1 text-xs">{tradesToggle}</div>
        <Toolbar filters={filters} onFilters={onFilters} data={data} />
        <div className="mb-2 flex flex-wrap items-center gap-3">
          <LevelTogglesBar toggles={toggles} onChange={setToggles} />
          <StructureTogglesBar toggles={structureToggles} onChange={setStructureToggles} stops={sessionId != null} candles={false} />
        </div>
        <HitRate surges={data.surges} />
        {data.underlying === "SENSEX" && (
          <p className="mb-2 text-xs text-warn">SENSEX futures trade thinly (hundreds to a few thousand contracts a minute), so its surges rest on small volumes.</p>
        )}
      </SettingsFold>
      {desk}
      <SurgeChart date={date} live={live} until={until} nav={nav} waiting={waiting} data={data} shown={shown} groups={groups} selected={selected} percent={percent}
        onSelect={setSelected} levels={levels.data} toggles={toggles} trades={shownTrades} onPickTrade={sessionId != null ? setPicked : undefined}
        structure={structure} structureToggles={structureToggles} onStructureToggles={setStructureToggles} drawing={shownDrawing}
        liveBars={pushed.bars} liveVersion={pushed.version} floating={floating} />
      {picked && sessionId != null && (
        <div className="mt-3">
          {pickedContext
            ? <TradeDetail trade={pickedContext} all={contexts.data ?? []} sessionId={sessionId} percent={percent} onClose={() => setPicked(null)} />
            : <p className="text-xs text-muted">{contexts.isLoading ? "Loading the trade's data…" : contexts.error
              ? `The trade's data is not available here (${String(contexts.error)}).` : "No stored data for this trade yet."}</p>}
        </div>
      )}
      {/* the pinned minute's panel (strategies, positions, features at that minute) is not shown (user 20 Nov 2026) */}
      <button type="button" aria-expanded={tableOpen || selected != null} onClick={() => setTableOpen(!(tableOpen || selected != null))}
        className="mt-3 flex items-center gap-1.5 text-sm font-semibold hover:text-accent">
        <span className="inline-block w-3 text-xs">{tableOpen || selected != null ? "▾" : "▸"}</span>
        Surge minutes <span className="text-xs font-normal text-muted">({groups.length})</span>
      </button>
      {(tableOpen || selected != null) && (
        <>
          <BurstTable groups={groups} index={data.index} live={live} selected={selected} onSelect={setSelected} />
          <p className="mt-2 text-xs text-muted">
            Surge: futures volume ≥ 5 × the median of the same minute over the previous 10 sessions. Flow compares the last
            quote of minute t−1 with minute t+1: futures OI ≥ 0.2 %; calls / puts: the ATM ± 2 strikes' OI ≥ 1 %, read with
            the ATM option's mid. Index moves are measured from the close of t+1, when the flow is first known. OI shows
            positions opening or closing, not who bought or sold. Trading this signal lost
            money over 18 sessions (docs/studies/2026-09-29-surge-oi-flow.md); today's hit rate is a description, not evidence.
          </p>
        </>
      )}
    </Panel>
  );
}

const SETTINGS_KEY = "surge-chart-settings";            // "open" / "closed" (default closed)

/** How many of the level layers are on (each toggle, zones unless off). */
function levelsOn(t: LevelToggles): number {
  return Object.entries(t).filter(([k, v]) => (k === "zones" ? v !== "off" : v === true)).length;
}

/** The chart's settings rows behind one line that opens and closes; closed, the line says what is set. */
function SettingsFold({ summary, children }: { summary: ReactNode; children: ReactNode }) {
  const [open, setOpenState] = useState(() => { try { return localStorage.getItem(SETTINGS_KEY) === "open"; } catch { return false; } });
  const setOpen = (v: boolean) => { setOpenState(v); try { localStorage.setItem(SETTINGS_KEY, v ? "open" : "closed"); } catch { /* not kept */ } };
  const id = `chart-settings-${useId().replace(/:/g, "")}`;
  return (
    <div className="mb-2">
      <button type="button" aria-expanded={open} aria-controls={open ? id : undefined} onClick={() => setOpen(!open)}
        className="flex min-h-9 w-full items-center gap-2 rounded border border-line bg-panel-2/40 px-3 py-1.5 text-left text-xs hover:border-accent">
        <span className="inline-block w-3 text-muted">{open ? "▾" : "▸"}</span>
        <span className="font-semibold">Chart settings</span>
        {!open && <span className="flex min-w-0 flex-1 flex-wrap gap-x-3 text-muted">{summary}</span>}
        <span className="ml-auto shrink-0 text-accent">{open ? "close" : "open"}</span>
      </button>
      {open && <div id={id} className="mt-2">{children}</div>}
    </div>
  );
}

const SHOW_TRADES_KEY = "surge-chart-show-trades";

/** Whether the chart draws the day's trades and finished chart orders; kept in the browser (on by default). */
function useShowTrades(): [boolean, (on: boolean) => void] {
  const [on, setOn] = useState<boolean>(() => {
    try { return localStorage.getItem(SHOW_TRADES_KEY) !== "off"; } catch { return true; }
  });
  const update = (next: boolean) => {
    setOn(next);
    try { localStorage.setItem(SHOW_TRADES_KEY, next ? "on" : "off"); } catch { /* not persisted */ }
  };
  return [on, update];
}

const HIDDEN_TRADES_KEY = "surge-chart-hidden-trades";
const HIDDEN_TRADES_MAX = 300;                      // the newest entries kept in the browser (older days drop off)
/** A chart trade's identity within a day and index: its number, side and entry time. */
const tradeKey = (t: ChartTrade) => `trade:${t.n}|${t.side}|${t.from}`;

/** The trades hidden one by one on this day and index ({@code scope}), kept in the browser. */
function useHiddenTrades(scope: string): [Set<string>, (key: string) => void, () => void] {
  const read = (): string[] => {
    try {
      const raw = localStorage.getItem(HIDDEN_TRADES_KEY);
      return raw ? (JSON.parse(raw) as string[]).filter((x) => typeof x === "string") : [];
    } catch { return []; }
  };
  const [all, setAll] = useState<string[]>(read);
  const write = (next: string[]) => {
    const kept = next.slice(-HIDDEN_TRADES_MAX);
    setAll(kept);
    try { localStorage.setItem(HIDDEN_TRADES_KEY, JSON.stringify(kept)); } catch { /* not persisted */ }
  };
  const prefix = `${scope}#`;
  const hidden = useMemo(() => new Set(all.filter((x) => x.startsWith(prefix)).map((x) => x.slice(prefix.length))), [all, prefix]);
  const toggle = (key: string) => {
    const full = prefix + key;
    write(all.includes(full) ? all.filter((x) => x !== full) : [...all, full]);
  };
  const showAll = () => write(all.filter((x) => !x.startsWith(prefix)));
  return [hidden, toggle, showAll];
}

function TradesToggle({ on, onChange, count, trades, boxes, hidden, onToggle, onShowAll, percent = false }: { on: boolean; onChange: (on: boolean) => void;
  count: number; trades: ChartTrade[]; boxes: DrawnBox[]; hidden: Set<string>; onToggle: (key: string) => void; onShowAll: () => void;
  /** a member's chart: each trade's result as % of premium, not the live set's model-account rupees */
  percent?: boolean }) {
  const chip = (key: string, label: string, color: string, title: string) => {
    const off = hidden.has(key);
    return (
      <button key={key} type="button" aria-pressed={!off} onClick={() => onToggle(key)} title={off ? `show ${title}` : `hide ${title}`}
        className={`num rounded-full border px-2 py-0.5 ${off ? "border-transparent text-muted line-through opacity-60" : "border-line"}`}
        style={off ? undefined : { color }}>{label}</button>
    );
  };
  const someHidden = trades.some((t) => hidden.has(tradeKey(t))) || boxes.some((bx) => hidden.has(`box:${bx.key}`));
  return (
    <>
      <button type="button" aria-pressed={on} onClick={() => onChange(!on)}
        title={on ? "hide the trades and finished chart orders to read the chart" : "show the trades and finished chart orders"}
        className={`rounded-full border px-2.5 py-1 ${on ? "border-line bg-panel-2" : "border-transparent text-muted opacity-60"}`}>
        trades{count > 0 ? ` (${count})` : ""}{on ? "" : " hidden"}
      </button>
      {on && trades.map((t) => chip(tradeKey(t), `#${t.n} ${t.who} ${t.to ? "" : "open "}${tradeResult(t, percent)}`,
        t.net >= 0 ? TRADE_UP : TRADE_DOWN, `trade #${t.n} ${t.who} (entry ${t.from})`))}
      {/* a traded box's label is empty (its trade marker reads "#n +₹…"): the chip names the order, never an empty button */}
      {on && boxes.map((bx) => chip(`box:${bx.key}`, bx.label || `#${bx.key}`, bx.colors.entry, `chart order ${bx.label || `#${bx.key}`}`))}
      {on && someHidden && <button type="button" className="text-accent underline" onClick={onShowAll}>show all</button>}
    </>
  );
}

function Toolbar({ filters, onFilters, data }: { filters: Filters; onFilters: (f: Filters) => void; data: UnderlyingSurges }) {
  const toggle = (f: Flow) => {
    const flows = filters.flows.includes(f) ? filters.flows.filter((x) => x !== f) : [...filters.flows, f];
    onFilters({ ...filters, flows: flows.length ? flows : [f] });
  };
  return (
    <div className="mb-3 flex flex-wrap items-center gap-x-4 gap-y-2 text-xs">
      <div className="flex items-center gap-1" role="group" aria-label="Flow filter">
        {FLOWS.map((f) => {
          const on = filters.flows.includes(f);
          return (
            <button key={f} type="button" aria-pressed={on} onClick={() => toggle(f)}
              className={`flex items-center gap-1.5 rounded-full border px-2.5 py-1 ${on ? "border-line bg-panel-2" : "border-transparent text-muted opacity-60"}`}>
              <i className="inline-block h-2.5 w-2.5 rounded-full"
                style={f === "mixed" ? { border: `1.5px solid ${flowColor(f)}` } : { background: flowColor(f) }} />
              {f}
            </button>
          );
        })}
      </div>
      <div className="flex items-center gap-1" role="group" aria-label="Minimum volume multiple">
        <span className="text-muted">min</span>
        {THRESHOLDS.map((x) => (
          <button key={x} type="button" aria-pressed={filters.minX === x} onClick={() => onFilters({ ...filters, minX: x })}
            className={`rounded px-2 py-1 num ${filters.minX === x ? "bg-panel-2 font-semibold" : "text-muted"}`}>≥{x}×</button>
        ))}
      </div>
      <span className="text-muted">futures {data.futuresExpiry ?? "–"} · options {data.optionsExpiry ?? "–"}</span>
    </div>
  );
}

/** Today's description: after bullish (bearish) flow, was the index higher (lower) 15 minutes later? */
function HitRate({ surges }: { surges: Surge[] }) {
  const rate = (f: Flow) => {
    const v = surges.filter((s) => s.flow === f && s.move15 != null);
    const right = v.filter((s) => (f === "bullish" ? s.move15! > 0 : s.move15! < 0)).length;
    return { n: v.length, right };
  };
  const b = rate("bullish"), r = rate("bearish");
  if (b.n + r.n === 0) return null;
  return (
    <p className="mb-2 text-xs text-muted">
      Today, index 15 min after the flow was known (close of t+1): bullish flow right <span className="num text-text">{b.right}/{b.n}</span>
      {" · "}bearish flow right <span className="num text-text">{r.right}/{r.n}</span>
    </p>
  );
}

const T = 10, GAP = 10, AXIS = 24;
const FULL_W = 1000;                                  // the viewBox width on a wide screen (scaled to fit)
/** Layout for a width: below FULL_W the chart is drawn 1:1 in pixels so text stays readable on a phone. */
export function layout(boxWidth: number | null, oneToOne = false) {
  // expanded (full screen) the chart is drawn 1:1 at any width, so it gains room instead of growing its text
  const W = boxWidth && (oneToOne || boxWidth < FULL_W) ? Math.max(280, Math.round(boxWidth)) : FULL_W;
  const narrow = W < 600;
  const L = narrow ? 48 : 60, R = narrow ? 84 : 104;   // the right gutter holds the price tags
  return { W, L, R, PW: W - L - R, narrow };
}
// the day's minutes: from 09:15 to the day's chart end (15:30 to 4 Dec 2026, 15:41 from 7 Dec: chartDayEnd)
const X0 = CHART_DAY_START;
const X_CAP = 30;                                     // the volume pane tops out at 30 × normal
const MIN_SPAN = 15;                                  // zoomed in no further than 15 minutes
const SIZES = { S: { price: 200, prem: 70, vol: 70 }, M: { price: 320, prem: 100, vol: 90 }, L: { price: 480, prem: 140, vol: 110 } } as const;
type Size = keyof typeof SIZES;
const SIZE_KEY = "surge-chart-size";
/** Windows floating over the expanded chart (3 Dec 2026: the OI tape and strikes) and their toggles in its toolbar. */
export interface Floating { panels: ReactNode; tools: ReactNode }
/** The indices whose chart is expanded (full screen), across the remount a day step causes. */
const EXPANDED = new Set<string>();
const expandListeners = new Set<() => void>();
const setExpanded = (underlying: string, on: boolean) => {
  if (EXPANDED.has(underlying) === on) return;
  if (on) EXPANDED.add(underlying); else EXPANDED.delete(underlying);
  expandListeners.forEach((f) => f());
};
/**
 * Whether this index's chart is expanded now (review 7 Dec 2026): the page's manual line steps aside while it is, so its
 * confirm never stays open behind the modal chart next to the floating buy window's own.
 */
export function useChartExpanded(underlying: string) {
  return useSyncExternalStore((f) => { expandListeners.add(f); return () => { expandListeners.delete(f); }; },
    () => EXPANDED.has(underlying));
}
const PRESETS: { label: string; span: number | null }[] = [{ label: "day", span: null }, { label: "2h", span: 120 }, { label: "1h", span: 60 }, { label: "30m", span: 30 }];

interface YRange { lo: number; hi: number }           // a stretched price axis; null = fit the visible minutes
interface Drag { kind: "pan" | "yscale" | "xscale" | "line"; x: number; y: number; view: View; yr: YRange; manualY: boolean; moved: boolean; id: number;
  /** kind "line": the drawn line held */
  key?: string;
  /**
   * kind "line": the pointer's screen position at the press and chart units per screen pixel then. A held line follows
   * the pointer's own movement on screen (review 30 Nov 2026: the legend row above the chart re-wrapped when the hover was
   * cleared, the chart shifted under a still pointer and the line was sent moved by the shift)
   */
  cx?: number; cy?: number; k?: number;
  /** kind "pan": the pointer's latest positions (chart units) and times, for the glide after it is let go */
  samples?: { x: number; t: number }[] }

/** One horizontal line drawn on the price pane by the trader (a chart order's entry, stop or target). */
export interface DrawnLine { key: string; price: number; color: string; label: string; dashed?: boolean; draggable?: boolean;
  /** the line's meaning when its colour is its trade's (a stop red, a target green): a mark at its left end and its handle */
  accent?: string }
/**
 * Chart orders on the price pane (14 Nov 2026): the lines to draw; {@code placing} (a side) while a click on the price
 * pane places a new order's entry ({@code onPlace} gets the price there); {@code onDrag} gets a draggable line's new
 * price when it is let go.
 */
export interface ChartDrawing { lines: DrawnLine[]; placing: string | null; onPlace: (price: number) => void;
  onDrag: (key: string, price: number) => void;
  /** finished chart orders (15 Nov 2026): their lines from arming to the end, the target and stop zones shaded */
  boxes?: DrawnBox[] }
/** A finished chart order as a trade box: entry, stop and target from {@code from} to {@code to} ("HH:mm:ss"). */
export interface DrawnBox { key: string; from: string; to: string; entry: number; stop: number; target: number; label: string;
  colors: { entry: string; stop: string; target: string };
  /** the profit and risk zones' fills when the lines are in the trade's own colour (default: the lines' colours) */
  zones?: { stop: string; target: string };
  /** false: the order never bought anything (cancelled, void, expired, refused, not filled): faint dashed lines, no zones */
  traded?: boolean }
/** "HH:mm[:ss]" in minutes of the day, to the second */
const minutesAt = (t: string) => { const [h, m, sec] = t.split(":").map(Number); return h * 60 + m + (sec || 0) / 60; };
/** A drawn price: to half a point (the index's own tick is 0.05; lines are levels, not ticks). */
const linePrice = (v: number) => Math.round(v * 2) / 2;
interface Pinch { dist: number; mid: number; view: View }
/** The glide after a pan is let go: chart units per ms, slowed by half about every 225 ms (as pro charts do). */
const GLIDE_MIN = 0.25, GLIDE_STOP = 0.02, GLIDE_DECAY_MS = 325;
interface Premium { strike: number; expiry: string; CE: [string, number, number][]; PE: [string, number, number][] }
const PREMIUM_KEY = "surge-chart-premium";
const TRADE_UP = "#16a34a", TRADE_DOWN = "#dc2626", TRADE_STRADDLE = "#2563eb";   // as on the session chart
const NO_TRADES: ChartTrade[] = [];
const NO_SURGES: Surge[] = [];
const NO_BURSTS: Burst[] = [];
/** a halo in the panel's colour, so a label stays readable over the price line and the surge dots */
const HALO = { stroke: "var(--color-panel)", strokeWidth: 3, paintOrder: "stroke" } as const;
const TABLE_KEY = "surge-table";                     // the surge-minute table: "open" / "closed" (default closed)
const PREMIUM_COLORS = { CE: "#22c55e", PE: "#ef4444" } as const;
const strikeStep = (u: string) => (u === "SENSEX" ? 100 : u === "BANKNIFTY" ? 100 : 50);

function clampView(a: number, b: number, X1: number): View {
  const span = Math.min(X1 - X0, Math.max(MIN_SPAN, b - a));
  if (a < X0) return { a: X0, b: X0 + span };
  if (a + span > X1) return { a: X1 - span, b: X1 };
  return { a, b: a + span };
}

/**
 * The window zoomed by {@code f} (below 1 zooms in) about minute {@code m}, which stays where it was on screen; the span
 * held between 15 minutes and the whole session (at a limit the window does not creep sideways).
 */
export function zoomView(v: View, f: number, m: number, X1: number): View {
  const span = v.b - v.a, next = Math.min(X1 - X0, Math.max(MIN_SPAN, span * f));
  if (Math.abs(next - span) < 1e-9) return v;
  const a = m - (m - v.a) * (next / span);
  return clampView(a, a + next, X1);
}

/** The window moved by {@code minutes} (negative: earlier), its span kept, inside the session. */
export function panView(v: View, minutes: number, X1: number): View {
  return clampView(v.a + minutes, v.b + minutes, X1);
}

/** The window holding the latest minute {@code last}, its span kept, the minute a little in from the right edge. */
export function latestView(v: View, last: number, X1: number): View {
  const span = v.b - v.a;
  if (span >= X1 - X0 - 0.5) return { a: X0, b: X1 };
  const pad = Math.min(5, span / 4);
  return clampView(last + pad - span, last + pad, X1);
}

/*
 * While the market runs (or a replay's clock moves) the latest price stays on the chart (user 28 Nov 2026: "sometimes I
 * see spot movement won't fit into the chart window"). Before, a zoomed window stayed where it was set, so the new
 * minutes ran off its right edge, and a hand-set price axis stayed put, so a move past it was cut off.
 */

/**
 * A zoomed window that held the previous latest minute follows the new one: same span, the latest minute kept `pad`
 * minutes from the right edge (as the 2h / 1h / 30m buttons place it). A window panned back into the day (the latest
 * minute out of it) or the whole session stays as it is.
 */
export function followLive(v: View, prevLast: number, last: number, X1: number): View {
  const span = v.b - v.a;
  if (last <= prevLast || span >= X1 - X0 - 0.5) return v;
  if (prevLast < v.a || prevLast > v.b + 0.5) return v;
  const pad = Math.min(5, span / 4);
  if (last <= v.b - pad) return v;
  return clampView(last + pad - span, last + pad, X1);
}

/** A hand-set price range moved (its height kept) just enough that the latest price sits inside it, 5 % from an edge. */
export function keepInRange(r: YRange, price: number): YRange {
  const h = r.hi - r.lo, m = h * 0.05;
  if (price > r.hi - m) return { lo: price + m - h, hi: price + m };
  if (price < r.lo + m) return { lo: price - m, hi: price - m + h };
  return r;
}

/** A round grid step giving at most about `n` lines over `range`. */
function niceStep(range: number, n: number) {
  const raw = range / n, p = 10 ** Math.floor(Math.log10(raw));
  return [1, 2, 2.5, 5, 10].map((k) => k * p).find((s) => s >= raw) ?? 10 * p;
}

function loadSize(): Size {
  try { const s = localStorage.getItem(SIZE_KEY); if (s && s in SIZES) return s as Size; } catch { /* default */ }
  return "S";
}

function SurgeChart({ date, live, until, nav, waiting, data, shown, groups, selected, onSelect, levels, toggles, trades, onPickTrade,
  structure, structureToggles, onStructureToggles, plain = false, percent = plain, drawing, liveBars, liveVersion = 0, floating }:
  { date: string; live?: boolean; until?: string; nav?: DayNav; waiting?: string; data: UnderlyingSurges; shown: Surge[]; groups: Burst[]; selected: string | null;
    /** shown only while expanded: windows floating over the chart and their toggles in the toolbar */
    floating?: Floating;
    onSelect: (t: string | null) => void; levels?: LevelsData; toggles: LevelToggles; trades: ChartTrade[];
    /** a click on a trade's entry arrow or exit square (its data opens under the chart) */
    onPickTrade?: (t: ChartTrade) => void;
    /** ma-cross's 3-minute candles, EMA9 / EMA20 and its trades' stops and targets, each drawn when toggled on */
    structure?: SessionStructure; structureToggles: StructureToggles;
    /** the candles / line choice in the chart's toolbar (absent on a member's plain chart: a line only) */
    onStructureToggles?: (t: StructureToggles) => void;
    /** the pushed price's minute ranges (live and paced replays): the newest minutes' high / low; changes with {@code liveVersion} */
    liveBars?: Map<string, { h: number; l: number }>; liveVersion?: number;
    /** a member's chart: no premium pane */
    plain?: boolean;
    /** each trade's result as % of premium, not the model account's rupees (a member's chart) */
    percent?: boolean;
    /** chart orders' lines: drawn on the price pane, placed by a click and moved by dragging */
    drawing?: ChartDrawing }) {
  const svgRef = useRef<SVGSVGElement>(null);
  // a drawn line being dragged: its key and the price under the pointer (sent on release)
  const [lineDrag, setLineDrag] = useState<{ key: string; price: number } | null>(null);
  const clipId = `plot-${useId().replace(/:/g, "")}`;
  const [hover, setHover] = useState<{ m: number; y: number } | null>(null);
  // the day's chart end, and its whole-day window
  const X1 = chartDayEnd(date);
  const FULL = useMemo<View>(() => ({ a: X0, b: X1 }), [X1]);
  const [view, setView] = useChartView(date, data.underlying, FULL);
  // the moment under the mouse, shared with the OI panels below: hover there and a line marks it here
  const [cursor, setCursor] = useMoment("cursor", date, data.underlying);
  // the moment pinned here or on the OI panels below (shared): a solid line; a plain click on the plot pins or unpins
  const [pin, setPin] = useMoment("pin", date, data.underlying);
  const hoverMinute = hover?.m ?? null;
  useEffect(() => { setCursor(hoverMinute); }, [hoverMinute]);   // eslint-disable-line react-hooks/exhaustive-deps
  const [linked, setLinked] = useLinkedTime();
  const [premiumChosen, setShowPremium] = useState(() => { try { return localStorage.getItem(PREMIUM_KEY) !== "false"; } catch { return true; } });
  const showPremium = premiumChosen && !plain;
  const [pickedStrike, setPickedStrike] = useState<number | null>(null);
  const pointers = useRef(new Map<number, number>());
  const pinch = useRef<Pinch | null>(null);
  const [manualY, setManualY] = useState<YRange | null>(null);
  const [size, setSizeState] = useState<Size>(loadSize);
  const drag = useRef<Drag | null>(null);
  const boxRef = useRef<HTMLDivElement>(null);
  const [boxWidth, setBoxWidth] = useState<number | null>(null);
  // Expand (6 Nov 2026, user: "can't we make existing chart zoomable and expandable"): the chart fills the screen, drawn
  // 1:1, a plain scroll zooms (no page to scroll behind it), Esc or Close leaves
  // kept per index outside the component: a day step remounts the chart (the page keys it by day) and stays expanded
  const [full, setFullState] = useState(() => EXPANDED.has(data.underlying));
  const setFull = (on: boolean) => { setExpanded(data.underlying, on); setFullState(on); };
  const fullRef = useRef(full);
  fullRef.current = full;
  const rootRef = useRef<HTMLDivElement>(null);
  const [viewportH, setViewportH] = useState(() => window.innerHeight);
  const { W, L, R, PW, narrow } = layout(boxWidth, full);
  const geo = useRef({ view, y0: 0, y1: 1, priceH: 200, W, L, PW });
  const pts = data.index;
  const prices = useMemo(() => new Map(pts.map(([t, p]) => [minutes(t), p])), [pts]);
  const vols = useMemo(() => new Map((data.volume ?? []).map(([t, v, n]) => [minutes(t), { v, n }])), [data.volume]);
  const byMinute = useMemo(() => new Map(shown.map((s) => [minutes(s.t), s])), [shown]);
  const lineMaps = useMemo(() => ({
    vwap: new Map((levels?.lines.vwap ?? []).map(([t, v]) => [minutes(t), v])),
    ema20: new Map((levels?.lines.ema20 ?? []).map(([t, v]) => [minutes(t), v])),
  }), [levels]);
  // the nearest expiry's max pain as the day went: [time, strike, strikes with OI] where it changed
  const maxPain = useMaxPain(date, data.underlying, live, toggles.maxPain);
  // a max-pain step is known at its end (30 s after its label)
  const mpRows = toggles.maxPain ? (maxPain.data?.series ?? []).filter(([t]) => !until || secsOf(t) + 30 <= secsOf(until)) : [];
  const mpAt = (m: number) => { let v: number | undefined; for (const r of mpRows) { if (minutes(r[0]) <= m) v = r[1]; else break; } return v; };
  // the closing auction (the day's window: 15:10-15:30 to 4 Dec 2026, 15:25-15:40 from 7 Dec): the options' synthetic
  // index, and from a minute before the random close the auction's indicative close; a 15-second step is known at its end
  const auction = useCloseAuction(date, data.underlying, live, toggles.auction, until);
  const auWin = auctionWindow(auction.data);
  const iepFrom = shiftTime(auWin.closeFrom, -60);
  const auRows = toggles.auction ? (auction.data?.series ?? []).filter(([t]) => !until || secsOf(t) + 15 <= secsOf(until)) : [];
  const synthRows = auRows.filter((r) => r[1] != null) as [string, number, number | null, number | null][];
  const iepRows = auRows.filter((r) => r[2] != null && r[0] >= iepFrom) as [string, number | null, number, number | null][];
  const closePrint = auction.data?.close != null && auction.data.closeAt && (!until || secsOf(auction.data.closeAt) <= secsOf(until))
    ? { m: secsOf(auction.data.closeAt) / 60, v: auction.data.close } : null;
  const auAt = (m: number) => { let r: (typeof auRows)[number] | undefined; for (const x of auRows) { if (secsOf(x[0]) / 60 <= m) r = x; else break; } return r; };
  const lastMinute = pts.length ? minutes(pts[pts.length - 1][0]) : X1;
  const hasChart = pts.length >= 2;
  // the premium pane's strike: picked, else the selected surge's ATM, else the latest ATM
  const step = strikeStep(data.underlying);
  const selectedSurge = selected ? shown.find((s) => s.t === selected) : undefined;
  const lastSpot = pts.length ? pts[pts.length - 1][1] : null;
  const strike = pickedStrike ?? selectedSurge?.atm ?? (lastSpot != null ? Math.round(lastSpot / step) * step : null);
  const premium = useQuery({
    queryKey: ["premium", date, data.underlying, data.optionsExpiry, strike],
    queryFn: () => get<Premium>(`/api/premium?date=${date}&underlying=${data.underlying}&expiry=${data.optionsExpiry}&strike=${strike}`),
    enabled: showPremium && strike != null && !!data.optionsExpiry,
    refetchInterval: live ? 30_000 : false,
    placeholderData: (prev) => prev,
  });
  const prem = !showPremium || !premium.data ? undefined : until
    ? { ...premium.data, CE: premium.data.CE.filter(([t]) => secsOf(t) + 60 <= secsOf(until)), PE: premium.data.PE.filter(([t]) => secsOf(t) + 60 <= secsOf(until)) }
    : premium.data;
  const premMaps = useMemo(() => ({
    CE: new Map((prem?.CE ?? []).map(([t, mid]) => [minutes(t), mid])),
    PE: new Map((prem?.PE ?? []).map(([t, mid]) => [minutes(t), mid])),
  }), [prem]);
  // the candles' timeframe (3 minutes by default, ma-cross's own); the minute bars for the legend's open / high / low
  const [tf, setTf] = useTimeframe();
  const candlesOn = structureToggles.candles;
  const minuteSeries = useMemo(() => (plain ? null : minuteBars(structure, pts, liveBars)),
    [plain, structure, pts, liveBars, liveVersion]);   // eslint-disable-line react-hooks/exhaustive-deps
  const allCandles = useMemo(() => (candlesOn ? candlesFor(tf, structure, pts, liveBars) : { candles: [], approx: false }),
    [candlesOn, tf, structure, pts, liveBars, liveVersion]);   // eslint-disable-line react-hooks/exhaustive-deps

  const setSize = (s: Size) => { setSizeState(s); try { localStorage.setItem(SIZE_KEY, s); } catch { /* not kept */ } };
  // the glide after a pan is let go (inertia): a frame loop moving the window, stopped by any new gesture and by every
  // other move of the window (a preset, reset, a picked surge), which it would otherwise carry on from
  const glide = useRef<number | null>(null);
  const stopGlide = () => { if (glide.current != null) cancelAnimationFrame(glide.current); glide.current = null; };
  useEffect(() => stopGlide, []);
  /** {@code v}: chart units per ms the pointer was moving (right: positive) when let go. */
  const startGlide = (v0: number) => {
    stopGlide();
    let v = v0, last = performance.now();
    const step = (now: number) => {
      // a frame's own time can be a little before the glide began: never a step backwards (review 30 Nov 2026)
      const dt = Math.max(0, Math.min(48, now - last)), g = geo.current;
      last = Math.max(last, now);
      let stuck = false;
      if (dt > 0) setView((cur) => { const next = panView(cur, (-v * dt / g.PW) * (cur.b - cur.a), X1); stuck = next.a === cur.a; return next; });
      v *= Math.exp(-dt / GLIDE_DECAY_MS);
      glide.current = Math.abs(v) < GLIDE_STOP || stuck ? null : requestAnimationFrame(step);
    };
    glide.current = requestAnimationFrame(step);
  };
  const reset = () => { stopGlide(); setView({ a: X0, b: X1 }); setManualY(null); };
  const preset = (span: number | null) => {
    stopGlide();
    setManualY(null);
    setView(span == null ? { a: X0, b: X1 } : clampView(Math.min(lastMinute, X1) - span + 5, Math.min(lastMinute, X1) + 5, X1));
  };
  /**
   * Zoom by {@code f} about minute {@code at}; without one (the − / + buttons and keys) about the latest minute while it
   * is in view (the live edge stays put), else the middle.
   */
  const zoomX = (f: number, at?: number) => {
    stopGlide();
    setView((v) => zoomView(v, f, at ?? (lastMinute >= v.a && lastMinute <= v.b ? lastMinute : (v.a + v.b) / 2), X1));
  };
  const goLatest = () => {
    stopGlide();
    setView((v) => latestView(v, lastMinute, X1));
    if (lastSpot != null) setManualY((r) => (r ? keepInRange(r, lastSpot) : r));
  };

  // a surge picked in the table is brought into view
  useEffect(() => {
    if (!selected) return;
    stopGlide();
    const m = minutes(selected);
    setView((v) => (m >= v.a && m <= v.b ? v : clampView(m - (v.b - v.a) / 2, m + (v.b - v.a) / 2, X1)));
  }, [selected]);

  // the latest minute stays in a zoomed window as it moves on (followLive); not while the chart is being dragged or
  // pinched (the minute is taken up after the gesture)
  const followedLast = useRef(lastMinute);
  useEffect(() => {
    if (!live && !until) { followedLast.current = lastMinute; return; }
    if (drag.current || pinch.current || glide.current != null) return;
    const next = followLive(view, followedLast.current, lastMinute, X1);
    followedLast.current = lastMinute;
    if (next.a !== view.a || next.b !== view.b) setView(next);
  }, [lastMinute]);   // eslint-disable-line react-hooks/exhaustive-deps

  // a hand-set price axis moves with the latest price while that minute is on the chart (keepInRange)
  const lastShownInView = lastMinute >= view.a && lastMinute <= view.b;
  useEffect(() => {
    if ((!live && !until) || lastSpot == null || !lastShownInView || drag.current || pinch.current || glide.current != null) return;
    setManualY((r) => (r ? keepInRange(r, lastSpot) : r));
  }, [lastSpot, lastShownInView]);   // eslint-disable-line react-hooks/exhaustive-deps

  // expanded, the chart is modal (review 3 Dec 2026): the page behind it is inert, so Tab never lands on a control hidden
  // under it (the page's own copies of Arm, Exit now and Buy, now that the line orders and manual buy float here)
  useEffect(() => {
    const root = rootRef.current;
    if (!full || !root) return;
    const made: HTMLElement[] = [];
    for (let n: HTMLElement | null = root; n && n !== document.body; n = n.parentElement) {
      for (const sib of Array.from(n.parentElement?.children ?? [])) {
        if (sib !== n && sib instanceof HTMLElement && !sib.inert) { sib.inert = true; made.push(sib); }
      }
    }
    return () => made.forEach((el) => { el.inert = false; });
  }, [full]);

  useEffect(() => {
    if (!full) return;
    const onKey = (e: KeyboardEvent) => { if (e.key === "Escape") setFull(false); };
    const onResize = () => setViewportH(window.innerHeight);
    onResize();
    const overflow = document.body.style.overflow;
    document.body.style.overflow = "hidden";              // the page behind does not scroll
    document.addEventListener("keydown", onKey);
    window.addEventListener("resize", onResize);
    return () => {
      document.body.style.overflow = overflow;
      document.removeEventListener("keydown", onKey);
      window.removeEventListener("resize", onResize);
    };
  }, [full]);

  /*
   * The mouse wheel over the chart (30 Nov 2026, user: "zoom in zoom out, move left, move right, I want a professional
   * chart"): a plain wheel or two-finger scroll zooms time about the pointer, a trackpad pinch (ctrl + wheel) too; over the
   * price axis it stretches prices about the pointer's price; a sideways swipe or shift + wheel pans. Steps arriving in
   * one frame are applied together (smooth on a trackpad's stream of small steps). Nothing moves while a chart order's
   * line is held: its price is read from the axis as it stands.
   */
  const wheelRef = useRef({ zoom: 0, at: 0, pan: 0, yZoom: 0, yAt: 0, frame: 0 });
  // the latest setters and day end for the wheel handler, which is attached once (it must not keep a stale end)
  const apply = useRef({ setView, setManualY, X1 });
  apply.current = { setView, setManualY, X1 };
  useEffect(() => {
    const svg = svgRef.current;
    if (!svg) return;
    const flush = () => {
      const w = wheelRef.current, { setView: sv, setManualY: sy, X1: end } = apply.current;
      w.frame = 0;
      // a line grabbed after these steps arrived: they are dropped (its price is read on the axis the trader sees)
      if (drag.current?.kind === "line") { w.zoom = 0; w.pan = 0; w.yZoom = 0; return; }
      if (w.zoom) { const f = Math.exp(w.zoom), at = w.at; sv((v) => zoomView(v, f, at, end)); }
      if (w.pan) { const by = w.pan; sv((v) => panView(v, by, end)); }
      if (w.yZoom) {
        const f = Math.exp(w.yZoom), v = w.yAt, g = geo.current;
        sy({ lo: v - (v - g.y0) * f, hi: v + (g.y1 - v) * f });
      }
      w.zoom = 0; w.pan = 0; w.yZoom = 0;
    };
    const onWheel = (e: WheelEvent) => {
      // the whole session shown and the wheel zooming out (not over the price axis, not expanded): nothing to zoom,
      // so the page scrolls on (review 30 Nov 2026: a tall chart otherwise trapped the page's scrolling)
      const g0 = geo.current, b0 = svg.getBoundingClientRect();
      const k0 = g0.W / b0.width;
      const overPriceAxis = (e.clientX - b0.left) * k0 < g0.L && (e.clientY - b0.top) * k0 <= T + g0.priceH;
      if (!e.ctrlKey && !e.metaKey && !e.shiftKey && e.deltaY > 0 && Math.abs(e.deltaY) >= Math.abs(e.deltaX) && !fullRef.current
        && !overPriceAxis && g0.view.b - g0.view.a >= apply.current.X1 - X0 - 0.5 && drag.current?.kind !== "line") return;
      e.preventDefault();
      if (drag.current?.kind === "line") return;
      stopGlide();
      const box = svg.getBoundingClientRect();
      const g = geo.current;
      const k = g.W / box.width;                        // the viewBox scales uniformly
      const x = (e.clientX - box.left) * k, y = (e.clientY - box.top) * k;
      // lines (Firefox's mouse wheel) and pages in pixels
      const unit = e.deltaMode === 1 ? 16 : e.deltaMode === 2 ? box.height : 1;
      const dx = e.deltaX * unit, dy = e.deltaY * unit;
      const w = wheelRef.current, span = g.view.b - g.view.a;
      const pinchLike = e.ctrlKey || e.metaKey;
      if (!pinchLike && (e.shiftKey || Math.abs(dx) > Math.abs(dy))) {
        // a sideways swipe (or shift + wheel): pan, the content following the fingers (screen pixels in chart units)
        w.pan += (((e.shiftKey && Math.abs(dy) > Math.abs(dx) ? dy : dx) * k) / g.PW) * span;
      } else {
        // a pinch sends small steps; a mouse wheel ~100 a notch (×1.28), a trackpad scroll a stream of small ones
        const step = pinchLike ? Math.max(-1, Math.min(1, dy * 0.01)) : Math.max(-0.25, Math.min(0.25, dy * 0.0025));
        if (x < g.L && y <= T + g.priceH) {
          w.yZoom += step;
          w.yAt = g.y1 - ((y - T) / g.priceH) * (g.y1 - g.y0);
        } else {
          w.zoom += step;
          w.at = Math.max(X0, Math.min(apply.current.X1, g.view.a + ((x - g.L) / g.PW) * span));
        }
      }
      if (!w.frame) w.frame = requestAnimationFrame(flush);
    };
    svg.addEventListener("wheel", onWheel, { passive: false });
    return () => {
      svg.removeEventListener("wheel", onWheel);
      if (wheelRef.current.frame) cancelAnimationFrame(wheelRef.current.frame);
      wheelRef.current.frame = 0;
    };
  }, [hasChart]);   // eslint-disable-line react-hooks/exhaustive-deps

  useEffect(() => {
    const box = boxRef.current;
    if (!box) return;
    const observer = new ResizeObserver(([entry]) => setBoxWidth(entry.contentRect.width));
    observer.observe(box);
    return () => observer.disconnect();
  }, [hasChart]);

  if (!hasChart) {
    return <p className="text-sm text-muted">{live ? (waiting ?? "No index data yet: the chart starts with the first index tick.")
      : `No index data for ${date}: neither auto-trade's own capture (from 28 Sep 2026) nor zt-tiger-v2 has this day's ticks.`}</p>;
  }

  // expanded: premium and volume a little taller, the price pane takes the rest of the screen (less the toolbar and the
  // legend row)
  const sized = full ? { prem: 130, vol: 120, price: Math.max(240, viewportH - 160 - (showPremium ? 130 : 0) - 120) } : SIZES[size];
  const { price: PRICE_H, prem: PREM_SIZE, vol: VOL_H } = sized;
  const PREM_H = showPremium ? PREM_SIZE : 0;
  const PY0 = T + PRICE_H + GAP;                       // premium pane top
  const VY0 = PY0 + (PREM_H ? PREM_H + GAP : 0);       // volume pane top
  const H = VY0 + VOL_H + AXIS;
  const { a, b } = view;
  const span = b - a;
  const X = (m: number) => L + ((m - a) / span) * PW;
  const visible = pts.filter(([t]) => { const m = minutes(t); return m >= a && m <= b; });
  const ys = (visible.length ? visible : pts).map((p) => p[1]);
  const pLo = Math.min(...ys), pHi = Math.max(...ys), near = Math.max((pHi - pLo) * 0.15, 1);
  const lv = levels ? mergeLevels(visibleLevels(levels.levels, toggles), levels.tolerancePct).filter((l) => minutes(l.from) <= b) : [];
  const zs = levels ? visibleZones(levels.zones, toggles).filter((z) => minutes(z.from) <= b && (!z.until || minutes(z.until) >= a)) : [];
  // ma-cross's structure, as toggled: 3-minute candles (stamped with their first minute), its EMAs, each trade's stop and
  // target from its entry decision to its exit (to the latest minute while open)
  const candles = allCandles.candles.filter(([t]) => minutes(t) + tf >= a && minutes(t) <= b);
  const emaLines = structureToggles.emas && structure ? [
    { key: "ema9-3m", name: "EMA9 3m", tag: "EMA9", color: EMA9_COLOR, points: structure.ema9 },
    { key: "ema20-3m", name: "EMA20 3m", tag: "EMA20 3m", color: EMA20_3M_COLOR, points: structure.ema20 },
  ] : [];
  const emaAt = (points: [string, number][], m: number) => { let v: number | undefined; for (const [t, p] of points) { if (minutes(t) <= m) v = p; else break; } return v; };
  const stopLines = structureToggles.stops && structure ? structure.trades.flatMap((tr) => {
    const m0 = minutes(tr.at), m1 = tr.exit ? minutes(tr.exit) : lastMinute;
    if (m1 < a || m0 > b) return [];
    return [
      ...(tr.stop != null ? [{ key: `stop-${tr.position}`, v: tr.stop, color: STOP_COLOR, m0, m1, name: `${tr.side} stop` }] : []),
      ...(tr.target != null ? [{ key: `target-${tr.position}`, v: tr.target, color: TARGET_COLOR, m0, m1, name: `${tr.side} target` }] : []),
    ];
  }) : [];
  // auto-fit: the visible prices, widened a little for levels just outside them
  const inBand = (v: number) => v >= pLo - near && v <= pHi + near;
  const mpNow = mpAt(b);
  // the auction lines in view are part of the picture: the range always holds them
  // (only when zoomed into the close: on a whole day an off auction estimate would flatten the day's line)
  const auInView = a < minutes("15:00") ? [] : [...synthRows.map((r) => [r[0], r[1]] as const), ...iepRows.map((r) => [r[0], r[2]] as const)]
    .filter(([t]) => secsOf(t) / 60 >= a && secsOf(t) / 60 <= b).map(([, v]) => v);
  const fitted = [pLo, pHi, ...auInView, ...(closePrint && closePrint.m >= a && closePrint.m <= b ? [closePrint.v] : []),
    ...lv.filter((l) => inBand(l.price)).map((l) => l.price),
    ...(mpNow != null && inBand(mpNow) ? [mpNow] : []),
    ...zs.filter((z) => inBand(z.lo) || inBand(z.hi)).flatMap((z) => [z.lo, z.hi]),
    ...candles.flatMap((c) => [c[2], c[3]]), ...stopLines.filter((s) => inBand(s.v)).map((s) => s.v),
    // chart orders' lines are always in view (the trader acts on them), a finished order's box while its time is
    ...(drawing?.lines ?? []).map((l) => l.price),
    ...(drawing?.boxes ?? []).filter((bx) => minutesAt(bx.to) >= a && minutesAt(bx.from) <= b).flatMap((bx) => [bx.stop, bx.target])];
  const fLo = Math.min(...fitted), fHi = Math.max(...fitted), pad = Math.max((fHi - fLo) * 0.06, 1);
  const y0 = manualY?.lo ?? fLo - pad, y1 = manualY?.hi ?? fHi + pad;
  geo.current = { view, y0, y1, priceH: PRICE_H, W, L, PW };
  const Y = (v: number) => T + ((y1 - v) / (y1 - y0)) * PRICE_H;
  const inY = (v: number) => v >= y0 && v <= y1;
  const drawnLevels = lv.filter((l) => inY(l.price));
  const drawnZones = zs.filter((z) => z.hi >= y0 && z.lo <= y1);
  // off the chart: the nearest levels (and max pain) above and below, named in a note
  const off = mpNow != null ? [...lv, { name: "Max pain", price: mpNow }] : lv;
  const above = off.filter((l) => l.price > y1).sort((p, q) => p.price - q.price).slice(0, narrow ? 1 : 2);
  const below = off.filter((l) => l.price < y0).sort((p, q) => q.price - p.price).slice(0, narrow ? 1 : 2);
  // max pain as a step line: flat until it moves
  const mpPoints = mpRows.flatMap((r, i) => {
    const next = mpRows[i + 1];
    const x0 = X(minutes(r[0])), y = Y(r[1]);
    // the last value holds to the replay's clock (the series lists only the steps where it moved, and the day's last)
    const end = until ? X(secsOf(until) / 60) : x0;
    return next ? [`${x0.toFixed(1)},${y.toFixed(1)}`, `${X(minutes(next[0])).toFixed(1)},${y.toFixed(1)}`]
      : [`${x0.toFixed(1)},${y.toFixed(1)}`, `${Math.max(x0, end).toFixed(1)},${y.toFixed(1)}`];
  }).join(" ");
  const VY = (x: number) => VY0 + VOL_H - (Math.min(x, X_CAP) / X_CAP) * VOL_H;
  const gridStep = niceStep(y1 - y0, PRICE_H / 40);
  const grid: number[] = [];
  for (let v = Math.ceil(y0 / gridStep) * gridStep; v <= y1; v += gridStep) grid.push(v);
  // premium pane: the strike's call and put mid, scaled to the visible minutes
  const premVisible = (["CE", "PE"] as const).flatMap((k) => (prem?.[k] ?? []).filter(([t]) => { const m = minutes(t); return m >= a && m <= b; }).map((r) => r[1]));
  const pmLo = premVisible.length ? Math.min(...premVisible) : 0, pmHi = premVisible.length ? Math.max(...premVisible) : 1;
  const pmPad = Math.max((pmHi - pmLo) * 0.08, 0.5);
  const PYv = (v: number) => PY0 + ((pmHi + pmPad - v) / (pmHi - pmLo + 2 * pmPad)) * PREM_H;
  const premAt = (k: "CE" | "PE", m: number) => { const map = premMaps[k]; for (let i = m; i >= m - 5; i--) { const v = map.get(i); if (v != null) return v; } return null; };
  // as many time labels as fit (about one per 52 units; a phone's ~4): 1-minute labels at the closest zoom
  const tStep = [1, 2, 5, 10, 15, 30, 60, 120].find((s) => span / s <= Math.max(3, Math.floor(PW / (narrow ? 60 : 52)))) ?? 120;
  const tOffset = tStep >= 60 ? minutes("09:30") % tStep : 0;   // hourly ticks on the half hour: 09:30, 10:30 …
  const ticks: number[] = [];
  for (let m = Math.ceil((a - tOffset) / tStep) * tStep + tOffset; m <= b; m += tStep) ticks.push(m);
  const barW = Math.max(1, (PW / span) * 0.7);
  const lastShown = visible.length ? visible[visible.length - 1] : pts[pts.length - 1];
  const at = (m: number) => { for (let k = m; k >= m - 5; k--) { const v = prices.get(k); if (v != null) return v; } return null; };

  const toSvg = (e: { clientX: number; clientY: number }) => {
    const box = svgRef.current!.getBoundingClientRect();
    return { x: ((e.clientX - box.left) / box.width) * W, y: ((e.clientY - box.top) / box.height) * H };
  };
  /** A held line's point: where it was pressed plus the pointer's movement on screen since (never the page's layout). */
  const held = (d: Drag, e: { clientX: number; clientY: number }) =>
    ({ x: d.x + (e.clientX - (d.cx ?? e.clientX)) * (d.k ?? 1), y: d.y + (e.clientY - (d.cy ?? e.clientY)) * (d.k ?? 1) });
  /** The index price at a height of the price pane. */
  const priceAtY = (y: number) => y1 - ((y - T) / PRICE_H) * (y1 - y0);
  /** The shown price of a drawn line (the pointer's while it is dragged). */
  const shownPrice = (l: DrawnLine) => (lineDrag?.key === l.key ? lineDrag.price : l.price);
  /** The draggable drawn line within 7 units of a point of the plot, the nearest. */
  const drawnLineAt = (x: number, y: number) => {
    if (!drawing || x < L || x > W - R || y < T || y > T + PRICE_H) return undefined;
    return drawing.lines.filter((l) => l.draggable && Math.abs(Y(shownPrice(l)) - y) <= 7)
      .sort((p, q) => Math.abs(Y(shownPrice(p)) - y) - Math.abs(Y(shownPrice(q)) - y))[0];
  };
  /** Pointer capture, if the browser still knows the pointer (a pointer already gone throws; the gesture goes on). */
  const capture = (id: number) => { try { svgRef.current?.setPointerCapture(id); } catch { /* not captured */ } };
  const onPointerDown = (e: PointerEvent<SVGSVGElement>) => {
    if (e.button !== 0) return;
    stopGlide();                                        // a touch stops the glide where it is
    const p = toSvg(e);
    pointers.current.set(e.pointerId, p.x);
    if (pointers.current.size > 2) return;              // a third finger during a pinch: ignored (never grabs a line)
    if (pointers.current.size === 2) {                  // two fingers: pinch to zoom time
      const [x1, x2] = [...pointers.current.values()];
      pinch.current = { dist: Math.max(10, Math.abs(x2 - x1)), mid: a + (((x1 + x2) / 2 - L) / PW) * span, view };
      // a line drag in progress is dropped, never sent; the price axis it held is given back
      if (drag.current?.kind === "line" && !drag.current.manualY) setManualY(null);
      drag.current = null;
      setLineDrag(null);
      return;
    }
    const held = drawnLineAt(p.x, p.y);
    if (held) {                                         // a chart order's line: drag it up or down
      // wheel steps still waiting for their frame are dropped: the axis stays as the trader sees it
      const w = wheelRef.current;
      if (w.frame) { cancelAnimationFrame(w.frame); w.frame = 0; }
      w.zoom = 0; w.pan = 0; w.yZoom = 0;
      const box = svgRef.current!.getBoundingClientRect();
      drag.current = { kind: "line", key: held.key, x: p.x, y: p.y, view, yr: { lo: y0, hi: y1 }, manualY: manualY != null, moved: false, id: e.pointerId,
        cx: e.clientX, cy: e.clientY, k: W / box.width };
      // review 16 Nov 2026: the price axis holds still while a line is dragged (a live rescale moved the price under a
      // still pointer); given back on release
      if (manualY == null) setManualY({ lo: y0, hi: y1 });
      capture(e.pointerId);
      return;
    }
    const kind = p.x < L && p.y <= T + PRICE_H ? "yscale" : p.y > VY0 + VOL_H ? "xscale" : "pan";
    drag.current = { kind, x: p.x, y: p.y, view, yr: { lo: y0, hi: y1 }, manualY: manualY != null, moved: false, id: e.pointerId,
      samples: [{ x: p.x, t: e.timeStamp }] };
  };
  const onPointerMove = (e: PointerEvent<SVGSVGElement>) => {
    const p = toSvg(e);
    if (pointers.current.has(e.pointerId)) pointers.current.set(e.pointerId, p.x);
    const pz = pinch.current;
    if (pz && pointers.current.size === 2) {
      // two fingers: the minute first between them stays between them as they spread (zoom) and move together (pan)
      const [x1, x2] = [...pointers.current.values()];
      const s0 = pz.view.b - pz.view.a;
      const s1 = Math.min(X1 - X0, Math.max(MIN_SPAN, s0 * (pz.dist / Math.max(10, Math.abs(x2 - x1)))));
      const a1 = pz.mid - (((x1 + x2) / 2 - L) / PW) * s1;
      setView(clampView(a1, a1 + s1, X1));
      setHover(null);
      return;
    }
    const d = drag.current;
    if (d && d.kind === "line" && d.key) {
      // review 16 Nov 2026: a move only after 5 units, mostly up or down (2 units let a sideways pan drift a line)
      const q = held(d, e);
      if (!d.moved && Math.abs(q.y - d.y) > 5 && Math.abs(q.y - d.y) > Math.abs(q.x - d.x)) d.moved = true;
      if (d.moved) setLineDrag({ key: d.key, price: linePrice(priceAtY(q.y)) });
      setHover(null);
      return;
    }
    if (d) {
      const dx = p.x - d.x, dy = p.y - d.y;
      if (!d.moved && Math.abs(dx) + Math.abs(dy) > 3) {
        d.moved = true;
        capture(d.id);                                   // only once it is a drag, so clicks still reach the markers
      }
      if (d.moved) {
        const s0 = d.view.b - d.view.a, r0 = d.yr.hi - d.yr.lo;
        if (d.samples) {                                 // the last 100 ms of the pointer's path, for the glide
          d.samples.push({ x: p.x, t: e.timeStamp });
          while (d.samples.length > 2 && e.timeStamp - d.samples[0].t > 100) d.samples.shift();
        }
        if (d.kind === "pan") {
          const shift = (-dx / PW) * s0;
          setView(clampView(d.view.a + shift, d.view.b + shift, X1));
          if (d.manualY) {
            const dv = (dy / PRICE_H) * r0;
            setManualY({ lo: d.yr.lo + dv, hi: d.yr.hi + dv });
          }
        } else if (d.kind === "yscale") {                // drag down compresses, up stretches
          const r = r0 * Math.exp(dy / 120), mid = (d.yr.lo + d.yr.hi) / 2;
          setManualY({ lo: mid - r / 2, hi: mid + r / 2 });
        } else {                                         // drag right zooms in about the middle
          setView(zoomView(d.view, Math.exp(-dx / 200), (d.view.a + d.view.b) / 2, X1));
        }
        setHover(null);
        return;
      }
    }
    const m = Math.round(a + ((p.x - L) / PW) * span);
    setHover(p.x >= L && p.x <= W - R && m >= X0 && m <= X1 ? { m, y: p.y } : null);
  };
  /** A pan let go while moving glides on: the pointer's speed over its last 100 ms (none if it had stopped). */
  const glideAfter = (d: Drag, e: PointerEvent<SVGSVGElement>) => {
    const sm = d.samples;
    if (d.kind !== "pan" || !sm || sm.length < 2 || pointers.current.size > 0) return;
    const first = sm[0], last = sm[sm.length - 1];
    if (e.timeStamp - last.t > 60 || last.t - first.t < 8) return;   // held still before letting go: no glide
    const v = (last.x - first.x) / (last.t - first.t);
    if (Math.abs(v) >= GLIDE_MIN) startGlide(v);
  };
  /** A pinch continues from the two fingers still down and the window as it is (a third finger was lifted). */
  const repinch = () => {
    if (pointers.current.size !== 2 || !pinch.current) return;
    const [x1, x2] = [...pointers.current.values()];
    pinch.current = { dist: Math.max(10, Math.abs(x2 - x1)), mid: a + (((x1 + x2) / 2 - L) / PW) * span, view };
  };
  const onPointerUp = (e: PointerEvent<SVGSVGElement>) => {
    pointers.current.delete(e.pointerId);
    if (pointers.current.size < 2) pinch.current = null;
    repinch();
    const d = drag.current;
    drag.current = null;
    if (d && d.moved && d.kind === "pan") glideAfter(d, e);
    if (d && d.kind === "line") {
      // the price where the pointer was let go (the last render's may lag a move behind), on the held axis
      if (d.moved && d.key && drawing) drawing.onDrag(d.key, linePrice(priceAtY(held(d, e).y)));
      setLineDrag(null);
      if (!d.manualY) setManualY(null);
      return;
    }
    // placing a chart order: a click on the price pane is its entry
    if (d && !d.moved && d.kind === "pan" && drawing?.placing) {
      const p = toSvg(e);
      if (p.x >= L && p.x <= W - R && p.y >= T && p.y <= T + PRICE_H) drawing.onPlace(linePrice(priceAtY(p.y)));
      return;
    }
    // a click (no drag) on the plot, not on a surge marker (they select their surge): pin that minute, or unpin it
    if (d && !d.moved && d.kind === "pan" && !(e.target instanceof SVGCircleElement)) {
      const p = toSvg(e);
      const m = Math.round(a + ((p.x - L) / PW) * span);
      if (p.x >= L && p.x <= W - R && m >= X0 && m <= X1) setPin(pin === m ? null : m);
    }
  };

  /**
   * The browser took the gesture (a touch scroll, a lost pointer): nothing is committed (review 16 Nov 2026: cancel ran
   * the release, so a touch on a line sent a move of the touch slop and then scrolled the page).
   */
  const onPointerCancel = (e: PointerEvent<SVGSVGElement>) => {
    pointers.current.delete(e.pointerId);
    if (pointers.current.size < 2) pinch.current = null;
    repinch();
    const d = drag.current;
    drag.current = null;
    setLineDrag(null);
    if (d?.kind === "line" && !d.manualY) setManualY(null);
  };

  /**
   * A double-click resets what it is on: the price axis its auto-scale, the time axis the whole session, the plot both. On a
   * chart order's line it does nothing (its two clicks are a held line let go unmoved: nothing is sent).
   */
  const onDoubleClick = (e: { clientX: number; clientY: number }) => {
    const p = toSvg(e);
    if (drawnLineAt(p.x, p.y)) return;
    stopGlide();
    if (p.x < L && p.y >= T && p.y <= T + PRICE_H) setManualY(null);
    else if (p.y > VY0 + VOL_H) setView(FULL);
    else reset();
  };

  /** Keys while the chart has focus: ← → pan (shift: half a window), + − zoom, Home the open, End the latest, 0 resets. */
  const onKeyDown = (e: ReactKeyboardEvent<SVGSVGElement>) => {
    if (e.altKey || e.ctrlKey || e.metaKey || drag.current) return;   // a held line or a drag: keys wait
    const by = span * (e.shiftKey ? 0.5 : 0.1);
    switch (e.key) {
      case "ArrowLeft": stopGlide(); setView((v) => panView(v, -by, X1)); break;
      case "ArrowRight": stopGlide(); setView((v) => panView(v, by, X1)); break;
      case "+": case "=": zoomX(1 / 1.25); break;
      case "-": case "_": zoomX(1.25); break;
      case "Home": stopGlide(); setView((v) => clampView(X0, X0 + (v.b - v.a), X1)); break;
      case "End": goLatest(); break;
      case "0": stopGlide(); reset(); break;
      default: return;
    }
    e.preventDefault();
  };

  const tip = hover == null ? null : (() => {
    const price = at(hover.m);
    // levels and zones known at that minute, nearest above and below
    const known = [
      ...lv.filter((l) => minutes(l.from) <= hover.m).map((l) => ({ name: l.name, lo: l.price, hi: l.price })),
      ...zs.filter((z) => minutes(z.from) <= hover.m && (!z.until || minutes(z.until) > hover.m))
        .map((z) => ({ name: `${z.kind === "support" ? "S" : "R"} ${z.touches}×`, lo: z.lo, hi: z.hi })),
    ];
    const inside = price == null ? [] : known.filter((k) => price >= k.lo - 0.01 && price <= k.hi + 0.01 && k.hi > k.lo);
    const up = price == null ? undefined : known.filter((k) => k.lo > price).sort((p, q) => p.lo - q.lo)[0];
    const down = price == null ? undefined : known.filter((k) => k.hi < price).sort((p, q) => q.hi - p.hi)[0];
    const burst = groups.find((g) => minutes(g.start) <= hover.m && hover.m <= minutes(g.end) && g.flips.length > 0);
    // a burst of several surge minutes: its futures bought / sold summed over those minutes
    const whole = groups.find((g) => minutes(g.start) <= hover.m && hover.m <= minutes(g.end) && g.surges.length > 1);
    const split = whole?.surges.reduce((a, x) => (x.aggressor ? { b: a.b + x.aggressor.bought, s: a.s + x.aggressor.sold } : a), { b: 0, s: 0 });
    const burstSplit = whole && split && split.b + split.s > 0
      ? { start: whole.start, end: whole.end, pct: Math.round((100 * split.b) / (split.b + split.s)) } : null;
    // the volume, VWAP / EMAs and premium are the legend row's
    return { m: hover.m, price, surge: byMinute.get(hover.m), inside, up, down, flips: burst?.flips ?? [], burstSplit,
      maxPain: mpAt(hover.m), auction: hover.m >= secsOf(auWin.showFrom) / 60 ? auAt(hover.m + 59 / 60) : undefined };
  })();
  // the floating box keeps what the legend row does not show: the auction, max pain, the levels around, a surge, flips
  const tipMore = tip != null && ((tip.auction != null && (tip.auction[1] != null || tip.auction[2] != null)) || (tip.maxPain != null && tip.price != null)
    || (tip.price != null && (tip.up != null || tip.down != null || tip.inside.length > 0)) || tip.surge != null || tip.flips.length > 0);
  const tipLeft = hover == null ? 0 : (X(hover.m) / W) * 100;
  /*
   * The legend row over the chart (as pro charts have): the hovered minute, else the latest one shown; its candle's open,
   * high, low and close at the chosen timeframe (the minute's own bar on the line), the change, the EMAs, VWAP, the futures
   * volume and the premium pane's call and put.
   */
  const legend = (() => {
    const m = hover?.m ?? minutes(lastShown[0]);
    const candle = candlesOn ? candleAt(allCandles.candles, tf, m) : undefined;
    const bar = !candle && minuteSeries && !minuteSeries.approx ? candleAt(minuteSeries.bars, 1, m) : undefined;
    const ohlc = candle ?? bar;
    const close = ohlc ? ohlc[4] : at(m);
    return { m, ohlc, span: candle ? tf : 1, close, prevClose: levels?.levels.find((l) => l.name === "Prev close")?.price,
      emas: emaLines.map((e) => ({ key: e.key, tag: e.tag, color: e.color, v: emaAt(e.points, m) })).filter((e) => e.v != null),
      // as the old tooltip: VWAP and the 1-minute EMA20 whether or not their lines are drawn
      vwap: lineMaps.vwap.get(m), ema20: lineMaps.ema20.get(m),
      vol: vols.get(m), ce: prem ? premAt("CE", m) : null, pe: prem ? premAt("PE", m) : null };
  })();
  // distances from the hovered minute's own price (with 5 / 15-minute candles the candle's close is a later minute's)
  const legendPrice = at(legend.m);
  const gap = (v: number | undefined) => (v == null || legendPrice == null ? "" : ` (${signed(legendPrice - v, 0)})`);
  const latestOut = lastMinute > b + 0.5 || lastMinute < a - 0.5;
  const crossY = hover && hover.y >= T && hover.y <= T + PRICE_H ? hover.y : null;
  const zoomed = span < X1 - X0 || manualY != null;
  // to the previous day's close / the next day's open, keeping the zoom, so the two days read as one strip
  const stepDay = (dir: "prev" | "next") => {
    const target = dir === "prev" ? nav?.prev : nav?.next;
    if (!nav || !target) return;
    // the target day's own end (a day before 7 Dec 2026 ends at 15:30, one from it at 15:41), its span at most its whole day
    const end = chartDayEnd(target), keep = Math.min(span, end - X0);
    presetView(target, data.underlying, dir === "prev" ? { a: end - keep, b: end } : { a: X0, b: X0 + keep });
    nav.go(target);
  };

  const btn = (on: boolean) => `rounded px-2 py-0.5 ${on ? "bg-panel-2 font-semibold" : "text-muted hover:text-text"}`;
  return (
    <div ref={rootRef} data-chart className={full ? "fixed inset-0 z-50 overflow-auto bg-panel p-3" : undefined}
      {...(full ? { role: "dialog", "aria-modal": true, "aria-label": `${data.underlying} chart, expanded (Esc closes)` } : {})}>
      {/* expanded, the floating windows stay below this toolbar (its Close and their own toggles are never covered) */}
      <div className="mb-1 flex flex-wrap items-center gap-x-3 gap-y-1 text-xs" {...(full ? { [FLOAT_TOP_ATTR]: "" } : {})}>
        {full && <span className="text-sm font-semibold">{data.underlying} · {shortDay(date)}</span>}
        <div className="flex items-center gap-0.5" role="group" aria-label="Time zoom">
          <button type="button" className={btn(false)} aria-label="Zoom out" onClick={() => zoomX(1.5)}>−</button>
          <button type="button" className={btn(false)} aria-label="Zoom in" onClick={() => zoomX(1 / 1.5)}>+</button>
          {PRESETS.map((p) => (
            <button key={p.label} type="button" className={btn(p.span == null ? span >= X1 - X0 : Math.abs(span - p.span) < 1)}
              onClick={() => preset(p.span)} title={p.span ? `the last ${p.label} of data` : "the whole session"}>{p.label}</button>
          ))}
        </div>
        {onStructureToggles && (
          <div className="flex items-center gap-0.5" role="group" aria-label="Candles">
            <button type="button" className={btn(!candlesOn)} aria-pressed={!candlesOn} title="the index as a line of minute closes"
              onClick={() => onStructureToggles({ ...structureToggles, candles: false })}>line</button>
            {TIMEFRAMES.map((f) => (
              <button key={f} type="button" className={btn(candlesOn && tf === f)} aria-pressed={candlesOn && tf === f}
                title={f === 3 ? "3-minute candles: ma-cross's own (its EMAs are of their closes)" : `${f}-minute candles`}
                onClick={() => { setTf(f); if (!candlesOn) onStructureToggles({ ...structureToggles, candles: true }); }}>{f}m</button>
            ))}
          </div>
        )}
        <button type="button" className={btn(manualY == null)} aria-pressed={manualY == null}
          onClick={() => setManualY(manualY == null ? { lo: y0, hi: y1 } : null)}
          title={manualY == null ? "the price axis fits the visible minutes (click to hold it where it is)" : "fit the price axis to the visible minutes again"}>auto-scale</button>
        {!full && <div className="flex items-center gap-0.5" role="group" aria-label="Chart height">
          <span className="text-muted">height</span>
          {(Object.keys(SIZES) as Size[]).map((s) => (
            <button key={s} type="button" className={btn(size === s)} aria-pressed={size === s} onClick={() => setSize(s)}>{s}</button>
          ))}
        </div>}
        {!plain && <div className="flex items-center gap-0.5" role="group" aria-label="Premium pane">
          <button type="button" className={btn(showPremium)} aria-pressed={showPremium}
            onClick={() => { setShowPremium(!showPremium); try { localStorage.setItem(PREMIUM_KEY, String(!showPremium)); } catch { /* not kept */ } }}
            title="the call and put of one strike, by minute">premium</button>
          {showPremium && strike != null && (
            <>
              <button type="button" className={btn(false)} aria-label="Lower strike" onClick={() => setPickedStrike(strike - step)}>‹</button>
              <span className="num">{nf(strike)}</span>
              <button type="button" className={btn(false)} aria-label="Higher strike" onClick={() => setPickedStrike(strike + step)}>›</button>
              {pickedStrike != null && <button type="button" className="text-accent hover:underline" onClick={() => setPickedStrike(null)}
                title="back to the selected surge's ATM, or the latest ATM">ATM</button>}
            </>
          )}
        </div>}
        <button type="button" className={btn(linked)} aria-pressed={linked} onClick={() => setLinked(!linked)}
          title="NIFTY and SENSEX show the same minutes">link time</button>
        {/* always in the row (hidden when there is nothing to reset): it appearing as a line is grabbed must not move the chart */}
        <button type="button" className={`text-accent hover:underline ${zoomed ? "" : "invisible"}`} onClick={reset}
          tabIndex={zoomed ? 0 : -1} aria-hidden={!zoomed}>reset</button>
        {nav && (nav.prev || nav.next) && (
          <div className="flex items-center gap-0.5" role="group" aria-label="Day">
            <button type="button" className={btn(false)} disabled={!nav.prev} onClick={() => stepDay("prev")}
              title="the previous day, at the same zoom (its close when zoomed in)">‹ {nav.prev ? shortDay(nav.prev) : ""}</button>
            <span className="num font-semibold">{shortDay(date)}</span>
            <button type="button" className={btn(false)} disabled={!nav.next} onClick={() => stepDay("next")}
              title="the next day, at the same zoom (its open when zoomed in)">{nav.next ? shortDay(nav.next) : ""} ›</button>
          </div>
        )}
        {full && floating?.tools}
        <span className="ml-auto hidden text-muted sm:inline">scroll or pinch to zoom · drag or swipe to pan · ← → + − keys · drag an axis to stretch it · double-click an axis to reset it{full ? " · Esc closes" : ""}</span>
        <span className="text-muted sm:hidden">pinch to zoom · drag to pan · double-tap resets</span>
        <button type="button" onClick={() => setFull(!full)} title={full ? "back to the page (Esc)" : "full screen: a plain scroll zooms there"}
          className="ml-auto rounded border border-line px-2 py-0.5 font-medium hover:border-accent sm:ml-0">{full ? "✕ Close" : "⤢ Expand"}</button>
      </div>
      {/* a fixed height (three lines on a phone, two on a wider screen; the least needed items last, clipped if they do not
          fit): the chart never moves under a pointer or finger as the
          legend's content changes */}
      <div className="num flex h-[3.4rem] flex-wrap content-start items-baseline gap-x-3 gap-y-0.5 overflow-hidden px-1 pb-1 text-[11px] text-muted sm:h-[2.3rem]" aria-live="off" data-testid="chart-legend">
        <span className="font-semibold text-text">{legend.span > 1 && legend.ohlc
          ? `${legend.ohlc[0]}–${hhmm(minutes(legend.ohlc[0]) + legend.span - 1)} · ${legend.span}m` : hhmm(legend.m)}</span>
        {legend.ohlc ? (() => {
          const [, o, h, l, c] = legend.ohlc, ch = c - o, col = ch >= 0 ? "var(--color-up)" : "var(--color-down)";
          return (
            <span>O <b className="font-medium" style={{ color: col }}>{nf(o, 2)}</b> H <b className="font-medium" style={{ color: col }}>{nf(h, 2)}</b>
              {" "}L <b className="font-medium" style={{ color: col }}>{nf(l, 2)}</b> C <b className="font-medium" style={{ color: col }}>{nf(c, 2)}</b>
              {" "}<span style={{ color: col }}>{signed(ch, 2)}</span></span>
          );
        })() : <span>{nf(legend.close, 2)}</span>}
        {legendPrice != null && legend.prevClose != null && (
          <span title="the minute's price against the previous session's close" className={tone(legendPrice - legend.prevClose)}>
            day {signed(legendPrice - legend.prevClose, 1)} ({signed((100 * (legendPrice - legend.prevClose)) / legend.prevClose, 2)} %)</span>
        )}
        {/* each line's value and the price's distance from it (as the tooltip had) */}
        {legend.emas.map((e) => <span key={e.key} style={{ color: e.color }}>{e.tag} {nf(e.v, 1)}{gap(e.v)}</span>)}
        {legend.vwap != null && <span style={{ color: LEVEL_COLORS.vwap }}>VWAP {nf(legend.vwap, 1)}{gap(legend.vwap)}</span>}
        {legend.ema20 != null && <span style={{ color: LEVEL_COLORS.ema20 }}>EMA20 {nf(legend.ema20, 1)}{gap(legend.ema20)}</span>}
        {legend.vol && <span>fut vol {nf(legend.vol.v)}{legend.vol.n ? ` · ${nf(legend.vol.v / legend.vol.n, 1)}×` : ""}</span>}
        {prem && (legend.ce != null || legend.pe != null) && (
          <span>{nf(prem.strike)} <span style={{ color: PREMIUM_COLORS.CE }}>CE {nf(legend.ce, 1)}</span> <span style={{ color: PREMIUM_COLORS.PE }}>PE {nf(legend.pe, 1)}</span></span>
        )}
        {candlesOn && allCandles.approx && <span className="text-warn" title="the server sent no 1-minute open / high / low (an older server): the candles are drawn from minute closes">candles from closes</span>}
      </div>
      <div ref={boxRef} className="relative overflow-hidden rounded border border-line">
        {/* panned to the open (close): the previous (next) day is one click away */}
        {nav?.prev && a <= X0 + 0.5 && (
          <button type="button" onClick={() => stepDay("prev")}
            className="absolute left-1 top-1/3 z-10 rounded border border-line bg-panel/90 px-1.5 py-1 text-xs shadow hover:border-accent"
            title={`${shortDay(nav.prev)}: its close, at this zoom`}>‹ {shortDay(nav.prev)}</button>
        )}
        {nav?.next && b >= X1 - 0.5 && (
          <button type="button" onClick={() => stepDay("next")}
            className="absolute right-1 top-1/3 z-10 rounded border border-line bg-panel/90 px-1.5 py-1 text-xs shadow hover:border-accent"
            title={`${shortDay(nav.next)}: its open, at this zoom`}>{shortDay(nav.next)} ›</button>
        )}
        <svg ref={svgRef} viewBox={`0 0 ${W} ${H}`} className="block w-full select-none outline-none focus-visible:ring-2 focus-visible:ring-accent"
          tabIndex={0} role="application" aria-roledescription="chart" onKeyDown={onKeyDown}
          style={{ touchAction: "pan-y", cursor: lineDrag || (hover && drawnLineAt(X(hover.m), hover.y)) ? "ns-resize"
            : drag.current?.moved ? "grabbing" : drawing?.placing ? "copy" : "crosshair" }}
          aria-label={`${data.underlying} index and futures volume by minute with surges. Arrow keys pan, plus and minus zoom, Home and End go to the open and the latest minute, 0 resets.`}
          onPointerDown={onPointerDown} onPointerMove={onPointerMove} onPointerUp={onPointerUp} onPointerCancel={onPointerCancel}
          onPointerLeave={() => { if (!drag.current?.moved) setHover(null); }} onDoubleClick={onDoubleClick}>
          <defs>
            <clipPath id={clipId}><rect x={L} y={T} width={PW} height={VY0 + VOL_H - T} /></clipPath>
            <clipPath id={`${clipId}-price`}><rect x={L} y={T} width={PW} height={PRICE_H} /></clipPath>
          </defs>
          {/* axis strips: drag them to stretch */}
          <rect x={0} y={T} width={L} height={PRICE_H} fill="transparent" style={{ cursor: "ns-resize" }} />
          <rect x={L} y={VY0 + VOL_H} width={PW} height={AXIS} fill="transparent" style={{ cursor: "ew-resize" }} />
          {grid.map((v) => (
            <g key={v}>
              <line x1={L} x2={W - R} y1={Y(v)} y2={Y(v)} stroke="var(--color-line)" />
              <text x={L - (narrow ? 4 : 8)} y={Y(v) + 4} textAnchor="end" fontSize={narrow ? 9.5 : 11} fill="var(--color-muted)" className="num">{nf(v, gridStep < 1 ? 1 : 0)}</text>
            </g>
          ))}
          {ticks.map((m) => (
            <g key={m}>
              <line x1={X(m)} x2={X(m)} y1={T} y2={VY0 + VOL_H} stroke="var(--color-line)" strokeDasharray="2 4" />
              <text x={X(m)} y={H - 7} textAnchor="middle" fontSize="11" fill="var(--color-muted)" className="num">{hhmm(m)}</text>
            </g>
          ))}
          <g clipPath={`url(#${clipId})`}>
            {/* bursts: consecutive surge minutes shaded as one */}
            {groups.filter((g) => g.surges.length > 1).map((g) => (
              <rect key={g.start} x={X(minutes(g.start)) - 3} width={X(minutes(g.end)) - X(minutes(g.start)) + 6}
                y={T} height={VY0 + VOL_H - T} fill={g.flips.length ? "var(--color-muted)" : flowColor(dominant(g))} opacity={0.08} />
            ))}
          </g>
          <g clipPath={`url(#${clipId}-price)`}>
            {/* tested zones, from their second touch until broken; always named (user, 6 Nov 2026), in full when zoomed in */}
            {drawnZones.map((z) => {
              const x0 = X(minutes(z.from)), x1 = z.until ? X(minutes(z.until)) : W - R;
              const top = Y(z.hi), h = Math.max(3, Y(z.lo) - Y(z.hi));
              const c = z.kind === "support" ? LEVEL_COLORS.support : LEVEL_COLORS.resistance;
              return (
                <g key={`${z.kind}-${z.from}-${z.lo}`}>
                  <rect x={x0} width={Math.max(1, x1 - x0)} y={top} height={h} fill={c} opacity={0.14} />
                  <text x={Math.max(x0, L) + 3} y={top - 2} fontSize="9" fill={c} opacity={0.9} {...HALO}>
                    {span <= 120 ? (z.kind === "support" ? "support" : "resistance") : z.kind === "support" ? "S" : "R"} {z.touches}×</text>
                </g>
              );
            })}
            {/* prior-day and today levels, each from the minute it was known */}
            {drawnLevels.map((l) => (
              <line key={`${l.name}-${l.price}`} x1={X(minutes(l.from))} x2={W - R} y1={Y(l.price)} y2={Y(l.price)}
                stroke={levelColor(l.group)} strokeWidth="1" strokeDasharray="5 4" opacity={0.85} />
            ))}
            {toggles.lines && levels && (["vwap", "ema20"] as const).map((k) => {
              const line = levels.lines[k];
              return line.length > 1 && (
                <polyline key={k} fill="none" stroke={LEVEL_COLORS[k]} strokeWidth="1.2" opacity={0.85}
                  points={line.map(([t, v]) => `${X(minutes(t)).toFixed(1)},${Y(v).toFixed(1)}`).join(" ")} />
              );
            })}
            {mpRows.length > 0 && (
              <polyline fill="none" stroke={LEVEL_COLORS.maxPain} strokeWidth="1.4" strokeDasharray="2 3" opacity={0.9} points={mpPoints} />
            )}
            {synthRows.length > 1 && (
              <polyline fill="none" stroke={LEVEL_COLORS.synthetic} strokeWidth="1.5" strokeDasharray="5 3" opacity={0.95}
                points={synthRows.map((r) => `${X(secsOf(r[0]) / 60).toFixed(1)},${Y(r[1]).toFixed(1)}`).join(" ")}>
                <title>{`synthetic index from the options (strike + call − put, less the ${auWin.from.slice(0, 5)}-${auWin.freeze.slice(0, 5)} premium${auction.data?.expiry ? `, ${auction.data.expiry} expiry` : ""}${auction.data?.optionsUntil ? `, to ${auction.data.optionsUntil.slice(0, 5)} when those expiring options stopped` : ""}): where the options trade, not the close`}</title>
              </polyline>
            )}
            {iepRows.length > 1 && (
              <polyline fill="none" stroke={LEVEL_COLORS.auction} strokeWidth="1.8" opacity={0.95}
                points={iepRows.map((r) => `${X(secsOf(r[0]) / 60).toFixed(1)},${Y(r[2]).toFixed(1)}`).join(" ")}>
                <title>the closing auction's indicative close (each stock's indicative price, weighted): in the old auction (to 4 Dec 2026) usually within about 10 NIFTY points of the close two minutes before it, far off on some expiry days; not yet measured for CAS 2.0</title>
              </polyline>
            )}
            {closePrint && closePrint.m >= a && closePrint.m <= b && inY(closePrint.v) && (
              <g>
                <circle cx={X(closePrint.m)} cy={Y(closePrint.v)} r={4} fill="var(--color-panel)" stroke="var(--color-text)" strokeWidth={1.5} />
                <title>official close {nf(closePrint.v, 2)} at {auction.data?.closeAt}</title>
              </g>
            )}
            {/* ma-cross's 3-minute candles, EMAs and its trades' stop / target */}
            {candles.map(([t, o, hi, lo, c]) => {
              // a candle of tf minutes sits over its minutes' points (each minute drawn at its own time, as the line and
              // the volume bars are): a 1-minute candle on its minute, a 3-minute one centred on its middle minute
              const m = minutes(t), x = X(m + (tf - 1) / 2), w = Math.max(1, (PW / span) * tf * 0.7);
              const col = c >= o ? "var(--color-up)" : "var(--color-down)";
              return (
                <g key={`c-${t}`} opacity={0.8}>
                  <line x1={x} x2={x} y1={Y(hi)} y2={Y(lo)} stroke={col} strokeWidth={1} />
                  <rect x={x - w / 2} width={w} y={Y(Math.max(o, c))} height={Math.max(1, Math.abs(Y(o) - Y(c)))} fill={col} />
                </g>
              );
            })}
            {emaLines.map((e) => e.points.length > 1 && (
              <polyline key={e.key} fill="none" stroke={e.color} strokeWidth="1.8" opacity={0.9}
                points={e.points.map(([t, v]) => `${X(minutes(t)).toFixed(1)},${Y(v).toFixed(1)}`).join(" ")}>
                <title>{e.name}: ma-cross's EMA of 3-minute closes, each point at its bar's close</title>
              </polyline>
            ))}
            {stopLines.map((s) => (
              <line key={s.key} x1={X(s.m0)} x2={X(s.m1)} y1={Y(s.v)} y2={Y(s.v)} stroke={s.color} strokeWidth={2} strokeDasharray="6 4">
                <title>ma-cross {s.name} {nf(s.v, 2)}</title>
              </line>
            ))}
            {/* finished chart orders: a trade box from arming to the end (target zone green, stop zone red), display only */}
            {(drawing?.boxes ?? []).filter((bx) => minutesAt(bx.to) >= a && minutesAt(bx.from) <= b).map((bx) => {
              const x0 = X(minutesAt(bx.from)), x1 = Math.max(X(minutesAt(bx.to)), x0 + 3);
              const ye = Y(bx.entry), ys = Y(bx.stop), yt = Y(bx.target);
              // user 29 Nov 2026: an order that never bought is not a trade: no profit / risk zones, its lines faint and dashed
              const traded = bx.traded !== false, dash = traded ? undefined : "3 3";
              return (
                <g key={`box-${bx.key}`} pointerEvents="none" opacity={traded ? 1 : 0.45}>
                  {traded && <rect x={x0} width={x1 - x0} y={Math.min(ye, yt)} height={Math.abs(yt - ye)} fill={bx.zones?.target ?? bx.colors.target} opacity={0.1} />}
                  {traded && <rect x={x0} width={x1 - x0} y={Math.min(ye, ys)} height={Math.abs(ys - ye)} fill={bx.zones?.stop ?? bx.colors.stop} opacity={0.1} />}
                  <line x1={x0} x2={x1} y1={yt} y2={yt} stroke={bx.colors.target} strokeWidth={traded ? 1.2 : 1} strokeDasharray={dash} />
                  <line x1={x0} x2={x1} y1={ye} y2={ye} stroke={bx.colors.entry} strokeWidth={traded ? 1.4 : 1} strokeDasharray={dash} />
                  <line x1={x0} x2={x1} y1={ys} y2={ys} stroke={bx.colors.stop} strokeWidth={traded ? 1.2 : 1} strokeDasharray={dash} />
                  {bx.label && <text x={x0 + 3} y={Math.max(ye, ys, yt) + 11} fontSize="10" fill="var(--color-muted)" className="num" {...HALO}>{bx.label}</text>}
                </g>
              );
            })}
            {/* chart orders: entry, stop and target across the pane; a draggable one has a handle at its right end */}
            {(drawing?.lines ?? []).map((l) => {
              const v = shownPrice(l), y = Y(v);
              return (
                <g key={`draw-${l.key}`} pointerEvents="none">
                  <line x1={L} x2={W - R} y1={y} y2={y} stroke={l.color} strokeWidth={lineDrag?.key === l.key ? 2.5 : 1.8}
                    strokeDasharray={l.dashed ? "7 4" : undefined} />
                  {l.accent && <line x1={L} x2={L + 14} y1={y} y2={y} stroke={l.accent} strokeWidth={4} />}
                  <text x={W - R - 22} y={y - 4} textAnchor="end" fontSize="10" fill={l.color} className="num font-semibold" {...HALO}>{l.label} {nf(v, 1)}</text>
                  {l.draggable && <rect x={W - R - 16} y={y - 4} width={12} height={8} rx={2} fill={l.accent ?? l.color} opacity={0.9} />}
                </g>
              );
            })}
            {/* review 16 Nov 2026: a touch on a draggable line is the chart's, not a page scroll (pan-y on the chart took a
                vertical finger drag as a scroll and cancelled it): a strip with touch-action none along each such line */}
            {(drawing?.lines ?? []).filter((l) => l.draggable).map((l) => {
              const y = Y(shownPrice(l));
              return (
                <rect key={`touch-${l.key}`} data-line={l.key} x={L} y={y - 7} width={W - R - L} height={14} fill="transparent"
                  pointerEvents="all" style={{ touchAction: "none", cursor: "ns-resize" }} />
              );
            })}
            <polyline fill="none" stroke="var(--color-accent)" strokeWidth={candles.length ? 1 : 1.6} opacity={candles.length ? 0.4 : 1}
              points={pts.map((p) => `${X(minutes(p[0])).toFixed(1)},${Y(p[1]).toFixed(1)}`).join(" ")} />
            {shown.filter((s) => s.spot != null && minutes(s.t) >= a - 1 && minutes(s.t) <= b + 1).map((s) => {
              const r = Math.min(6.5, 2.5 + Math.sqrt(s.x) * 0.8);
              const on = selected === s.t;
              return s.flow === "mixed" ? (
                <circle key={s.t} cx={X(minutes(s.t))} cy={Y(s.spot!)} r={on ? r + 2 : r} fill="none"
                  stroke="var(--color-muted)" strokeWidth={on ? 2.5 : 1.2} opacity={0.8}
                  className="cursor-pointer" onClick={() => onSelect(on ? null : s.t)} />
              ) : (
                <circle key={s.t} cx={X(minutes(s.t))} cy={Y(s.spot!)} r={on ? r + 2 : r} fill={flowColor(s.flow)}
                  stroke={on ? "var(--color-text)" : "var(--color-panel)"} strokeWidth={on ? 2 : 1}
                  className="cursor-pointer" onClick={() => onSelect(on ? null : s.t)} />
              );
            })}
            {/* drawn over the surge dots (no pointer events, so the dots stay clickable). The day's trades: entry arrow (a call below the price, a put above, a straddle as a dot), the index from entry to
                exit (dashed while open, to the latest price), an exit square coloured by the result; display only (no clicks) */}
            {trades.map((tr) => {
              const pickable = (t: ChartTrade) => onPickTrade ? {
                pointerEvents: "all" as const, className: "cursor-pointer", role: "button", tabIndex: 0,
                "aria-label": `trade #${t.n} ${t.who}: show its entry and exit data`,
                onPointerDown: (e: PointerEvent<SVGElement>) => e.stopPropagation(),
                onClick: (e: { stopPropagation: () => void }) => { e.stopPropagation(); onPickTrade(t); },
                onKeyDown: (e: { key: string; preventDefault: () => void }) => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); onPickTrade(t); } },
              } : {};
              const m0 = minutes(tr.from), m1 = tr.to ? minutes(tr.to) : lastMinute;
              const p0 = at(m0), p1 = at(m1);
              if (p0 == null || m1 < a || m0 > b) return null;
              const won = tr.net >= 0, col = won ? TRADE_UP : TRADE_DOWN;
              const x0 = X(m0), y0 = Y(p0), x1 = X(m1), y1p = p1 == null ? y0 : Y(p1);
              const put = tr.side === "PE", entryCol = tr.side === "CE" ? TRADE_UP : put ? TRADE_DOWN : TRADE_STRADDLE;
              const ay = put ? y0 - 9 : y0 + 9, dir = put ? 1 : -1;      // a put's arrow points down from above, a call's up from below
              return (
                <g key={`${tr.n}-${tr.from}`} pointerEvents="none">
                  <line x1={x0} y1={y0} x2={x1} y2={y1p} stroke={col} strokeWidth={3.5} strokeLinecap="round" opacity={0.85}
                    strokeDasharray={tr.to ? undefined : "6 4"} />
                  <g {...pickable(tr)}>
                    {tr.side === "STRADDLE"
                      ? <circle cx={x0} cy={y0} r={4.5} fill={entryCol} stroke="var(--color-panel)" />
                      : <path d={`M${x0 - 5},${ay - 4 * dir} L${x0 + 5},${ay - 4 * dir} L${x0},${ay + 5 * dir} Z`} fill={entryCol} />}
                    <title>#{tr.n} {tr.who} entry {tr.from}{onPickTrade ? ": click for the data at entry and exit" : ""}</title>
                  </g>
                  <text x={x0 + 6} y={put ? ay - 6 : ay + 13} fontSize="10" fill={entryCol} className="num" {...HALO}>#{tr.n} {tr.who}</text>
                  {tr.to && <rect x={x1 - 4} y={y1p + (put ? 6 : -14)} width={8} height={8} fill={col} {...pickable(tr)}>
                    <title>#{tr.n} {tr.who} exit {tr.to}{onPickTrade ? ": click for the data at entry and exit" : ""}</title></rect>}
                  {/* an exit near the right edge is labelled to its left (23 Nov 2026: "#4 +62.7%" was cut to "#4 +6") */}
                  <text x={x1 > X(b) - 80 ? x1 - 6 : x1 + 6} textAnchor={x1 > X(b) - 80 ? "end" : "start"}
                    y={y1p + (put ? 15 : -8)} fontSize="10" fill={col} className="num font-semibold" {...HALO}>
                    #{tr.n} {tr.to ? "" : "open "}{tradeResult(tr, percent)}</text>
                </g>
              );
            })}
          </g>

          {/* price-axis tags in the right gutter, nudged apart: levels, VWAP / EMA20 and the last visible price */}
          {nudge([
            ...drawnLevels.map((l) => ({ key: `l-${l.name}`, y: Y(l.price), text: `${tagName(l.name)} ${nf(l.price, 0)}`, full: l.name,
              color: levelColor(l.group), fill: false })),
            ...(toggles.lines ? (["vwap", "ema20"] as const).flatMap((k) => {
              const v = lineMaps[k].get(minutes(lastShown[0]));
              return v != null && inY(v) ? [{ key: k, y: Y(v), text: `${k === "vwap" ? "VWAP" : "EMA"} ${nf(v, 0)}`, full: k, color: LEVEL_COLORS[k], fill: false }] : [];
            }) : []),
            ...emaLines.flatMap((e) => {
              const v = emaAt(e.points, minutes(lastShown[0]));
              return v != null && inY(v) ? [{ key: e.key, y: Y(v), text: `${e.tag} ${nf(v, 0)}`, full: e.name, color: e.color, fill: false }] : [];
            }),
            // the zones still standing at the right edge, at their middle
            ...drawnZones.filter((z) => !z.until || minutes(z.until) >= b).map((z) => ({
              key: `z-${z.kind}-${z.from}-${z.lo}`, y: Y((z.lo + z.hi) / 2), text: `${z.kind === "support" ? "S" : "R"} ${z.touches}× ${nf((z.lo + z.hi) / 2, 0)}`,
              full: `${z.kind} zone ${nf(z.lo, 0)}–${nf(z.hi, 0)}, ${z.touches} touches`,
              color: z.kind === "support" ? LEVEL_COLORS.support : LEVEL_COLORS.resistance, fill: false })),
            ...(mpNow != null && inY(mpNow) ? [{ key: "maxpain", y: Y(mpNow), text: `MaxP ${nf(mpNow, 0)}`,
              full: `max pain, expiry ${maxPain.data?.expiry ?? ""}`, color: LEVEL_COLORS.maxPain, fill: false }] : []),
            ...(() => {
              // the auction lines' last values in view
              const s = [...synthRows].reverse().find((r) => secsOf(r[0]) / 60 <= b);
              const i = [...iepRows].reverse().find((r) => secsOf(r[0]) / 60 <= b);
              return [
                ...(s && secsOf(s[0]) / 60 >= a && inY(s[1]) ? [{ key: "synth", y: Y(s[1]), text: `Syn ${nf(s[1], 0)}`,
                  full: `synthetic index from the options at ${s[0]}`, color: LEVEL_COLORS.synthetic, fill: false }] : []),
                ...(i && secsOf(i[0]) / 60 >= a && inY(i[2]) ? [{ key: "iep", y: Y(i[2]), text: `Auc ${nf(i[2], 0)}`,
                  full: `the auction's indicative close at ${i[0]}`, color: LEVEL_COLORS.auction, fill: false }] : []),
                // the official close: from 7 Dec 2026 it prints ~15:38-15:40, after the index has held at its 15:30 value
                // through the auction, and can sit well away from it (+73 NIFTY points on 7 Dec), so it gets its own tag;
                // not once the index line itself has reached it (the last-price tag is then the close, at the same height)
                ...(closePrint && closePrint.m >= a && closePrint.m <= b && inY(closePrint.v)
                  && !(minutes(lastShown[0]) >= Math.floor(closePrint.m) && Math.abs(lastShown[1] - closePrint.v) < 0.005)
                  ? [{ key: "close", y: Y(closePrint.v),
                  text: `Close ${nf(closePrint.v, 0)}`, full: `official close ${nf(closePrint.v, 2)} at ${auction.data?.closeAt}`,
                  color: "var(--color-text)", fill: false }] : []),
              ];
            })(),
            ...(drawing?.lines ?? []).filter((l) => inY(shownPrice(l))).map((l) => ({ key: `draw-${l.key}`, y: Y(shownPrice(l)),
              text: nf(shownPrice(l), 1), full: `${l.label} ${nf(shownPrice(l), 2)}`, color: l.color, fill: true })),
            { key: "last", y: Y(lastShown[1]), text: nf(lastShown[1], 1), color: "var(--color-accent)", fill: true,
              full: closePrint && minutes(lastShown[0]) >= Math.floor(closePrint.m) && Math.abs(lastShown[1] - closePrint.v) < 0.005
                ? `${data.underlying} official close ${nf(closePrint.v, 2)} at ${auction.data?.closeAt}` : `${data.underlying} at ${lastShown[0]}` },
          ]).map((t) => (
            <g key={t.key}>
              <title>{t.full}</title>
              {t.fill && <rect x={W - R + 2} y={t.y - 12} width={R - 4} height={14} rx={2} fill={t.color} />}
              <text x={W - R + 6} y={t.y - 1.5} fontSize={narrow ? 9 : 10} fill={t.fill ? "var(--color-panel)" : t.color} className="num">{t.text}</text>
            </g>
          ))}
          {above.length > 0 && (
            <text x={L + 4} y={T + 10} fontSize="9" fill="var(--color-muted)">
              ↑ {above.map((l) => `${l.name} ${nf(l.price, 0)}`).join(" · ")}
            </text>
          )}
          {below.length > 0 && (
            <text x={L + 4} y={T + PRICE_H - 4} fontSize="9" fill="var(--color-muted)">
              ↓ {below.map((l) => `${l.name} ${nf(l.price, 0)}`).join(" · ")}
            </text>
          )}
          {/* premium pane: one strike's call and put mid by minute (own capture) */}
          {PREM_H > 0 && (
            <g>
              <line x1={L} x2={W - R} y1={PY0 + PREM_H} y2={PY0 + PREM_H} stroke="var(--color-line)" />
              {prem && premVisible.length > 0 ? (
                <>
                  {[pmLo, pmHi].map((v, i) => (
                    <text key={i} x={L - 8} y={PYv(v) + 4} textAnchor="end" fontSize="10" fill="var(--color-muted)" className="num">{nf(v, v < 100 ? 1 : 0)}</text>
                  ))}
                  <g clipPath={`url(#${clipId})`}>
                    {(["CE", "PE"] as const).map((k) => (
                      <polyline key={k} fill="none" stroke={k === "CE" ? PREMIUM_COLORS.CE : PREMIUM_COLORS.PE} strokeWidth="1.3"
                        points={prem[k].map(([t, v]) => `${X(minutes(t)).toFixed(1)},${PYv(v).toFixed(1)}`).join(" ")} />
                    ))}
                  </g>
                  {nudge((["CE", "PE"] as const).flatMap((k) => {
                    const v = premAt(k, Math.min(b, lastMinute));
                    return v == null ? [] : [{ k, y: PYv(v), v }];
                  })).map(({ k, y, v }) => (
                    <text key={k} x={W - R + 6} y={y + 3} fontSize="10" fill={PREMIUM_COLORS[k]} className="num">{k} {nf(v, 1)}</text>
                  ))}
                  <text x={L + 4} y={PY0 + 10} fontSize="9" fill="var(--color-muted)">{nf(prem.strike)} CE / PE mid · expiry {prem.expiry}</text>
                </>
              ) : (
                <text x={L + 4} y={PY0 + PREM_H / 2} fontSize="10" fill="var(--color-muted)">
                  {premium.isFetching ? "loading premium…" : `no ${strike != null ? nf(strike) + " " : ""}option quotes in the own capture for this day (it began 28 Sep)`}
                </text>
              )}
            </g>
          )}
          {/* bursts whose flow changed direction: named above the volume pane */}
          <g clipPath={`url(#${clipId})`}>
            {groups.filter((g) => g.flips.length > 0).map((g) => (
              <text key={`flip-${g.start}`} x={X(minutes(g.start)) - 3} y={VY0 - 3} fontSize={narrow ? 9 : 10}
                fill="var(--color-text)" stroke="var(--color-panel)" strokeWidth="3" style={{ paintOrder: "stroke" }}>
                ⇄ flow flipped {g.flips.map((f) => `${f.from === "bullish" ? "▲" : "▼"}→${f.to === "bullish" ? "▲" : "▼"}`).join(" ")}
              </text>
            ))}
          </g>
          {/* volume pane: futures volume as a multiple of the minute's normal, surge threshold dashed */}
          <line x1={L} x2={W - R} y1={VY0 + VOL_H} y2={VY0 + VOL_H} stroke="var(--color-line)" />
          {[5, 15, 30].map((x) => (
            <g key={x}>
              <line x1={L} x2={W - R} y1={VY(x)} y2={VY(x)} stroke={x === 5 ? "var(--color-muted)" : "var(--color-line)"}
                strokeDasharray={x === 5 ? "4 3" : "2 4"} opacity={x === 5 ? 0.7 : 1} />
              <text x={L - 8} y={VY(x) + 4} textAnchor="end" fontSize="10" fill="var(--color-muted)" className="num">{x === 30 ? "30×+" : `${x}×`}</text>
            </g>
          ))}
          <g clipPath={`url(#${clipId})`}>
            {[...vols.entries()].map(([m, { v, n }]) => {
              if (n == null || n <= 0 || m < a - 1 || m > b + 1) return null;
              const x = v / n;
              const s = byMinute.get(m);
              return (
                <rect key={m} x={X(m) - barW / 2} width={barW} y={VY(x)} height={VY0 + VOL_H - VY(x)}
                  fill={s ? flowColor(s.flow) : "var(--color-muted)"} opacity={s ? 0.9 : 0.35} />
              );
            })}
          </g>
          <text x={W - R - 4} y={VY0 + 9} textAnchor="end" fontSize="10" fill="var(--color-muted)">futures volume × normal</text>

          {hover != null && (
            <line x1={X(hover.m)} x2={X(hover.m)} y1={T} y2={VY0 + VOL_H} stroke="var(--color-text)" strokeOpacity={0.35} pointerEvents="none" />
          )}
          {pin != null && pin >= a && pin <= b && (
            <line x1={X(pin)} x2={X(pin)} y1={T} y2={VY0 + VOL_H} stroke="var(--color-accent)" strokeWidth={1.5} pointerEvents="none">
              <title>{`pinned ${hhmm(Math.floor(pin))}${pin % 1 >= 0.5 ? ":30" : ""} (the strike ladder below shows it); click again to unpin`}</title>
            </line>
          )}
          {hover == null && cursor != null && cursor >= a && cursor <= b && (
            <line x1={X(cursor)} x2={X(cursor)} y1={T} y2={VY0 + VOL_H} stroke="var(--color-accent)" strokeOpacity={0.6}
              strokeDasharray="4 3" pointerEvents="none" />
          )}
          {hover != null && (
            <g pointerEvents="none">
              <rect x={X(hover.m) - 21} y={VY0 + VOL_H + 3} width={42} height={16} rx={2} fill="var(--color-text)" />
              <text x={X(hover.m)} y={VY0 + VOL_H + 15} textAnchor="middle" fontSize="10.5" fill="var(--color-panel)" className="num">{hhmm(hover.m)}</text>
            </g>
          )}
          {crossY != null && (
            <g pointerEvents="none">
              <line x1={L} x2={W - R} y1={crossY} y2={crossY} stroke="var(--color-text)" strokeOpacity={0.25} strokeDasharray="3 3" />
              <rect x={2} y={crossY - 8} width={L - 6} height={16} rx={2} fill="var(--color-text)" />
              <text x={L - 8} y={crossY + 4} textAnchor="end" fontSize="10" fill="var(--color-panel)" className="num">
                {nf(y1 - ((crossY - T) / PRICE_H) * (y1 - y0), 0)}
              </text>
            </g>
          )}
        </svg>
        {latestOut && (
          <button type="button" onClick={goLatest} title="go to the latest minute (End)" aria-label="Go to the latest minute"
            className="absolute z-10 rounded border border-line bg-panel/90 px-1.5 py-0.5 text-xs shadow hover:border-accent"
            style={{ right: `calc(${(R / W) * 100}% + 6px)`, top: `calc(${((T + PRICE_H) / H) * 100}% - 1.75rem)` }}>latest ⇥</button>
        )}
        {tip && tipMore && (
          <div className="pointer-events-none absolute top-2 z-10 w-72 rounded border border-line bg-panel px-3 py-2 text-xs shadow-lg"
            style={{ left: `calc(${tipLeft}% + ${tipLeft > 55 ? "-18.5rem" : "0.75rem"})` }}>
            {/* the time, price, volume, VWAP / EMAs and premium are in the legend row above the chart */}
            <div className="num font-semibold">{hhmm(tip.m)} · {nf(tip.price, 2)}</div>
            {tip.auction && (tip.auction[1] != null || tip.auction[2] != null) && (
              <div className="num text-muted">
                {tip.auction[0]}{tip.auction[1] != null && <> · synthetic {nf(tip.auction[1], 1)}</>}
                {tip.auction[2] != null && <> · auction est. {nf(tip.auction[2], 1)} ({tip.auction[3]} % of the weight priced{tip.auction[0] < iepFrom ? ", still noisy" : ""})</>}
                {closePrint && <> · close {nf(closePrint.v, 2)} at {auction.data?.closeAt}</>}
              </div>
            )}
            {tip.maxPain != null && tip.price != null && (
              <div className="num text-muted">max pain {nf(tip.maxPain, 0)} ({signed(tip.price - tip.maxPain, 0)}) · expiry {maxPain.data?.expiry}</div>
            )}
            {tip.price != null && (tip.up || tip.down || tip.inside.length > 0) && (
              <div className="num text-muted">
                {tip.inside.length > 0 && <div>in {tip.inside.map((k) => `${k.name} ${nf(k.lo, 0)}–${nf(k.hi, 0)}`).join(", ")}</div>}
                {tip.up && <div>above: {tip.up.name} {nf(tip.up.lo, 0)} ({signed(tip.up.lo - tip.price, 0)})</div>}
                {tip.down && <div>below: {tip.down.name} {nf(tip.down.hi, 0)} ({signed(tip.down.hi - tip.price, 0)})</div>}
              </div>
            )}
            {tip.surge && (
              <div className="mt-1 space-y-0.5 border-t border-line pt-1">
                <div style={{ color: flowColor(tip.surge.flow) }} className="font-semibold">{tip.surge.flow} surge · {nf(tip.surge.x, 1)}×</div>
                {tip.surge.aggressor && tip.surge.aggressor.boughtPct != null && (
                  <div className="num" title="futures trades at or above the ask count as bought, at or below the bid as sold (estimate)">
                    <span className={tip.surge.aggressor.boughtPct >= 60 ? "text-up" : tip.surge.aggressor.boughtPct <= 40 ? "text-down" : ""}>
                      {tip.surge.aggressor.boughtPct >= 60 ? "buyers hit the ask" : tip.surge.aggressor.boughtPct <= 40 ? "sellers hit the bid" : "two-sided"}
                    </span>{" "}
                    · bought {tip.surge.aggressor.boughtPct} % · sold {100 - tip.surge.aggressor.boughtPct} %
                    <div className="text-muted">{nf(tip.surge.aggressor.bought)} bought · {nf(tip.surge.aggressor.sold)} sold
                      {tip.surge.aggressor.unclassified > 0 && <> · {nf(tip.surge.aggressor.unclassified)} unclear</>}</div>
                  </div>
                )}
                {tip.burstSplit && (
                  <div className="num text-muted">burst {tip.burstSplit.start}–{tip.burstSplit.end}: bought {tip.burstSplit.pct} % · sold {100 - tip.burstSplit.pct} %</div>
                )}
                <div>futures OI {signed(tip.surge.futures?.pct, 2)} % {short(tip.surge.futures?.label)}</div>
                <div>calls {signed(tip.surge.CE?.pct, 1)} % {short(tip.surge.CE?.label)} · puts {signed(tip.surge.PE?.pct, 1)} % {short(tip.surge.PE?.label)}</div>
                <div className="num">from {tip.surge.from ?? "t+1"}: +5 {signed(tip.surge.move5)} · +15 {signed(tip.surge.move15)} · +30 {signed(tip.surge.move30)}</div>
                <div className="num text-muted">within 15 min: best {signed(tip.surge.best15)} · worst {signed(tip.surge.worst15)}</div>
              </div>
            )}
            {tip.flips.length > 0 && (
              <div className="mt-1 border-t border-line pt-1">
                {tip.flips.map((f) => (
                  <div key={f.toT}>⇄ flow flipped: <span style={{ color: flowColor(f.from) }}>{f.from} {f.fromT}</span> →{" "}
                    <span style={{ color: flowColor(f.to) }}>{f.to} {f.toT}</span></div>
                ))}
                <div className="text-muted">windows t−1 → t+1 overlap: the turn falls between the two minutes</div>
              </div>
            )}
          </div>
        )}
      </div>
      {full && floating?.panels}
    </div>
  );
}

/** Label positions at least 12 px apart (sorted top to bottom). */
function nudge<T extends { y: number }>(items: T[]): T[] {
  const sorted = [...items].sort((a, b) => a.y - b.y);
  for (let i = 1; i < sorted.length; i++) {
    if (sorted[i].y - sorted[i - 1].y < 12) sorted[i] = { ...sorted[i], y: sorted[i - 1].y + 12 };
  }
  return sorted;
}

function SideCell({ side }: { side?: SideFlow }) {
  if (!side) return <td className="px-1.5 py-1.5 text-right text-muted">–</td>;
  return (
    <td className="px-1.5 py-1.5 text-right" title={`ATM mid ${nf(side.mid0, 2)} → ${nf(side.mid1, 2)} · bid/ask ${nf(side.bid, 2)}/${nf(side.ask, 2)} · OI ${signed(side.oi, 0)}`}>
      <span className={tone(side.score)}>{signed(side.pct, 1)}%</span> <span className="text-muted">{short(side.label)}</span>
    </td>
  );
}

/** +5 / +15 / +30 and the 15-minute best / worst, all from the close of t+1. */
function Moves({ s, cell }: { s: Surge; cell: string }) {
  return (
    <>
      <td className={`${cell} text-right ${tone(s.move5)}`}>{signed(s.move5)}</td>
      <td className={`${cell} text-right ${tone(s.move15)}`}>{signed(s.move15)}</td>
      <td className={`${cell} text-right ${tone(s.move30)}`}>{signed(s.move30)}</td>
      <td className={`${cell} text-right`}>
        <span className={tone(s.best15)}>{signed(s.best15)}</span><span className="text-muted"> / </span>
        <span className={tone(s.worst15)}>{signed(s.worst15)}</span>
      </td>
    </>
  );
}

/** A burst whose flow changed direction (bearish then bullish, or the reverse). */
function FlipChip({ flips }: { flips: Flip[] }) {
  const title = flips.map((f) => `${f.from} ${f.fromT} → ${f.to} ${f.toT}`).join("; ");
  return (
    <span title={title} className="inline-flex items-center gap-1 rounded-full border border-line px-2 py-0.5 text-[11px] font-sans">
      ⇄ <span style={{ color: flowColor(flips[0].from) }}>{flips[0].from === "bullish" ? "bull" : "bear"}</span>→
      <span style={{ color: flowColor(flips[flips.length - 1].to) }}>{flips[flips.length - 1].to === "bullish" ? "bull" : "bear"}</span>
      {flips.length > 1 && <span className="text-muted">×{flips.length}</span>}
    </span>
  );
}

function FlowChip({ flow }: { flow: Flow }) {
  return <span className="rounded-full border px-2 py-0.5 text-xs" style={{ color: flowColor(flow), borderColor: flowColor(flow) }}>{flow}</span>;
}

function BurstTable({ groups, index, live, selected, onSelect }:
  { groups: Burst[]; index: [string, number][]; live?: boolean; selected: string | null; onSelect: (t: string | null) => void }) {
  const [open, setOpen] = useState<Set<string>>(new Set());
  const price = useMemo(() => new Map(index.map(([t, p]) => [t, p])), [index]);
  if (groups.length === 0) return <p className="mt-2 text-sm text-muted">No surge minutes match the filters.</p>;
  const ordered = live ? [...groups].reverse() : groups;
  const toggle = (k: string) => setOpen((s) => { const n = new Set(s); n.has(k) ? n.delete(k) : n.add(k); return n; });
  const cell = "px-1.5 py-1.5";
  return (
    <div className="mt-3 max-h-[30rem] overflow-auto rounded border border-line">
      <table className="w-full text-[13px]">
        <thead className="sticky top-0 z-10 whitespace-nowrap bg-panel text-[11px] uppercase text-muted">
          <tr>
            <th className={`${cell} sticky left-0 bg-panel text-left`}>Minute</th>
            <th className={`${cell} text-right`} title="futures volume in the minute">Fut vol</th>
            <th className={`${cell} text-right`} title="multiple of the same minute's normal volume">×</th>
            <th className={`${cell} text-right`}>Index</th>
            <th className={`${cell} text-right`} title="futures OI change t−1 → t+1">Fut OI</th>
            <th className={`${cell} text-right`} title="calls, ATM ± 2 strikes: OI change and its reading">Calls ±2</th>
            <th className={`${cell} text-right`} title="puts, ATM ± 2 strikes: OI change and its reading">Puts ±2</th>
            <th className={`${cell} text-left`}>Flow</th>
            <th className={`${cell} text-right`} title="index points 5 minutes after the close of t+1, when the flow is known">+5m</th>
            <th className={`${cell} text-right`} title="index points 15 minutes after the close of t+1">+15m</th>
            <th className={`${cell} text-right`} title="index points 30 minutes after the close of t+1">+30m</th>
            <th className={`${cell} text-right`} title="best / worst minute close within 15 minutes of t+1 (index points)">15m range</th>
          </tr>
        </thead>
        <tbody className="num">
          {ordered.map((g) => {
            const multi = g.surges.length > 1;
            const isOpen = open.has(g.start) || !multi || g.surges.some((s) => s.t === selected);
            const last = g.surges[g.surges.length - 1];
            const move = (price.get(g.end) ?? NaN) - (price.get(g.start) ?? NaN);
            const minutesRows = live ? [...g.surges].reverse() : g.surges;
            return (
              <Fragment key={g.start}>
                {multi && (
                  <tr className="cursor-pointer border-t border-line bg-panel-2 whitespace-nowrap" onClick={() => toggle(g.start)}>
                    <td className={`${cell} sticky left-0 bg-panel-2 font-semibold`}>
                      <span className="mr-1 text-muted">{isOpen ? "▾" : "▸"}</span>{g.start}–{g.end}
                      <span className="ml-1 text-[11px] font-normal text-muted">{g.surges.length}m</span>
                    </td>
                    <td className={`${cell} text-right`} title="total futures volume of the burst's surge minutes">Σ {nf(g.volume)}</td>
                    <td className={`${cell} text-right`} title="the burst's highest multiple of normal volume">{nf(g.peak, 1)}×</td>
                    <td className={`${cell} text-right ${tone(move)}`} title="index change over the burst">{Number.isFinite(move) ? `Δ ${signed(move, 1)}` : "–"}</td>
                    <td className={`${cell} text-right text-muted`} colSpan={3}>
                      <span style={{ color: flowColor("bullish") }}>{g.flows.bullish} bullish</span> ·{" "}
                      <span style={{ color: flowColor("bearish") }}>{g.flows.bearish} bearish</span> · {g.flows.mixed} mixed
                    </td>
                    <td className={cell}>{g.flips.length > 0 ? <FlipChip flips={g.flips} /> : <FlowChip flow={dominant(g)} />}</td>
                    <Moves s={last} cell={cell} />
                  </tr>
                )}
                {isOpen && minutesRows.map((s) => (
                  <tr key={s.t} onClick={() => onSelect(selected === s.t ? null : s.t)}
                    className={`cursor-pointer border-t border-line whitespace-nowrap ${selected === s.t ? "bg-panel-2" : ""}`}>
                    <td className={`${cell} sticky left-0 bg-panel ${multi ? "pl-6" : ""}`}>{s.t}</td>
                    <td className={`${cell} text-right`}>{nf(s.vol)}</td>
                    <td className={`${cell} text-right`}>{nf(s.x, 1)}×</td>
                    <td className={`${cell} text-right`}>{nf(s.spot, 2)}</td>
                    <td className={`${cell} text-right`} title={s.futures ? `OI ${signed(s.futures.oi, 0)} · futures price ${signed(s.futures.px, 1)}` : ""}>
                      {s.futures ? <><span className={tone(s.futures.score)}>{signed(s.futures.pct, 2)}%</span> <span className="text-muted">{short(s.futures.label)}</span></> : <span className="text-muted">–</span>}
                    </td>
                    <SideCell side={s.CE} />
                    <SideCell side={s.PE} />
                    <td className={cell}><FlowChip flow={s.flow} /></td>
                    <Moves s={s} cell={cell} />
                  </tr>
                ))}
              </Fragment>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}
