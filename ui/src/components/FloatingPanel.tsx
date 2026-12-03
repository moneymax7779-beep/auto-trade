import { type KeyboardEvent, type PointerEvent, type ReactNode, useEffect, useLayoutEffect, useRef, useState, useSyncExternalStore } from "react";

/**
 * Floating windows over the expanded chart (user 3 Dec 2026: the OI tape and the strike ladder floating over the
 * candles at 80 % opacity, each moved on its own, like a trader's floating windows). A window is dragged by its title
 * bar, resized from its corner, folded to its bar, faded, closed and reopened, and its place is kept per browser.
 */
export interface FloatRect { x: number; y: number; w: number; h: number }
interface FloatState extends FloatRect { open: boolean; collapsed: boolean; opacity: number }

const KEY = "float-panel-v1:";
const BAR = 30;                // the title bar's height
const KEEP = 120;              // this much of the title bar always stays on screen (a window is never lost off an edge)
const MIN_W = 260, MIN_H = 140;
const STEP = 10, BIG_STEP = 50;
// the window's opacity, set from its title bar (user 3 Dec 2026: "add opacity buttons to these to make the chart visible")
const MIN_OPACITY = 0.2, OPACITY_STEP = 0.1;
/**
 * Marks the element windows may not cover (the expanded chart's toolbar: its Close button and the windows' own
 * toggles); a window's top is held below its bottom edge. Set on one element at a time (the expanded chart's).
 */
export const FLOAT_TOP_ATTR = "data-float-top";

// stored choices, shared by every component reading one window (its toggle in the chart's toolbar, the window itself)
const listeners = new Set<() => void>();
const cache = new Map<string, Partial<FloatState> | null>();
const subscribe = (l: () => void) => { listeners.add(l); return () => { listeners.delete(l); }; };
function stored(id: string): Partial<FloatState> | null {
  if (cache.has(id)) return cache.get(id)!;
  let v: Partial<FloatState> | null = null;
  try {
    const raw = localStorage.getItem(KEY + id);
    if (raw) { const p = JSON.parse(raw); if (p && typeof p === "object") v = p as Partial<FloatState>; }
  } catch { /* private window or blocked storage: the default place */ }
  cache.set(id, v);
  return v;
}
function store(id: string, v: Partial<FloatState> | null) {
  cache.set(id, v);
  try { if (v) localStorage.setItem(KEY + id, JSON.stringify(v)); else localStorage.removeItem(KEY + id); } catch { /* kept for this page only */ }
  listeners.forEach((l) => l());
}
/** Merges fields into a window's stored state (only those given: a fold or fade never pins the default place). */
const patch = (id: string, p: Partial<FloatState>) => store(id, { ...(stored(id) ?? {}), ...p });
const num = (v: unknown): v is number => typeof v === "number" && Number.isFinite(v);

/** One window's stored state: open (default) or closed, and how to change it. Shared with the window itself. */
export function useFloatOpen(id: string): [boolean, (open: boolean) => void] {
  const s = useSyncExternalStore(subscribe, () => stored(id));
  return [s?.open !== false, (open) => patch(id, { open })];
}
/** Back to the default place, size and opacity, open and unfolded. */
export const resetFloat = (id: string) => store(id, null);

function useViewport() {
  const [vp, setVp] = useState(() => ({ w: window.innerWidth, h: window.innerHeight }));
  useEffect(() => {
    const on = () => setVp({ w: window.innerWidth, h: window.innerHeight });
    window.addEventListener("resize", on);
    return () => window.removeEventListener("resize", on);
  }, []);
  return vp;
}

/** The bottom edge of the element windows must stay below (0 when there is none); follows its wrapping and the screen. */
function useTopInset() {
  const [top, setTop] = useState(0);
  useLayoutEffect(() => {
    const el = document.querySelector<HTMLElement>(`[${FLOAT_TOP_ATTR}]`);
    if (!el) return;
    const on = () => setTop(Math.max(0, Math.ceil(el.getBoundingClientRect().bottom)));
    on();
    const ro = new ResizeObserver(on);
    ro.observe(el);
    window.addEventListener("resize", on);
    return () => { ro.disconnect(); window.removeEventListener("resize", on); };
  }, []);
  return top;
}

/** Wide enough for floating windows (the tablet and desktop layout); a phone keeps the plain expanded chart. */
export function useWide(query = "(min-width: 768px)") {
  const [wide, setWide] = useState(() => typeof window !== "undefined" && !!window.matchMedia?.(query).matches);
  useEffect(() => {
    const m = window.matchMedia?.(query);
    if (!m) return;
    const on = () => setWide(m.matches);
    m.addEventListener("change", on);
    return () => m.removeEventListener("change", on);
  }, [query]);
  return wide;
}

