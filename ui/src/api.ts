// Thin client for trading-core's API (same origin; Vite proxies /api in development).

export type Json = Record<string, unknown>;

/**
 * The live PAPER account's own sessions (PAPER-1), not the signal source's (SIGNAL-1, also PAPER_LIVE since the live
 * execution signal source runs alongside it): what "the live session" means on every page.
 */
export function isPrimaryLive(row: { mode: string; account?: string }): boolean {
  return row.mode === "PAPER_LIVE" && !(row.account ?? "").startsWith("SIGNAL-");
}

/**
 * An API error as a sentence for the page (23 Nov 2026, the desk showed "409 no NIFTY spot ... for /api/execution/desk/
 * quote?..."): get's "409 why for /api/x" and postJson's "409: why" become "Why"; a server fault (5xx) says so with its
 * status; anything else is shown as it is.
 */
export function plainError(e: unknown): string {
  const text = e instanceof Error ? e.message : String(e ?? "");
  const m = /^(\d{3}):?(?:\s+([\s\S]*?))?(?:\s+for\s+\/\S*)?$/.exec(text.trim());
  if (!m) return text;
  const status = Number(m[1]);
  const why = (m[2] ?? "").trim();
  if (status >= 500) return `The server could not do it (error ${status})${why ? `: ${why}` : ""}.`;
  if (!why) return `Refused (${status}).`;
  return why.charAt(0).toUpperCase() + why.slice(1);
}

export async function get<T>(path: string): Promise<T> {
  const response = await fetch(path);
  if (!response.ok) {
    // the server's reason when it sent one (a 409 refusal says why), as postJson does (code review 9 Nov 2026)
    let reason = "";
    try {
      const body = (await response.json()) as Json;
      reason = (body?.message as string) || (body?.error as string) || "";
    } catch {
      reason = "";
    }
    throw new Error(`${response.status} ${reason || response.statusText} for ${path}`);
  }
  return (await response.json()) as T;
}

export async function post<T>(path: string): Promise<T> {
  const response = await fetch(path, { method: "POST" });
  if (!response.ok) {
    // the server's reason, as get and postJson give it (15 Nov 2026: a refused replay pause read "409 for /api/…")
    let reason = "";
    try {
      const body = (await response.json()) as Json;
      reason = (body?.message as string) || (body?.error as string) || "";
    } catch {
      reason = "";
    }
    throw new Error(`${response.status}: ${reason || response.statusText || path}`);
  }
  return (await response.json()) as T;
}

export interface PositionRow {
  underlying: string;
  strategy?: string;
  /** "" for a single-leg position, "CE"/"PE" for a straddle leg */
  leg?: string;
  boughtQuantity?: number;
  lotSize?: number;
  premiumPaid?: number;
  bid?: number | null;
  value?: number | null;
  unrealised?: number;
  realised?: number;
  costs?: number;
  exitPrice?: number | null;
  targetPct?: number | null;
  stopPct?: number | null;
  side: string;
  symbol: string;
  state: string;
  quantity: number;
  averageCost: number;
  stages: string[];
  net: number;
  exitReason: string | null;
  opened: string | null;
  closed: string | null;
  /** A-358: LONG or SHORT (sold to open). */
  direction?: string | null;
}

export interface MarketState {
  direction: number;
  participation: number;
  structure: number;
  continuation: number;
  regime: string;
  label?: string | null;
}

export interface StrategyView {
  time: string;
  spot: number;
  CE: string;
  PE: string;
  state: MarketState;
  volatility?: Record<string, number | string>;
  cas?: Record<string, number | string>;
}

export interface Status {
  session?: number;
  status: string;
  mode?: string;
  date?: string;
  account?: string;
  feed?: string;
  events?: number;
  lastEvent?: string | null;
  /** a paced replay's Restart from the replay bar: "RESTARTING" while the day loads, "FAILED: …" if it failed */
  replayRestart?: string | null;
  feedLagSeconds?: number | null;
  dayPnl?: number;
  /** risk v8/v9: the session's capital (equity at its start), the starting capital, sizing and the daily loss limit */
  capital?: number;
  startingCapital?: number;
  budgetScale?: number;
  dailyLossLimit?: number;
  /** risk v16 (A-101): operator releases of the daily-loss switch left today, and the limit raise per release (% of equity). */
  dailyLossReleasesLeft?: number;
  dailyLossReleaseRaisePct?: number;
  dailyLossAutoRelease?: boolean;
  /** Who released the daily-loss switch today: the limit is then overridden for the rest of the day (10 Dec 2026). */
  dailyLossOverriddenBy?: string;
  killSwitches?: string[];
  openPositions?: PositionRow[];
  closedPositions?: PositionRow[];
  strategy?: Record<string, StrategyView>;
  recentRejections?: string[];
  schedule?: { mode: string; nextStart?: string; dailyWindow?: string };
}

export interface SessionRow {
  id: number;
  account: string;
  mode: string;
  session_date: string;
  /** config file name -> content hash, e.g. {"ma-cross.v1.yaml": "sha256:..."} */
  configs?: Record<string, string>;
  feed: string;
  strategy_id: string;
  strategy_hash: string;
  code_version: string;
  started_at: string;
  ended_at: string | null;
  status: string;
  summary: { positions?: number; wins?: number; net?: number; costs?: number; events?: number; reconciled?: boolean };
  error: string | null;
}

