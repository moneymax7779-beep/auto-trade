import { useSyncExternalStore } from "react";

/** The visible minutes of a surge chart (minutes since midnight IST). */
export interface View { a: number; b: number }

/**
 * The minute a day's charts end (minutes since midnight IST), shared by the price chart, the OI tape and the session
 * page so a linked window means the same on each. To 4 Dec 2026 the index froze at 15:15 and the auction's close printed
 * by 15:30: 15:30. From 7 Dec (CAS 2.0) the index trades to 15:30 and the auction runs 15:30-15:40 with the close
 * printed in its last two minutes: 15:41, so the auction lines and the close fit. One row per exchange file whose
 * auction ends after 15:30 (config/exchange, by effective_from); ExchangeChartEndTest checks this table against them.
 */
const CHART_ENDS: [from: string, end: number][] = [["2026-12-07", 15 * 60 + 41]];
export const CHART_DAY_START = 9 * 60 + 15;
export function chartDayEnd(date: string | undefined): number {
  let end = 15 * 60 + 30;
  for (const [from, e] of CHART_ENDS) if (date != null && date >= from) end = e;
  return end;
}

const LINK_KEY = "chart-link-time";
const views = new Map<string, View>();
const listeners = new Set<() => void>();
let linked = (() => {
  try { return localStorage.getItem(LINK_KEY) !== "false"; } catch { return true; }
})();

const notify = () => listeners.forEach((l) => l());
const subscribe = (l: () => void) => { listeners.add(l); return () => { listeners.delete(l); }; };

/**
 * A chart's time window. Linked (the default), NIFTY and SENSEX of the same day share one window, so
 * switching index keeps 13:00-14:00 in view; unlinked, each index keeps its own.
 */
export function useChartView(date: string, underlying: string, full: View): [View, (v: View | ((v: View) => View)) => void] {
  const key = () => (linked ? date : `${date}|${underlying}`);
  const view = useSyncExternalStore(subscribe, () => views.get(key()) ?? full);
  const set = (v: View | ((v: View) => View)) => {
    const k = key();
    const next = typeof v === "function" ? v(views.get(k) ?? full) : v;
    views.set(k, next);
    if (linked) views.set(`${date}|${underlying}`, next);
    notify();
  };
  return [view, set];
}

/** Sets the window another day's chart opens with (stepping to the previous day lands on its close, and so on). */
export function presetView(date: string, underlying: string, view: View) {
  views.set(linked ? date : `${date}|${underlying}`, view);
  views.set(`${date}|${underlying}`, view);
  notify();
}

export function useLinkedTime(): [boolean, (on: boolean) => void] {
  const on = useSyncExternalStore(subscribe, () => linked);
  const set = (value: boolean) => {
    linked = value;
    try { localStorage.setItem(LINK_KEY, String(value)); } catch { /* not kept */ }
    notify();
  };
  return [on, set];
}

/*
 * The moment under the mouse ("cursor") and the moment clicked ("pin") on one index's day, shared by the charts drawn
 * for it (the price chart and the OI panels under it), in minutes since midnight IST; null = none. Kept apart from the
 * window's listeners: the cursor changes on every mouse move.
 */
const moments = new Map<string, number | null>();
const momentListeners = new Set<() => void>();
const momentKey = (kind: "cursor" | "pin", date: string, underlying: string) => `${kind}|${date}|${underlying}`;

export function subscribeMoments(l: () => void) {
  momentListeners.add(l);
  return () => { momentListeners.delete(l); };
}

export function getMoment(kind: "cursor" | "pin", date: string, underlying: string): number | null {
  return moments.get(momentKey(kind, date, underlying)) ?? null;
}

export function setMoment(kind: "cursor" | "pin", date: string, underlying: string, m: number | null) {
  const key = momentKey(kind, date, underlying);
  if ((moments.get(key) ?? null) === m) return;
  moments.set(key, m);
  momentListeners.forEach((l) => l());
}

/** A component's view of the shared cursor or pin (re-renders when it changes). */
export function useMoment(kind: "cursor" | "pin", date: string, underlying: string): [number | null, (m: number | null) => void] {
  const m = useSyncExternalStore(subscribeMoments, () => getMoment(kind, date, underlying));
  return [m, (v: number | null) => setMoment(kind, date, underlying, v)];
}
