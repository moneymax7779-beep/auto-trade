import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { get, post, type MemberTenant } from "../api";
import { ConfirmButton, ErrorNote, Panel, Table } from "./ui";

interface MemberViewSetting { member: string; fullView: boolean; changedBy: string | null; changedAt: string | null }
interface MemberViewState { members: MemberViewSetting[]; logins: boolean }
interface Row { member: string; name: string | null; listed: boolean; setting: MemberViewSetting | undefined }

const when = (iso: string | null) => iso
  ? new Date(iso).toLocaleString("en-IN", { hour12: false, timeZone: "Asia/Kolkata", day: "numeric", month: "short",
    hour: "2-digit", minute: "2-digit" }) : null;

/**
 * The owner's switch for what each trader (member) login sees (user 28 Nov 2026: "create a flag or toggle for the owner to
 * enable so that trader accounts can see what exactly owner/primary account can see"; narrowed the same day: "users should
 * only see the index pages with all their panels"), set per trader (user 29 Nov 2026: "This flag has to be specific to a
 * trader, should not be global"). Off, every trader's default: the index chart and the trades only (10 Nov 2026). On: the
 * index pages with every panel the owner sees there, read-only. Their menu does not change; the owner's other pages stay
 * theirs.
 */
export function MemberViewSwitch() {
  const client = useQueryClient();
  const state = useQuery({ queryKey: ["member-view"], queryFn: () => get<MemberViewState>("/api/member-view") });
  // the same list (and cache) as the Family members panel below: each trader login, once
  const members = useQuery({ queryKey: ["exec-members"], queryFn: () => get<MemberTenant[]>("/api/execution/admin/members") });
  const change = useMutation({
    mutationFn: ({ member, on }: { member: string; on: boolean }) =>
      post<MemberViewSetting>(`/api/member-view?member=${encodeURIComponent(member)}&fullView=${on}`),
    // the row shows the change at once (no second click on the old state while the list reloads)
    onSuccess: (changed) => client.setQueryData<MemberViewState>(["member-view"], (prev) => prev && {
      ...prev, members: [...prev.members.filter((m) => m.member !== changed.member), changed] }),
  });
  // the owner's own login (always every panel) is no trader to switch
  const me = useQuery({ queryKey: ["me"], queryFn: () => get<{ user: string }>("/api/me"), staleTime: 60_000 });
  const self = me.data?.user?.trim().toLowerCase();

  const settings = new Map((state.data?.members ?? []).map((s) => [s.member, s]));
  const rows: Row[] = [];
  const seen = new Set<string>();
  for (const t of members.data ?? []) {
    // the owner's own workspace (they are its ADMIN): its logins are the owner's, not traders (e.g. local-owner)
    if (t.members.some((m) => m.role === "ADMIN" && m.username.trim().toLowerCase() === self)) continue;
    for (const m of t.members) {
      const login = m.username.trim().toLowerCase();
      if (m.role === "SUPPORT" || m.role === "ADMIN" || login === self || seen.has(login)) continue;
      seen.add(login);
      rows.push({ member: login, name: m.display_name, listed: true, setting: settings.get(login) });
    }
  }
  // a login set here but no longer a family member: still listed while it is on, so it can be turned off
  for (const s of settings.values()) {
    if (!seen.has(s.member) && s.member !== self && s.fullView) rows.push({ member: s.member, name: null, listed: false, setting: s });
  }
  const onCount = rows.filter((r) => r.setting?.fullView).length;
  const s = state.data;

  return (
    <Panel title="What trader accounts see" right={s && (
      <span className={`rounded px-2 py-0.5 text-xs font-semibold ${onCount > 0 ? "bg-warn/15 text-warn" : "bg-panel-2 text-muted"}`}>
        {onCount === 0 ? "all: chart and trades only" : `${onCount} of ${rows.length}: every index panel`}</span>)}>
      {state.error ? <ErrorNote error={state.error} /> : !s ? <p className="text-sm text-muted">Loading…</p> : (
        <div className="space-y-2 text-sm">
          <p>
            Set for each trader. <b>Off</b> (everyone's default): on the index pages they see the <b>chart and the trades
            only</b>. <b>On</b>: on the NIFTY, SENSEX and BANKNIFTY pages that trader sees <b>every panel you see</b>: surges
            and OI flow, levels, day context, OI tape and strikes, PCR, premium, strategy states and the trade inspector. They
            can only look: replay control and chart orders stay yours. Their own accounts, brokers and LIVE books are theirs
            either way. Your other pages (Overview, Sessions, Performance, Research, Replay, Config, Family) and your broker
            accounts stay yours.
          </p>
          {members.error && <ErrorNote error={members.error} />}
          <Table rows={rows} empty={members.isLoading ? "Loading traders…" : "No trader logins yet: add a member below."}
            columns={[
              { key: "u", label: "Login", render: (r) => <span className="font-semibold">{r.member}</span> },
              { key: "n", label: "Name", render: (r) => r.name ?? <span className="text-muted">not a family member now</span> },
              { key: "v", label: "Sees", render: (r) => r.setting?.fullView
                ? <span className="rounded bg-warn/15 px-2 py-0.5 text-xs font-semibold text-warn">every index panel</span>
                : <span className="rounded bg-panel-2 px-2 py-0.5 text-xs text-muted">chart and trades only</span> },
              { key: "c", label: "Last changed", render: (r) => r.setting?.changedAt
                ? <span className="text-xs text-muted">turned {r.setting.fullView ? "on" : "off"} by {r.setting.changedBy} · {when(r.setting.changedAt)}</span>
                : <span className="text-xs text-muted">never (off)</span> },
              { key: "x", label: "", render: (r) => r.setting?.fullView
                ? <ConfirmButton tone="neutral" label="Back to chart and trades" confirmLabel={`Hide the panels from ${r.member}?`}
                    disabled={change.isPending} onConfirm={() => change.mutate({ member: r.member, on: false })} />
                : r.listed && <ConfirmButton label="Show every index panel" confirmLabel={`Show ${r.member} your index panels?`}
                    disabled={change.isPending} onConfirm={() => change.mutate({ member: r.member, on: true })} /> },
            ]} />
          {!s.logins && <p className="text-xs text-muted">Sign-ins are off on this server (no trader accounts sign in here):
            the switches take effect where they sign in.</p>}
          {change.error && <ErrorNote error={change.error} />}
          <p className="text-xs text-muted">A trader's open page picks the change up within about 15 seconds, or at once when
            they reload. The one switch for everyone (before 29 Nov) no longer counts: each trader is off until you turn them on.</p>
        </div>
      )}
    </Panel>
  );
}
