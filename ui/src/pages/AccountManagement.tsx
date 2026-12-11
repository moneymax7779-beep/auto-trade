import { INDICES, IndexPicker } from "../components/IndexPicker";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useEffect, useMemo, useRef, useState } from "react";
import {
  get, postJson, type AccountDetails, type CredentialProfile, type ExecMe, type ExecPosition, type LedgerRow,
  type GlobalLiveStrategies, type LiveStrategyChoice, type Status,
} from "../api";
import { ErrorNote, Loading, Panel, Table } from "../components/ui";
import { useNavigate } from "react-router";
import { useWorkspace } from "../workspace";

// Account management (user, 24 Oct 2026): add a follower account and change its capital, loss limit, mode and
// strategies; its Kite login, today's positions and its daily P&L. Every change goes through the execution workers'
// API (OWNER / ADMIN only, audited). LIVE is never switched here.

const rupees = (v: number | null | undefined) => v == null ? "–" : `₹${Math.round(v).toLocaleString("en-IN")}`;
const input = "rounded border border-line bg-bg px-2 py-1 text-sm";
const button = "rounded border border-line px-3 py-1 text-sm hover:bg-panel-2 disabled:opacity-40";
const primary = "rounded bg-accent px-3 py-1 text-sm font-semibold text-white disabled:opacity-40";

/** Strategy ids a follower can take: the live set (trading-core) plus what the copy group published or has subscribed. */
function useStrategyIds() {
  // the owner's live set (an operator API: a family member gets 403 and sees the published ids only)
  const live = useQuery({ queryKey: ["strategies-live"], retry: false,
    queryFn: () => get<{ live: { strategy: string; version: string }[] }>("/api/strategies") });
  const published = useQuery({ queryKey: ["exec-strategy-ids"], queryFn: () => get<string[]>("/api/execution/strategy-ids") });
  // the owner's switches (owner-only API): an OFF strategy is not offered (user 11 Nov 2026); the published ids already
  // leave OFF ones out, the trading-core live set does not
  const switches = useQuery({ queryKey: ["live-strategies-global"], retry: false,
    queryFn: () => get<GlobalLiveStrategies>("/api/execution/live-strategies") });
  return useMemo(() => {
    const off = new Set(switches.data?.off ?? []);
    const versions = new Map<string, string>();
    (live.data?.live ?? []).forEach((s) => versions.set(s.strategy, s.version));
    const ids = new Set<string>([...versions.keys(), ...(published.data ?? [])]);
    return [...ids].filter((id) => !off.has(id)).sort().map((id) => ({ id, version: versions.get(id) }));
  }, [live.data, published.data, switches.data]);
}

function StrategyPicker({ value, onChange }: { value: string[]; onChange: (v: string[]) => void }) {
  const ids = useStrategyIds();
  return (
    <div className="flex flex-wrap gap-x-4 gap-y-1">
      {ids.length === 0 && <span className="text-xs text-muted">no strategies known yet</span>}
      {ids.map((s) => (
        <label key={s.id} className="flex items-center gap-1.5 text-sm">
          <input type="checkbox" checked={value.includes(s.id)}
            onChange={(e) => onChange(e.target.checked ? [...value, s.id] : value.filter((v) => v !== s.id))} />
          {s.id}{s.version && <span className="text-xs text-muted">({s.version}, live)</span>}
        </label>
      ))}
    </div>
  );
}

function Field({ label, hint, children }: { label: string; hint?: string; children: React.ReactNode }) {
  return (
    <label className="flex flex-col gap-1 text-xs text-muted">
      <span>{label}</span>
      {children}
      {hint && <span className="text-[11px]">{hint}</span>}
    </label>
  );
}

const amount = (s: string) => {
  const n = Number(s.replace(/[,₹\s]/g, ""));
  return s.trim() === "" || !Number.isFinite(n) ? null : n;
};

