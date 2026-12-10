import { type CSSProperties, Fragment, type MouseEvent, type ReactNode, useState } from "react";

/** A set of ids remembered in this browser under {@code key} (e.g. folded groups); toggle adds or removes one. */
export function useStoredSet(key: string): [Set<string>, (id: string) => void] {
  const [set, setSet] = useState<Set<string>>(() => {
    try { return new Set(JSON.parse(localStorage.getItem(key) ?? "[]") as string[]); } catch { return new Set(); }
  });
  const toggle = (id: string) => setSet((old) => {
    const next = new Set(old);
    if (next.has(id)) next.delete(id); else next.add(id);
    try { localStorage.setItem(key, JSON.stringify([...next])); } catch { /* storage blocked: only this visit */ }
    return next;
  });
  return [set, toggle];
}

/**
 * A titled box. With {@code collapsible} (a short id) the title is a toggle that shows or hides the body; the choice is
 * remembered in this browser per id ({@code defaultOpen} when nothing is stored).
 */
export function Panel({ title, right, children, collapsible, defaultOpen = true }: { title?: ReactNode; right?: ReactNode;
  children: ReactNode; collapsible?: string; defaultOpen?: boolean }) {
  const key = collapsible ? `panel-open:${collapsible}` : null;
  const [open, setOpen] = useState<boolean>(() => {
    if (!key) return true;
    try { const v = localStorage.getItem(key); return v == null ? defaultOpen : v === "1"; } catch { return defaultOpen; }
  });
  const toggle = () => setOpen((o) => {
    try { if (key) localStorage.setItem(key, o ? "0" : "1"); } catch { /* storage blocked: only this visit */ }
    return !o;
  });
  return (
    // min-w-0: inside a grid a panel may be narrower than its widest table (which then scrolls)
    <section className="min-w-0 rounded-lg border border-line bg-panel">
      {title != null && (
        <header className={`flex flex-wrap items-center justify-between gap-2 px-4 py-2.5 ${open ? "border-b border-line" : ""}`}>
          {key ? (
            <button type="button" onClick={toggle} aria-expanded={open} title={open ? "Collapse" : "Expand"}
              className="flex min-w-0 items-center gap-2 text-left text-sm font-semibold tracking-wide hover:text-accent">
              <span aria-hidden className={`inline-block text-xs text-muted transition-transform ${open ? "rotate-90" : ""}`}>▶</span>
              <h2 className="min-w-0">{title}</h2>
            </button>
          ) : <h2 className="min-w-0 text-sm font-semibold tracking-wide">{title}</h2>}
          {right}
        </header>
      )}
      {open && <div className="p-4">{children}</div>}
    </section>
  );
}

export function Stat({ label, value, tone }: { label: string; value: ReactNode; tone?: "up" | "down" | "warn" | "muted" }) {
  const color = tone === "up" ? "text-up" : tone === "down" ? "text-down" : tone === "warn" ? "text-warn" : "";
  return (
    <div className="min-w-0">
      <div className="text-xs text-muted">{label}</div>
      <div className={`num truncate text-lg font-semibold ${color}`}>{value}</div>
    </div>
  );
}

const STAGE_COLORS: Record<string, string> = {
  IDLE: "bg-panel-2 text-muted",
  WATCH: "bg-sky-500/15 text-sky-700 dark:text-sky-300",
  COMPRESSION: "bg-indigo-500/15 text-indigo-700 dark:text-indigo-300",
  ARMED: "bg-amber-500/20 text-amber-700 dark:text-amber-300",
  RETEST: "bg-teal-500/20 text-teal-700 dark:text-teal-300",
  EARLY_ENTRY: "bg-violet-500/20 text-violet-700 dark:text-violet-300",
  CONFIRMED: "bg-emerald-500/20 text-emerald-700 dark:text-emerald-300",
  RUNNER: "bg-emerald-600 text-white",
  EXITED: "bg-panel-2 text-muted line-through",
};

export function StageBadge({ stage }: { stage: string }) {
  return (
    <span className={`inline-block rounded px-2 py-0.5 text-xs font-semibold ${STAGE_COLORS[stage] ?? "bg-panel-2"}`}>
      {stage.replace("_", " ")}
    </span>
  );
}

/** 0..100 score as a bar with the value. */
export function ScoreBar({ label, value, threshold }: { label: string; value: number; threshold?: number }) {
  const width = Number.isFinite(value) ? Math.max(0, Math.min(100, value)) : 0;
  const passed = threshold != null && value >= threshold;
  return (
    <div className="flex items-center gap-2 text-xs">
      <span className="w-14 text-muted">{label}</span>
      <div className="relative h-2 flex-1 rounded bg-panel-2">
        <div className={`h-2 rounded ${passed ? "bg-up" : "bg-accent"}`} style={{ width: `${width}%` }} />
        {threshold != null && (
          <div className="absolute top-[-2px] h-3 w-px bg-warn" style={{ left: `${threshold}%` }} title={`threshold ${threshold}`} />
        )}
      </div>
      <span className="num w-8 text-right">{Number.isFinite(value) ? Math.round(value) : "–"}</span>
    </div>
  );
}