/**
 * A rectangle kept on screen: never smaller than the minimum, at most the room below {@code top}, its top edge below
 * {@code top} and at least {@link KEEP} pixels of its title bar on screen sideways and its whole bar above the bottom.
 */
export function clampRect(r: FloatRect, vw: number, vh: number, top = 0): FloatRect {
  const room = Math.max(MIN_H, vh - top);
  const w = Math.round(Math.min(Math.max(r.w, MIN_W), Math.max(MIN_W, vw)));
  const h = Math.round(Math.min(Math.max(r.h, MIN_H), room));
  const x = Math.round(Math.min(Math.max(r.x, KEEP - w), vw - KEEP));
  const y = Math.round(Math.max(Math.min(r.y, vh - BAR), top));
  return { x, y, w, h };
}

// the window last touched is drawn on top of the other
let topZ = 20;

export function FloatingPanel({ id, title, defaults, opacity = 0.8, children }: {
  /** the key its place is kept under in this browser */
  id: string;
  title: string;
  /** its place and size before it is moved, for a screen of this size */
  defaults: (vw: number, vh: number) => FloatRect;
  /** its opacity before one is chosen */
  opacity?: number;
  children: ReactNode;
}) {
  const vp = useViewport();
  const topInset = useTopInset();
  const saved = useSyncExternalStore(subscribe, () => stored(id));
  const placed = num(saved?.x) && num(saved?.y) && num(saved?.w) && num(saved?.h);
  const s: FloatState = {
    open: saved?.open !== false, collapsed: saved?.collapsed === true,
    opacity: num(saved?.opacity) ? Math.min(1, Math.max(MIN_OPACITY, saved.opacity)) : opacity,
    ...(placed ? { x: saved!.x!, y: saved!.y!, w: saved!.w!, h: saved!.h! } : defaults(vp.w, vp.h)),
  };
  // a drag or resize in progress: drawn as it goes, stored once let go (the latest rectangle is kept in a ref too, so
  // the release stores where the pointer really ended, not the last rendered step)
  const [temp, setTemp] = useState<FloatRect | null>(null);
  const latest = useRef<FloatRect | null>(null);
  const gesture = useRef<{ kind: "move" | "size"; px: number; py: number; r: FloatRect } | null>(null);
  const [z, setZ] = useState(() => ++topZ);
  const r = clampRect(temp ?? s, vp.w, vp.h, topInset);
  const place = (next: FloatRect) => patch(id, clampRect(next, vp.w, vp.h, topInset));
  const raise = () => { if (z !== topZ) setZ(++topZ); };
  if (!s.open) return null;

  const start = (kind: "move" | "size") => (e: PointerEvent<HTMLElement>) => {
    if (e.button !== 0) return;
    // the bar's own buttons (fade, fold, reset, close) are clicks, not drags
    if (kind === "move" && (e.target as HTMLElement).closest("[data-no-drag]")) return;
    e.preventDefault();
    e.currentTarget.setPointerCapture(e.pointerId);
    gesture.current = { kind, px: e.clientX, py: e.clientY, r };
    latest.current = null;
  };
  const move = (e: PointerEvent<HTMLElement>) => {
    const g = gesture.current;
    if (!g) return;
    const dx = e.clientX - g.px, dy = e.clientY - g.py;
    const next = g.kind === "move" ? { ...g.r, x: g.r.x + dx, y: g.r.y + dy } : { ...g.r, w: g.r.w + dx, h: g.r.h + dy };
    latest.current = next;
    setTemp(next);
  };
  const end = () => {
    if (!gesture.current) return;
    gesture.current = null;
    if (latest.current) place(latest.current);
    latest.current = null;
    setTemp(null);
  };
  const keys = (kind: "move" | "size") => (e: KeyboardEvent<HTMLElement>) => {
    const d = e.shiftKey ? BIG_STEP : STEP;
    const by: Record<string, [number, number]> = { ArrowLeft: [-d, 0], ArrowRight: [d, 0], ArrowUp: [0, -d], ArrowDown: [0, d] };
    const v = by[e.key];
    if (!v) return;
    e.preventDefault();
    e.stopPropagation();
    place(kind === "move" ? { ...r, x: r.x + v[0], y: r.y + v[1] } : { ...r, w: r.w + v[0], h: r.h + v[1] });
  };
  const fade = (by: number) => patch(id, { opacity: Math.round(Math.min(1, Math.max(MIN_OPACITY, s.opacity + by)) * 10) / 10 });
  const pct = Math.round(s.opacity * 100);
  const barBtn = "rounded px-1.5 leading-6 text-muted hover:bg-panel-2 hover:text-text focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent";
  const arrows = "ArrowUp ArrowDown ArrowLeft ArrowRight Shift+ArrowUp Shift+ArrowDown Shift+ArrowLeft Shift+ArrowRight";
  return (
    <section aria-label={`${title} (floating window)`} data-float={id} onPointerDownCapture={raise} onFocusCapture={raise}
      className="fixed flex flex-col overflow-hidden rounded-lg border border-line shadow-xl"
      style={{ left: r.x, top: r.y, width: r.w, height: s.collapsed ? BAR + 2 : r.h, zIndex: z }}>
      {/* the content fades to the chosen opacity; the title bar never below 80 %, so its buttons stay readable */}
      <div className="flex shrink-0 cursor-move select-none items-center gap-1 border-b border-line bg-panel pl-1 pr-1 text-xs"
        style={{ height: BAR, touchAction: "none", opacity: Math.max(0.8, s.opacity) }}
        onPointerDown={start("move")} onPointerMove={move} onPointerUp={end} onPointerCancel={end} onLostPointerCapture={end}
        onDoubleClick={(e) => { if (!(e.target as HTMLElement).closest("[data-no-drag]")) patch(id, { collapsed: !s.collapsed }); }}>
        <button type="button" onKeyDown={keys("move")} aria-roledescription="window handle" aria-keyshortcuts={arrows}
          aria-label={`Move ${title}: arrow keys move it, Shift + arrow keys by more`}
          title="drag to move · arrow keys move it (Shift: further) · double-click the bar to fold it"
          className="flex min-w-0 flex-1 cursor-move items-center gap-1.5 rounded px-1 text-left font-semibold focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent">
          <span aria-hidden className="text-muted">⠿</span><span className="truncate">{title}</span>
        </button>
        <span data-no-drag className="flex shrink-0 items-center">
          <span role="group" aria-label={`${title} opacity`} className="mr-1 flex items-center">
            <button type="button" className={`${barBtn} disabled:opacity-30`} aria-label={`More see-through: ${title}`} title="more see-through (the chart shows more)"
              disabled={s.opacity <= MIN_OPACITY + 1e-6} onClick={() => fade(-OPACITY_STEP)}>◌</button>
            <button type="button" className={`${barBtn} num w-11 text-center`} aria-label={`${title} opacity ${pct} %: click to toggle between 40 % and 100 %`}
              title="opacity: click for 40 % / 100 %" onClick={() => patch(id, { opacity: s.opacity > 0.4 + 1e-6 ? 0.4 : 1 })}>{pct}%</button>
            <button type="button" className={`${barBtn} disabled:opacity-30`} aria-label={`Less see-through: ${title}`} title="less see-through"
              disabled={s.opacity >= 1 - 1e-6} onClick={() => fade(OPACITY_STEP)}>●</button>
          </span>
          <button type="button" className={barBtn} aria-expanded={!s.collapsed} aria-label={s.collapsed ? `Unfold ${title}` : `Fold ${title}`}
            title={s.collapsed ? "unfold" : "fold to its title bar"} onClick={() => patch(id, { collapsed: !s.collapsed })}>{s.collapsed ? "▸" : "▾"}</button>
          <button type="button" className={barBtn} aria-label={`Put ${title} back in its default place`} title="default place, size and opacity"
            onClick={() => resetFloat(id)}>↺</button>
          <button type="button" className={barBtn} aria-label={`Close ${title}`} title="close (reopen it from the chart's toolbar)"
            onClick={() => patch(id, { open: false })}>✕</button>
        </span>
      </div>
      {!s.collapsed && (
        <>
          {/* bottom padding: the resize grip never sits on the content */}
          <div className="min-h-0 flex-1 overflow-auto overscroll-contain bg-panel p-2 pb-4" style={{ opacity: s.opacity }}>{children}</div>
          <div role="button" tabIndex={0} aria-roledescription="resize handle" aria-keyshortcuts={arrows}
            aria-label={`Resize ${title}: arrow keys change its size`} title="drag to resize · arrow keys too"
            onPointerDown={start("size")} onPointerMove={move} onPointerUp={end} onPointerCancel={end} onLostPointerCapture={end}
            onKeyDown={keys("size")}
            className="absolute bottom-0 right-0 h-4 w-4 cursor-nwse-resize text-muted focus-visible:outline focus-visible:outline-2 focus-visible:outline-accent"
            style={{ touchAction: "none" }}>
            <svg viewBox="0 0 16 16" className="h-4 w-4" aria-hidden><path d="M15 6 6 15M15 11 11 15" stroke="currentColor" strokeWidth="1.3" /></svg>
          </div>
        </>
      )}
    </section>
  );
}
