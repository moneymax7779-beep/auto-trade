import { useEffect, useState } from "react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { BROKER_NAMES, get, plainError, postJson, type ExecMe, type LoginResult } from "../api";
import { Loading, Panel } from "../components/ui";
import { INDICES, IndexPicker } from "../components/IndexPicker";
import { ManualTradePanel } from "../components/ManualTradePanel";

/**
 * Today's page (trader day link, plan docs/plans/2026-11-30-trader-day-link-plan.md): for each real broker account of a
 * member workspace, the broker login, today's capital, loss limit and strategies (LIVE / PAPER / OFF), Confirm, the day's
 * PAPER/LIVE switch, the stop controls and the manual BUY CE / PE / EXIT. Opened from the Telegram day link (a limited
 * session that sees only this page) or from the menu. The platform admin also sets each account's ceilings here.
 */

interface DayPlan { capital: number; dailyLossLimit: number; live: string[]; paper: string[]; at: string; viaLink: boolean;
  underlyings?: string[] | null }

interface DayAccount {
  id: number; account: string; broker: string; tenantId: number; dailySwitch: boolean; todaysBroker: boolean;
  todayMode: string | null; dayBroker: string | null; dayMode: string | null; openPositions: number; killed: string | null;
  connection: string; sessionUntil: string | null; loggedInThisLink: boolean;
  login: string | null; capital: number | null; dailyLossLimit: number | null; capitalMax: number | null;
  lossMax: number | null; liveChoosable: string[]; live: string[]; subscribed: string[]; offered: string[];
  plan: DayPlan | null; canEdit: boolean; canSwitchLive: boolean; canStop: boolean; tightenOnly: boolean;
  /** follower-risk v24: a small account's single pool (null: per-strategy shares) */
  pool: { maxRiskPct: number; maxRisk: number; maxOpen: number; lowPriority: string[]; lowPriorityFreePct: number;
    belowEquity: number; atMost?: boolean; fitsStop?: boolean; minStopPct?: number | null } | null;
  /** V65: the indices it trades (null: every index the live set trades) and what the set trades */
  underlyings: string[] | null;
  setIndices: string[];
}

interface Day {
  day: string; tradingDay: boolean; marketOpen: boolean; user: string; viaLink: boolean; linkSince: string | null;
  accounts: DayAccount[];
}

type Choice = "LIVE" | "PAPER" | "OFF";
const CHOICES: Choice[] = ["LIVE", "PAPER", "OFF"];

const rupees = (v: number | null | undefined) => v == null || !Number.isFinite(v) ? "–"
  : `₹${Math.round(v).toLocaleString("en-IN")}`;
const hhmm = (iso: string | null | undefined) => iso == null ? "" : new Date(iso).toLocaleTimeString("en-IN",
  { hour: "2-digit", minute: "2-digit", timeZone: "Asia/Kolkata" });
/** A rupee amount as typed: digits with at most one decimal point; NaN otherwise. */
const amount = (s: string) => /^\d+(\.\d{1,2})?$/.test(s.trim()) ? Number(s) : NaN;
const digitsDot = (s: string) => s.replace(/[^\d.]/g, "").replace(/(\..*)\./g, "$1");

/** A refusal or failure as a sentence, announced (not "Could not load"). */
function Refusal({ error }: { error: unknown }) {
  return <p role="alert" className="text-sm text-down">{plainError(error)}</p>;
}

const unauthorized = (e: unknown) => e instanceof Error && /^401\b/.test(e.message);

/** The day-link session is over (revoked, or past its end): what to do next, never a bare sign-in page. */
export function DayLinkEnded() {
  return (
    <div className="mx-auto max-w-md space-y-2 rounded-lg border border-line bg-panel p-5 text-sm">
      <h1 className="text-base font-semibold">Your Telegram session has ended</h1>
      <p>Send <b>/day</b> to the auto-trade bot for a new one-time link, or sign in on the site.</p>
      <p className="text-muted">Open positions and orders are not affected.</p>
    </div>
  );
}

