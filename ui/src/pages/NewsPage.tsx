import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { Link } from "react-router";
import { get, postJson, type NewsAlert, type NewsItem, type NewsPageData, type NewsTier } from "../api";
import { ErrorNote, Loading, Panel } from "../components/ui";

// News (news-awareness plan, 2 Dec 2026): what is scheduled, what just moved the market and what came out just before
// it, and the filtered feed by source reliability. Awareness only: nothing in strategies, risk or orders reads any of it,
// and nothing here says which way the market goes next.

const IST = { timeZone: "Asia/Kolkata", hour12: false } as const;
const istDay = (d: Date) => d.toLocaleDateString("en-CA", { timeZone: "Asia/Kolkata" });
const hm = (iso: string) => new Date(iso).toLocaleTimeString("en-IN", { ...IST, hour: "2-digit", minute: "2-digit" });
/** "14:05" today, "Mon 14:05" on another day (the 24 h and 72 h views span days). */
const when = (iso: string) => {
  const d = new Date(iso);
  return istDay(d) === istDay(new Date()) ? hm(iso)
    : `${d.toLocaleDateString("en-IN", { timeZone: "Asia/Kolkata", weekday: "short" })} ${hm(iso)}`;
};
const ago = (iso: string) => {
  const m = Math.max(0, Math.round((Date.now() - new Date(iso).getTime()) / 60_000));
  return m < 1 ? "now" : m < 60 ? `${m}m ago` : m < 1440 ? `${Math.floor(m / 60)}h ago` : `${Math.floor(m / 1440)}d ago`;
};
const dayHm = (iso: string) => new Date(iso).toLocaleString("en-IN", { ...IST, weekday: "short", day: "numeric",
  month: "short", hour: "2-digit", minute: "2-digit" });
const chip = (on: boolean) => `rounded border px-2 py-0.5 text-xs ${on ? "border-accent bg-accent/15 text-text"
  : "border-line text-muted hover:text-text"}`;
/** Tiers are reliability, not direction: neutral tones (green / red mean up / down in this app). */
const TIER_TONE: Record<NewsTier, string> = { OFFICIAL: "border border-text/60 text-text", WIRE: "border border-line text-text",
  MEDIA: "border border-line text-muted" };
const TOPIC_NAMES: Record<string, string> = { RBI_POLICY: "RBI", SEBI_MARKETS: "SEBI", FED_US_RATES: "Fed / US rates",
  US_DATA: "US data", INDIA_DATA: "India data", BUDGET_TAX: "Budget / tax", TRADE_TARIFF: "Trade / tariffs", CRUDE: "Crude",
  RUPEE: "Rupee", FLOWS: "FII / DII", GEOPOLITICS: "Geopolitics", GLOBAL_MARKETS: "Global markets",
  INDEX_WEIGHTS: "Nifty stocks", MARKET_MOVE: "Market" };
/** "NIFTY:HDFCBANK:9.85" tags: the NIFTY 50 stocks an item names, with their index weight. */
const stockTags = (topics: string) => topics.split(",").filter((t) => t.startsWith("NIFTY:")).map((t) => {
  const [, symbol, weight] = t.split(":");
  return { symbol, weight: Number(weight) };
});
/** An aggregator repeats the title (and its outlet) as the summary: shown once. */
const bare = (t: string) => t.replace(/\s+[-–|]\s+[^-–|]{2,40}$/, "").trim();
const repeats = (title: string, summary: string) => {
  const a = bare(title).toLowerCase(), b = summary.toLowerCase();
  return !b || b.startsWith(a) || a.startsWith(bare(summary).toLowerCase());
};
const wrapText = "whitespace-pre-wrap font-sans [overflow-wrap:anywhere]";

function TierBadge({ tier }: { tier: NewsTier }) {
  return <span className={`rounded px-1.5 py-0.5 text-[10px] font-semibold tracking-wide ${TIER_TONE[tier]}`}>{tier}</span>;
}

function Importance({ n }: { n: number }) {
  const label = n === 3 ? "major" : n === 2 ? "important" : "minor";
  return <span className="text-warn" role="img" aria-label={`importance: ${label}`} title={`importance: ${label}`}>
    {"●".repeat(n)}<span className="text-muted">{"○".repeat(3 - n)}</span></span>;
}