/** One run on the Sessions page's dropdown (GET /api/sessions/runs): sessions with the same mode, code, strategy set,
 * config files and data kind; a re-run day counts once. */
export interface SessionRunRow {
  mode: string;
  code_version: string;
  strategy_id: string;
  /** hash of the config files: the run filter's {@code configs} parameter */
  config_key: string;
  data: "bars" | "ticks";
  configs?: Record<string, string>;
  feeds: string;
  days: number;
  sessions: number;
  date_from: string;
  date_to: string;
  net: number;
  last_started: string;
}

export interface Scores { stage: string; early: number; confirm: number; runner: number }

export interface DecisionRow {
  t: string;
  strategy_id?: string;
  spot: number | null;
  ce_stage: string;
  pe_stage: string;
  ce_scores: Scores;
  pe_scores: Scores;
  state: MarketState;
  orders: string | null;
}

/** The last decision of one underlying and strategy in a session (the Live page's last-session view). */
export interface LastDecisionRow extends DecisionRow {
  underlying: string;
  strategy_id: string;
}

export interface RejectionRow {
  strategy_id: string | null;
  underlying: string;
  intent: string;
  reason: string;
  at: string;
}

export interface OrderRow {
  client_order_id: string;
  underlying: string;
  option_side: string;
  role: string;
  order_side: string;
  order_type: string;
  symbol: string;
  quantity: number;
  limit_price: number;
  trigger_price: number | null;
  sent_at: string;
  status: string | null;
  filled: number | null;
  average_price: number | null;
}

export interface TradePositionRow {
  id?: number;
  strategy_id?: string | null;
  quantity?: number | null;
  lot_size?: number | null;
  average_cost?: number | null;
  average_exit?: number | null;
  /** A-358: LONG (bought to open; every row before V31) or SHORT (sold to open: average_cost is the credit). */
  direction?: string | null;
  underlying: string;
  option_side: string;
  symbol: string;
  opened_at: string;
  closed_at: string | null;
  stages: string[];
  exit_reason: string | null;
  realised: number;
  costs: number;
  net: number;
}

export interface RunRow {
  id: number;
  kind: string;
  status: string;
  started_at: string;
  finished_at: string | null;
  code_version: string;
  source: string;
  sessions: string;
  underlyings: string;
  config: Record<string, string>;
  notes: Json;
  error: string | null;
}

export interface EpisodeRow {
  lane: string;
  session_date: string;
  underlying: string;
  side: string;
  symbol: string;
  entry_stage: string;
  stages: string[];
  exit_reason: string;
  tranches: number;
  max_quantity: number;
  average_cost: number | null;
  gross: number;
  costs: number;
  net: number;
  risk: number | null;
  r_multiple: number | null;
  mfe_per_unit: number | null;
  mae_per_unit: number | null;
  opened_at: string | null;
  closed_at: string | null;
}

export interface FrameRow {
  t: string;
  spot: number | null;
  regime: string;
  ce_stage: string;
  pe_stage: string;
  ce_early: number | null;
  ce_confirm: number | null;
  ce_runner: number | null;
  pe_early: number | null;
  pe_confirm: number | null;
  pe_runner: number | null;
  direction: number | null;
  participation: number | null;
  structure: number | null;
  continuation: number | null;
  orders: string | null;
}

export interface ConfigRow { file: string; id?: string; version?: string; status?: string; hash?: string; error?: string }

/** Parses "STAGE early N confirm N runner N" from the live status. */
export function parseSide(text: string): Scores {
  const m = /^(\S+) early (-?\d+) confirm (-?\d+) runner (-?\d+)/.exec(text ?? "");
  return m
    ? { stage: m[1], early: Number(m[2]), confirm: Number(m[3]), runner: Number(m[4]) }
    : { stage: text ?? "?", early: NaN, confirm: NaN, runner: NaN };
}

export const rupees = (value: number | null | undefined) =>
  value == null || Number.isNaN(value) ? "–" : `₹${Math.round(value).toLocaleString("en-IN")}`;

export const fixed = (value: number | null | undefined, digits = 2) =>
  value == null || Number.isNaN(value) ? "–" : value.toFixed(digits);

/** /api/equity: the live account's equity, starting capital + realised net of every finished live session. */
export interface EquityDay {
  date: string;
  equityBefore: number;
  net: number;
  equityAfter: number;
}
export interface Equity {
  account: string;
  riskVersion?: string | null;
  equityMode: boolean;
  startingCapital: number;
  /** risk v10: the date the equity counts from (null = every live session) */
  equityFrom?: string | null;
  realisedNet: number;
  equity: number;
  budgetScale: number;
  dailyLossLimit: number;
  asOf: string;
  days: EquityDay[];
}

/** One closed position with its day, from /api/performance (the Performance page aggregates these). */
export interface PerformanceRow {
  session_id: number;
  session_date: string;
  strategy_id: string | null;
  underlying: string;
  option_side: string;
  symbol: string;
  opened_at: string;
  closed_at: string;
  exit_reason: string | null;
  realised: number;
  costs: number;
  net: number;
  quantity: number | null;
  lot_size: number | null;
  average_cost: number | null;
  average_exit: number | null;
  /** A-358: LONG or SHORT (sold to open); undefined on rows older than V31 means LONG. */
  direction?: string | null;
}