export function AddAccountPanel({ tenants, members = [], onDone, openRequest = 0 }: {
  /** The caller's own workspaces it manages (not a member's daily-switch one): an account is created here. */
  tenants: ExecMe["tenants"];
  /** Members' daily-switch workspaces the caller sees: their broker is added on their Brokers page, not here. */
  members?: ExecMe["tenants"];
  onDone: (text: string, ok: boolean) => void;
  /** Bumped by the page's "+ Add account" button: opens the form (once per bump). */
  openRequest?: number;
}) {
  const navigate = useNavigate();
  const { current, select } = useWorkspace();
  const client = useQueryClient();
  const profiles = useQuery({ queryKey: ["exec-profiles"],
    queryFn: () => get<CredentialProfile[]>("/api/execution/credential-profiles") });
  const [open, setOpen] = useState(false);
  const [name, setName] = useState("");
  const [broker, setBroker] = useState<"ZERODHA" | "PAPER">("ZERODHA");
  const [clientId, setClientId] = useState("");
  const [profile, setProfile] = useState("");
  const [allocation, setAllocation] = useState("");
  const [equityMode, setEquityMode] = useState("FIXED");
  const [loss, setLoss] = useState("");
  const [strategies, setStrategies] = useState<string[]>([]);
  const [enabled, setEnabled] = useState(true);
  // account-management review 19 Nov 2026: an account meant for a member went into the admin's workspace while the
  // header showed the member's; the header's workspace is the default, and a member's opens their Brokers page
  const defaultTenant = (): number | "" =>
    current && members.some((m) => m.id === current.id) ? current.id : tenants.length === 1 ? tenants[0].id : "";
  const [tenantId, setTenantId] = useState<number | "">(defaultTenant);
  // review 2 Dec 2026: a request opens a closed form; an open one (a workspace already picked, fields filled) stays as it is
  const opened = useRef(open);
  opened.current = open;
  useEffect(() => {
    if (openRequest > 0 && !opened.current) { setTenantId(defaultTenant()); setOpen(true); }
  }, [openRequest]);
  const member = members.find((m) => m.id === tenantId);
  const zerodhaProfiles = (profiles.data ?? []).filter((p) => p.broker_type === "ZERODHA" && p.status === "ACTIVE"
    && (tenantId === "" || p.tenant_id === tenantId));
  useEffect(() => {
    if (zerodhaProfiles.length === 1 && profile !== zerodhaProfiles[0].name) setProfile(zerodhaProfiles[0].name);
    else if (profile !== "" && !zerodhaProfiles.some((p) => p.name === profile)) setProfile("");
  }, [zerodhaProfiles, profile]);

  const create = useMutation({
    mutationFn: () => postJson<{ id: number; name: string }>("/api/execution/accounts", {
      name: name.trim(), broker, mode: broker === "PAPER" ? "PAPER" : "DRY_RUN",
      clientId: broker === "ZERODHA" ? clientId.trim() : null, credentialProfile: broker === "ZERODHA" ? profile || null : null,
      allocation: amount(allocation), equityMode, dailyLossLimit: amount(loss), strategies, enabled,
      tenantId: tenantId === "" ? null : tenantId,
    }),
    onSuccess: (r) => {
      onDone(`${r.name} created (${broker === "PAPER" ? "PAPER" : "DRY_RUN"})`, true);
      setOpen(false); setName(""); setClientId(""); setAllocation(""); setLoss(""); setStrategies([]);
      ["exec-accounts", "exec-members", "exec-audit"].forEach((k) => client.invalidateQueries({ queryKey: [k] }));
    },
    onError: (e) => onDone(e instanceof Error ? e.message : String(e), false),
  });
  const alloc = amount(allocation);
  const lossValue = amount(loss);
  const ready = tenantId !== "" && name.trim().length >= 2 && alloc != null && alloc > 0 && (broker === "PAPER" || clientId.trim().length >= 6)
    && (lossValue == null || (lossValue > 0 && alloc != null && lossValue <= alloc));

  return (
    <Panel title="Add account" right={<button className={button} onClick={() => {
      if (!open) setTenantId(defaultTenant());            // the header's workspace as it is now, not at page load
      setOpen(!open);
    }}>{open ? "Close" : "Add account…"}</button>}>
      {!open ? (
        <p className="text-sm text-muted">A follower account takes the chosen strategies' signals from the live PAPER set and
          trades them with its own allocation. New broker accounts start in DRY_RUN (orders go to a local simulator); LIVE is a
          separate, confirmed step on the account (Manage). You choose whose account it is first: one of your own
          workspaces, or a family member's, which opens their Brokers page (their broker belongs in their workspace).</p>
      ) : (
        <div className="space-y-3">
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4">
            <Field label="Whose account" hint="family members trade their own money">
              <select className={input} value={tenantId}
                onChange={(e) => setTenantId(e.target.value === "" ? "" : Number(e.target.value))}>
                {tenants.length !== 1 && <option value="">choose…</option>}
                {tenants.map((t) => <option key={t.id} value={t.id}>{t.name} (yours)</option>)}
                {members.map((t) => <option key={t.id} value={t.id}>{t.name} (member: their Brokers page)</option>)}
              </select>
            </Field>
            {!member && <>
            <Field label="Account name"><input className={input} value={name} placeholder="e.g. ZERODHA-2"
              onChange={(e) => setName(e.target.value)} /></Field>
            <Field label="Broker">
              <select className={input} value={broker} onChange={(e) => setBroker(e.target.value as "ZERODHA" | "PAPER")}>
                <option value="ZERODHA">Zerodha (DRY_RUN)</option>
                <option value="PAPER">Paper (simulated fills)</option>
              </select>
            </Field>
            {broker === "ZERODHA" && <>
              <Field label="Zerodha client id" hint="the daily Kite login must come from it">
                <input className={input} value={clientId} placeholder="AB1234"
                  onChange={(e) => setClientId(e.target.value.toUpperCase())} /></Field>
              <Field label="Kite app" hint={zerodhaProfiles.length === 0 ? "no Kite app for this person yet: PAPER until "
                + "their own broker connection is set up" : undefined}>
                <select className={input} value={profile} onChange={(e) => setProfile(e.target.value)}>
                  {zerodhaProfiles.length !== 1 && <option value="">choose…</option>}
                  {zerodhaProfiles.map((p) => <option key={p.id} value={p.name}>{p.name}</option>)}
                </select>
              </Field>
            </>}
            <Field label="Allocation (₹)" hint="the most it ever uses, whatever the broker holds">
              <input className={input} value={allocation} placeholder="200000" inputMode="numeric"
                onChange={(e) => setAllocation(e.target.value)} /></Field>
            <Field label="Equity">
              <select className={input} value={equityMode} onChange={(e) => setEquityMode(e.target.value)}>
                <option value="FIXED">Fixed (the allocation)</option>
                <option value="COMPOUNDING">Compounding (adds realised P&amp;L)</option>
              </select>
            </Field>
            <Field label="Daily loss limit (₹)" hint="new entries stop once reached; raising it later the same day reopens them; blank = risk file %">
              <input className={input} value={loss} placeholder="20000" inputMode="numeric"
                onChange={(e) => setLoss(e.target.value)} /></Field>
            <Field label="Enabled">
              <label className="flex items-center gap-1.5 text-sm text-text">
                <input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} /> follow signals
              </label>
            </Field>
            </>}
          </div>
          {member ? (
            <div className="rounded border border-accent/40 bg-accent/5 p-3 text-sm">
              <p><b>{member.name}</b> is a family member's workspace: their broker is added on their Brokers page, which also
                makes its paper twin and its daily PAPER/LIVE switch (an account made here would be yours, not theirs).
                {!member.manages && " You are SUPPORT there: they add it themselves, or grant you access on their Settings page first."}</p>
              <button className={`${primary} mt-2`} onClick={() => { select(member.id); navigate("/brokers"); }}>
                Open {member.name}'s Brokers page</button>
            </div>
          ) : <>
          <Field label="Strategies"><StrategyPicker value={strategies} onChange={setStrategies} /></Field>
          <div className="flex items-center gap-2">
            <button className={primary} disabled={!ready || create.isPending} onClick={() => create.mutate()}>
              {create.isPending ? "Creating…" : "Create account"}</button>
            {lossValue != null && alloc != null && lossValue > alloc &&
              <span className="text-xs text-down">the loss limit cannot exceed the allocation</span>}
          </div>
          </>}
        </div>
      )}
    </Panel>
  );
}

