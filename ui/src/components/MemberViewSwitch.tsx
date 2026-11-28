import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { get, post } from "../api";
import { ConfirmButton, ErrorNote, Panel } from "./ui";

interface MemberViewState { fullView: boolean; changedBy: string | null; changedAt: string | null; logins: boolean }

const when = (iso: string | null) => iso
  ? new Date(iso).toLocaleString("en-IN", { hour12: false, timeZone: "Asia/Kolkata", day: "numeric", month: "short",
    hour: "2-digit", minute: "2-digit" }) : null;

/**
 * The owner's switch for what the trader (member) logins see (user 28 Nov 2026: "create a flag or toggle for the owner to
 * enable so that trader accounts can see what exactly owner/primary account can see"; narrowed the same day: "users should
 * only see the index pages with all their panels"). Off: the index chart and the trades only (10 Nov 2026). On: the index
 * pages with every panel the owner sees there, read-only. Their menu does not change; the owner's other pages stay theirs.
 */
export function MemberViewSwitch() {
  const client = useQueryClient();
  const state = useQuery({ queryKey: ["member-view"], queryFn: () => get<MemberViewState>("/api/member-view") });
  const change = useMutation({
    mutationFn: (on: boolean) => post<MemberViewState>(`/api/member-view?fullView=${on}`),
    onSuccess: (data) => client.setQueryData(["member-view"], data),
  });
  const s = state.data;
  const on = s?.fullView === true;
  return (
    <Panel title="What trader accounts see" right={s && (
      <span className={`rounded px-2 py-0.5 text-xs font-semibold ${on ? "bg-warn/15 text-warn" : "bg-panel-2 text-muted"}`}>
        {on ? "index pages, every panel" : "chart and trades only"}</span>)}>
      {state.error ? <ErrorNote error={state.error} /> : !s ? <p className="text-sm text-muted">Loading…</p> : (
        <div className="space-y-2 text-sm">
          <p>
            {on
              ? <>On the NIFTY, SENSEX and BANKNIFTY pages trader accounts see <b>every panel you see</b>: surges and OI
                flow, levels, day context, OI tape and strikes, PCR, premium, strategy states and the trade inspector. They
                can only look: replay control and chart orders stay yours.</>
              : <>On the index pages trader accounts see the <b>chart and the trades only</b>.</>}
            {" "}Their own accounts, brokers and LIVE books are theirs either way. Your other pages (Overview, Sessions,
            Performance, Research, Replay, Config, Family) and your broker accounts stay yours.
          </p>
          <div className="flex flex-wrap items-center gap-3">
            {on
              ? <ConfirmButton tone="neutral" label="Back to chart and trades only" confirmLabel="Hide the panels again?"
                  disabled={change.isPending} onConfirm={() => change.mutate(false)} />
              : <ConfirmButton label="Show them every index panel" confirmLabel="Show them your index panels?"
                  disabled={change.isPending} onConfirm={() => change.mutate(true)} />}
            {s.changedAt && <span className="text-xs text-muted">turned {s.fullView ? "on" : "off"} by {s.changedBy} · {when(s.changedAt)}</span>}
          </div>
          {!s.logins && <p className="text-xs text-muted">Sign-ins are off on this server (no trader accounts sign in here):
            the switch takes effect where they sign in.</p>}
          {change.error && <ErrorNote error={change.error} />}
          <p className="text-xs text-muted">A trader's open page picks the change up within about 15 seconds, or at once when they reload.</p>
        </div>
      )}
    </Panel>
  );
}