/** A signed state (−100 bearish … +100 bullish) drawn from the centre. */
export function SignedGauge({ label, value, signed = true }: { label: string; value: number; signed?: boolean }) {
  const v = Number.isFinite(value) ? value : 0;
  const pct = Math.min(100, Math.abs(v));
  const positive = v >= 0;
  return (
    <div className="text-xs">
      <div className="mb-1 flex justify-between">
        <span className="text-muted">{label}</span>
        <span className={`num font-semibold ${signed ? (positive ? "text-up" : "text-down") : ""}`}>
          {Number.isFinite(value) ? (signed && v > 0 ? "+" : "") + Math.round(v) : "–"}
        </span>
      </div>
      <div className="relative h-2 rounded bg-panel-2">
        {signed ? (
          <>
            <div className="absolute left-1/2 h-2 w-px bg-line" />
            <div
              className={`absolute h-2 rounded ${positive ? "bg-up" : "bg-down"}`}
              style={positive ? { left: "50%", width: `${pct / 2}%` } : { right: "50%", width: `${pct / 2}%` }}
            />
          </>
        ) : (
          <div className="h-2 rounded bg-accent" style={{ width: `${pct}%` }} />
        )}
      </div>
    </div>
  );
}

/** A button that asks for a second click before acting (for kill switch, exit-all, stop). */
export function ConfirmButton({ label, confirmLabel, onConfirm, tone = "danger", disabled }: {
  label: string; confirmLabel: string; onConfirm: () => void; tone?: "danger" | "neutral"; disabled?: boolean;
}) {
  const [armed, setArmed] = useState(false);
  const base = "rounded px-3 py-1.5 text-sm font-semibold transition-colors disabled:opacity-40";
  const color = armed
    ? "bg-down text-white"
    : tone === "danger" ? "border border-down/60 text-down hover:bg-down/10" : "border border-line hover:bg-panel-2";
  return (
    <button
      className={`${base} ${color}`}
      disabled={disabled}
      onClick={() => {
        if (armed) {
          setArmed(false);
          onConfirm();
        } else {
          setArmed(true);
          setTimeout(() => setArmed(false), 4000);
        }
      }}
    >
      {armed ? confirmLabel : label}
    </button>
  );
}

export function Table<T>({ rows, columns, empty = "Nothing yet.", rowStyle, before, hidden, baseline = false, onRowClick, rowKey }: {
  rows: T[];
  /** Optional: a stable key per row (a position's id), so a row's state (an exit in flight) stays with its row. */
  rowKey?: (row: T, i: number) => string | number;
  /**
   * width: the column's width (CSS, e.g. "5rem"). Tables that give the same widths line up with each other; a column
   * without one takes the room left over, and every column still grows to fit its content.
   */
  columns: { key: string; label: string; render: (row: T) => ReactNode; align?: "right"; width?: string }[];
  empty?: string;
  /** Optional per-row style (e.g. a background band per group of rows). */
  rowStyle?: (row: T, i: number) => CSSProperties | undefined;
  /** Optional full-width row rendered above row i (e.g. a group heading); null for none. */
  before?: (row: T, i: number) => ReactNode;
  /** Optional: rows not drawn (a folded group); the heading {@code before} them is still drawn. */
  hidden?: (row: T, i: number) => boolean;
  /** Line the cells up on their first line of text (rows whose cells hold two lines, e.g. a P&L and its %). */
  baseline?: boolean;
  /** Optional: a click anywhere on the row (not on its buttons, links or fields) opens it; the row keeps a button for keyboards. */
  onRowClick?: (row: T, i: number) => void;
}) {
  if (rows.length === 0) return <p className="text-sm text-muted">{empty}</p>;
  const click = (row: T, i: number) => (e: MouseEvent) => {
    if ((e.target as HTMLElement).closest("button, a, input, select, textarea, label")) return;
    if (window.getSelection()?.toString()) return;        // a drag to select the row's text, not a click
    onRowClick?.(row, i);
  };
  return (
    <div className="overflow-x-auto">
      <table className="w-full text-sm">
        {columns.some((c) => c.width) && <colgroup>{columns.map((c) => <col key={c.key} style={c.width ? { width: c.width } : undefined} />)}</colgroup>}
        <thead>
          <tr className="border-b border-line text-left text-xs text-muted">
            {columns.map((c) => (
              <th key={c.key} className={`px-2 py-1.5 align-bottom font-medium ${c.align === "right" ? "text-right" : ""}`}>{c.label}</th>
            ))}
          </tr>
        </thead>
        <tbody>
          {rows.map((row, i) => {
            const heading = before?.(row, i);
            return (
              <Fragment key={rowKey ? rowKey(row, i) : i}>
                {heading != null && heading !== false && (
                  <tr><td colSpan={columns.length} className="px-2 pb-1 pt-4">{heading}</td></tr>
                )}
                {!hidden?.(row, i) && <tr className={`border-b border-line/50 hover:bg-panel-2/50 ${onRowClick ? "cursor-pointer" : ""}`}
                  style={rowStyle?.(row, i)} onClick={onRowClick ? click(row, i) : undefined}>
                  {columns.map((c) => (
                    <td key={c.key} className={`px-2 py-1.5 ${baseline ? "align-baseline" : ""} ${c.align === "right" ? "num text-right" : ""}`}>{c.render(row)}</td>
                  ))}
                </tr>}
              </Fragment>
            );
          })}
        </tbody>
      </table>
    </div>
  );
}

export function Loading({ what }: { what: string }) {
  return <p className="text-sm text-muted">Loading {what}…</p>;
}

export function ErrorNote({ error }: { error: unknown }) {
  return <p className="text-sm text-down">Could not load: {error instanceof Error ? error.message : String(error)}</p>;
}

export function Pnl({ value }: { value: number | null | undefined }) {
  if (value == null || Number.isNaN(value)) return <span className="text-muted">–</span>;
  const r = Math.round(value);   // the sign of what is shown: −0.4 is "₹0", not "−₹0"
  return (
    <span className={`num ${r > 0 ? "text-up" : r < 0 ? "text-down" : ""}`}>
      {r > 0 ? "+" : r < 0 ? "−" : ""}₹{Math.abs(r).toLocaleString("en-IN")}
    </span>
  );
}
