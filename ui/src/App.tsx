import { useQuery } from "@tanstack/react-query";
import { type ComponentType, lazy, Suspense, useEffect, useRef, useState } from "react";
import { Navigate, NavLink, Route, Routes, useLocation } from "react-router";
import { get, type ExecMe, type ExecutionAccount } from "./api";
import { MobileNav, type NavItem } from "./components/MobileNav";
import { AppUpdate } from "./components/AppUpdate";
import { AdminExitBanner } from "./components/AdminExitBanner";
import { EventBanner } from "./components/EventBanner";
import { PageBoundary } from "./components/PageBoundary";
import { WorkspaceProvider, WorkspaceSwitcher } from "./workspace";

// Mobile phase 0 (17 Nov 2026): each page is its own chunk, so a phone downloads only the page it opens. A deploy
// renames the chunks, so a tab opened before it cannot load a page it has not opened yet: reload once (at most once a
// minute, so a real outage shows the error instead of looping) to get the new build.
const page = <K extends string>(load: () => Promise<Record<K, ComponentType>>, name: K) =>
  lazy(() => load().then((m) => ({ default: m[name] }), (error: unknown) => {
    let last = 0;
    try {
      last = Number(sessionStorage.getItem("autotrade.chunkReload") ?? 0);
      sessionStorage.setItem("autotrade.chunkReload", String(Date.now()));
    } catch {
      last = Date.now();   // no storage: never reload, show the error
    }
    // offline the chunk is simply not reachable: a reload would only blank the screen (the page boundary says so)
    if (navigator.onLine !== false && Date.now() - last > 60_000) {
      window.location.reload();
      return new Promise<never>(() => undefined);   // the page is reloading; render nothing meanwhile
    }
    throw error;
  }));
const AccountsPage = page(() => import("./pages/AccountsPage"), "AccountsPage");
const BrokersPage = page(() => import("./pages/BrokersPage"), "BrokersPage");
const ConfigPage = page(() => import("./pages/ConfigPage"), "ConfigPage");
const HouseholdPage = page(() => import("./pages/HouseholdPage"), "HouseholdPage");
const IndexPage = page(() => import("./pages/IndexPage"), "IndexPage");
const LivePage = page(() => import("./pages/LivePage"), "LivePage");
const PerformancePage = page(() => import("./pages/PerformancePage"), "PerformancePage");
const ReplayPage = page(() => import("./pages/ReplayPage"), "ReplayPage");
const ResearchPage = page(() => import("./pages/ResearchPage"), "ResearchPage");
const RunDetailPage = page(() => import("./pages/ResearchPage"), "RunDetailPage");
const SessionDetailPage = page(() => import("./pages/SessionsPage"), "SessionDetailPage");
const SessionsPage = page(() => import("./pages/SessionsPage"), "SessionsPage");
const SettingsPage = page(() => import("./pages/SettingsPage"), "SettingsPage");
const TodayPage = page(() => import("./pages/TodayPage"), "TodayPage");
const DayPage = page(() => import("./pages/DayPage"), "DayPage");
const DayLinkEnded = page(() => import("./pages/DayPage"), "DayLinkEnded");
// mobile phase 1: the phone's trading screens (also reachable on the desktop by their address)
const HomeScreen = page(() => import("./mobile/HomeScreen"), "HomeScreen");
const PositionsScreen = page(() => import("./mobile/PositionsScreen"), "PositionsScreen");
const LedgerScreen = page(() => import("./mobile/LedgerScreen"), "LedgerScreen");
const BrokerWizard = page(() => import("./mobile/BrokerWizard"), "BrokerWizard");
const StrategiesScreen = page(() => import("./mobile/StrategiesScreen"), "StrategiesScreen");
const NotificationsScreen = page(() => import("./mobile/NotificationsScreen"), "NotificationsScreen");
const AdminPositionsPage = page(() => import("./pages/AdminPositionsPage"), "AdminPositionsPage");
const DeskPage = page(() => import("./pages/DeskPage"), "DeskPage");
const NewsPage = page(() => import("./pages/NewsPage"), "NewsPage");
const TraderOverviewPage = page(() => import("./pages/TraderOverviewPage"), "TraderOverviewPage");

