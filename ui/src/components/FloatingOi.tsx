import { type ComponentProps, type ReactNode, useId } from "react";
import { FloatingPanel, resetFloat, useFloatOpen, useWide, type FloatRect } from "./FloatingPanel";
import { OiTapePanel } from "./OiTapePanel";

/**
 * Windows floating over the expanded chart (user 3 Dec 2026): the OI tape and the strike ladder (from a screenshot of
 * both over the NIFTY 1-minute candles at 80 % opacity), and on a live day the line orders (the chart-order desk: draw,
 * ticket, Arm, Exit; a replay's controls with them) and the manual buy ("also add line strategy and manual buy too"),
 * which the full-screen chart otherwise hid. Each is moved, resized, faded, folded or closed on its own. Wide screens
 * only; a phone keeps the plain expanded chart. The page's own panels under the chart are unchanged.
 */
export interface FloatWindow {
  id: string;
  /** the window's title bar */
  title: string;
  /** its toggle in the expanded chart's toolbar */
  label: string;
  /** its toggle's tooltip */
  help: string;
  defaults: (vw: number, vh: number) => FloatRect;
  content: ReactNode;
}

type TapeProps = Omit<ComponentProps<typeof OiTapePanel>, "part" | "bare" | "title" | "insets">;

/** The OI tape (left-centre, top) and the ATM ± 7 strike ladder (right, top, clear of the price tags). */
export function oiWindows(props: TapeProps): FloatWindow[] {
  return [
    { id: "oi-tape", title: `${props.underlying} · OI tape`, label: "OI tape", help: "the OI tape as a floating window",
      defaults: (vw, vh) => ({ x: Math.round(vw * 0.19), y: Math.round(vh * 0.09), w: Math.min(640, Math.round(vw * 0.4)), h: Math.min(600, Math.round(vh * 0.46)) }),
      content: <OiTapePanel {...props} part="tape" /> },
    { id: "oi-strikes", title: `${props.underlying} · strikes`, label: "strikes", help: "the strike ladder (ATM ± 7) as a floating window",
      // tall enough for the 15 rows without scrolling
      defaults: (vw, vh) => { const w = Math.min(560, Math.round(vw * 0.3)); return { x: vw - w - 120, y: Math.round(vh * 0.09), w, h: Math.min(490, Math.round(vh * 0.8)) }; },
      content: <OiTapePanel {...props} part="strikes" /> },
  ];
}

/**
 * The line orders (bottom-left, under the tape) and the manual buy (beside them, clear of the price scale), each only when
 * given. A replay's desk is its controls with its chart orders (one window, titled for the replay).
 */
export function tradeWindows(underlying: string, desk: ReactNode | null, manual: ReactNode | null, replay: boolean): FloatWindow[] {
  const out: FloatWindow[] = [];
  if (desk) {
    out.push({ id: "chart-orders", title: `${underlying} · ${replay ? "replay · chart orders" : "line orders"}`, label: replay ? "replay" : "lines",
      help: replay ? "the replay's controls and chart orders as a floating window" : "the line strategy's desk (draw, arm, exit) as a floating window",
      defaults: (vw, vh) => { const h = Math.min(330, Math.round(vh * 0.36)); return { x: Math.round(vw * 0.19), y: vh - h - 30, w: Math.min(640, Math.round(vw * 0.4)), h }; },
      content: desk });
  }
  if (manual) {
    out.push({ id: "manual-buy", title: `${underlying} · manual buy`, label: "buy", help: "the manual Buy CE / PE and Exit as a floating window",
      // 10 Dec 2026 (user: the window covered the price scale and the level tags): beside the line orders, ending at
      // least 240 px short of the right edge, where the scale and the tags are; taller for the one-line card and its lines
      defaults: (vw, vh) => {
        const x = Math.round(vw * 0.19) + Math.min(640, Math.round(vw * 0.4)) + 12;
        const w = Math.max(360, Math.min(520, vw - x - 240)), h = Math.min(380, Math.round(vh * 0.42));
        return { x: Math.max(8, Math.min(x, vw - w - 240)), y: vh - h - 30, w, h };
      },
      content: manual });
  }
  return out;
}

export function FloatingWindows({ windows }: { windows: FloatWindow[] }) {
  const wide = useWide();
  if (!wide) return null;
  return <>{windows.map((w) => <FloatingPanel key={w.id} id={w.id} title={w.title} defaults={w.defaults}>{w.content}</FloatingPanel>)}</>;
}

/** A window this day can't have (no live session, a replay), shown greyed in the toolbar with the reason. */
export interface UnavailableWindow {
  label: string;
  /** short, shown next to the greyed buttons and as their tooltip, e.g. "live session only" */
  why: string;
}

/**
 * The expanded chart's toolbar: show or hide each window, and put them all back in their default places. Windows this
 * day can't have stay visible but greyed, with the reason beside them (user 3 Dec 2026: "show greyed buttons with live
 * session only note"), so the line orders and the manual buy don't seem to have gone missing on a past day.
 */
export function FloatingTools({ windows, unavailable = [] }: { windows: FloatWindow[]; unavailable?: UnavailableWindow[] }) {
  const wide = useWide();
  const noteId = useId();
  if (!wide || windows.length + unavailable.length === 0) return null;
  const whys = [...new Set(unavailable.map((u) => u.why))];
  return (
    <div className="flex items-center gap-0.5" role="group" aria-label="Floating windows">
      <span className="text-muted">float</span>
      {windows.map((w) => <Toggle key={w.id} w={w} />)}
      {unavailable.map((u) => (
        // aria-disabled, not disabled: it stays focusable and its tooltip shows
        <button key={u.label} type="button" aria-disabled="true" aria-describedby={noteId} title={`${u.label}: ${u.why}`}
          className="cursor-not-allowed rounded px-2 py-0.5 text-muted opacity-50">{u.label}</button>
      ))}
      {whys.length > 0 && <span id={noteId} className="text-[11px] italic text-muted">({whys.join(" · ")})</span>}
      {windows.length > 0 && (
        <button type="button" className="ml-1 text-accent hover:underline" onClick={() => windows.forEach((w) => resetFloat(w.id))}
          title="every window open, in its default place, size and opacity">reset windows</button>
      )}
    </div>
  );
}

function Toggle({ w }: { w: FloatWindow }) {
  const [open, setOpen] = useFloatOpen(w.id);
  return (
    <button type="button" aria-pressed={open} onClick={() => setOpen(!open)} title={w.help}
      className={`rounded px-2 py-0.5 ${open ? "bg-panel-2 font-semibold" : "text-muted hover:text-text"}`}>{w.label}</button>
  );
}