// ---------------------------------------------------------------- execution workers (Accounts page)
// Same origin: trading-core forwards /api/execution/** to app-execution (ExecutionProxyController).

/** POST a JSON body; a refusal's reason (the API's "message" or "error") becomes the thrown error. */
export async function postJson<T>(path: string, body: unknown): Promise<T> {
  const response = await fetch(path, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body ?? {}),
  });
  const text = await response.text();
  let parsed: Json | null = null;
  try {
    parsed = text ? (JSON.parse(text) as Json) : null;
  } catch {
    parsed = null;
  }
  if (!response.ok) {
    const reason = (parsed?.message as string) || (parsed?.error as string) || response.statusText;
    throw new Error(`${response.status}: ${reason}`);
  }
  return parsed as T;
}

export interface AccountTurn {
  accountId: number;
  tenantId: number;
  account: string;
  mode: string;
  broker: string;
  route: string | null;
  leaseEpoch: number | null;
  state: string;
  lastRun: string;
  lastResult: string;
}

export interface WorkerStatus {
  worker: string;
  copyGroup: string;
  day: string;
  lastTick: string | null;
  stale: boolean;
  accounts: AccountTurn[];
}

/** GET /api/execution/me: the signed-in user's tenants and role in each (family members: their own tenant only). */
export interface ExecMe {
  user: string;
  admin: boolean;
  tenants: {
    id: number; name: string; role: string; mayAct: boolean; manages: boolean; follows?: string[];
    /** trader workspaces (V29): DAILY_SWITCH = a member's workspace with today's broker and PAPER/LIVE switch */
    control?: "ACCOUNT_MODE" | "DAILY_SWITCH"; canStop?: boolean; support?: boolean; helping?: boolean;
    grantUntil?: string | null;
    /** deleted (closed) workspace: nothing added or traded there, its trades readable (V73, 7 Dec 2026) */
    deleted?: boolean;
  }[];
  telegramLinked?: boolean;
  keycloakAdmin?: boolean;
}

// ---------------------------------------------------------------- trader workspaces (7 Nov 2026)

export interface DayResult { net: number; trades: number; open: number }

export interface WorkspaceBroker {
  id: number;
  name: string;
  broker: "PAPER" | "ZERODHA" | "UPSTOX" | "KOTAK_NEO" | "GROWW";
  clientId: string | null;
  brokerApp: string | null;
  connection: string | null;
  sessionUntil: string | null;
  enabled: boolean;
  liveCapable: boolean;
  liveEligible: boolean;
  /** Why the latest canary keeps it PAPER (none run, or it did not pass); null when it passed (23 Nov 2026). */
  canaryBlock?: string | null;
  paperTwinId: number | null;
  allocation: number;
  equityMode: string;
  sizeStepPct: number;
  strategies: string[];
  liveStrategies: string[];
  chosen: boolean;
  /** Whether this user may remove it (its own trader, the workspace's OWNER, the platform admin; 7 Dec 2026). */
  canRemove?: boolean;
  /** Why it cannot be removed now (open positions, pending orders, LIVE today); null when it can. */
  removeBlock?: string | null;
  paper: DayResult;
  live: DayResult;
}

/** GET /api/execution/workspaces/{tenant}/today */
export interface WorkspaceToday {
  tenantId: number;
  name: string;
  control: "ACCOUNT_MODE" | "DAILY_SWITCH";
  role: string;
  day: string;
  members: { username: string; display_name: string; role: string; telegram: boolean; status: string }[];
  state: null | {
    brokerAccountId: number | null; broker: string | null; mode: "PAPER" | "LIVE"; since: string | null;
    targetAccountId: number | null; trading: "OFF" | "PAPER" | "LIVE";
  };
  brokers: WorkspaceBroker[];
  totals: { paperNet: number; liveNet: number; paperOpen: number; liveOpen: number };
  lossLimit: { dailyLossLimit: number | null; liveNetToday: number; reached: boolean };
  killSwitches: { id: number; scope: string; broker_account_id: number | null; what: string | null; reason: string;
    engaged_by: string; engaged_at: string }[];
  support: { id: number; granted_to: string; break_glass: boolean; reason: string | null; granted_at: string;
    expires_at: string }[];
  pending: { id: number; name: string; needs: "BROKER_APP" | "CLIENT_ID" | "LOGIN" }[];
  events: { at: string; broker: string; mode: string; reason: string; by: string }[];
  canSwitch: boolean;
  canStop: boolean;
  canManage: boolean;
  platformAdmin: boolean;
}

/** GET /api/execution/household: one card per family workspace (the platform admin). */
export type HouseholdCard = Pick<WorkspaceToday, "tenantId" | "name" | "control" | "members" | "state" | "lossLimit"
  | "killSwitches" | "support" | "pending"> & { today: WorkspaceToday["totals"] };