export function DayPage() {
  const client = useQueryClient();
  const day = useQuery({ queryKey: ["day"], queryFn: () => get<Day>("/api/execution/day"), refetchInterval: 20_000,
    retry: (n, e) => !unauthorized(e) && n < 2 });
  const me = useQuery({ queryKey: ["me"], queryFn: () => get<{ dayLink?: boolean; dayLinkEndsAt?: string }>("/api/me") });
  // the platform admin sets each account's ceilings here (never asked in a link session: not on its list)
  const execMe = useQuery({ queryKey: ["exec-me"], queryFn: () => get<ExecMe>("/api/execution/me"), retry: false,
    enabled: me.data != null && !me.data.dayLink });
  const admin = execMe.data?.admin === true;
  const [ended, setEnded] = useState(false);
  const end = useMutation({
    mutationFn: () => postJson<unknown>("/api/execution/day-links/revoke", {}),
    onSuccess: () => setEnded(true),
  });
  if (ended || (me.data?.dayLink && day.error && unauthorized(day.error))) return <DayLinkEnded />;
  if (day.isPending) return <Loading what="today's page" />;
  if (day.error) return <Refusal error={day.error} />;
  const d = day.data!;
  const restricted = d.accounts.some((a) => a.tightenOnly);
  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-baseline justify-between gap-2">
        <h1 className="text-lg font-semibold">Today · {d.day}</h1>
        <span className="text-sm text-muted">{!d.tradingDay ? "not a trading day" : !d.marketOpen ? "before the open"
          : restricted ? "market open: capital and loss limit can still change (up to the broker's funds); no new LIVE strategy or index" : "market open"}</span>
      </div>
      {me.data?.dayLink && (
        <div className="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-warn/40 bg-warn/10 px-4 py-2 text-sm">
          <span>Signed in from your Telegram link until {hhmm(me.data.dayLinkEndsAt)} IST. This session shows today's page
            only; sign in on the site for anything else.</span>
          <button type="button" className="min-h-11 rounded border border-line px-3 py-1 hover:bg-panel-2"
            disabled={end.isPending} onClick={() => end.mutate()}>End all my Telegram sessions</button>
        </div>
      )}
      {end.error && <Refusal error={end.error} />}
      {d.accounts.length === 0 && <p className="text-sm text-muted">No broker account in your workspace yet: add one on the
        Brokers page (sign in on the site).</p>}
      {d.accounts.map((a) => <AccountDay key={a.id} a={a} day={d} admin={admin}
        onChange={() => client.invalidateQueries({ queryKey: ["day"] })} />)}
      {/* user 9 Dec 2026: "manual trading is always allowed by any trader account", a Telegram link session included
          (this is the only page it sees); nothing shows when no account may be bought or exited on */}
      {d.tradingDay && <ManualTradePanel />}
    </div>
  );
}