export function AccountDetailPanel({ accountId, canManage, canAct, onClose, onDone, dailySwitch = false, onDirtyChange }: {
  accountId: number;
  /** A member's workspace (trader workspaces): PAPER/LIVE is the day's switch, not a mode of the account; no Kite button here. */
  dailySwitch?: boolean;
  /** OWNER / ADMIN of the account's tenant: may change its settings; anyone else sees them read-only. */
  canManage: boolean;
  /** May act on it (OWNER, ADMIN, TRADER): the broker login. */
  canAct: boolean;
  onClose: () => void;
  onDone: (text: string, ok: boolean) => void;
  /** Whether the settings form holds changes not saved yet (the Accounts drawer asks before it throws them away). */
  onDirtyChange?: (dirty: boolean) => void;
}) {
  const client = useQueryClient();
  const details = useQuery({ queryKey: ["exec-details", accountId], refetchInterval: 10000,
    queryFn: () => get<AccountDetails>(`/api/execution/accounts/${accountId}/details`) });
  const [day, setDay] = useState("");
  const positions = useQuery({ queryKey: ["exec-positions", accountId, day], refetchInterval: 10000,
    queryFn: () => get<ExecPosition[]>(`/api/execution/accounts/${accountId}/positions${day ? `?day=${day}` : ""}`) });
  const ledger = useQuery({ queryKey: ["exec-ledger", accountId], refetchInterval: 30000,
    queryFn: () => get<LedgerRow[]>(`/api/execution/accounts/${accountId}/ledger?days=60`) });

  const d = details.data;
  // V49 (review 19 Nov 2026): a mirror account's open positions are the running session's (the engine writes a position
  // when it closes), read from /api/status as the chart reads them; shown with today's positions and in the Today line
  const mirrorStatus = useQuery({ queryKey: ["status"], enabled: !!d?.mirrorOf, refetchInterval: 5000,
    queryFn: () => get<Status>("/api/status") });
  const istToday = new Date(Date.now() + 330 * 60_000).toISOString().slice(0, 10);
  const ms = mirrorStatus.data;
  const mirrorOpen: ExecPosition[] = d?.mirrorOf && ms?.status === "RUNNING" && ms.date === istToday
    && (ms.account == null || ms.account === d.mirrorOf)
    ? (ms.openPositions ?? []).filter((p) => p.quantity > 0).map((p, i) => ({
      id: -(i + 1), strategy_id: p.strategy ?? "", underlying: p.underlying, option_side: p.side, symbol: p.symbol,
      quantity_open: p.quantity, average_entry: p.averageCost, opened: (p.opened ?? "").slice(-8), closed: null,
      exit_reason: null, realised_gross: null, charges: null, status: "OPEN" }))
    : [];
  type Form = { allocation: string; equityMode: string; loss: string; mode: string; enabled: boolean;
    clientId: string; strategies: string[]; size: number; indices: string[]; hand: boolean };
  const [form, setForm] = useState<Form | null>(null);
  // what the form was filled with: "unsaved changes" are the user's edits against it, not the account changing on the
  // server underneath (a LIVE switch, another admin's save) while the drawer is open (review 2 Dec 2026)
  const [base, setBase] = useState<Form | null>(null);
  useEffect(() => {
    if (d && form == null) {
      const filledIn: Form = { allocation: String(d.allocatedCapital), equityMode: d.equityMode, loss: d.dailyLossLimit == null ? "" : String(d.dailyLossLimit),
        mode: d.mode, enabled: d.enabled, clientId: d.clientId ?? "", size: d.sizeStepPct,
        strategies: d.strategies.filter((s) => s.enabled).map((s) => s.strategy_id),
        indices: d.underlyings ?? INDICES, hand: d.manageHandPositions ?? false };
      setForm(filledIn);
      setBase(filledIn);
    }
  }, [d, form]);

  // what the form changes against the saved account: the save's body, and "unsaved changes" while it is not empty
  const changes = (): Record<string, unknown> => {
      if (!d || !form) return {};
      const body: Record<string, unknown> = {};
      const alloc = amount(form.allocation);
      if (alloc != null && alloc !== d.allocatedCapital) body.allocation = alloc;
      if (form.equityMode !== d.equityMode) body.equityMode = form.equityMode;
      const loss = amount(form.loss);
      if (form.loss.trim() === "" && d.dailyLossLimit != null) body.clearDailyLossLimit = true;
      else if (loss != null && loss !== d.dailyLossLimit) body.dailyLossLimit = loss;
      if (form.mode !== d.mode) body.mode = form.mode;
      if (form.enabled !== d.enabled) body.enabled = form.enabled;
      if (form.size !== d.sizeStepPct) body.sizeStepPct = form.size;
      if (form.hand !== (d.manageHandPositions ?? false)) body.manageHandPositions = form.hand;
      if (!dailySwitch && d.broker === "ZERODHA" && form.clientId.trim() !== (d.clientId ?? "")) body.clientId = form.clientId.trim();
      const before = d.strategies.filter((s) => s.enabled).map((s) => s.strategy_id).sort().join(",");
      if ([...form.strategies].sort().join(",") !== before) body.strategies = form.strategies;
      if ([...form.indices].sort().join(",") !== [...(d.underlyings ?? INDICES)].sort().join(",")) body.underlyings = form.indices;
      return body;
  };
  // only someone who may change it has a form to lose; any edit counts, typed text that is not an amount yet included
  const dirty = canManage && form != null && base != null && JSON.stringify(form) !== JSON.stringify(base);
  useEffect(() => { onDirtyChange?.(dirty); }, [dirty, onDirtyChange]);
  useEffect(() => () => onDirtyChange?.(false), [onDirtyChange]);
  const save = useMutation({
    mutationFn: () => {
      if (!d || !form) throw new Error("not loaded");
      const body = changes();
      if (Object.keys(body).length === 0) throw new Error("nothing changed");
      return postJson<AccountDetails>(`/api/execution/accounts/${accountId}/settings`, body);
    },
    onSuccess: (r) => {
      onDone(`${r.name}: settings saved`, true);
      // the saved account is the form's new start at once (review 2 Dec 2026: the form refilled from the cached details,
      // showed the old values and called them unsaved, so a second Save would have put them back)
      client.setQueryData(["exec-details", accountId], r);
      setForm(null);
      ["exec-details", "exec-accounts", "exec-members", "exec-audit"].forEach((k) => client.invalidateQueries({ queryKey: [k] }));
    },
    onError: (e) => onDone(e instanceof Error ? e.message : String(e), false),
  });

  if (details.isLoading || !form) return <Panel title="Account"><Loading what="account" /></Panel>;
  if (details.error) return <Panel title="Account"><ErrorNote error={details.error} /></Panel>;
  const a = d!;
  const ledgerRows = ledger.data ?? [];
  const totalNet = ledgerRows.reduce((sum, r) => sum + r.net, 0);
  const startEquity = ledgerRows.length ? ledgerRows[ledgerRows.length - 1].openingEquity : null;
  const lastEquity = ledgerRows.length ? ledgerRows[0].closingEquity : null;
  const kite = a.broker === "ZERODHA";
  const sessionActive = a.session?.status === "ACTIVE";

  return (
    <Panel title={<span>Account <span className="font-semibold">{a.name}</span></span>}
      right={<button className={button} onClick={onClose}>Close</button>}>
      <div className="space-y-4">
        <div className="flex flex-wrap items-center gap-x-6 gap-y-2 text-sm">
          <span><span className="text-muted">Broker </span>{a.broker}{a.clientId ? ` · ${a.clientId}` : ""}
            {a.credentialProfile ? <span className="text-muted"> · app {a.credentialProfile}</span> : null}</span>
          <span><span className="text-muted">Today </span>{a.today.open + mirrorOpen.length} open · {a.today.closed} closed ·{" "}
            <span className={Number(a.today.net) >= 0 ? "text-up" : "text-down"}>{rupees(Number(a.today.net))}</span></span>
          {kite && <span><span className="text-muted">Kite session </span>
            <span className={sessionActive ? "text-up" : "text-down"}>{sessionActive ? `active until ${a.session!.expires}` : "not logged in"}</span>
          </span>}
          {kite && canAct && !dailySwitch && <a className={primary} href={`/api/execution/accounts/${a.id}/kite/login`} target="_blank" rel="noreferrer">
            {sessionActive ? "Log in to Kite again" : "Log in to Kite"}</a>}
        </div>

        {a.mirrorOf && (
          <div className="rounded border border-line bg-panel-2 p-3 text-sm">
            <b>Mirrors {a.mirrorOf}.</b> The positions, P&amp;L and ledger below are {a.mirrorOf}'s trades, the same as{" "}
            {a.mirrorOf}. This account takes no trades of its own, so the allocation, loss limit and strategies in its
            settings are not used while it mirrors.
          </div>
        )}
        {!canManage ? (
          <div className="rounded border border-line p-3 text-sm">
            <div className="mb-2 text-xs font-semibold uppercase tracking-wide text-muted">Settings</div>
            <div className="flex flex-wrap gap-x-6 gap-y-1">
              <span><span className="text-muted">Allocation </span>{rupees(a.allocatedCapital)}</span>
              <span><span className="text-muted">Equity </span>{a.equityMode}</span>
              <span><span className="text-muted">Daily loss limit </span>{a.dailyLossLimit == null ? "risk file %" : rupees(a.dailyLossLimit)}</span>
              <span><span className="text-muted">Mode </span>{a.mode}</span>
              <span><span className="text-muted">Size </span>{sizeLabel(a.sizeStepPct)}</span>
              <span><span className="text-muted">Following </span>
                {a.mirrorOf ? `${a.mirrorOf}'s trades (mirror)`
                  : a.strategies.filter((s) => s.enabled).map((s) => s.strategy_id).join(", ") || "nothing"}</span>
            </div>
            <p className="mt-2 text-xs text-muted">Only the account's owner or the admin changes these.</p>
          </div>
        ) : (
        <div className="rounded border border-line p-3">
          <div className="mb-2 text-xs font-semibold uppercase tracking-wide text-muted">Settings</div>
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-4">
            <Field label="Allocation (₹)"><input className={input} value={form.allocation} inputMode="numeric"
              onChange={(e) => setForm({ ...form, allocation: e.target.value })} /></Field>
            <Field label="Equity">
              <select className={input} value={form.equityMode} onChange={(e) => setForm({ ...form, equityMode: e.target.value })}>
                <option value="FIXED">Fixed</option><option value="COMPOUNDING">Compounding</option>
              </select>
            </Field>
            <Field label="Daily loss limit (₹)" hint="blank = the risk file's %">
              <input className={input} value={form.loss} inputMode="numeric"
                onChange={(e) => setForm({ ...form, loss: e.target.value })} /></Field>
            {!dailySwitch && <Field label="Mode" hint="LIVE is a separate step">
              <select className={input} value={form.mode} onChange={(e) => setForm({ ...form, mode: e.target.value })}
                disabled={a.broker === "PAPER" || a.mode === "LIVE"}>
                {a.broker !== "PAPER" && <option value="DRY_RUN">DRY_RUN (broker simulator)</option>}
                <option value="PAPER">PAPER (simulated fills)</option>
                {a.mode === "LIVE" && <option value="LIVE">LIVE</option>}
              </select>
            </Field>}
            {kite && !dailySwitch && <Field label="Zerodha client id"><input className={input} value={form.clientId}
              onChange={(e) => setForm({ ...form, clientId: e.target.value.toUpperCase() })} /></Field>}
            {a.broker !== "PAPER" && <Field label="Size per entry" hint={form.size > 0 && a.mode === "LIVE"
                ? "LIVE: lots from the allocation, real money" : "full: lots from the allocation"}>
              <select className={input} value={form.size} onChange={(e) => setForm({ ...form, size: Number(e.target.value) })}>
                <option value={0}>{sizeLabel(0)}</option>
                <option value={100}>{sizeLabel(100)}</option>
                {a.sizeStepPct !== 0 && a.sizeStepPct !== 100 && <option value={a.sizeStepPct}>{sizeLabel(a.sizeStepPct)}</option>}
              </select>
            </Field>}
            <Field label="Enabled">
              <label className="flex items-center gap-1.5 text-sm text-text">
                <input type="checkbox" checked={form.enabled} onChange={(e) => setForm({ ...form, enabled: e.target.checked })} />
                follow signals</label>
            </Field>
            {a.broker !== "PAPER" && <Field label="Hand trades" hint="buys made in the broker's app">
              <label className="flex items-center gap-1.5 text-sm text-text"
                title="On: a long option bought by hand in the broker's app is adopted after two checks: it gets the account's broker stop and is sold by flatten, flatten-all, the daily loss stop and the end-of-day square-off. Entries still stop until the kill switch is released.">
                <input type="checkbox" checked={form.hand} onChange={(e) => setForm({ ...form, hand: e.target.checked })} />
                manage them (stop + exits)</label>
            </Field>}
          </div>
          <div className="mt-3"><Field label="Indices it trades">
            <IndexPicker value={form.indices} traded={d?.setIndices ?? []} onChange={(v) => setForm({ ...form, indices: v })} />
          </Field></div>
          <div className="mt-3"><Field label="Strategies">
            <StrategyPicker value={form.strategies} onChange={(v) => setForm({ ...form, strategies: v })} /></Field></div>
          <div className="mt-3 flex flex-wrap items-center gap-2">
            <button className={primary} disabled={save.isPending} onClick={() => save.mutate()}>
              {save.isPending ? "Saving…" : "Save settings"}</button>
            <button className={button} onClick={() => setForm(null)}>Reset</button>
            <span className="text-xs text-muted">Applies from the account's next turn (about a second); sizing uses the new
              allocation for new entries only.</span>
          </div>
        </div>
        )}

        {kite && canManage && !dailySwitch && <LiveSwitch account={a} onDone={onDone} />}
        {a.broker === "PAPER" && canManage && <MirrorControl account={a} onDone={onDone} />}
        {a.broker !== "PAPER" && <LiveStrategiesPicker accountId={a.id} onDone={onDone} />}

        <div>
          <div className="mb-2 flex items-center gap-2">
            <span className="text-xs font-semibold uppercase tracking-wide text-muted">Positions</span>
            <input type="date" className={input} value={day} onChange={(e) => setDay(e.target.value)} />
            {day && <button className="text-xs text-muted" onClick={() => setDay("")}>today</button>}
          </div>
          {positions.error ? <ErrorNote error={positions.error} /> : (
            <Table rows={[...(positions.data ?? []), ...(day === "" || day === istToday ? mirrorOpen : [])]}
              empty="No positions that day." columns={[
              { key: "s", label: "Strategy", render: (p) => p.strategy_id },
              { key: "c", label: "Contract", render: (p) => <span className="num">{p.symbol}</span> },
              { key: "o", label: "Opened", render: (p) => <span className="num text-xs">{p.opened}</span> },
              { key: "x", label: "Closed", render: (p) => <span className="num text-xs">{p.closed ?? "–"}</span> },
              { key: "e", label: "Entry", align: "right", render: (p) => <span className="num">{p.average_entry.toFixed(2)}</span> },
              { key: "q", label: "Open qty", align: "right", render: (p) => <span className="num">{p.quantity_open}</span> },
              { key: "r", label: "Exit", render: (p) => <span className="text-xs">{p.exit_reason ?? p.status}</span> },
              { key: "n", label: "Net", align: "right", render: (p) => p.realised_gross == null ? "–" : (
                <span className={`num ${p.realised_gross - (p.charges ?? 0) >= 0 ? "text-up" : "text-down"}`}>
                  {rupees(p.realised_gross - (p.charges ?? 0))}</span>) },
            ]} />
          )}
        </div>

        <div>
          <div className="mb-2 text-xs font-semibold uppercase tracking-wide text-muted">
            Ledger · {ledgerRows.length} days · net <span className={totalNet >= 0 ? "text-up" : "text-down"}>{rupees(totalNet)}</span>
            {startEquity != null && lastEquity != null && <> · equity {rupees(startEquity)} → {rupees(lastEquity)}</>}
            <span className="ml-2 font-normal normal-case">(click a day for its positions)</span>
          </div>
          {ledger.error ? <ErrorNote error={ledger.error} /> : (
            <Table rows={ledgerRows} empty="No trades yet." rowStyle={(r) => r.day === day ? { background: "var(--color-panel-2)" } : undefined}
              columns={[
              { key: "d", label: "Day", render: (r) => <button className="num underline decoration-dotted" onClick={() => setDay(r.day)}>{r.day}</button> },
              { key: "o", label: "Opening", align: "right", render: (r) => <span className="num">{rupees(r.openingEquity)}</span> },
              { key: "t", label: "Trades", align: "right", render: (r) => <span className="num">{r.trades}{r.open ? ` + ${r.open} open` : ""}</span> },
              { key: "w", label: "Won", align: "right", render: (r) => <span className="num">{r.wins}</span> },
              { key: "g", label: "Gross", align: "right", render: (r) => <span className="num">{rupees(r.gross)}</span> },
              { key: "c", label: "Charges", align: "right", render: (r) => <span className="num">{rupees(r.charges)}</span> },
              { key: "n", label: "Net", align: "right", render: (r) => (
                <span className={`num ${r.net >= 0 ? "text-up" : "text-down"}`}>{rupees(r.net)}</span>) },
              { key: "e", label: "Closing", align: "right", render: (r) => <span className="num">{rupees(r.closingEquity)}</span> },
              { key: "b", label: "Broker", align: "right", render: (r) => r.brokerNet == null ? <span className="text-muted">–</span>
                  : <span className={`num ${Math.abs(r.difference ?? 0) >= 1 ? "text-down" : ""}`}>{rupees(r.brokerNet)}
                    {Math.abs(r.difference ?? 0) >= 1 ? ` (diff ${rupees(r.difference)})` : ""}</span> },
            ]} />
          )}
        </div>
      </div>
    </Panel>
  );
}