export interface BrokerApp {
  id: number;
  name: string;
  broker: "ZERODHA" | "UPSTOX" | "KOTAK_NEO" | "GROWW";
  status: "ACTIVE" | "DISABLED";
  redirect_uri: string | null;
  ips: string | null;
  settings: Record<string, string>;
  key_hint: string | null;
  secret_set_at: string | null;
  secret_set_by: string | null;
  verified_at: string | null;
  last_check_error: string | null;
  keysSet: boolean;
  /** false for the owner's server-set-up apps (env:/file: keys): keys, name and removal are changed on the server */
  managedHere: boolean;
  accounts: string[];
}

/** GET /api/execution/workspaces/{tenant}/broker-apps */
export interface BrokerApps {
  apps: BrokerApp[];
  register: Record<string, { redirectUrl: string | null; staticIps: string[]; liveCapable: boolean }>;
  canManage: boolean;
}

export interface SupportGrant {
  id: number; granted_to: string; granted_by: string; reason: string | null; break_glass: boolean; granted_at: string;
  expires_at: string; revoked_at: string | null; active: boolean;
}

export interface LoginResult { ok: boolean; account: string | null; message: string }

/** Where a broker's daily login starts in the browser (Zerodha, Upstox); null: the others log in on the Brokers page. */
export function brokerLoginUrl(broker: string, accountId: number): string | null {
  if (broker === "ZERODHA") return `/api/execution/accounts/${accountId}/kite/login`;
  if (broker === "UPSTOX") return `/api/execution/accounts/${accountId}/upstox/login`;
  return null;
}

export const BROKER_NAMES: Record<string, string> = {
  PAPER: "Paper", ZERODHA: "Zerodha", UPSTOX: "Upstox", KOTAK_NEO: "Kotak Neo", GROWW: "Groww",
};

/** GET /api/execution/admin/members (ADMIN): each tenant the caller administers, its members and the groups it follows. */
export interface MemberTenant {
  tenantId: number;
  tenant: string;
  members: { username: string; display_name: string; status: string; role: string; relationship?: string | null;
    last_seen?: string | null; telegram?: boolean; invite?: string | null }[];
  accounts: number;
  follows: { id: number; name: string; owner: string }[];
  /** deleted (closed) workspace (V73, 7 Dec 2026) */
  deleted?: boolean;
}

/** GET /api/execution/workspaces/{tenant}/delete-check (7 Dec 2026). */
export interface WorkspaceDeleteCheck {
  tenantId: number;
  removable: boolean;
  /** DELETE: nothing ever happened there, it goes entirely; CLOSE: its brokers go, its trades stay readable */
  how: "DELETE" | "CLOSE";
  reason: string | null;
}

export interface ExecutionAccount {
  id: number;
  tenantId: number;
  name: string;
  broker: string;
  mode: string;
  role: string;
  enabled: boolean;
  allocatedCapital: number;
  riskFile: string;
  connection: string | null;
  lastTurn: AccountTurn | null;
  /** the real account this one is the paper twin of (absent from older workers) */
  paperOf?: number | null;
  /** the account's own book today (IST): closed net after charges, closed trades, open positions; live* = the part
   *  entered with a LIVE intent (real money), whatever the account's mode is now */
  today?: DayResult & { liveNet: number; liveTrades: number; liveOpen: number };
  /** V49: the engine account (e.g. PAPER-1) whose trades this paper account shows; it takes none of its own */
  mirrorOf?: string | null;
  /**
   * A trader workspace's real account today (23 Nov 2026): LIVE (real orders), PAPER (its paper twin takes the entries),
   * OTHER (another account is today's broker), OFF (no trading today); null otherwise
   */
  dayRole?: "LIVE" | "PAPER" | "OTHER" | "OFF" | null;
  /** the account's latest canary (23 Nov 2026: LIVE needs it passed); null when none ran or a paper account */
  canary?: { result: string; at: string; message: string } | null;
}

/** GET/POST /api/execution/accounts/{id}/live-strategies: the owner's choice of LIVE strategies (V32, 9 Nov 2026) */
export interface LiveStrategyChoice {
  id: number;
  account: string;
  riskFile: string;
  /** what the risk file lets trade LIVE (the list to choose from) */
  available: string[];
  /** what trades LIVE until the owner chooses */
  defaults: string[];
  /** the account's own choice; null = it follows the global list (or, with none, its default) */
  chosen: string[] | null;
  /** the owner's global list (V33); null = not set */
  global?: string[] | null;
  /** where the account's list comes from now */
  source?: "ACCOUNT" | "GLOBAL" | "DEFAULT";
  /** turned OFF by the owner for every account (V35) */
  off?: string[];
  /** what this account may switch between PAPER and LIVE: the owner's LIVE strategies within its risk file, not OFF */
  choosable?: string[];
  /** in the risk file but on PAPER only by the owner's choice: not for this account to make LIVE */
  paperOnly?: string[];
  /** what trades LIVE now */
  effective: string[];
  canEdit: boolean;
}

/** GET/POST /api/execution/live-strategies: the owner's global LIVE list (V33, 9 Nov 2026) and OFF list (V35, 11 Nov) */
export interface GlobalLiveStrategies {
  /** what some account's risk file lets trade LIVE */
  available: string[];
  /** what the live PAPER session runs (PAPER-1's set, from its latest session) */
  running: string[];
  global: string[] | null;
  /** turned OFF by the owner: no new entry or add on any paper or LIVE account */
  off: string[];
  accounts: { id: number; account: string; mode: string; source: "ACCOUNT" | "GLOBAL" | "DEFAULT"; effective: string[] }[];
  canEdit: boolean;
}

