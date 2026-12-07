import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useState } from "react";
import { Link } from "react-router";
import {
  BROKER_NAMES, get, postJson, type BrokerApp, type BrokerApps, type LoginResult, type WorkspaceBroker, type WorkspaceToday,
} from "../api";
import { ErrorNote, Loading, Panel, Table } from "../components/ui";
import { SupportBanner, useWorkspace } from "../workspace";
import { AccountDetailPanel } from "./AccountManagement";
import { loggedIn, loginUrl } from "./TodayPage";

// Brokers (trader workspaces, user 7 Nov 2026: "dedicated users and broker management in the trader account only"): the
// member's own broker accounts (Zerodha, Upstox, Kotak Neo, Groww), their broker apps with write-only keys, the daily
// login, and the admin's one-time LIVE eligibility. Nothing typed here is ever shown again.

const input = "rounded border border-line bg-bg px-2 py-1 text-sm";
const button = "rounded border border-line px-3 py-1 text-sm hover:bg-panel-2 disabled:opacity-40";
const primary = "rounded bg-accent px-3 py-1 text-sm font-semibold text-white disabled:opacity-40";
const BROKERS = ["ZERODHA", "UPSTOX", "KOTAK_NEO", "GROWW"] as const;
const when = (iso: string | null | undefined) => iso ? new Date(iso).toLocaleString("en-IN", { timeZone: "Asia/Kolkata",
  hour12: false, day: "2-digit", month: "short", hour: "2-digit", minute: "2-digit" }) : "–";

export function BrokersPage() {
  const { current } = useWorkspace();
  if (!current) return <Panel title="Brokers"><p className="text-sm text-muted">No member workspace to show.</p></Panel>;
  return <BrokersFor tenant={current.id} />;
}

function BrokersFor({ tenant }: { tenant: number }) {
  const client = useQueryClient();
  const { current } = useWorkspace();
  const today = useQuery({ queryKey: ["ws-today", tenant], refetchInterval: 10000,
    queryFn: () => get<WorkspaceToday>(`/api/execution/workspaces/${tenant}/today`) });
  const apps = useQuery({ queryKey: ["ws-apps", tenant], refetchInterval: 15000,
    queryFn: () => get<BrokerApps>(`/api/execution/workspaces/${tenant}/broker-apps`) });
  const [message, setMessage] = useState<{ ok: boolean; text: string } | null>(null);
  const [open, setOpen] = useState<number | null>(null);
  const done = (text: string, ok = true) => {
    setMessage({ ok, text });
    ["ws-today", "ws-apps", "exec-accounts", "exec-audit", "household"].forEach((k) => client.invalidateQueries({ queryKey: [k] }));
  };
  const fail = (e: unknown) => setMessage({ ok: false, text: e instanceof Error ? e.message : String(e) });

  if (today.isLoading || apps.isLoading) return <Loading what="brokers" />;
  if (today.error || !today.data) return <ErrorNote error={today.error} />;
  if (apps.error || !apps.data) return <ErrorNote error={apps.error} />;
  const t = today.data;
  return (
    <div className="space-y-4">
      <SupportBanner workspace={current} />
      {message && (
        <div className={`rounded border px-3 py-2 text-sm ${message.ok ? "border-up/40 text-up" : "border-down/40 text-down"}`}>
          {message.text} <button className="ml-2 text-muted" onClick={() => setMessage(null)}>dismiss</button>
        </div>
      )}
      <Panel title="Your brokers" right={t.canManage ? <Link to="/brokers/add"
        className="rounded bg-sky-700 px-3 py-1.5 text-sm font-semibold text-white">Add a broker step by step</Link> : undefined}>
        <div className="space-y-3">
          {t.brokers.length === 0 && <p className="text-sm text-muted">No broker account yet: add one below.</p>}
          {t.brokers.map((b) => (
            <BrokerRow key={b.id} b={b} apps={apps.data!.apps} register={apps.data!.register} t={t} onDone={done} onError={fail}
              onManage={() => setOpen(open === b.id ? null : b.id)} open={open === b.id} />
          ))}
        </div>
      </Panel>
      {open != null && t.brokers.some((x) => x.id === open) && <AccountDetailPanel accountId={open} canManage={t.canManage} canAct={t.canSwitch} dailySwitch
        onClose={() => setOpen(null)} onDone={(text, ok) => (ok ? done(text) : setMessage({ ok, text }))} />}
      {t.canManage && <AddBroker tenant={tenant} onDone={done} onError={fail} />}
      <AppsPanel tenant={tenant} data={apps.data} onDone={done} onError={fail} />
    </div>
  );
}