/**
 * The account owner's LIVE switch (the Kite pilot, user 2 Nov 2026): real orders at Zerodha. The server checks every
 * condition again (risk file with live limits, one lot an entry unless the file sizes LIVE from the allocation (v11),
 * today's Kite session, no open position); typing the
 * account's name confirms. Back to DRY_RUN only with no position open.
 */
/**
 * The account's LIVE strategies (user, 9 Nov 2026: "As the owner I should be able to select or deselect"; 11 Nov 2026:
 * "if I Off the strategy shouldn't appear in Follower accounts/Demo accounts, also if choose PAPER ... shouldn't make it
 * LIVE, only if choose LIVE - Follower/Demo accounts should switch from PAPER/LIVE"). Whoever manages the account switches
 * each of the platform owner's LIVE strategies between Paper and Live for it; the owner's Paper ones are listed as paper
 * only; OFF ones are not shown. Stored per account, audited; exits of held positions always run.
 */
function LiveStrategiesPicker({ accountId, onDone }: { accountId: number; onDone: (text: string, ok: boolean) => void }) {
  const client = useQueryClient();
  const choice = useQuery({ queryKey: ["live-strategies", accountId], refetchInterval: 30000,
    queryFn: () => get<LiveStrategyChoice>(`/api/execution/accounts/${accountId}/live-strategies`) });
  const [picked, setPicked] = useState<string[] | null>(null);
  const save = useMutation({
    mutationFn: (body: { strategies?: string[]; reset?: boolean }) =>
      postJson<LiveStrategyChoice>(`/api/execution/accounts/${accountId}/live-strategies`, body),
    onSuccess: (r) => {
      onDone(`${r.account}: LIVE strategies now ${r.effective.join(", ") || "none"}`, true);
      setPicked(null);
      client.setQueryData(["live-strategies", accountId], r);
      ["exec-audit", "exec-accounts", "live-strategies-global"].forEach((k) => client.invalidateQueries({ queryKey: [k] }));
    },
    onError: (e) => onDone(e instanceof Error ? e.message : String(e), false),
  });
  if (choice.error) return <ErrorNote error={choice.error} />;
  if (!choice.data) return null;
  const c = choice.data;
  if (c.available.length === 0) return null;                 // a risk file without LIVE limits: nothing to choose
  const choosable = c.choosable ?? c.available.filter((s) => !(c.off ?? []).includes(s));
  const paperOnly = c.paperOnly ?? [];
  const current = picked ?? c.effective;
  const changed = picked != null && [...picked].sort().join() !== [...c.effective].sort().join();
  const set = (s: string, live: boolean) => setPicked((p) => {
    const base = p ?? c.effective;
    return live ? [...new Set([...base, s])] : base.filter((x) => x !== s);
  });
  const toLive = current.filter((s) => !c.effective.includes(s));
  return (
    <div className="rounded border border-line p-3 text-sm">
      <div className="mb-2 text-xs font-semibold uppercase tracking-wide text-muted">
        LIVE strategies · {c.source === "ACCOUNT" ? "this account's own choice" : c.source === "GLOBAL"
          ? "the owner's LIVE list" : "risk-file default"} · {c.riskFile}
      </div>
      {choosable.length === 0 && <p className="text-xs text-muted">The platform owner has no strategy on LIVE for this
        account: everything paper-trades.</p>}
      <div className="grid gap-x-6 gap-y-1.5 sm:grid-cols-2">
        {choosable.map((s) => {
          const live = current.includes(s);
          return (
            <div key={s} className="flex items-center justify-between gap-2">
              <span className={live ? "font-semibold" : ""}>{s}
                {c.defaults.includes(s) && <span className="ml-1 text-[10px] text-muted">default</span>}
                {picked != null && live !== c.effective.includes(s) && <span className="ml-1 text-warn" title="not saved">•</span>}
              </span>
              <span role="group" aria-label={`${s}: paper or live on this account`}
                className="inline-flex overflow-hidden rounded border border-line text-[11px] font-semibold">
                {[false, true].map((on) => (
                  <button key={String(on)} type="button" aria-pressed={live === on}
                    disabled={!c.canEdit || save.isPending} onClick={() => set(s, on)}
                    className={`px-2 py-0.5 disabled:cursor-not-allowed ${live === on
                      ? (on ? "bg-down text-white" : "bg-accent text-white") : "text-muted hover:bg-panel-2"}`}>
                    {on ? "Live" : "Paper"}
                  </button>
                ))}
              </span>
            </div>
          );
        })}
      </div>
      {paperOnly.length > 0 && <p className="mt-2 text-xs text-muted">Paper only (the platform owner's choice):
        {" "}{paperOnly.join(", ")}.</p>}
      {c.canEdit ? (
        <div className="mt-2 flex flex-wrap items-center gap-2">
          <button className={primary} disabled={!changed || save.isPending}
            onClick={() => save.mutate({ strategies: current.filter((s) => choosable.includes(s)) })}>
            {save.isPending ? "Saving…" : "Save LIVE strategies"}</button>
          {picked != null && <button className={button} disabled={save.isPending} onClick={() => setPicked(null)}>Undo</button>}
          {c.chosen != null && <button className={button} disabled={save.isPending || picked != null}
            onClick={() => save.mutate({ reset: true })}>Follow the owner's LIVE list</button>}
          {changed && toLive.length > 0 && <span className="text-xs font-semibold text-down">Real money: {toLive.join(", ")}
            {" "}will trade LIVE on {c.account} from its next entry (when the account is LIVE).</span>}
          <span className="text-xs text-muted">Saving gives this account its own list, always within the owner's LIVE
            strategies. Applies to the next LIVE entry or add; exits always run. A strategy also needs the account to
            follow it (Strategies above).</span>
        </div>
      ) : (
        <p className="mt-2 text-xs text-muted">Trades LIVE: {c.effective.join(", ") || "none"}.</p>
      )}
    </div>
  );
}

/**
 * A PAPER account's mirror (V49; account-management review 19 Nov 2026: set by SQL until now). Platform admin only: the
 * account then shows an engine account's trades (e.g. PAPER-1) and takes none of its own. The server refuses it while the
 * account holds positions, working orders or pending entries, and for a paper twin.
 */
function MirrorControl({ account, onDone }: { account: AccountDetails; onDone: (text: string, ok: boolean) => void }) {
  const client = useQueryClient();
  const me = useQuery({ queryKey: ["exec-me"], queryFn: () => get<ExecMe>("/api/execution/me"), staleTime: 30_000 });
  const [to, setTo] = useState(account.mirrorOf ?? "PAPER-1");
  const save = useMutation({
    mutationFn: (mirrorOf: string) => postJson<{ mirrorOf: string }>(`/api/execution/accounts/${account.id}/mirror`, { mirrorOf }),
    onSuccess: (r) => {
      onDone(r.mirrorOf ? `${account.name} now mirrors ${r.mirrorOf}` : `${account.name} no longer mirrors`, true);
      ["exec-details", "exec-accounts", "exec-live-book"].forEach((k) => client.invalidateQueries({ queryKey: [k] }));
    },
    onError: (e) => onDone(e instanceof Error ? e.message : String(e), false),
  });
  if (!me.data?.admin) return null;
  return (
    <div className="rounded border border-line p-3 text-sm">
      <div className="mb-2 text-xs font-semibold uppercase tracking-wide text-muted">Mirror</div>
      {account.mirrorOf ? (
        <div className="flex flex-wrap items-center gap-2">
          <span>Shows <b>{account.mirrorOf}</b>'s trades; takes none of its own.</span>
          <button className={button} disabled={save.isPending} onClick={() => window.confirm(`Stop mirroring ${account.mirrorOf}? `
            + `${account.name} then shows its own trades again and takes new entries by its own settings and strategies.`)
            && save.mutate("")}>Stop mirroring</button>
        </div>
      ) : (
        <div className="flex flex-wrap items-center gap-2">
          <span className="text-muted">Show an engine account's trades instead of its own:</span>
          <input className={`${input} w-28`} value={to} onChange={(e) => setTo(e.target.value)} />
          <button className={button} disabled={save.isPending || to.trim() === ""} onClick={() => window.confirm(
            `${account.name} will show ${to.trim()}'s trades and take none of its own (its allocation, loss limit and `
            + "strategies are then not used). Continue?") && save.mutate(to.trim())}>Mirror</button>
        </div>
      )}
    </div>
  );
}

function LiveSwitch({ account, onDone }: { account: AccountDetails; onDone: (text: string, ok: boolean) => void }) {
  const client = useQueryClient();
  const [confirm, setConfirm] = useState("");
  const live = account.mode === "LIVE";
  const flip = useMutation({
    mutationFn: () => postJson<{ mode: string }>(`/api/execution/accounts/${account.id}/live`,
      { on: !live, confirm: live ? "" : confirm }),
    onSuccess: (r) => {
      onDone(`${account.name} is now ${r.mode}`, true);
      setConfirm("");
      ["exec-details", "exec-accounts", "exec-audit"].forEach((k) => client.invalidateQueries({ queryKey: [k] }));
    },
    onError: (e) => onDone(e instanceof Error ? e.message : String(e), false),
  });
  return (
    <div className={`rounded border p-3 text-sm ${live ? "border-down" : "border-line"}`}>
      <div className="mb-2 text-xs font-semibold uppercase tracking-wide text-muted">
        LIVE trading · <span className={live ? "text-down" : ""}>{live ? "ON: real orders at Zerodha" : "off"}</span>
      </div>
      {live ? (
        <div className="flex flex-wrap items-center gap-2">
          <button className={button} disabled={flip.isPending} onClick={() => flip.mutate()}>Back to DRY_RUN</button>
          <span className="text-xs text-muted">Only with no position open. To stop new entries while positions are open, use
            the account's kill switch; exits always run.</span>
        </div>
      ) : (
        <div className="flex flex-wrap items-center gap-2">
          <input className={input} placeholder={`type ${account.name} to confirm`} value={confirm}
            onChange={(e) => setConfirm(e.target.value)} />
          <button className={primary} disabled={flip.isPending || confirm !== account.name} onClick={() => flip.mutate()}>
            {flip.isPending ? "Switching…" : "Switch to LIVE"}</button>
          <span className="text-xs text-muted">Needs: risk file with live limits ({account.riskFile.replace("config/risk/", "")}),
            size step 0 (now {account.sizeStepPct}), today's Kite login, no open position.</span>
        </div>
      )}
    </div>
  );
}

/** An account's size step in words: 0 = the one-lot pilot, 100 = the allocation's full size. */
function sizeLabel(step: number): string {
  return step === 0 ? "One lot an entry" : step === 100 ? "Full (from the allocation)" : `${step} % of full size`;
}
