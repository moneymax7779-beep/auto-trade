import { type ReactNode } from "react";
import { type MarketState } from "../api";
import { Panel, SignedGauge } from "./ui";

/** One index's market state from the latest snapshot: the four gauges, the volatility regime and the auction. */
export function MarketCard({ title, spot, time, state, volatility, cas, right }: {
  title: ReactNode; spot: number | null; time: string; state: MarketState;
  volatility?: Record<string, number | string>; cas?: Record<string, number | string>; right?: ReactNode;
}) {
  return (
    <Panel
      title={<>{title} <span className="num ml-2 text-base">{spot != null && Number.isFinite(spot) ? spot.toFixed(2) : "–"}</span></>}
      right={right ?? <span className="text-xs text-muted">{time} IST · {state?.label ? state.label + " · " : ""}{state?.regime}</span>}
    >
      <div className="grid grid-cols-2 gap-x-6 gap-y-3 sm:grid-cols-4">
        <SignedGauge label="Direction" value={state?.direction} />
        <SignedGauge label="Structure" value={state?.structure} />
        <SignedGauge label="Participation" value={state?.participation} signed={false} />
        <SignedGauge label="Continuation" value={state?.continuation} />
      </div>
      <FactPanel title="Volatility regime" facts={volatility} />
      {cas && (cas.indicative !== undefined || cas.iepPressurePct !== undefined)
        ? <FactPanel title="Closing auction" facts={cas} /> : null}
    </Panel>
  );
}

const FACT_LABELS: Record<string, string> = {
  dte: "DTE", minutesToExpiry: "Min to expiry", atmIvPct: "ATM IV %", ivPercentile: "IV pctl", ivTrend: "IV trend",
  vix: "India VIX", vixPercentile252d: "VIX pctl 252d", vixChange15m: "VIX Δ15m", realizedVolPct: "Realised vol %",
  realizedVolPercentile: "RV pctl", atrPercentile: "ATR pctl", futuresRvol: "Futures RVOL", gexShare: "GEX share",
  expectedMoveRemaining: "Exp. move left", event: "Event", phase: "Phase", indicative: "Indicative",
  reference: "Reference", iepPressurePct: "IEP pressure %", imbalance: "Imbalance", breadthPct: "CAS breadth %",
  top3: "Top-3 share", futuresVsIndicative: "Fut − indicative", liquidityPercentile: "Liquidity pctl",
  coveragePct: "Coverage %",
};

export function FactPanel({ title, facts }: { title: string; facts?: Record<string, number | string> }) {
  if (!facts || Object.keys(facts).length === 0) return null;
  return (
    <div className="mt-4 rounded border border-line p-3">
      <div className="mb-2 text-xs font-semibold">{title}</div>
      <dl className="grid grid-cols-2 gap-x-4 gap-y-1 text-xs sm:grid-cols-3">
        {Object.entries(facts).map(([key, value]) => (
          <div key={key} className="flex min-w-0 justify-between gap-2">
            <dt className="truncate text-muted">{FACT_LABELS[key] ?? key}</dt>
            <dd className="num">{String(value)}</dd>
          </div>
        ))}
      </dl>
    </div>
  );
}


/**
 * Whether a strategy's state is a real market read. The chart-line strategy (orders drawn by hand) reads nothing: its
 * state is NaN on every gauge with the regime "CHART_LINE", and a page that took the first strategy's state showed an
 * empty read labelled CHART_LINE (user's screenshot, 3 Dec 2026).
 */
export const hasRead = (state: MarketState | null | undefined): state is MarketState =>
  // a number, not Number(x): NaN arrives as null or "NaN", and Number(null) is 0
  state != null && typeof state.direction === "number" && Number.isFinite(state.direction);

/**
 * The index page's market card (user 3 Dec 2026: "move things marked in red to the top and align it properly"): the
 * four gauges, then the day's context ({@code children}) under a rule, in one card.
 */
export function MarketRead({ state, time, children, wide = false }: { state?: MarketState | null; time?: string; children?: ReactNode;
  /** across the page (3 Dec 2026, the side column gone): the four gauges in one row */
  wide?: boolean }) {
  const read = hasRead(state);
  const meta = read ? [time ? `${time.slice(0, 5)} IST` : "", state.label, state.regime].filter(Boolean).join(" · ") : "";
  return (
    <Panel title="Market read" right={meta ? <span className="text-xs text-muted">{meta}</span> : undefined}>
      {read ? (
        <div className={`grid grid-cols-2 gap-x-6 gap-y-3 ${wide ? "sm:grid-cols-4" : ""}`}>
          <SignedGauge label="Direction" value={state.direction} />
          <SignedGauge label="Structure" value={state.structure} />
          <SignedGauge label="Participation" value={state.participation} signed={false} />
          <SignedGauge label="Continuation" value={state.continuation} />
        </div>
      ) : <p className="text-xs text-muted">No strategy has read the market yet.</p>}
      {children != null && (
        <div className="mt-4 border-t border-line pt-3 [&>[data-day-context]]:mb-0">
          <div className="mb-2 text-[11px] font-semibold uppercase tracking-wide text-muted">Day context</div>
          {children}
        </div>
      )}
    </Panel>
  );
}