export function NewsPage() {
  const [hours, setHours] = useState(24);
  const [tier, setTier] = useState<NewsTier | null>(null);
  const [topic, setTopic] = useState<string | null>(null);
  const [minImportance, setMinImportance] = useState(2);
  const params = new URLSearchParams({ hours: String(hours), minImportance: String(minImportance) });
  if (tier) params.set("tier", tier);
  if (topic) params.set("topic", topic);
  const news = useQuery({ queryKey: ["news", hours, tier, topic, minImportance],
    queryFn: () => get<NewsPageData>(`/api/execution/news?${params}`), refetchInterval: 30_000,
    placeholderData: keepPreviousData });
  const qc = useQueryClient();
  const level = useMutation({ mutationFn: (l: string) => postJson("/api/execution/news/subscription", { level: l }),
    onSuccess: () => qc.invalidateQueries({ queryKey: ["news"] }) });

  if (news.isLoading) return <Loading what="news" />;
  if (!news.data) return <ErrorNote error={news.error} />;      // only when there is nothing to show
  const d = news.data;
  return (
    <div className="space-y-4">
      <p className="text-xs text-muted">Only what can move NIFTY / SENSEX is kept: policy decisions, macro prints, real
        shocks, flows, and events at NIFTY 50 stocks (all in F&amp;O; weight = share of the index). Tips, outlooks, previews
        and market wraps are dropped. Awareness only: nothing in trading reads this, and nothing here says which way the
        market goes next.</p>
      {news.error && <p className="text-xs text-warn">Could not refresh just now; showing what was loaded at
        {" "}{new Date(news.dataUpdatedAt).toLocaleTimeString("en-IN", { ...IST })}.</p>}
      {!d.running && <p className="rounded border border-warn/60 bg-warn/10 px-3 py-2 text-sm">News is not running:
        {" "}{d.reason}</p>}

      {d.running && d.canSubscribe && (
        <Panel title="My alerts on Telegram"
          right={d.admin ? <span className="text-xs text-muted">the admin chat also gets every alert</span> : undefined}>
          <div className="flex flex-wrap items-center gap-2 text-sm">
            {(["ALL", "IMPORTANT", "OFF"] as const).map((l) => (
              <button key={l} type="button" className={chip(d.level === l)} aria-pressed={d.level === l}
                disabled={level.isPending} onClick={() => level.mutate(l)}>
                {l === "ALL" ? "Everything" : l === "IMPORTANT" ? "Moves, decisions and briefs" : "Off"}
              </button>))}
            <span className="text-xs text-muted">At most {d.hourlyCap ?? 10} moves / developing stories an hour; none
              22:00–07:00 (held items come at 07:00).</span>
          </div>
          {d.level !== "OFF" && d.telegramLinked === false && (
            <p className="mt-2 text-xs text-warn">Your Telegram is not linked, so nothing reaches you yet. Link it in
              {" "}<Link to="/settings" className="underline">Settings</Link>.</p>)}
          {level.error && <ErrorNote error={level.error} />}
        </Panel>)}

      <div className="grid gap-4 md:grid-cols-2">
        <Panel title="Unusual moves today">
          {(d.moves ?? []).length === 0 ? <p className="text-sm text-muted">None: the index futures and India VIX moved within
            their usual range for each minute.</p> : (
            <ul className="space-y-3">
              {d.moves!.filter((m, i, all) => all.findIndex((x) => x.minute === m.minute) === i).map((m) => (
                <li key={m.id} className="text-sm"><pre className={wrapText}>{m.message}</pre></li>))}
            </ul>)}
        </Panel>
        <Panel title="Scheduled events (next 7 days)">
          {d.events.length === 0 ? <p className="text-sm text-muted">None listed.</p> : (
            <ul className="space-y-1 text-sm">
              {d.events.map((e) => {
                const done = new Date(e.at).getTime() < Date.now();
                return (
                  <li key={e.id} className={done ? "text-muted" : undefined}><span className="num text-muted">{dayHm(e.at)}</span>
                    {" "}· {e.name}{done && " (done)"}
                    {!e.confirmed && !done && <span className="text-xs text-muted"> (time not confirmed)</span>}</li>);
              })}
            </ul>)}
        </Panel>
      </div>

      {d.running && (
        <Panel title="Feed" right={<span className="text-xs text-muted">refreshes every 30 s</span>}>
          <div className="mb-3 flex flex-wrap gap-2" role="group" aria-label="Feed filters">
            {[6, 24, 72].map((h) => <button key={h} type="button" className={chip(hours === h)} aria-pressed={hours === h}
              onClick={() => setHours(h)}>{h} h</button>)}
            <span className="mx-1 text-line" aria-hidden>|</span>
            {(["OFFICIAL", "WIRE", "MEDIA"] as const).map((t) => (
              <button key={t} type="button" className={chip(tier === t)} aria-pressed={tier === t}
                onClick={() => setTier(tier === t ? null : t)}>{t}</button>))}
            <span className="mx-1 text-line" aria-hidden>|</span>
            {[2, 3].map((n) => <button key={n} type="button" className={chip(minImportance === n)}
              aria-pressed={minImportance === n} onClick={() => setMinImportance(n)}>
              {n === 2 ? "All important" : "Major only"}</button>)}
          </div>
          <div className="mb-3 flex flex-wrap gap-1" role="group" aria-label="Topics">
            {(d.topics ?? []).map((t) => (
              <button key={t} type="button" className={chip(topic === t)} aria-pressed={topic === t}
                onClick={() => setTopic(topic === t ? null : t)}>{TOPIC_NAMES[t] ?? t}</button>))}
          </div>
          <div className={news.isPlaceholderData ? "opacity-50 transition-opacity" : "transition-opacity"}>
            <Feed items={d.items ?? []} />
          </div>
        </Panel>)}

      {d.running && (
        <div className="grid gap-4 md:grid-cols-2">
          <Panel title={`Sent today (${(d.alerts ?? []).length})`} collapsible="news-sent" defaultOpen={false}>
            <AlertList alerts={d.alerts ?? []} empty="Nothing yet." />
            {(d.held ?? []).length > 0 && (
              <>
                <h3 className="mt-4 text-xs font-semibold text-muted">Held back (night hours or the hourly cap)</h3>
                <AlertList alerts={d.held!} empty="" />
              </>)}
          </Panel>
          <Panel title="Sources" collapsible="news-sources" defaultOpen={false}>
            <ul className="space-y-1 text-sm">
              {(d.sources ?? []).map((s) => (
                <li key={s.id} className="flex flex-wrap items-center gap-2">
                  <span className={`inline-block h-2 w-2 rounded-full ${s.failures > 0 ? "bg-down" : s.lastOk ? "bg-up" : "bg-line"}`}
                    aria-label={s.failures > 0 ? "failing" : s.lastOk ? "working" : "not read yet"} role="img" />
                  <TierBadge tier={s.tier} /> {s.publisher}
                  <span className="text-xs text-muted">{s.lastOk ? `read ${ago(s.lastOk)}` : "not read yet"}
                    {s.failures > 0 ? ` · ${s.failures} failure(s)${s.lastError ? `: ${s.lastError}` : ""}` : ""}</span>
                </li>))}
            </ul>
          </Panel>
        </div>)}
    </div>
  );
}