/** Below the md breakpoint "/" opens the phone's Home instead of the desktop's first page. */
const phone = () => typeof window !== "undefined" && window.matchMedia?.("(max-width: 767px)").matches;

const NAV: readonly NavItem[] = [
  ["/live", "Overview"],
  ["/index/NIFTY", "NIFTY"],
  ["/index/SENSEX", "SENSEX"],
  ["/index/BANKNIFTY", "BANKNIFTY"],   // recorded for context, never traded (A-108)
  // ["/strategies", "Strategies"],   hidden 2026-10-09 (user: "Hide the Strategies page for now"); StrategiesPage.tsx kept
  ["/sessions", "Sessions"],
  ["/performance", "Performance"],
  ["/research", "Research"],
  ["/replay", "Replay"],
  ["/accounts", "Accounts"],          // live execution: accounts, kill switches, flatten (feature/live-execution)
  ["/household", "Family"],           // trader workspaces (7 Nov 2026): every member's day at a glance, members
  ["/news", "News"],                  // news awareness (2 Dec 2026): events, unusual moves, the feed; never a signal
  ["/overview", "Accounts overview"], // the trader's Overview (10 Dec 2026), over the operator's own trading accounts
  ["/config", "Config"],
];

/**
 * A family member or viewer (signed in without the operator role) sees the index charts with the trades and nothing
 * more (user, 10 Nov 2026: "Other than Owner, all other accounts ... should only see the chart and trades, nothing
 * more"; the Overview they had from 5 Nov is the owner's again), and their own workspace to run their trading (trader
 * workspaces, 7 Nov 2026: Today's broker and PAPER/LIVE switch, their brokers and logins, settings, their accounts).
 */
const MEMBER_NAV: readonly NavItem[] = [
  ["/overview", "Overview"],          // the trader's Overview (10 Dec 2026): own accounts' money, risk, signals vs you
  ["/index/NIFTY", "NIFTY"],          // the index charts, read-only: the chart and the trades only (10 Nov 2026)
  ["/index/SENSEX", "SENSEX"],
  ["/index/BANKNIFTY", "BANKNIFTY"],
  ["/day", "Today's plan"],           // trader day link (30 Nov 2026): broker login, capital, loss limit, strategies
  ["/today", "Today"],
  ["/news", "News"],                  // news awareness (2 Dec 2026)
  ["/brokers", "Brokers"],
  ["/accounts", "My accounts"],
  ["/settings", "Settings"],
];

/**
 * The operator's desktop bar (23 Nov 2026: eleven pages and the admin ones no longer fitted, and those scrolled off the
 * edge were hidden): the daily pages stay in the bar, the rest go under More, with the platform admin's pages under it.
 * The phone menu (MobileNav) keeps the whole list.
 */
const BAR_KEEP = new Set(["/live", "/index/NIFTY", "/index/SENSEX", "/index/BANKNIFTY", "/accounts", "/household", "/news"]);
const BAR_NAV = NAV.filter(([to]) => BAR_KEEP.has(to));
/** Below the xl width (1280 px) these leave the bar for More too, so nothing is ever cut off at the edge (with the
 * workspace selector the whole bar needs about 1,180 px). */
const BAR_WIDE_ONLY = new Set(["/index/BANKNIFTY", "/accounts", "/household", "/news"]);
const MORE_NAV = NAV.filter(([to]) => !BAR_KEEP.has(to));

/** The platform admin's exit desk (20 Nov 2026): every open position of every workspace; shown to them only. */
// "User activity" is the Activity panel on the Family page (23 Nov 2026: "why I am unable to see the Users login sessions":
// it was there, below the workspaces, and easy to miss)
const ADMIN_NAV: readonly NavItem[] = [["/admin/positions", "Open positions"], ["/admin/desk", "Desk"],
  ["/day", "Members' day plans"],     // trader day link (30 Nov 2026): each member account's plan and the admin's ceilings
  ["/household#activity", "User activity"]];

/**
 * The pages not in the bar, in one list behind a button (a disclosure, not an ARIA menu: Tab moves through its links,
 * Escape or a click outside closes it); sections: the rest of the pages, Admin. Review 23 Nov 2026: a link to the same page
 * with another #part (User activity on the Family page) left it open and did not scroll; below xl the pages moved out of
 * the bar were not named on the button.
 */
