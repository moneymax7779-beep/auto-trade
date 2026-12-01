// V65 (user 1 Dec 2026): the indices an account trades; shared by the Accounts page and today's page.

/** V65: the indices an account may trade. */
export const INDICES = ["NIFTY", "SENSEX", "BANKNIFTY"];

/**
 * The account's indices (user 1 Dec 2026). One the live set does not trade (BANKNIFTY today: recorded, not traded, A-483)
 * can be chosen but gets no signal; at least one stays chosen.
 */
export function IndexPicker({ value, traded, onChange, disabled }: { value: string[]; traded: string[];
  onChange: (v: string[]) => void; disabled?: (index: string) => string | null }) {
  return (
    <div className="flex flex-wrap gap-2">
      {INDICES.map((ix) => {
        const on = value.includes(ix);
        const why = disabled?.(ix) ?? null;
        const idle = traded.length > 0 && !traded.includes(ix);
        return (
          <label key={ix} title={why ?? (idle ? "the live set does not trade it now: no signals" : undefined)}
            className={`flex min-h-11 items-center gap-2 rounded border px-3 text-sm ${on ? "border-accent bg-accent/10 font-semibold"
              : "border-line"} ${why ? "opacity-40" : ""}`}>
            <input type="checkbox" checked={on} disabled={why != null || (on && value.length === 1)}
              onChange={(e) => onChange(e.target.checked ? [...value, ix] : value.filter((v) => v !== ix))} />
            {ix}{idle && <span className="text-xs font-normal text-muted">(no signals)</span>}
          </label>
        );
      })}
    </div>
  );
}