function AccountDay({ a, day, admin, onChange }: { a: DayAccount; day: Day; admin: boolean; onChange: () => void }) {
  const base = a.plan ?? { capital: a.capital ?? 0, dailyLossLimit: a.dailyLossLimit ?? 0, live: a.live,
    paper: a.subscribed.filter((s) => !a.live.includes(s)), at: "", viaLink: false };
  const names = [...new Set([...a.liveChoosable, ...a.offered, ...a.subscribed])].sort();
  const initial = () => Object.fromEntries(names.map((n) => [n, base.live.includes(n) ? "LIVE"
    : base.paper.includes(n) ? "PAPER" : "OFF"])) as Record<string, Choice>;
  const [capital, setCapital] = useState(base.capital ? String(base.capital) : "");
  const [loss, setLoss] = useState(base.dailyLossLimit ? String(base.dailyLossLimit) : "");
  const [choice, setChoice] = useState<Record<string, Choice>>(initial);
  const [chosenIndices, setChosenIndices] = useState<string[]>(a.underlyings ?? INDICES);
  const [changedElsewhere, setChangedElsewhere] = useState(false);
  const [dirty, setDirty] = useState(false);
  const planKey = a.plan?.at ?? "none";
  useEffect(() => {
    // a plan saved (here or on another device): the form shows it, and says so when it replaced unsaved edits
    if (dirty) setChangedElsewhere(true);
    setCapital(base.capital ? String(base.capital) : "");
    setLoss(base.dailyLossLimit ? String(base.dailyLossLimit) : "");
    setChoice(initial());
    setChosenIndices(a.underlyings ?? INDICES);
    setDirty(false);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [planKey]);
  const pick = (n: string): Choice => choice[n] ?? "OFF";            // a strategy that appeared after the form opened: OFF
  const cap = amount(capital), lim = amount(loss);
  const save = useMutation({
    mutationFn: () => postJson<unknown>(`/api/execution/accounts/${a.id}/day-plan`, {
      capital: cap, dailyLossLimit: lim,
      live: names.filter((n) => pick(n) === "LIVE"), paper: names.filter((n) => pick(n) === "PAPER"),
      underlyings: chosenIndices,
    }),
    onSuccess: () => { setDirty(false); setChangedElsewhere(false); onChange(); },
  });
  const submit = () => {
    const before = a.plan ?? { capital: a.capital ?? 0, dailyLossLimit: a.dailyLossLimit ?? 0 };
    const big = (now: number, was: number) => was > 0 && now > 2 * was;
    const liveNames = names.filter((n) => pick(n) === "LIVE");
    if ((big(cap, before.capital) || big(lim, before.dailyLossLimit)) && !window.confirm(`Capital ${rupees(cap)} and loss `
      + `limit ${rupees(lim)} for ${a.account}: more than twice ${rupees(before.capital)} / ${rupees(before.dailyLossLimit)}. `
      + "Is that right?")) return;
    if (liveNames.length > 0 && !(a.plan?.live ?? []).length && !window.confirm(`${a.account}: ${liveNames.join(", ")} `
      + "LIVE today (real money once you switch LIVE). Confirm?")) return;
    save.mutate();
  };
  const edit = <T,>(f: (v: T) => void) => (v: T) => { setDirty(true); f(v); };
  const loggedIn = a.connection === "ACTIVE" && a.sessionUntil != null;
  const planLive = a.plan?.live.length ?? 0;
  const liveBlocked = (n: string) => !a.liveChoosable.includes(n) ? "not LIVE for this account"
    : a.tightenOnly && !(a.plan?.live ?? []).includes(n) ? "no new LIVE after 09:15" : null;
  const valid = Number.isFinite(cap) && cap > 0 && Number.isFinite(lim) && lim > 0 && lim <= cap;
  return (
    <Panel title={<span>{a.account} <span className="font-normal text-muted">· {BROKER_NAMES[a.broker] ?? a.broker}</span></span>}
      right={<span className="text-xs text-muted">{a.todaysBroker ? `today's broker · ${a.todayMode ?? "PAPER"}`
        : a.dayBroker ? `today's broker: ${a.dayBroker} (${a.dayMode ?? "PAPER"})` : "no broker chosen today"}</span>}>
      <div className="grid gap-5 md:grid-cols-2">
        <section className="space-y-2">
          <h3 className="text-xs font-semibold uppercase tracking-wide text-muted">1 · Broker login</h3>
          <p className="text-sm">{loggedIn ? `Logged in until ${hhmm(a.sessionUntil)} IST` : "Not logged in today"}
            {day.viaLink && loggedIn && !a.loggedInThisLink && <span className="text-warn"> · to switch LIVE from this
              link, log in again now</span>}</p>
          {a.canEdit && <BrokerLogin a={a} onDone={onChange} />}
        </section>
        <section className="space-y-2">
          <h3 className="text-xs font-semibold uppercase tracking-wide text-muted">2 · Today's plan</h3>
          {a.plan ? <p className="text-sm">Confirmed {hhmm(a.plan.at)} IST: {rupees(a.plan.capital)} capital, loss limit
            {" "}{rupees(a.plan.dailyLossLimit)}, LIVE {a.plan.live.join(", ") || "none"}, indices
            {" "}{(a.plan.underlyings ?? a.underlyings ?? INDICES).join(", ")}.</p>
            : <p className="text-sm text-warn">No plan for today: this account trades PAPER until you confirm one.</p>}
          <p className="text-xs text-muted">The plan also becomes the account's capital, loss limit and strategies from now on.</p>
          {a.pool && (a.pool.fitsStop ? <p className="rounded border border-accent/40 bg-accent/5 px-2 py-1 text-xs"
            data-testid="pool-full">
            <b>Small-account pool</b> (capital {a.pool.atMost ? "up to" : "under"} {rupees(a.pool.belowEquity)}): the
            first signal from any of this account's strategies takes 97 % of the free capital; other signals are ignored
            while {a.pool.maxOpen === 1 ? "that position is" : `${a.pool.maxOpen} positions are`} open. Its broker stop is
            set so a stop-out loses no more than what is left of the day's loss limit, so it can sit closer than the
            strategy's own stop. The entry is sized down only when that stop would be closer than {a.pool.minStopPct} %.
          </p> : <p className="rounded border border-accent/40 bg-accent/5 px-2 py-1 text-xs">
            <b>Small-account pool</b> (capital {a.pool.atMost ? "up to" : "under"} {rupees(a.pool.belowEquity)}): the capital
            is not split between strategies. The first LIVE signal takes what is free, sized so its stop risks at most
            {" "}{rupees(a.pool.maxRisk)} ({a.pool.maxRiskPct} %); at most {a.pool.maxOpen} open
            {a.pool.lowPriority.length > 0 ? `; ${a.pool.lowPriority.join(", ")} only while ${a.pool.lowPriorityFreePct} % is free` : ""}.
          </p>)}
          {changedElsewhere && <p role="status" className="text-xs text-warn">The plan was changed (here or on another
            device): the form now shows it; your unsaved edits were replaced.</p>}
          {a.canEdit ? (
            <form className="space-y-3" onSubmit={(e) => { e.preventDefault(); submit(); }}>
              <div className="flex flex-wrap gap-3">
                <label className="flex flex-col gap-1 text-xs text-muted">Capital (₹){a.capitalMax != null && ` · at most ${rupees(a.capitalMax)}`}
                  <input inputMode="decimal" className="min-h-11 w-40 rounded border border-line bg-bg px-2 py-1 text-sm text-text"
                    value={capital} onChange={(e) => edit(setCapital)(digitsDot(e.target.value))} />
                  <span className="num text-text">{rupees(cap)}</span></label>
                <label className="flex flex-col gap-1 text-xs text-muted">Loss limit for the day (₹){a.lossMax != null && ` · at most ${rupees(a.lossMax)}`}
                  <input inputMode="decimal" className="min-h-11 w-40 rounded border border-line bg-bg px-2 py-1 text-sm text-text"
                    value={loss} onChange={(e) => edit(setLoss)(digitsDot(e.target.value))} />
                  <span className="num text-text">{rupees(lim)}</span></label>
              </div>
              {Number.isFinite(cap) && Number.isFinite(lim) && lim > cap && <p className="text-xs text-down">The loss limit
                cannot be more than the capital.</p>}
              <div>
                <p className="mb-1 text-xs text-muted">Indices to trade</p>
                <IndexPicker value={chosenIndices} traded={a.setIndices} onChange={edit(setChosenIndices)}
                  disabled={(ix) => a.tightenOnly && !(a.underlyings ?? INDICES).includes(ix) ? "no index is added after 09:15" : null} />
              </div>
              <div className="space-y-2">
                {names.map((n) => (
                  <fieldset key={n} className="rounded border border-line px-3 py-2">
                    <legend className="px-1 text-sm">{n}</legend>
                    <div className="flex flex-wrap gap-2">
                      {CHOICES.map((c) => {
                        const blocked = c === "LIVE" ? liveBlocked(n) : null;
                        const on = pick(n) === c;
                        return (
                          <label key={c} className={`flex min-h-11 min-w-20 cursor-pointer items-center justify-center gap-2 rounded border px-3 text-sm ${on
                            ? (c === "LIVE" ? "border-down bg-down/10 font-semibold" : "border-accent bg-accent/10 font-semibold") : "border-line"} ${blocked ? "cursor-not-allowed opacity-40" : ""}`}>
                            <input type="radio" name={`${a.id}-${n}`} value={c} checked={on} disabled={blocked != null}
                              aria-label={`${n}: ${c}`}
                              onChange={() => edit(setChoice)({ ...choice, [n]: c })} />{c}</label>
                        );
                      })}
                    </div>
                    {liveBlocked(n) && <p className="mt-1 text-xs text-muted">LIVE: {liveBlocked(n)}</p>}
                  </fieldset>
                ))}
              </div>
              <button type="submit" disabled={save.isPending || !valid}
                className="min-h-11 rounded bg-accent px-4 py-1.5 text-sm font-semibold text-white disabled:opacity-50">
                {a.plan ? "Update today's plan" : "Confirm today's plan"}</button>
              {save.error && <Refusal error={save.error} />}
            </form>
          ) : <p className="text-sm text-muted">Read-only role in this workspace.</p>}
        </section>
      </div>
      {a.dailySwitch && a.canEdit && (
        <section className="mt-5 border-t border-line pt-4">
          <h3 className="mb-2 text-xs font-semibold uppercase tracking-wide text-muted">3 · PAPER or LIVE</h3>
          <DaySwitch a={a} planLive={planLive} onDone={onChange} />
        </section>
      )}
      {a.canStop && (a.todaysBroker || a.openPositions > 0 || a.killed) && <StopControls a={a} onDone={onChange} />}
      {admin && <Ceilings a={a} onDone={onChange} />}
    </Panel>
  );
}

/** Stop trouble from the phone (allowed in a link session): no new entries, or sell everything on the account. */
function StopControls({ a, onDone }: { a: DayAccount; onDone: () => void }) {
  const call = useMutation({
    mutationFn: ({ path, body }: { path: string; body: unknown }) => postJson<unknown>(path, body),
    onSuccess: onDone,
  });
  return (
    <section className="mt-5 border-t border-line pt-4">
      <h3 className="mb-2 text-xs font-semibold uppercase tracking-wide text-muted">Stop</h3>
      <p className="mb-2 text-sm">{a.openPositions} open position{a.openPositions === 1 ? "" : "s"} on {a.account}.
        {a.killed && <span className="text-down"> Kill switch on: {a.killed}.</span>}</p>
      <div className="flex flex-wrap gap-2">
        {!a.killed && <button type="button" className="min-h-11 rounded border border-down/60 px-3 text-sm font-semibold text-down"
          disabled={call.isPending} onClick={() => window.confirm("Stop new entries on all your accounts? Open positions "
            + "keep their exits.") && call.mutate({ path: "/api/execution/kill-switches", body: { scope: "TENANT",
            tenantId: a.tenantId, reason: "stopped from today's page" } })}>Stop new entries</button>}
        {a.openPositions > 0 && <button type="button" className="min-h-11 rounded bg-down px-3 text-sm font-semibold text-white"
          disabled={call.isPending} onClick={() => window.confirm(`Sell every open position on ${a.account} now, at the `
            + "market? New entries stop too.") && call.mutate({ path: `/api/execution/accounts/${a.id}/flatten`,
            body: { confirm: "FLATTEN", reason: "from today's page" } })}>Sell everything on {a.account}</button>}
      </div>
      {call.error && <Refusal error={call.error} />}
      {a.killed && <p className="mt-2 text-xs text-muted">Releasing the kill switch needs a full sign-in (Today page).</p>}
    </section>
  );
}

/** The platform admin's ceilings for what the account's own people may set (empty: no ceiling). */
function Ceilings({ a, onDone }: { a: DayAccount; onDone: () => void }) {
  const [capitalMax, setCapitalMax] = useState(a.capitalMax == null ? "" : String(a.capitalMax));
  const [lossMax, setLossMax] = useState(a.lossMax == null ? "" : String(a.lossMax));
  const save = useMutation({
    mutationFn: () => postJson<unknown>(`/api/execution/accounts/${a.id}/ceilings`, {
      capitalMax: capitalMax ? amount(capitalMax) : null, lossMax: lossMax ? amount(lossMax) : null }),
    onSuccess: onDone,
  });
  return (
    <section className="mt-5 border-t border-line pt-4">
      <h3 className="mb-2 text-xs font-semibold uppercase tracking-wide text-muted">Admin · ceilings for this account's people</h3>
      <form className="flex flex-wrap items-end gap-3" onSubmit={(e) => { e.preventDefault(); save.mutate(); }}>
        <label className="flex flex-col gap-1 text-xs text-muted">Capital at most (₹)
          <input inputMode="decimal" className="min-h-11 w-40 rounded border border-line bg-bg px-2 py-1 text-sm text-text"
            placeholder="no ceiling" value={capitalMax} onChange={(e) => setCapitalMax(digitsDot(e.target.value))} /></label>
        <label className="flex flex-col gap-1 text-xs text-muted">Loss limit at most (₹)
          <input inputMode="decimal" className="min-h-11 w-40 rounded border border-line bg-bg px-2 py-1 text-sm text-text"
            placeholder="no ceiling" value={lossMax} onChange={(e) => setLossMax(digitsDot(e.target.value))} /></label>
        <button type="submit" disabled={save.isPending} className="min-h-11 rounded border border-line px-3 text-sm hover:bg-panel-2">
          Save ceilings</button>
        {save.isSuccess && <span role="status" className="text-sm text-up">Saved.</span>}
      </form>
      {save.error && <Refusal error={save.error} />}
    </section>
  );
}

function BrokerLogin({ a, onDone }: { a: DayAccount; onDone: () => void }) {
  const [totp, setTotp] = useState("");
  const [mpin, setMpin] = useState("");
  const login = useMutation({
    mutationFn: ({ path, body }: { path: string; body: unknown }) => postJson<LoginResult>(path, body),
    onSuccess: () => { setTotp(""); setMpin(""); onDone(); },
  });
  const result = login.data;
  if (a.login == null) return null;
  return (
    <div className="space-y-2">
      {a.login.startsWith("/api/") && (
        <a className="inline-flex min-h-11 items-center rounded bg-accent px-4 text-sm font-semibold text-white" href={a.login}>
          Log in to {BROKER_NAMES[a.broker] ?? a.broker}</a>
      )}
      {a.login === "groww" && (
        <button type="button" className="min-h-11 rounded bg-accent px-4 text-sm font-semibold text-white" disabled={login.isPending}
          onClick={() => login.mutate({ path: `/api/execution/accounts/${a.id}/groww/login`, body: {} })}>
          Log in to Groww (approve the key on Groww first)</button>
      )}
      {a.login === "kotak" && (
        <form className="flex flex-wrap items-end gap-2" onSubmit={(e) => {
          e.preventDefault(); login.mutate({ path: `/api/execution/accounts/${a.id}/kotak/login`, body: { totp, mpin } }); }}>
          <label className="flex flex-col gap-1 text-xs text-muted">TOTP<input inputMode="numeric" autoComplete="one-time-code"
            maxLength={6} className="min-h-11 w-24 rounded border border-line bg-bg px-2 py-1 text-sm text-text" value={totp}
            onChange={(e) => setTotp(e.target.value.replace(/\D/g, "").slice(0, 6))} /></label>
          <label className="flex flex-col gap-1 text-xs text-muted">MPIN<input type="password" inputMode="numeric"
            autoComplete="off" className="min-h-11 w-24 rounded border border-line bg-bg px-2 py-1 text-sm text-text" value={mpin}
            onChange={(e) => setMpin(e.target.value.replace(/\D/g, ""))} /></label>
          <button type="submit" disabled={login.isPending || totp.length !== 6 || mpin.length < 4}
            className="min-h-11 rounded bg-accent px-4 text-sm font-semibold text-white disabled:opacity-50">Log in to Kotak</button>
        </form>
      )}
      {result && <p role="status" className={`text-sm ${result.ok ? "text-up" : "text-down"}`}>{result.message}</p>}
      {login.error && <Refusal error={login.error} />}
    </div>
  );
}

function DaySwitch({ a, planLive, onDone }: { a: DayAccount; planLive: number; onDone: () => void }) {
  const [typed, setTyped] = useState("");
  const call = useMutation({
    mutationFn: ({ path, body }: { path: string; body: unknown }) => postJson<unknown>(path, body),
    onSuccess: () => { setTyped(""); onDone(); },
  });
  const tenant = a.tenantId;
  if (!a.todaysBroker) {
    const leavingLive = a.dayMode === "LIVE" && a.dayBroker != null;
    return (
      <div className="space-y-2 text-sm">
        <button type="button" className="min-h-11 rounded border border-line px-3 hover:bg-panel-2" disabled={call.isPending}
          onClick={() => (!leavingLive || window.confirm(`Today is LIVE on ${a.dayBroker}. Make ${a.account} today's broker `
            + `instead? New signals then paper-trade on ${a.account}; ${a.dayBroker}'s open positions keep their exits there.`))
            && call.mutate({ path: `/api/execution/workspaces/${tenant}/today/broker`, body: { accountId: a.id } })}>
          Make {a.account} today's broker{a.dayBroker ? ` (instead of ${a.dayBroker})` : ""}, PAPER</button>
        {call.error && <Refusal error={call.error} />}
      </div>
    );
  }
  const live = a.todayMode === "LIVE";
  return (
    <div className="space-y-2 text-sm">
      {live ? (
        <button type="button" className="min-h-11 rounded border border-line px-3 hover:bg-panel-2" disabled={call.isPending}
          onClick={() => call.mutate({ path: `/api/execution/workspaces/${tenant}/today/mode`, body: { mode: "PAPER" } })}>
          Back to PAPER (new signals only; open positions keep their exits)</button>
      ) : !a.canSwitchLive ? (
        <p className="text-muted">Only the workspace's owner switches LIVE.</p>
      ) : (
        <form className="flex flex-wrap items-end gap-2" onSubmit={(e) => {
          e.preventDefault();
          call.mutate({ path: `/api/execution/workspaces/${tenant}/today/mode`, body: { mode: "LIVE", confirm: typed } }); }}>
          <label className="flex flex-col gap-1 text-xs text-muted">Type LIVE to send real orders from the next signal
            <input className="min-h-11 w-28 rounded border border-line bg-bg px-2 py-1 text-sm text-text" value={typed}
              autoCapitalize="characters" onChange={(e) => setTyped(e.target.value.toUpperCase())} /></label>
          <button type="submit" disabled={call.isPending || typed !== "LIVE" || planLive === 0}
            className="min-h-11 rounded bg-down px-4 font-semibold text-white disabled:opacity-50">Switch LIVE</button>
          {planLive === 0 && <span className="text-xs text-muted">Today's plan needs a LIVE strategy first.</span>}
        </form>
      )}
      {call.error && <Refusal error={call.error} />}
    </div>
  );
}