function MoreMenu({ path, sections }: { path: string;
  sections: { title?: string; items: readonly NavItem[]; narrowOnly?: boolean }[] }) {
  const [open, setOpen] = useState(false);
  const wide = useWide();
  const box = useRef<HTMLDivElement>(null);
  useEffect(() => setOpen(false), [path]);
  useEffect(() => {
    if (!open) return;
    const outside = (e: MouseEvent) => { if (box.current && !box.current.contains(e.target as Node)) setOpen(false); };
    const escape = (e: KeyboardEvent) => { if (e.key === "Escape") setOpen(false); };
    document.addEventListener("mousedown", outside);
    document.addEventListener("keydown", escape);
    return () => { document.removeEventListener("mousedown", outside); document.removeEventListener("keydown", escape); };
  }, [open]);
  // a narrow-only section's pages are in the bar from xl up: named on the button only below it
  const items = sections.filter((x) => !x.narrowOnly || !wide).flatMap((x) => x.items);
  const current = items.find(([to]) => !to.includes("#") && (path === to || path.startsWith(`${to}/`)));
  const pick = (to: string) => {
    setOpen(false);
    const [page, part] = to.split("#");
    if (part && page === path) document.getElementById(part)?.scrollIntoView({ block: "start" });
  };
  return (
    <div ref={box} className="relative hidden shrink-0 md:block">
      <button type="button" aria-expanded={open} aria-controls="more-pages" onClick={() => setOpen((o) => !o)}
        className={`whitespace-nowrap rounded px-3 py-1.5 text-sm ${current ? "bg-panel-2 font-semibold" : "text-muted hover:text-text"}`}>
        {current ? current[1] : "More"} ▾</button>
      {open && (
        <div id="more-pages" className="absolute right-0 z-20 mt-1 min-w-48 rounded-lg border border-line bg-panel p-1 shadow-lg">
          {sections.map((section, i) => (
            <div key={i} className={`${section.narrowOnly ? "xl:hidden " : ""}${i > 0 && !sections[i - 1].narrowOnly
              ? "mt-1 border-t border-line pt-1" : i > 0 ? "mt-1 border-t border-line pt-1 xl:mt-0 xl:border-t-0 xl:pt-0" : ""}`}>
              {section.title && <p className="px-3 pb-1 pt-1 text-[11px] font-semibold uppercase tracking-wide text-muted">{section.title}</p>}
              {section.items.map(([to, label]) => (
                <NavLink key={to} to={to} onClick={() => pick(to)} aria-current={current?.[0] === to ? "page" : undefined}
                  className={() => `block whitespace-nowrap rounded px-3 py-2 text-sm ${current?.[0] === to ? "bg-panel-2 font-semibold"
                    : "hover:bg-panel-2"}`}>{label}</NavLink>
              ))}
            </div>
          ))}
        </div>
      )}
    </div>
  );
}

/** True from the xl width (1280 px) up, following the window. */
function useWide(): boolean {
  const query = "(min-width: 1280px)";
  const [wide, setWide] = useState(() => typeof window !== "undefined" && window.matchMedia(query).matches);
  useEffect(() => {
    const m = window.matchMedia(query);
    const on = () => setWide(m.matches);
    m.addEventListener("change", on);
    return () => m.removeEventListener("change", on);
  }, []);
  return wide;
}

/** The phone's bottom tabs (mobile phase 0); every other menu item is under More. "/index" covers the three charts. */
// Phase 1: Home, Positions, Chart, Ledger for everyone; the rest of each menu (Overview, Accounts, Today, Brokers...) under More.
const TABS: readonly NavItem[] = [["/home", "Home"], ["/positions", "Positions"], ["/index/NIFTY", "Chart"], ["/ledger", "Ledger"]];
const MEMBER_TABS = TABS;
/** In the phone's More sheet only (phase 3): the desktop keeps these switches on Accounts. */
const PHONE_MORE: readonly NavItem[] = [["/strategies", "Strategies"], ["/notifications", "Notifications"]];