export interface KillSwitch {
  id: number;
  tenantId: number | null;
  scope: "GLOBAL_LIVE" | "TENANT" | "ACCOUNT" | "STRATEGY" | "INSTRUMENT";
  accountId: number | null;
  strategyId: string | null;
  instrumentKey: string | null;
  reason: string;
  engagedBy: string;
  engagedAt: string;
}

export interface AuditRow {
  id: number;
  tenant_id: number | null;
  broker_account_id: number | null;
  actor: string;
  action: string;
  detail: string;
  at: string;
}

// ---------------------------------------------------------------- account management (Accounts page)

/** GET /api/execution/accounts/{id}/details */
export interface AccountDetails {
  id: number;
  name: string;
  /** V65: the indices the account trades (null: every index the live set trades), and what the set trades */
  underlyings?: string[] | null;
  setIndices?: string[];
  /** V49: the engine session account (e.g. PAPER-1) whose trades every view of this account shows; it takes none */
  mirrorOf?: string | null;
  broker: string;
  mode: string;
  enabled: boolean;
  allocatedCapital: number;
  equityMode: string;
  equityFrom: string;
  riskFile: string;
  sizeStepPct: number;
  /** fix 2 (V82): hand trades at the broker adopted and managed (broker stop, platform exits) */
  manageHandPositions?: boolean;
  clientId: string | null;
  credentialProfile: string | null;
  /** rupees; null = the risk file's percentage */
  dailyLossLimit: number | null;
  connection: string | null;
  session: { status: string; expires: string } | null;
  strategies: { strategy_id: string; enabled: boolean; size_multiplier: number; copy_group: string }[];
  today: { open: number; closed: number; net: number };
}

/** GET /api/execution/accounts/{id}/positions?day= */
export interface ExecPosition {
  id: number;
  strategy_id: string;
  underlying: string;
  option_side: string;
  symbol: string;
  quantity_open: number;
  average_entry: number;
  opened: string;
  closed: string | null;
  exit_reason: string | null;
  realised_gross: number | null;
  charges: number | null;
  status: string;
}

/** GET /api/execution/accounts/{id}/live-book?days=: a LIVE account's own positions (LIVE intents only), open and closed. */
export interface LiveBook {
  account: string;
  mode: string;
  /** whether the caller may act on the account (exit, book a hand exit); a viewer only reads */
  canAct: boolean;
  /** engaged switches that stop the account's entries, oldest first */
  killSwitches: { id: number; text: string; releasable: boolean }[];
  summary: { openPnl: number; atRisk: number; realisedToday: number; sinceLiveNet: number; sinceLiveTrades: number;
    sinceLiveFrom: string | null; bookedOnOpen?: number;
    /** rupees per index point of the open positions (delta x quantity), by index */
    perPoint?: Record<string, number> };
  open: LiveOpenPosition[];
  closed: LiveClosedPosition[];
  /** PAPER: a paper account's book (its PAPER entries); LIVE: a broker account's LIVE entries */
  bookMode?: "LIVE" | "PAPER";
  /** V49: the engine session account (e.g. PAPER-1) whose trades this paper account shows instead of its own; read-only */
  mirrorOf?: string | null;
  /** the account's end-of-day square-off, "HH:MM" (IST) */
  squareOff?: string | null;
  /** SUPPORT may exit without a grant */
  canStop?: boolean;
  /** admin exit desk (20 Nov 2026): the caller is not the workspace's own (SUPPORT): an exit needs a reason */
  reasonRequired?: boolean;
}

interface LiveBookRow {
  id: number;
  strategy: string;
  underlying: string;
  side: string;
  symbol: string;
  lotSize: number | null;
  entry: number;
  /** IST, ISO local date-time */
  opened: string;
  quantity: number;
}

export interface LiveOpenPosition extends LiveBookRow {
  status: string;
  /** null when no quote was captured in the last 10 minutes */
  bid: number | null;
  ask?: number;
  ltp?: number | null;
  quoteAt?: string;
  best: number | null;
  stop: number | null;
  stopStatus: string | null;
  stopWorking: boolean;
  pnl?: number;
  pnlPct?: number | null;
  atRisk?: number;
  /**
   * The reconciler found the broker no longer holds it (sold outside the app): the window to price the hand sale from
   * (IST, its stop's cancel or a minute before the kill, to the kill) and the captured bids in it.
   */
  notAtBroker?: { from: string; to: string; bidLow: number | null; bidHigh: number | null; bidFirst: number | null };
  /** the strategy exited this contract at this IST time and the position is still open: nothing will exit it but you or the square-off */
  strategyExitedAt?: string;
  /** bought long after its signal (IST times), at the signal's price */
  lateJoin?: { signalAt: string; joinedAt: string };
  /** net already booked by partial exits of this still-open position */
  bookedSoFar?: number;
  /** rupees per index point (delta x quantity) at the newest quote */
  perPoint?: number;
  /** the trader's manual first target on this position (24 Nov 2026), when one is set */
  manualTarget?: ManualTarget;
  /** the trader's spot exit on this position (27 Nov 2026), when one is set */
  spotTarget?: SpotTarget;
  /** the newest captured price of this position's index, and its age in seconds (old: the feed is not recording it) */
  spot?: number;
  spotAge?: number;
}

