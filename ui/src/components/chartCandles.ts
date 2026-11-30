import { useState } from "react";
import type { SessionStructure } from "../api";

/**
 * The index chart's candles (30 Nov 2026, user: "I want a professional chart"): 1, 3, 5 or 15 minutes, aligned to 09:15.
 * 3 minutes stays the default and is ma-cross's own structure (its EMAs are of those closes, whatever the candles shown).
 */
export type Timeframe = 1 | 3 | 5 | 15;
export const TIMEFRAMES: Timeframe[] = [1, 3, 5, 15];
const TF_KEY = "surge-chart-timeframe";
const OPEN_MINUTE = 9 * 60 + 15, CLOSE_MINUTE = 15 * 60 + 30;
/** Candles cover 09:15-15:29, as the server's minute bars do (the 15:30 point is the closing print, not a minute). */
const inSession = (t: string) => { const m = minutesOf(t); return m >= OPEN_MINUTE && m < CLOSE_MINUTE; };

/** One candle: its first minute "HH:mm", open, high, low, close, and the number of minutes it spans. */
export type Candle = [string, number, number, number, number];

const minutesOf = (t: string) => { const [h, m] = t.split(":").map(Number); return h * 60 + m; };
const hhmm = (m: number) => `${String(Math.floor(m / 60)).padStart(2, "0")}:${String(m % 60).padStart(2, "0")}`;

/** The candles' timeframe, kept in the browser (3 minutes when nothing is kept or storage is unavailable). */
export function useTimeframe(): [Timeframe, (tf: Timeframe) => void] {
  const [tf, setTf] = useState<Timeframe>(() => {
    try {
      const v = Number(localStorage.getItem(TF_KEY));
      if (TIMEFRAMES.includes(v as Timeframe)) return v as Timeframe;
    } catch { /* storage unavailable: the default */ }
    return 3;
  });
  const update = (next: Timeframe) => {
    setTf(next);
    try { localStorage.setItem(TF_KEY, String(next)); } catch { /* not kept */ }
  };
  return [tf, update];
}

/**
 * The day's 1-minute bars: the server's (structure.minutes), carried on to the latest index close the chart has (a live
 * or replayed minute newer than the structure's last refresh, the forming minute). Those newer minutes take the pushed
 * high / low ({@code live}, the price stream's own minute range) where it has them, else only their closes (open = the
 * previous close). Without the server's bars at all (an older server) every minute is made from closes ({@code approx}).
 */
export function minuteBars(structure: SessionStructure | undefined, all: [string, number][],
  live?: Map<string, { h: number; l: number }>): { bars: Candle[]; approx: boolean } {
  // the structure not read yet: no bars (rather than a moment of "candles from closes")
  if (!structure) return { bars: [], approx: false };
  const server = structure.minutes, closes = all.filter(([t]) => inSession(t));
  const bars = (server ?? []).map((b) => [...b] as Candle);
  const byMinute = new Map(bars.map((b, i) => [minutesOf(b[0]), i]));
  let last = bars.length ? minutesOf(bars[bars.length - 1][0]) : -1;
  const widen = (b: Candle) => {
    const r = live?.get(b[0]);
    if (r) { b[2] = Math.max(b[2], r.h); b[3] = Math.min(b[3], r.l); }
  };
  for (const [t, c] of closes) {
    const m = minutesOf(t), i = byMinute.get(m);
    if (i != null) {
      // the server's last minute may still be forming: its close moves on (the structure is refreshed every 30 s)
      if (m === last) { const b = bars[i]; b[4] = c; b[2] = Math.max(b[2], c); b[3] = Math.min(b[3], c); widen(b); }
      continue;
    }
    if (m < last) continue;
    const o = bars.length ? bars[bars.length - 1][4] : c;
    const b: Candle = [t, o, Math.max(o, c), Math.min(o, c), c];
    widen(b);
    bars.push(b);
    last = m;
  }
  return { bars, approx: server === undefined };
}

/** Minute bars into {@code tf}-minute candles aligned to 09:15, each stamped with its first minute. */
export function aggregate(bars: Candle[], tf: number): Candle[] {
  if (tf <= 1) return bars;
  const out: Candle[] = [];
  let slot = Number.NaN;
  for (const [t, o, h, l, c] of bars) {
    const m = minutesOf(t);
    if (m < OPEN_MINUTE) continue;
    const s = Math.floor((m - OPEN_MINUTE) / tf);
    if (s !== slot) { out.push([hhmm(OPEN_MINUTE + s * tf), o, h, l, c]); slot = s; continue; }
    const k = out[out.length - 1];
    k[2] = Math.max(k[2], h); k[3] = Math.min(k[3], l); k[4] = c;
  }
  return out;
}

/**
 * The candles the chart draws at {@code tf}: 3 minutes are ma-cross's own (structure.candles, a bar once it has closed);
 * the other timeframes come from the minute bars and include the forming one. {@code approx}: made from closes only.
 */
export function candlesFor(tf: Timeframe, structure: SessionStructure | undefined, closes: [string, number][],
  live?: Map<string, { h: number; l: number }>): { candles: Candle[]; approx: boolean } {
  if (tf === 3) return { candles: structure?.candles ?? [], approx: false };
  const { bars, approx } = minuteBars(structure, closes, live);
  return { candles: aggregate(bars, tf), approx };
}

/** The candle of {@code tf} minutes holding minute {@code m}, if any. */
export function candleAt(candles: Candle[], tf: number, m: number): Candle | undefined {
  // candles are sorted: a binary search for the last one starting at or before m
  let lo = 0, hi = candles.length - 1, found = -1;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (minutesOf(candles[mid][0]) <= m) { found = mid; lo = mid + 1; } else hi = mid - 1;
  }
  if (found < 0) return undefined;
  const c = candles[found];
  return m < minutesOf(c[0]) + tf ? c : undefined;
}