export function App() {
  // read again every 15 s: the owner's member switch (28 Nov 2026) reaches an open index page without a reload (turned
  // off, the extra panels would otherwise show refusals until the next read)
  const me = useQuery({ queryKey: ["me"], queryFn: () => get<Me>("/api/me"), staleTime: 15_000, refetchInterval: 15_000 });
  const execMe = useQuery({ queryKey: ["exec-me"], queryFn: () => get<ExecMe>("/api/execution/me"), staleTime: 30_000,
    retry: false, enabled: me.data != null && !me.data.dayLink });     // not on a day-link session's list
  const location = useLocation();
  // the cockpit pages (the index pages, the Overview at /live and /) are wider than the rest, header included
  const wide = location.pathname.startsWith("/index/") || location.pathname === "/live" || location.pathname === "/" || location.pathname === "/accounts";
  // offline, React Query pauses the call (it never fails): show the shell then, and let each page say it is offline
  if (me.isPending && me.fetchStatus !== "paused") return null;
  // a Telegram day-link session (30 Nov 2026): today's page only, whatever the address (the server refuses the rest);
  // remembered in the tab so that its end shows "send /day" instead of a Keycloak sign-in (main.tsx)
  let wasDayLink = false;
  try {
    if (me.data?.dayLink) sessionStorage.setItem("autotrade.dayLink", "1");
    else if (me.data) sessionStorage.removeItem("autotrade.dayLink");
    wasDayLink = sessionStorage.getItem("autotrade.dayLink") === "1";
  } catch { wasDayLink = !!me.data?.dayLink; }
  if (!me.data && me.error && wasDayLink) {
    return <main className="px-4 pt-10"><Suspense fallback={null}><DayLinkEnded /></Suspense></main>;
  }
  if (me.data?.dayLink) {
    return (
      <div className="min-h-full">
        <header className="sticky top-0 z-20 border-b border-line bg-bg/90 pt-[env(safe-area-inset-top)] backdrop-blur">
          <div className="mx-auto flex max-w-5xl items-center justify-between gap-3 px-4 py-2.5">
            <span className="font-semibold">auto-trade · today</span>
            <span className="text-sm text-muted">{me.data.user}</span>
          </div>
        </header>
        <main className="mx-auto max-w-5xl px-4 pb-10 pt-4">
          {location.pathname !== "/day" && <Navigate to="/day" replace />}
          <Suspense fallback={<p className="text-sm text-muted">Loading…</p>}><DayPage /></Suspense>
        </main>
      </div>
    );
  }
  // fails closed: if /api/me cannot be read, the member's menu (the server refuses the rest anyway)
  const member = !me.data || (me.data.mode === "oidc" && !me.data.operator);
  // the exit desk is the platform admin's (the server refuses everyone else too)
  const nav = member ? MEMBER_NAV : NAV;
  // the platform admin's pages sit in one Admin menu outside the scrolling bar (23 Nov 2026: with them in the bar it no
  // longer fitted, "Open positions" wrapped and the bar pushed the page sideways)
  const admin = !member && execMe.data?.admin === true;
  return (
    <WorkspaceProvider>
    <div className="min-h-full">
      <header className="sticky top-0 z-20 border-b border-line bg-bg/90 pt-[env(safe-area-inset-top)] backdrop-blur">
        <div className={`mx-auto flex ${wide ? "max-w-[96rem]" : "max-w-7xl"} items-center gap-3 py-2.5 pl-[max(1rem,env(safe-area-inset-left))] pr-[max(1rem,env(safe-area-inset-right))] sm:gap-6`}>
          <div className="flex shrink-0 items-center gap-2">
            <span className="font-semibold">auto-trade</span>
            <MoneyBadge />
          </div>
          {/* below md the menu is the bottom tab bar and its More sheet (MobileNav) */}
          <nav className="hidden min-w-0 flex-1 gap-1 overflow-x-auto md:flex">
            {(member ? nav : BAR_NAV).map(([to, label]) => (
              <NavLink key={to} to={to}
                className={({ isActive }) => `shrink-0 whitespace-nowrap rounded px-3 py-1.5 text-sm ${!member && BAR_WIDE_ONLY.has(to)
                  ? "hidden xl:block " : ""}${isActive ? "bg-panel-2 font-semibold" : "text-muted hover:text-text"}`}>
                {label}
              </NavLink>
            ))}
          </nav>
          {!member && <MoreMenu path={location.pathname} sections={[
            { items: BAR_NAV.filter(([to]) => BAR_WIDE_ONLY.has(to)), narrowOnly: true }, { items: MORE_NAV },
            ...(admin ? [{ title: "Admin", items: ADMIN_NAV }] : [])]} />}
          {/* gap-2 and a p-1 bell: with the bell, gap-3 cut "News" off the bar by 3 px at the 7xl width (8 Dec 2026) */}
          <div className="hidden shrink-0 items-center gap-2 md:flex">
            <NotificationsLink />
            <WorkspaceSwitcher />
            <SignedIn />
          </div>
        </div>
      </header>
      {/* the index pages are a cockpit with a side column (2 Dec 2026): wider than the rest */}
      <main className={`mx-auto ${wide ? "max-w-[96rem]" : "max-w-7xl"} pb-[calc(5rem+env(safe-area-inset-bottom))] pl-[max(1rem,env(safe-area-inset-left))] pr-[max(1rem,env(safe-area-inset-right))] pt-4 md:pb-4`}>
        <AdminExitBanner />
        <EventBanner />
        <PageBoundary key={location.pathname}>
        <Suspense fallback={<p className="text-sm text-muted">Loading…</p>}>
        {member ? (
          <Routes>
            <Route path="/" element={<Navigate to={phone() ? "/home" : "/overview"} replace />} />
            <Route path="/overview" element={<TraderOverviewPage />} />
            <Route path="/home" element={<HomeScreen />} />
            <Route path="/positions" element={<PositionsScreen />} />
            <Route path="/ledger" element={<LedgerScreen />} />
            <Route path="/strategies" element={<StrategiesScreen />} />
            <Route path="/notifications" element={<NotificationsScreen />} />
            <Route path="/live" element={<Navigate to="/index/NIFTY" replace />} />
            <Route path="/index/:underlying" element={<IndexPage />} />
            <Route path="/day" element={<DayPage />} />
            <Route path="/today" element={<TodayPage />} />
            <Route path="/news" element={<NewsPage />} />
            <Route path="/brokers" element={<BrokersPage />} />
            <Route path="/brokers/add" element={<BrokerWizard />} />
            <Route path="/settings" element={<SettingsPage />} />
            <Route path="*" element={<AccountsPage />} />
          </Routes>
        ) : (
        <Routes>
          <Route path="/" element={phone() ? <Navigate to="/home" replace /> : <LivePage />} />
          <Route path="/home" element={<HomeScreen />} />
          <Route path="/positions" element={<PositionsScreen />} />
          <Route path="/ledger" element={<LedgerScreen />} />
          <Route path="/strategies" element={<StrategiesScreen />} />
          <Route path="/notifications" element={<NotificationsScreen />} />
          <Route path="/live" element={<LivePage />} />
          <Route path="/overview" element={<TraderOverviewPage />} />
          <Route path="/index/:underlying" element={<IndexPage />} />
          <Route path="/sessions" element={<SessionsPage />} />
          <Route path="/sessions/:id" element={<SessionDetailPage />} />
          <Route path="/performance" element={<PerformancePage />} />
          <Route path="/research" element={<ResearchPage />} />
          <Route path="/research/:id" element={<RunDetailPage />} />
          <Route path="/replay" element={<ReplayPage />} />
          <Route path="/config" element={<ConfigPage />} />
          <Route path="/accounts" element={<AccountsPage />} />
          <Route path="/household" element={<HouseholdPage />} />
          <Route path="/day" element={<DayPage />} />
          <Route path="/news" element={<NewsPage />} />
          <Route path="/today" element={<TodayPage />} />
          <Route path="/brokers" element={<BrokersPage />} />
            <Route path="/brokers/add" element={<BrokerWizard />} />
          <Route path="/settings" element={<SettingsPage />} />
          <Route path="/admin/positions" element={<AdminPositionsPage />} />
          <Route path="/admin/desk" element={<DeskPage />} />
        </Routes>
        )}
        </Suspense>
        </PageBoundary>
      </main>
      <AppUpdate />
      <MobileNav tabs={member ? MEMBER_TABS : TABS} nav={admin ? [...nav, ...ADMIN_NAV] : nav} more={PHONE_MORE} extra={<><WorkspaceSwitcher /><SignedIn /></>} />
    </div>
    </WorkspaceProvider>
  );
}