/**
 * The trader's spot exit (POST .../positions/{id}/spot-target {level}; .../spot-target/clear, 27 Nov 2026): the whole
 * position is sold when the index reaches the level, a CE at or above it (UP), a PE at or below it (DOWN). WAITING until
 * then; FIRING: selling; SELLING: triggered, the rest sold again at nextTryAt whatever the index; DONE; ENDED: closed by
 * something else first; FAILED after its tries (the Exit button still works).
 */
export interface SpotTarget {
  underlying: string;
  direction: "UP" | "DOWN";
  level: number;
  status: "WAITING" | "FIRING" | "SELLING" | "DONE" | "ENDED" | "FAILED";
  setBy?: string;
  setAt?: string | null;
  spotAtSet?: number | null;
  firedAt?: string | null;
  firedSpot?: number | null;
  tries?: number;
  lastResult?: string | null;
  nextTryAt?: string | null;
  byAdmin?: boolean;
  adminReason?: string | null;
}

/**
 * The trader's manual first target (POST .../positions/{id}/target {pct}; .../target/clear): a lock at entry x (1 + pct %).
 * WAITING until the bid reaches the price; ARMED after that (the price fixed): a bid back at or below it sells the whole
 * position (FIRING, then DONE); SELLING: triggered, the rest sold again at nextTryAt whatever the bid; ENDED: closed by
 * something else; FAILED after its tries (the Exit button still works).
 */
export interface ManualTarget {
  pct: number;
  price: number;
  status: "WAITING" | "ARMED" | "FIRING" | "SELLING" | "DONE" | "ENDED" | "FAILED";
  setBy?: string;
  setAt?: string | null;
  armedAt?: string | null;
  armedBid?: number | null;
  firedAt?: string | null;
  firedBid?: number | null;
  tries?: number;
  lastResult?: string | null;
  /** SELLING: when the rest is sold again (ISO instant) */
  nextTryAt?: string | null;
  /** set by the platform admin from the exit desk (V55, 25 Nov 2026), and why */
  byAdmin?: boolean;
  adminReason?: string | null;
  /** made from the admin's global LIVE target (V72, 6 Dec 2026); setting or removing the position's own replaces it */
  fromGlobal?: boolean;
}

/** The admin's global first target for LIVE accounts (V72, GET/POST /api/execution/admin/global-target). */
export interface GlobalLiveTarget {
  pct: number | null;
  on: boolean;
  reason?: string | null;
  generation: number;
  setBy?: string | null;
  setAt?: string | null;
  /** open LIVE positions holding it now */
  holding: number;
  /** positions the last change set, restarted or removed */
  changedNow: number;
}

/** What an Exit of part or all of one open position would do now (GET .../positions/{id}/exit-preview). */
export interface ExitPreview {
  positionId: number;
  symbol: string;
  mode: "PAPER" | "DRY_RUN" | "LIVE";
  open: number;
  lotSize: number;
  quantity: number;
  lots: number;
  remaining: number;
  entry: number;
  bid?: number;
  ask?: number | null;
  quoteAgeSec?: number;
  spreadPct?: number;
  bidQuantity?: number | null;
  /** the estimate's price and where it came from: the captured bid, else the signal's or the entry's */
  price: number;
  priceFrom: "bid" | "signal" | "entry" | "stale-bid" | "none";
  /** a paper sale at today's older bid: its age (review 20 Nov 2026) */
  bidAgeSec?: number;
  /** what the paper price is when it is not a fresh bid ("last bid 14 min old") */
  priceNote?: string;
  gross: number;
  charges?: number;
  net?: number;
  freezeQuantity?: number | null;
  /** broker orders the exchange's freeze quantity splits the sale into */
  orders: number;
  how: string;
  rest?: string;
  warnings: string[];
  typeToConfirm: boolean;
  /** a paper exit the server would refuse now (no quote in the last 5 minutes; never booked at the entry price) */
  refusal?: string;
  /** the caller is not the account's owner: the exit needs a reason (admin exit desk, 20 Nov 2026) */
  reasonRequired?: boolean;
  /** a broker account's LIVE preconditions (phase D2) */
  preconditions?: Record<"session" | "staticIp" | "lease" | "squareOff", ExitCheck | undefined>;
  /** the broker session is down: what to do instead */
  brokerDown?: string;
}

/** One exit precondition: ok (null: not known here) and what it says. */
export interface ExitCheck { ok: boolean | null; text: string; at?: string; ours?: string | null; minutesLeft?: number }

// ---------------------------------------------------------------- admin exit desk (20 Nov 2026)

/** The member's standing consent to admin exits (V51). */
export interface AdminExitConsent { given: boolean; at: string | null; by: string | null; canChange?: boolean }

