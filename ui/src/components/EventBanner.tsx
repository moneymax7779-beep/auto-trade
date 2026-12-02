import { useQuery } from "@tanstack/react-query";
import { useEffect, useState } from "react";
import { Link } from "react-router";
import { get, type MarketEvents } from "../api";

const KEY = "autotrade.newsBannerDismissed";
const time = (iso: string) => new Date(iso).toLocaleTimeString("en-IN", { hour12: false, timeZone: "Asia/Kolkata",
  hour: "2-digit", minute: "2-digit" });

function dismissedIds(): Set<string> {
  try {
    return new Set(JSON.parse(window.localStorage.getItem(KEY) ?? "[]") as string[]);
  } catch {
    return new Set();
  }
}

/**
 * An unusual market move of the last 15 minutes (news service) and a scheduled market event in its window (news plan,
 * 2 Dec 2026): from 15 minutes before an RBI / Fed decision or a US CPI release until its reaction window ends.
 * Awareness only: nothing in trading reads it. Each line can be dismissed (this browser); nothing shows outside a window
 * or when the server cannot be read. Neutral colours: red / green mean down / up in this app.
 */
export function EventBanner() {
  const events = useQuery({ queryKey: ["market-events"], queryFn: () => get<MarketEvents>("/api/execution/market-events"),
    refetchInterval: 60_000, retry: false });
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const t = window.setInterval(() => setNow(Date.now()), 30_000);   // "Coming up" turns into "Now" on time
    return () => window.clearInterval(t);
  }, []);
  const [dismissed, setDismissed] = useState<Set<string>>(dismissedIds);
  const dismiss = (id: string) => {
    const next = new Set(dismissed).add(id);
    setDismissed(next);
    try {
      window.localStorage.setItem(KEY, JSON.stringify([...next].slice(-100)));
    } catch {
      // private window: dismissed for this page only
    }
  };
  const moves = (events.data?.moves ?? []).filter((m) => !dismissed.has(`move:${m.minute}`))
    .filter((m, i, all) => all.findIndex((x) => x.minute === m.minute) === i);
  const active = (events.data?.active ?? []).filter((e) => !dismissed.has(`event:${e.id}`));
  if (active.length === 0 && moves.length === 0) return null;
  const line = "flex items-start justify-between gap-2 rounded border border-warn/60 bg-warn/10 px-3 py-2 text-sm";
  const close = (id: string) => (
    <button type="button" className="shrink-0 text-xs text-muted hover:text-text" aria-label="Dismiss"
      onClick={() => dismiss(id)}>✕</button>);
  return (
    <div className="mb-3 space-y-1" role="status">
      {moves.map((m) => {
        const lines = m.message.split("\n");
        const cause = lines.find((l) => l.startsWith("• ")) ?? lines.find((l) => l.startsWith("No "));
        return (
          <div key={`move:${m.minute}`} className={line}>
            <Link to="/news" className="min-w-0 truncate md:whitespace-normal">
              <b>Unusual move</b> · {lines[0]}
              {cause && <span className="text-xs text-muted"> · {cause.replace(/^• /, "just before: ")}</span>}
            </Link>
            {close(`move:${m.minute}`)}
          </div>);
      })}
      {active.map((e) => {
        const at = new Date(e.at).getTime();
        const phase = now < at ? "Coming up" : e.confirmed ? "Just out" : "Due now (time not confirmed)";
        return (
          <div key={e.id} className={line}>
            <span className="min-w-0 truncate md:whitespace-normal">
              <b>{phase}: {e.name}</b> at {time(e.at)} IST
              <span className="text-xs text-muted"> · expect fast moves and wider spreads until about {time(new Date(at
                + e.windowMin * 60_000).toISOString())}</span>
            </span>
            {close(`event:${e.id}`)}
          </div>);
      })}
    </div>
  );
}