interface Me {
  mode: "none" | "oidc";
  user: string;
  operator: boolean;
  /**
   * the index pages with all their panels: the owner, and a member while the owner's switch for that member is on
   * (28 Nov 2026, per trader since 29 Nov); the member's menu stays the same
   */
  fullView?: boolean;
  logout: boolean;
  /** signed in from a Telegram day link (30 Nov 2026): today's page only, until dayLinkEndsAt */
  dayLink?: boolean;
  dayLinkEndsAt?: string;
}

/**
 * Desktop notifications (8 Dec 2026): the Notifications page from the desktop header, for the owner and members alike
 * (the phone has it under More). A bell, so the bar keeps its width; the page turns alerts on for this browser.
 */
function NotificationsLink() {
  return (
    <NavLink to="/notifications" aria-label="Notifications" title="Notifications"
      className={({ isActive }) => `flex shrink-0 items-center rounded p-1 ${isActive ? "bg-panel-2 text-text" : "text-muted hover:bg-panel-2 hover:text-text"}`}>
      <svg aria-hidden="true" viewBox="0 0 24 24" className="h-5 w-5" fill="none" stroke="currentColor" strokeWidth="2"
        strokeLinecap="round" strokeLinejoin="round">
        <path d="M6 8a6 6 0 0 1 12 0c0 7 3 9 3 9H3s3-2 3-9" /><path d="M10.3 21a1.94 1.94 0 0 0 3.4 0" />
      </svg>
    </NavLink>
  );
}