/** One open position on the desk (GET /api/execution/admin/open-positions). */
export interface DeskPosition {
  group: "LIVE" | "PAPER";
  tenantId: number; tenant: string; accountId: number; account: string;
  mode: "PAPER" | "DRY_RUN" | "LIVE"; accountMode: string; broker: string; brokerApp: string | null;
  connection: string | null; loggedIn: boolean | null; sessionUntil: string | null; lease: string | null;
  positionId: number;
  /** OPEN, or RECONCILIATION_REQUIRED (our record and the broker's disagree: an exit sends nothing) */
  status?: string;
  strategy: string; source: string | null; underlying: string; side: string; symbol: string;
  lotSize: number | null; quantity: number; lots: number | null; entry: number;
  /** IST wall time, ISO local date-time */
  opened: string;
  bid: number | null; ask: number | null; quoteAt: string | null; quoteAgeSec: number | null; quoteStale: boolean;
  pnl: number | null; premiumAtRisk: number; stop: number | null; stopStatus: string | null;
  consent: AdminExitConsent;
  /** the position's first target (25 Nov 2026), as on the Overview */
  manualTarget?: ManualTarget | null;
  /** the admin is not of this workspace: setting or removing its target takes a reason (the members are told) */
  targetNeedsReason?: boolean;
  /** the one-click exits (11 Dec 2026), as on the Overview: the caller may exit this account's positions */
  canExit?: boolean;
  /** an exit of it needs a reason (the caller is not of the workspace: the members are told, the audit says by_admin) */
  reasonRequired?: boolean;
  /** the reconciliation found the broker no longer holds it (sold outside the app): booked, never sold again */
  notAtBroker?: boolean;
  /** the account's orders go to its LIVE broker now (a broker account trading LIVE) */
  routeLive?: boolean;
  /** the account's route reaches the entry's book, the broker still holds it and it is OPEN: the exit buttons may send */
  exitable?: boolean;
  /** the owner's view (11 Dec 2026): a stop resting at the broker; the P&L if it fills (whole premium without one) */
  stopWorking?: boolean;
  atStop?: number;
  /** rupees per index point (delta x quantity), signed; null without a quote's delta */
  perPoint?: number | null;
}

/** An account the owner's view adds up (11 Dec 2026): its trades closed today and its daily loss limit, as the Overview's. */
export interface DeskDayAccount {
  accountId: number; account: string; tenantId: number; tenant: string; broker: string; mode: string;
  closedToday?: number; lossLimit?: number | null; lossLimitFrom?: string | null; limitSellsOpen?: boolean; error?: string;
}

/** The admin target on many positions (POST /api/execution/admin/targets, .../targets/clear). */
export interface TargetBatchResult {
  scope: DeskScope; count: number;
  results: { accountId: number; account: string | null; positionId: number; symbol: string | null; mode: string | null;
    outcome: "SET" | "UNCHANGED" | "CLEARED" | "REFUSED" | "ERROR"; detail: string | null; target?: ManualTarget }[];
}

export interface DeskOpenPositions {
  at: string;
  staleQuoteSec: number;
  positions: DeskPosition[];
  /** every account holding a position and every LIVE broker account, with its day (11 Dec 2026) */
  accounts?: DeskDayAccount[];
  mirrors: { account_id: number; account: string; tenant_id: number; tenant: string; mirror_of: string }[];
}

/** One engine session's open positions (trading-core GET /api/sessions/open-positions), read-only. */
export interface EngineSessionPositions {
  session: number; account: string; mode: string; date: string; status: string; lastEvent: string | null;
  /** the session's engaged kill switches; "GLOBAL" = its new entries are stopped (23 Nov 2026) */
  killSwitches?: string[];
  /** false: PAPER-1 (its exit touches paper only); true: SIGNAL-1 (its exit reaches every follower, LIVE and paper) */
  signalSource?: boolean;
  positions: PositionRow[];
}

/** The book the exit desk acts on (25 Nov 2026): its Exit selected / Exit everything never touch the other. */
export type DeskScope = "LIVE" | "PAPER" | "BOTH";

export interface BatchResultRow {
  accountId: number; account: string | null; positionId: number; symbol: string | null; mode: string | null;
  outcome: "PENDING" | "RUNNING" | "SOLD" | "PARTLY" | "REFUSED" | "ALREADY_CLOSED" | "UNKNOWN"; detail: string | null;
  lines: string[]; mirrorOf?: string; before?: number | null; after?: number | null;
  /** a part of the position asked for (quantity, whole lots; 25 Nov 2026); absent: all of it */
  asked?: number;
}

/** A batch running in the background (POST answers 202 at once; GET .../exit-batch/{batchId} follows it). */
export interface BatchResult {
  batchId: string; status: "RUNNING" | "DONE"; count: number; answered: number; killAfter: boolean; killed: string[];
  killFailed: Record<string, string>; order: number[]; results: (BatchResultRow | null)[]; repeat?: boolean;
  startedAt: string; finishedAt: string | null;
  /** GLOBAL_LIVE when asked (23 Nov 2026): "ENGAGED", "ALREADY", "FAILED: why"; null when not asked */
  globalLive?: string | null;
  /** the book it acted on (25 Nov 2026) */
  scope?: DeskScope;
}

/** An admin exit on one of the caller's accounts (the in-app banner). */
export interface AdminExitNotice { id: number; at: string; action: string; account: string; reason: string | null;
  positions: string | null }