/** Where each broker's key comes from (user, 8 Nov 2026: set up on the account's own row). */
const KEY_SOURCE: Record<string, string> = {
  ZERODHA: "developers.kite.trade → Create new app (Kite Connect): its API key and API secret",
  UPSTOX: "account.upstox.com/developer/apps → New app: its API key and API secret",
  KOTAK_NEO: "NEO app → More → Trade API: the application's TOKEN is the consumer key",
  GROWW: "Groww → Profile → Settings → Trading APIs → Generate API key (key and secret, not TOTP)",
};

function BrokerRow({ b, apps, register, t, open, onManage, onDone, onError }: {
  b: WorkspaceBroker; apps: BrokerApp[]; register: BrokerApps["register"]; t: WorkspaceToday; open: boolean;
  onManage: () => void;
  onDone: (text: string, ok?: boolean) => void; onError: (e: unknown) => void;
}) {
  const [clientId, setClientId] = useState(b.clientId ?? "");
  const [totp, setTotp] = useState("");
  const [mpin, setMpin] = useState("");
  const [eligibleName, setEligibleName] = useState("");
  const [removing, setRemoving] = useState(false);
  const [setupKey, setSetupKey] = useState("");
  const [setupSecret, setSetupSecret] = useState("");
  const [setupMobile, setSetupMobile] = useState("");
  const mine = apps.filter((a) => a.broker === b.broker && a.status === "ACTIVE");
  const call = useMutation({
    mutationFn: ({ path, body }: { path: string; body: unknown; ok: string }) => postJson<unknown>(path, body),
    onSuccess: (_d, v) => onDone(v.ok),
    onError,
  });
  // a login's outcome is shown on its own row too: the page's message bar is far above a lower row (user, 8 Nov)
  const [loginNote, setLoginNote] = useState<{ ok: boolean; text: string } | null>(null);
  const login = useMutation({
    mutationFn: ({ path, body }: { path: string; body: unknown }) => postJson<LoginResult>(path, body),
    onSuccess: (r) => { setLoginNote({ ok: r.ok, text: r.message }); onDone(r.message, r.ok); setTotp(""); setMpin(""); },
    onError: (e) => { setLoginNote({ ok: false, text: e instanceof Error ? e.message : String(e) }); onError(e);
      setTotp(""); setMpin(""); },
  });
  const isLogged = loggedIn(b);
  const real = b.broker !== "PAPER";
  // no login can start without an enabled app with keys: say what is missing instead of offering the login
  const linked = apps.find((a) => a.broker === b.broker && a.name === b.brokerApp);
  const loginBlocked = !real ? null : !linked
    ? `Before logging in, add your ${BROKER_NAMES[b.broker]} API key${b.broker === "KOTAK_NEO" ? "" : " and secret"} here.`
    : linked.status !== "ACTIVE" ? `${linked.name} is disabled: enable it under Broker apps (API keys).`
    : !linked.keysSet ? `Before logging in, add the keys of ${linked.name} here.` : null;
  const needsKeys = real && t.canManage && !isLogged && (!linked || (linked.status === "ACTIVE" && !linked.keysSet));
  const kotak = b.broker === "KOTAK_NEO";
  const setup = useMutation({
    mutationFn: () => postJson<{ name: string; keyHint: string; created: boolean }>(`/api/execution/accounts/${b.id}/broker-app/setup`,
      { apiKey: setupKey, apiSecret: kotak ? null : setupSecret, mobileNumber: kotak ? setupMobile : null }),
    onSuccess: (r) => { setSetupKey(""); setSetupSecret(""); setSetupMobile("");
      onDone(`${b.name}: ${r.created ? `app ${r.name} created and linked, ` : ""}keys stored (${r.keyHint}); you can log in now`); },
    onError: (e) => { setSetupSecret(""); onError(e); },
  });
  const reg = register[b.broker];
  return (
    <div className="rounded border border-line p-3 text-sm" data-broker={b.id}>
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1">
        <span className="font-semibold">{b.name}</span>
        <span className="text-muted">{BROKER_NAMES[b.broker]}</span>
        {b.chosen && <span className="rounded bg-accent/15 px-1.5 text-xs text-accent">today's broker</span>}
        {real && <span className={isLogged ? "text-up" : "text-muted"}>{isLogged ? `logged in until ${when(b.sessionUntil)}`
          : b.connection === "PENDING_CONNECT" ? "never logged in" : "not logged in"}</span>}
        {real && !b.liveCapable && <span className="text-xs text-muted">PAPER only (no LIVE adapter for {BROKER_NAMES[b.broker]} yet)</span>}
        {b.liveEligible && <span className="text-xs text-up">LIVE-eligible</span>}
        <button className={`${button} ml-auto`} onClick={onManage}>{open ? "Close" : "Capital & strategies"}</button>
        {(b.canRemove ?? t.canManage) && <button className={button} disabled={call.isPending}
          aria-expanded={removing} onClick={() => setRemoving(!removing)}>{removing ? "Keep it" : "Remove"}</button>}
      </div>
      {removing && (
        // one click to confirm, nothing typed (user, 7 Dec 2026); refused with the reason while it cannot go
        <div role="alert" className="mt-2 flex flex-wrap items-center gap-2 rounded border border-down/40 p-2 text-xs">
          {b.removeBlock ? <span className="text-down">{b.removeBlock}</span> : <>
            <span>Remove {b.name}{real ? ` (${BROKER_NAMES[b.broker]}${b.clientId ? ` ${b.clientId}` : ""})` : ""} from this
              workspace? {real ? "Its login, broker app and client id are cleared, so that client can be added again, here "
              + "or by another trader. " : ""}Anything it traded stays on the Accounts page.</span>
            <button className="rounded bg-down px-3 py-1 text-sm font-semibold text-white disabled:opacity-40"
              disabled={call.isPending} onClick={() => { setRemoving(false);
                call.mutate({ path: `/api/execution/accounts/${b.id}/remove`, body: {}, ok: `${b.name} removed` }); }}>
              Yes, remove</button>
          </>}
          <button className={button} onClick={() => setRemoving(false)}>Cancel</button>
        </div>
      )}
      {real && (
        <div className="mt-2 flex flex-wrap items-center gap-2">
          <label className="flex items-center gap-1 text-xs text-muted">Client id
            <input className={`${input} w-28`} value={clientId} disabled={!t.canManage}
              onChange={(e) => setClientId(e.target.value.toUpperCase())} /></label>
          {t.canManage && clientId !== (b.clientId ?? "") && <button className={button} disabled={call.isPending}
            onClick={() => call.mutate({ path: `/api/execution/accounts/${b.id}/settings`, body: { clientId },
              ok: `${b.name}: client id ${clientId}` })}>Save</button>}
          <label className="flex items-center gap-1 text-xs text-muted">Broker app
            <select className={input} value={mine.find((a) => a.name === b.brokerApp)?.id ?? ""} disabled={!t.canManage || isLogged}
              onChange={(e) => e.target.value && call.mutate({ path: `/api/execution/accounts/${b.id}/broker-app`,
                body: { profileId: Number(e.target.value) }, ok: `${b.name} uses that app` })}>
              <option value="">{mine.length === 0 ? `no ${BROKER_NAMES[b.broker]} app yet` : "choose…"}</option>
              {mine.map((a) => <option key={a.id} value={a.id}>{a.name}{a.keysSet ? "" : " (keys not set)"}</option>)}
            </select></label>
        </div>
      )}
      {real && t.canSwitch && loginBlocked && !isLogged && (
        <p className="mt-2 text-xs text-warn">{loginBlocked}</p>
      )}
      {needsKeys && (
        <form className="mt-2 flex flex-wrap items-end gap-2 rounded border border-line p-2" autoComplete="off"
          onSubmit={(e) => { e.preventDefault(); setup.mutate(); }}>
          <span className="w-full text-xs text-muted">From {KEY_SOURCE[b.broker]}
            {reg?.redirectUrl ? <>; register the redirect URL <code>{reg.redirectUrl}</code> on that app</> : null}.
            Keys go to the server's secret store and are never shown again.</span>
          <label className="flex flex-col gap-1 text-xs text-muted">{kotak ? "Consumer key (TOKEN)" : "API key"}
            <input className={`${input} w-56`} type="password" autoComplete="new-password" value={setupKey}
              onChange={(e) => setSetupKey(e.target.value)} /></label>
          {kotak ? <label className="flex flex-col gap-1 text-xs text-muted">Mobile number registered with Kotak
            <input className={`${input} w-40`} inputMode="tel" value={setupMobile} placeholder="98765 43210"
              onChange={(e) => setSetupMobile(e.target.value)} /></label>
            : <label className="flex flex-col gap-1 text-xs text-muted">API secret
              <input className={`${input} w-56`} type="password" autoComplete="new-password" value={setupSecret}
                onChange={(e) => setSetupSecret(e.target.value)} /></label>}
          <button className={primary} type="submit" disabled={setup.isPending || setupKey.trim().length < 6
            || (kotak ? setupMobile.replace(/\D/g, "").length < 10 : setupSecret.trim().length < 6)}>Save keys</button>
        </form>
      )}
      {real && t.canSwitch && (!loginBlocked || isLogged) && (
        <div className="mt-2 flex flex-wrap items-center gap-2">
          {loginUrl(b) && <a className={primary} href={loginUrl(b)!} target="_blank" rel="noreferrer">
            {isLogged ? "Log in again" : "Log in"} at {BROKER_NAMES[b.broker]}</a>}
          {b.broker === "GROWW" && <button className={primary} disabled={login.isPending}
            onClick={() => login.mutate({ path: `/api/execution/accounts/${b.id}/groww/login`, body: {} })}>
            Get today's token</button>}
          {b.broker === "GROWW" && <span className="text-xs text-muted">approve the API key on Groww's API keys page first</span>}
          {b.broker === "KOTAK_NEO" && <>
            <input className={`${input} w-24`} placeholder="TOTP" inputMode="numeric" autoComplete="one-time-code"
              value={totp} onChange={(e) => setTotp(e.target.value.replace(/\D/g, "").slice(0, 6))} />
            <input className={`${input} w-24`} placeholder="MPIN" type="password" inputMode="numeric" autoComplete="off"
              value={mpin} onChange={(e) => setMpin(e.target.value.replace(/\D/g, "").slice(0, 6))} />
            <button className={primary} disabled={login.isPending || totp.length !== 6 || mpin.length < 4}
              onClick={() => login.mutate({ path: `/api/execution/accounts/${b.id}/kotak/login`, body: { totp, mpin } })}>
              Log in to Kotak</button>
            <span className="text-xs text-muted">passed to Kotak once, never stored</span>
          </>}
          {isLogged && <button className={button} disabled={call.isPending}
            onClick={() => call.mutate({ path: `/api/execution/accounts/${b.id}/logout`, body: {}, ok: `${b.name} logged out here` })}>
            Log out here</button>}
          {loginNote && <span className={`w-full text-xs ${loginNote.ok ? "text-up" : "text-down"}`}>{loginNote.text}</span>}
        </div>
      )}
      {real && <StaticIp id={b.id} name={b.name} canManage={t.canManage} />}
      {real && t.platformAdmin && <Canary id={b.id} name={b.name} />}
      {real && b.liveCapable && t.platformAdmin && (
        <div className="mt-2 flex flex-wrap items-center gap-2 border-t border-line pt-2">
          <span className="text-xs text-muted">Admin: {b.liveEligible ? "LIVE-eligible (the member may switch LIVE)" : "one-time check before the member may switch LIVE"}</span>
          <input className={`${input} w-40`} placeholder={`type ${b.name}`} value={eligibleName}
            onChange={(e) => setEligibleName(e.target.value)} />
          <button className={button} disabled={eligibleName !== b.name || call.isPending}
            onClick={() => { call.mutate({ path: `/api/execution/accounts/${b.id}/live-eligible`,
              body: { on: !b.liveEligible, confirm: eligibleName }, ok: `${b.name}: LIVE eligibility ${b.liveEligible ? "removed" : "granted"}` });
              setEligibleName(""); }}>{b.liveEligible ? "Remove LIVE eligibility" : "Mark LIVE-eligible"}</button>
        </div>
      )}
    </div>
  );
}

function AddBroker({ tenant, onDone, onError }: { tenant: number; onDone: (t: string) => void; onError: (e: unknown) => void }) {
  const [open, setOpen] = useState(false);
  const [name, setName] = useState("");
  const [broker, setBroker] = useState<string>("ZERODHA");
  const [clientId, setClientId] = useState("");
  const [allocation, setAllocation] = useState("");
  const create = useMutation({
    mutationFn: () => postJson<{ id: number; name: string }>("/api/execution/accounts", {
      name: name.trim(), broker, clientId: broker === "PAPER" ? null : clientId.trim() || null,
      allocation: Number(allocation.replace(/[,₹\s]/g, "")), equityMode: "FIXED", strategies: [], enabled: true, tenantId: tenant,
    }),
    onSuccess: (r) => { onDone(`${r.name} added (PAPER, with its paper twin): choose its strategies under "Capital & strategies"`);
      setOpen(false); setName(""); setClientId(""); setAllocation(""); },
    onError,
  });
  const alloc = Number(allocation.replace(/[,₹\s]/g, ""));
  return (
    <Panel title="Add a broker account" right={<button className={button} onClick={() => setOpen(!open)}>{open ? "Close" : "Add…"}</button>}>
      {!open ? <p className="text-sm text-muted">Zerodha, Upstox, Kotak Neo or Groww (or a paper-only account). It starts in
        PAPER; it trades LIVE only on a day you choose it, log in and switch LIVE.</p> : (
        <div className="flex flex-wrap items-end gap-3">
          <label className="flex flex-col gap-1 text-xs text-muted">Name
            <input className={input} value={name} placeholder="e.g. Zerodha" onChange={(e) => setName(e.target.value)} /></label>
          <label className="flex flex-col gap-1 text-xs text-muted">Broker
            <select className={input} value={broker} onChange={(e) => setBroker(e.target.value)}>
              {BROKERS.map((b) => <option key={b} value={b}>{BROKER_NAMES[b]}</option>)}
              <option value="PAPER">Paper only</option>
            </select></label>
          {broker !== "PAPER" && <label className="flex flex-col gap-1 text-xs text-muted">Client id
            <input className={input} value={clientId} placeholder={broker === "ZERODHA" ? "AB1234" : "your client code"}
              onChange={(e) => setClientId(e.target.value.toUpperCase())} /></label>}
          <label className="flex flex-col gap-1 text-xs text-muted">Capital (₹)
            <input className={input} value={allocation} placeholder="300000" onChange={(e) => setAllocation(e.target.value)} /></label>
          <button className={primary} disabled={create.isPending || name.trim().length < 2 || !(alloc > 0)}
            onClick={() => create.mutate()}>Add</button>
        </div>
      )}
    </Panel>
  );
}

function AppsPanel({ tenant, data, onDone, onError }: {
  tenant: number; data: BrokerApps; onDone: (t: string) => void; onError: (e: unknown) => void;
}) {
  const [broker, setBroker] = useState<string>("ZERODHA");
  const [name, setName] = useState("");
  const [keysFor, setKeysFor] = useState<number | null>(null);
  const [renameFor, setRenameFor] = useState<number | null>(null);
  const [newName, setNewName] = useState("");
  const [apiKey, setApiKey] = useState("");
  const [apiSecret, setApiSecret] = useState("");
  const [mobile, setMobile] = useState("");
  const call = useMutation({
    mutationFn: ({ path, body }: { path: string; body: unknown; ok: string }) => postJson<unknown>(path, body),
    onSuccess: (_d, v) => { onDone(v.ok); setApiKey(""); setApiSecret(""); setMobile(""); setKeysFor(null); setRenameFor(null); },
    onError: (e) => { onError(e); setApiSecret(""); },
  });
  const editing = data.apps.find((a) => a.id === keysFor);
  const renaming = data.apps.find((a) => a.id === renameFor);
  return (
    <Panel title="Broker apps (API keys)">
      <p className="mb-3 text-xs text-muted">Create the app at your broker's developer site under your own login, register the
        redirect URL and static IP shown here, then paste its keys below. Keys go to the server's secret store and are never
        shown again (only their last 4 characters).</p>
      <Table rows={data.apps} empty="No broker app yet." columns={[
        { key: "n", label: "App", render: (a) => <span className="font-semibold">{a.name}</span> },
        { key: "b", label: "Broker", render: (a) => BROKER_NAMES[a.broker] },
        { key: "k", label: "Keys", render: (a) => a.keysSet ? <span>set {a.key_hint ?? ""} <span className="text-xs text-muted">
          {a.secret_set_by ? `by ${a.secret_set_by} ${when(a.secret_set_at)}` : ""}</span></span> : <span className="text-warn">not set</span> },
        { key: "c", label: "Last check", render: (a) => a.last_check_error ? <span className="text-down">{a.last_check_error}</span>
          : a.verified_at ? <span className="text-up">login worked {when(a.verified_at)}</span> : <span className="text-muted">not yet</span> },
        { key: "r", label: "Register at the broker", render: (a) => <span className="text-xs">
          {a.redirect_uri ? <>redirect <code>{a.redirect_uri}</code><br /></> : null}
          {a.ips ? <>IP <code>{a.ips}</code></> : null}
          {a.broker === "KOTAK_NEO" && a.settings.mobileNumber ? <>mobile {a.settings.mobileNumber}</> : null}</span> },
        { key: "u", label: "Used by", render: (a) => a.accounts.join(", ") || "–" },
        { key: "x", label: "", render: (a) => !data.canManage ? null : <span className="flex gap-1">
          {a.managedHere ? <>
            <button className={button} onClick={() => { setRenameFor(null); setKeysFor(keysFor === a.id ? null : a.id); }}>
              {a.keysSet ? "Replace keys" : "Set keys"}</button>
            <button className={button} onClick={() => { setKeysFor(null); setNewName(a.name); setRenameFor(renameFor === a.id ? null : a.id); }}>
              Rename</button>
            <button className={button} disabled={call.isPending || a.accounts.length > 0}
              title={a.accounts.length > 0 ? `Used by ${a.accounts.join(", ")}: link it to another app first` : undefined}
              onClick={() => window.confirm(`Delete ${a.name} (${BROKER_NAMES[a.broker]})? Its stored keys are removed too. `
                + "This cannot be undone.") && call.mutate({ path: `/api/execution/broker-apps/${a.id}/delete`, body: {},
                ok: `${a.name} deleted` })}>Delete</button>
          </> : <span className="self-center text-xs text-muted">set up on the server</span>}
          <button className={button} disabled={call.isPending} onClick={() => call.mutate({ path: `/api/execution/broker-apps/${a.id}/status`,
            body: { active: a.status !== "ACTIVE" }, ok: `${a.name} ${a.status === "ACTIVE" ? "disabled" : "enabled"}` })}>
            {a.status === "ACTIVE" ? "Disable" : "Enable"}</button></span> },
      ]} />
      {renaming && (
        <form className="mt-3 flex flex-wrap items-end gap-3 rounded border border-line p-3" autoComplete="off"
          onSubmit={(e) => { e.preventDefault(); call.mutate({ path: `/api/execution/broker-apps/${renaming.id}/name`,
            body: { name: newName.trim() }, ok: `${renaming.name} renamed to ${newName.trim()}` }); }}>
          <label className="flex flex-col gap-1 text-xs text-muted">New name for {renaming.name} (a label only, not sent to the broker)
            <input className={`${input} w-64`} value={newName} maxLength={40} onChange={(e) => setNewName(e.target.value)} /></label>
          <button className={primary} type="submit" disabled={call.isPending || newName.trim().length < 2
            || newName.trim() === renaming.name}>Save</button>
          <button className={button} type="button" onClick={() => setRenameFor(null)}>Cancel</button>
        </form>
      )}
      {editing && (
        <form className="mt-3 flex flex-wrap items-end gap-3 rounded border border-line p-3" autoComplete="off"
          onSubmit={(e) => { e.preventDefault(); call.mutate({ path: `/api/execution/broker-apps/${editing.id}/keys`,
            body: { apiKey, apiSecret: editing.broker === "KOTAK_NEO" ? null : apiSecret,
              mobileNumber: editing.broker === "KOTAK_NEO" ? mobile : null }, ok: `${editing.name}: keys stored` }); }}>
          <span className="w-full text-sm font-semibold">Keys for {editing.name} ({BROKER_NAMES[editing.broker]})</span>
          <label className="flex flex-col gap-1 text-xs text-muted">{editing.broker === "KOTAK_NEO" ? "Consumer key (NEO app → Trade API)" : "API key"}
            <input className={`${input} w-64`} type="password" autoComplete="new-password" value={apiKey}
              onChange={(e) => setApiKey(e.target.value)} /></label>
          {editing.broker !== "KOTAK_NEO" ? <label className="flex flex-col gap-1 text-xs text-muted">API secret
            <input className={`${input} w-64`} type="password" autoComplete="new-password" value={apiSecret}
              onChange={(e) => setApiSecret(e.target.value)} /></label>
            : <label className="flex flex-col gap-1 text-xs text-muted">Mobile number registered with Kotak
              <input className={`${input} w-40`} inputMode="tel" value={mobile} placeholder="98765 43210"
                onChange={(e) => setMobile(e.target.value)} /></label>}
          <button className={primary} type="submit" disabled={call.isPending || apiKey.trim().length < 6
            || (editing.broker === "KOTAK_NEO" ? mobile.replace(/\D/g, "").length < 10 : apiSecret.trim().length < 6)}>Store</button>
        </form>
      )}
      {data.canManage && (
        <div className="mt-4 flex flex-wrap items-end gap-3 border-t border-line pt-3">
          <label className="flex flex-col gap-1 text-xs text-muted">New app: broker
            <select className={input} value={broker} onChange={(e) => setBroker(e.target.value)}>
              {BROKERS.map((b) => <option key={b} value={b}>{BROKER_NAMES[b]}</option>)}
            </select></label>
          <label className="flex flex-col gap-1 text-xs text-muted">Name
            <input className={input} value={name} placeholder={`My ${BROKER_NAMES[broker]} app`} onChange={(e) => setName(e.target.value)} /></label>
          <button className={button} disabled={call.isPending || name.trim().length < 2}
            onClick={() => { call.mutate({ path: `/api/execution/workspaces/${tenant}/broker-apps`, body: { broker, name: name.trim() },
              ok: `${name.trim()} created: set its keys` }); setName(""); }}>Create app</button>
          {data.register[broker] && <span className="text-xs text-muted">
            {data.register[broker].redirectUrl ? <>register redirect <code>{data.register[broker].redirectUrl}</code>; </> : null}
            {data.register[broker].staticIps.length > 0 ? <>static IP <code>{data.register[broker].staticIps.join(", ")}</code></> : null}
          </span>}
        </div>
      )}
    </Panel>
  );
}

type Egress = {
  state: "NONE" | "REQUESTED" | "PROVISIONED" | "FAILED" | "RETIRED"; publicIp?: string | null; attempts?: number;
  error?: string | null; checkAt?: string | null; checkOk?: boolean | null; checkIp?: string | null;
  registeredAt?: string | null; registerAt?: string;
};

/**
 * The account's own static IP (18 Nov 2026, provisioned automatically): ask for one, see the IP to register at the
 * broker and whether calls really leave from it, and tick that it is registered (typing the IP). LIVE needs all three.
 */
function StaticIp({ id, name, canManage }: { id: number; name: string; canManage: boolean }) {
  const client = useQueryClient();
  const q = useQuery({ queryKey: ["egress", id], queryFn: () => get<Egress>(`/api/execution/accounts/${id}/egress`),
    refetchInterval: (query) => query.state.data?.state === "REQUESTED" ? 5000 : 30000 });
  const [typed, setTyped] = useState("");
  const [note, setNote] = useState<string | null>(null);
  const act = useMutation({
    mutationFn: ({ path, body }: { path: string; body: unknown }) => postJson<Egress>(path, body),
    onSuccess: (r) => { client.setQueryData(["egress", id], r); setTyped(""); setNote(null);
      client.invalidateQueries({ queryKey: ["ws-today"] }); },
    onError: (e) => setNote(e instanceof Error ? e.message : String(e)),
  });
  const e = q.data;
  if (!e) return null;
  const checked = e.checkOk === true;
  return (
    <div className="mt-2 flex flex-wrap items-center gap-2 border-t border-line pt-2 text-xs" data-testid={`static-ip-${id}`}>
      <span className="font-semibold text-text">Static IP</span>
      {(e.state === "NONE" || e.state === "RETIRED") && <>
        <span className="text-muted">none: brokers take LIVE orders only from an IP registered for the account</span>
        {canManage && <button className={button} disabled={act.isPending}
          onClick={() => act.mutate({ path: `/api/execution/accounts/${id}/egress`, body: {} })}>Get a static IP</button>}
      </>}
      {e.state === "REQUESTED" && <span className="text-muted">
        being set up{e.attempts ? ` (attempt ${e.attempts + 1}; last: ${e.error})` : ""}: usually a minute or two</span>}
      {e.state === "FAILED" && <>
        <span className="text-down">could not be set up: {e.error}</span>
        {canManage && <button className={button} disabled={act.isPending}
          onClick={() => act.mutate({ path: `/api/execution/accounts/${id}/egress`, body: {} })}>Try again</button>}
      </>}
      {e.state === "PROVISIONED" && <>
        <code className="rounded bg-panel-2 px-1.5 py-0.5 text-sm text-text">{e.publicIp}</code>
        <span className={checked ? "text-up" : "text-warn"}>
          {e.checkAt == null ? "checking that calls leave from it…" : checked ? `calls leave from it (checked ${when(e.checkAt)})`
            : `check failed: ${e.error ?? `seen from ${e.checkIp}`}`}</span>
        {e.registeredAt ? <>
          <span className="text-up">registered at the broker (your word, {when(e.registeredAt)})</span>
          {canManage && <button className={button} disabled={act.isPending}
            onClick={() => act.mutate({ path: `/api/execution/accounts/${id}/egress/registered`,
              body: { registered: false, confirm: null } })}>Not registered</button>}
        </> : <>
          <span className="w-full text-muted">Register <b>{e.publicIp}</b> as {name}'s primary static IP at the broker
            ({e.registerAt}), then type it here. Until then the account stays PAPER.</span>
          {canManage && <>
            <input className={`${input} w-36`} placeholder={e.publicIp ?? ""} value={typed} inputMode="decimal"
              onChange={(ev) => setTyped(ev.target.value.trim())} />
            <button className={button} disabled={act.isPending || typed !== e.publicIp}
              onClick={() => act.mutate({ path: `/api/execution/accounts/${id}/egress/registered`,
                body: { registered: true, confirm: typed } })}>I registered it</button>
          </>}
        </>}
      </>}
      {note && <span className="w-full text-down">{note}</span>}
    </div>
  );
}

type CanaryContract = { instrumentKey: string; symbol: string; expiry: string; lotSize: number; phrase: string };
type CanaryStep = { n: number; step: string; ok: boolean; millis: number; status: string | null; rawStatus: string | null;
  detail: string | null };
type CanaryRun = { runId: string; status: "RUNNING" | "DONE" | "UNKNOWN"; result?: string; message?: string;
  connection?: string | null; steps?: CanaryStep[]; bid?: number | null; ask?: number | null; buyPrice?: number | null;
  modifiedPrice?: number | null; funds?: number | null; leftover?: boolean };
const errorText = (e: unknown) => e instanceof Error ? e.message : String(e);

/**
 * The morning canary (18 Nov 2026, Kotak step 3): the platform admin proves an account's real order path with one lot
 * bought at half the bid (it never fills), read back by its tag, modified and cancelled. Only on the admin's typed
 * phrase, 09:20-15:00 IST on a trading day; the server checks everything again. Nothing here runs by itself.
 */
function Canary({ id, name }: { id: number; name: string }) {
  const [open, setOpen] = useState(false);
  const [index, setIndex] = useState("NIFTY");
  const [strike, setStrike] = useState("");
  const [side, setSide] = useState<"CE" | "PE">("CE");
  const [contract, setContract] = useState<CanaryContract | null>(null);
  const [typed, setTyped] = useState("");
  const [runId, setRunId] = useState<string | null>(null);
  const [note, setNote] = useState<string | null>(null);
  const find = useMutation({
    mutationFn: () => get<CanaryContract>(`/api/execution/accounts/${id}/canary/contract?index=${index}`
      + `&strike=${encodeURIComponent(strike.trim())}&side=${side}`),
    onSuccess: (c) => { setContract(c); setTyped(""); setNote(null); },
    onError: (e) => { setContract(null); setNote(errorText(e)); },
  });
  const start = useMutation({
    mutationFn: () => postJson<CanaryRun>(`/api/execution/accounts/${id}/canary`,
      { instrumentKey: contract?.instrumentKey, confirm: typed }),
    onSuccess: (r) => { setRunId(r.runId); setTyped(""); setNote(null); },
    onError: (e) => setNote(errorText(e)),
  });
  const run = useQuery({
    queryKey: ["canary", id, runId], enabled: runId != null,
    queryFn: () => get<CanaryRun>(`/api/execution/accounts/${id}/canary/${runId}`),
    refetchInterval: (q) => q.state.data == null || q.state.data.status === "RUNNING" ? 1500 : false,
  });
  const r = run.data;
  const running = runId != null && (r == null || r.status === "RUNNING");
  if (!open) {
    return (
      <div className="mt-2 flex flex-wrap items-center gap-2 border-t border-line pt-2 text-xs">
        <span className="text-muted">Admin: canary — one real order that never fills, to prove {name}'s order path</span>
        <button className={button} onClick={() => setOpen(true)}>Open</button>
      </div>
    );
  }
  return (
    <div className="mt-2 flex flex-col gap-2 border-t border-line pt-2 text-xs" data-testid={`canary-${id}`}>
      <span className="text-muted"><b className="text-text">Canary</b> (admin): buys one lot at half the bid on {name}'s
        real broker, reads it back by its tag, modifies it, cancels it. It never fills; new entries on the account are held
        while it runs. Trading days 09:20–15:00 IST, after today's broker login.</span>
      <div className="flex flex-wrap items-center gap-2">
        <select className={input} value={index} disabled={running} onChange={(e) => { setIndex(e.target.value); setContract(null); }}>
          {["NIFTY", "SENSEX", "BANKNIFTY"].map((x) => <option key={x}>{x}</option>)}
        </select>
        <input className={`${input} w-24`} placeholder="strike" inputMode="numeric" value={strike} disabled={running}
          onChange={(e) => { setStrike(e.target.value.replace(/[^0-9.]/g, "")); setContract(null); }} />
        <select className={input} value={side} disabled={running}
          onChange={(e) => { setSide(e.target.value as "CE" | "PE"); setContract(null); }}>
          <option>CE</option><option>PE</option>
        </select>
        <button className={button} disabled={running || find.isPending || !strike} onClick={() => find.mutate()}>Find</button>
        <span className="text-muted">a liquid near-the-money option: its bid must be well above 0.05</span>
      </div>
      {contract && !running && (
        <div className="flex flex-wrap items-center gap-2">
          <span>{contract.symbol} · lot {contract.lotSize} · <code>{contract.instrumentKey}</code></span>
          <input className={`${input} min-w-[22rem] flex-1`} placeholder={contract.phrase} value={typed}
            onChange={(e) => setTyped(e.target.value)} />
          <button className={primary} disabled={start.isPending || typed !== contract.phrase}
            onClick={() => start.mutate()}>Run the canary</button>
          <span className="w-full text-muted">type <code>{contract.phrase}</code> exactly: it sends a real order</span>
        </div>
      )}
      {runId && (
        <div className="rounded border border-line p-2">
          <div className="mb-1 flex flex-wrap gap-2">
            <b className={r?.result === "PASS" ? "text-up" : r?.status === "DONE" || r?.status === "UNKNOWN" ? "text-down"
              : "text-text"}>{r == null || r.status === "RUNNING" ? "running…" : r.result ?? r.status}</b>
            {r?.connection && <span className="text-muted">{r.connection}</span>}
          </div>
          {r?.message && <p className="mb-1">{r.message}</p>}
          <ol className="list-decimal pl-5">
            {(r?.steps ?? []).map((st) => (
              <li key={`${st.n}-${st.step}`} className={st.ok ? "" : "text-down"}>
                {st.step} {st.ok ? "ok" : "FAILED"} ({st.millis} ms){st.rawStatus ? ` · broker: ${st.rawStatus}` : ""}
                {st.detail ? ` · ${st.detail}` : ""}
              </li>
            ))}
          </ol>
          {r?.status !== "RUNNING" && r != null && <button className={`${button} mt-1`}
            onClick={() => { setRunId(null); setContract(null); }}>Done</button>}
        </div>
      )}
      {note && <span className="text-down">{note}</span>}
    </div>
  );
}