function AlertList({ alerts, empty }: { alerts: NewsAlert[]; empty: string }) {
  if (alerts.length === 0) return empty ? <p className="text-sm text-muted">{empty}</p> : null;
  return (
    <ul className="space-y-2 text-sm">
      {alerts.map((a) => (
        <li key={a.key}><span className="num text-muted">{hm(a.sent)}</span> · <span className="text-xs">{a.kind}</span>
          <pre className={`${wrapText} text-xs text-muted`}>{a.message}</pre></li>))}
    </ul>
  );
}

/** Items newest first; the same story from several outlets shows once, with its outlet count. */
function Feed({ items }: { items: NewsItem[] }) {
  const seen = new Set<number>();
  const shown = items.filter((i) => (seen.has(i.story) ? false : (seen.add(i.story), true)));
  if (shown.length === 0) return <p className="text-sm text-muted">No market news in this span.</p>;
  return (
    <ul className="divide-y divide-line">
      {shown.map((i) => (
        <li key={i.id} className="py-2">
          <div className="flex flex-wrap items-center gap-2 text-xs text-muted">
            <span className="num" title={dayHm(i.at)}>{when(i.at)} · {ago(i.at)}</span><TierBadge tier={i.tier} />
            <span>{i.publisher}</span><Importance n={i.importance} />
            {i.sources > 1 && <span className="rounded bg-panel-2 px-1.5">{i.sources} outlets</span>}
            {stockTags(i.topics).map((st) => (
              <span key={st.symbol} className="rounded border border-accent/60 px-1.5 font-semibold text-text"
                title={`${st.symbol} is ${st.weight}% of NIFTY 50`}>{st.symbol} {st.weight.toFixed(1)}%</span>))}
            {i.topics.split(",").filter((t) => t && !t.startsWith("NIFTY:") && t !== "INDEX_WEIGHTS")
              .map((t) => <span key={t}>#{TOPIC_NAMES[t] ?? t}</span>)}
          </div>
          <a href={i.link} target="_blank" rel="noopener noreferrer nofollow"
            className="text-sm [overflow-wrap:anywhere] hover:underline">{i.title}</a>
          {i.summary && !repeats(i.title, i.summary)
            && <p className="text-xs text-muted [overflow-wrap:anywhere]">{i.summary}</p>}
        </li>))}
    </ul>
  );
}