/** Who is signed in (Keycloak, autotrade.auth.mode=oidc) and a sign-out; nothing with mode none. */
function SignedIn() {
  const me = useQuery({ queryKey: ["me"], queryFn: () => get<Me>("/api/me"), staleTime: 60_000 });
  if (!me.data || me.data.mode !== "oidc") return null;
  return (
    <form method="post" action="/logout" className="flex shrink-0 items-center gap-2 text-sm">
      <span className="text-muted" title={me.data.operator ? "operator: may use kill, stop and exit-all" : "no operator role"}>
        {me.data.user}
        {me.data.operator && <span className="ml-1 text-[10px] font-bold tracking-wider text-warn">OP</span>}
      </span>
      <button type="submit" className="rounded px-2 py-1 text-muted hover:bg-panel-2 hover:text-text">Sign out</button>
    </form>
  );
}

/**
 * Real money or paper (review 19 Nov 2026: the header said PAPER while ZERODHA-1 traded LIVE). LIVE when an enabled real
 * broker account trades LIVE by its own mode (not a member's daily-switch workspace, where LIVE on the account only
 * means eligible), or when any account entered with real money today. Unknown when the accounts cannot be read.
 */
function MoneyBadge() {
  const accounts = useQuery({ queryKey: ["exec-accounts"], queryFn: () => get<ExecutionAccount[]>("/api/execution/accounts"),
    refetchInterval: 60_000, staleTime: 30_000, retry: false });
  const execMe = useQuery({ queryKey: ["exec-me"], queryFn: () => get<ExecMe>("/api/execution/me"), staleTime: 30_000,
    retry: false });
  const daily = new Set((execMe.data?.tenants ?? []).filter((t) => t.control === "DAILY_SWITCH").map((t) => t.id));
  const base = "rounded px-1.5 py-0.5 text-[10px] font-bold tracking-wider";
  // review 19 Nov 2026: without /api/execution/me a member's LIVE-eligible broker would count as real money
  if (!accounts.data || !execMe.data) {
    return <span className={`${base} bg-panel-2 text-muted`} title="accounts could not be read: real money or paper unknown">
      {accounts.isPending || execMe.isPending ? "…" : "MODE ?"}</span>;
  }
  const live = accounts.data.filter((a) => a.enabled && a.paperOf == null && a.broker !== "PAPER"
    && ((a.mode === "LIVE" && !daily.has(a.tenantId)) || (a.today?.liveTrades ?? 0) + (a.today?.liveOpen ?? 0) > 0));
  return live.length > 0
    ? <span className={`${base} bg-down/15 text-down`} title={`Real money: ${live.map((a) => a.name).join(", ")}`}>
        LIVE · {live.length}</span>
    : <span className={`${base} bg-warn/15 text-warn`} title="no account trades real money now">PAPER</span>;
}