/** A scheduled market event (news plan N0): awareness only, nothing in trading reads it. */
export interface MarketEvent { id: string; at: string; name: string; kind: string; windowMin: number; confirmed: boolean }
export interface MarketEvents { active: MarketEvent[]; upcoming: MarketEvent[]; version: string;
  /** unusual moves of the last 15 minutes (news service) */
  moves?: { underlying: string; minute: string; message: string }[] }

/** The News page (news-awareness plan): awareness only, nothing in trading reads it. */
export type NewsTier = "OFFICIAL" | "WIRE" | "MEDIA";
export interface NewsItem { id: number; tier: NewsTier; publisher: string; title: string; link: string; summary: string;
  at: string; importance: number; topics: string; story: number; sources: number }
export interface NewsMove { id: number; underlying: string; minute: string; kind: string; message: string }
export interface NewsSourceHealth { id: string; publisher: string; tier: NewsTier; lastOk: string | null; failures: number;
  lastError: string | null }
export interface NewsAlert { key: string; kind: string; message: string; sent: string }
export interface NewsPageData { running: boolean; reason?: string; items?: NewsItem[]; moves?: NewsMove[];
  events: { id: string; at: string; name: string; kind: string; confirmed: boolean }[]; alerts?: NewsAlert[];
  sources?: NewsSourceHealth[]; topics?: string[]; level?: "ALL" | "IMPORTANT" | "OFF";
  /** held back today (night hours, hourly cap): shown so nothing important is invisible */
  held?: NewsAlert[]; admin?: boolean; hourlyCap?: number; telegramLinked?: boolean; canSubscribe?: boolean }

export interface LiveClosedPosition extends LiveBookRow {
  /** best and worst captured bid while it was held; missed: left vs the best, saved: kept vs the worst (rupees) */
  bestBid?: number;
  worstBid?: number;
  missed?: number;
  saved?: number;
  exit: number | null;
  exitReason: string | null;
  closed: string;
  gross: number;
  charges: number;
  net: number;
  pct: number | null;
}

/** GET /api/execution/accounts/{id}/ledger?days=: the account's own ledger, newest day first. */
export interface LedgerRow {
  day: string;
  openingEquity: number;
  trades: number;
  wins: number;
  open: number;
  gross: number;
  charges: number;
  net: number;
  closingEquity: number;
  brokerNet: number | null;
  difference: number | null;
}

/** GET /api/execution/accounts/{id}/pnl?days= */
export interface PnlDay {
  day: string;
  trades: number;
  wins: number;
  net: number;
}

/** GET /api/execution/credential-profiles: a broker app's settings, never its secrets */
export interface CredentialProfile {
  id: number;
  /** whose app it is: a member's account can only use an app of its own tenant */
  tenant_id: number;
  name: string;
  broker_type: string;
  redirect_uri: string | null;
  ips: string;
  status: string;
}

/** A session's index in 3-minute bars with ma-cross's EMA9 / EMA20 and swings, and each ma-cross trade's stop / target. */
export interface SessionStructure {
  source: "ticks" | "bars";
  candles: [string, number, number, number, number][];
  /** the day's 1-minute bars [t, open, high, low, close] (30 Nov 2026; absent from an older server) */
  minutes?: [string, number, number, number, number][];
  ema9: [string, number][];
  ema20: [string, number][];
  swings: { t: string; at: string; price: number; high: boolean }[];
  trades: { position: number; side: string; at: string; exit: string | null; entry: number; stop: number | null;
    target: number | null; rewardToRisk: number; rewardToRiskAssumed: boolean }[];
}

/** One traded option's minute bars, entry, exit and best / worst premium while held. */
export interface TradePremium {
  symbol: string;
  error?: string;
  source?: "ticks" | "bars";
  expiry?: string;
  strike?: number;
  side?: string;
  quantity?: number;
  entry?: { t: string; price: number };
  exit?: { t: string; price: number } | null;
  bars?: [string, number, number, number, number][];
  iv?: [string, number][];
  excursion?: { bestPrice?: number; bestAt?: string; mfe?: number; mfeRupees?: number; worstPrice?: number;
    worstAt?: string; mae?: number; maeRupees?: number };
}

/** The day around a session: VIX, the ATM straddle and its implied volatility, gap, expiry, participants, shape. */
export interface DayContext {
  date: string;
  underlying: string;
  vix: [string, number][];
  vixDay: { open?: number; last?: number; high?: number; low?: number; percentile1y?: number | null; prevClose?: number;
    prevDay?: string; historyDays: number };
  index?: { open: number; high: number; low: number; last: number; lastAt: string; prevClose: number | null;
    gapPct: number | null };
  expectedMoveVix?: number | null;
  shape?: { range: number; bodyPct: number; rangeVsExpected: number | null; direction: string; type: string; final: boolean };
  expiry?: { expiry: string; calendarDays: number; expiryDay: boolean };
  /** minute, straddle (points), strike, implied volatility % (null near the expiry close) */
  straddle?: [string, number, number, number | null][];
  participants?: { who: string; asOf: string; indexFutLongPct: number; indexFutLongPctChange: number | null;
    indexCallNet: number; indexPutNet: number }[];
}
