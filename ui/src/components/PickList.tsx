import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";

/** One choice: a bold first line, an optional right-hand value (e.g. the net) and a wrapped second line. */
export interface PickOption {
  value: string;
  title: string;
  detail?: string;
  right?: string;
  /** colour of {@code right}: "up" green, "down" red */
  tone?: "up" | "down";
  disabled?: boolean;
}

/**
 * A drop-down for long labels. A native select cuts each option to one line, which hid the end of the run labels (days,
 * net). Each choice here shows its title, value and a wrapped detail line; a search box filters the list. The list is
 * placed in the viewport (fixed) so it never runs off the screen.
 */
export function PickList({ value, onChange, options, placeholder, ariaLabel, className = "" }: {
  value: string;
  onChange: (value: string) => void;
  options: PickOption[];
  /** the "" choice (no filter) */
  placeholder: string;
  ariaLabel: string;
  className?: string;
}) {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState("");
  const [active, setActive] = useState(0);
  const [pos, setPos] = useState<{ top: number; left: number; width: number; maxHeight: number } | null>(null);
  const button = useRef<HTMLButtonElement>(null);
  const panel = useRef<HTMLDivElement>(null);
  const list = useRef<HTMLUListElement>(null);

  const all: PickOption[] = useMemo(() => [{ value: "", title: placeholder }, ...options], [options, placeholder]);
  const shown = useMemo(() => {
    const words = query.toLowerCase().split(/\s+/).filter(Boolean);
    if (!words.length) return all;
    return all.filter((o) => {
      const text = `${o.title} ${o.detail ?? ""} ${o.right ?? ""}`.toLowerCase();
      return words.every((w) => text.includes(w));
    });
  }, [all, query]);
  const selected = all.find((o) => o.value === value) ?? all[0];

  const place = () => {
    const r = button.current?.getBoundingClientRect();
    if (!r) return;
    const width = Math.min(768, window.innerWidth - 32);
    const left = Math.max(16, Math.min(r.right - width, window.innerWidth - width - 16));
    const top = r.bottom + 4;
    setPos({ top, left, width, maxHeight: Math.max(200, window.innerHeight - top - 16) });
  };
  useLayoutEffect(() => { if (open) place(); }, [open]);
  useEffect(() => {
    if (!open) return;
    const outside = (e: MouseEvent) => {
      const t = e.target as Node;
      if (!panel.current?.contains(t) && !button.current?.contains(t)) setOpen(false);
    };
    const onScroll = (e: Event) => { if (!panel.current?.contains(e.target as Node)) setOpen(false); };
    document.addEventListener("mousedown", outside);
    window.addEventListener("resize", place);
    window.addEventListener("scroll", onScroll, true);
    return () => {
      document.removeEventListener("mousedown", outside);
      window.removeEventListener("resize", place);
      window.removeEventListener("scroll", onScroll, true);
    };
  }, [open]);
  useEffect(() => {
    list.current?.querySelector<HTMLElement>(`[data-index="${active}"]`)?.scrollIntoView({ block: "nearest" });
  }, [active]);

  const show = () => {
    setQuery("");
    setActive(Math.max(0, all.findIndex((o) => o.value === value)));
    setOpen(true);
  };
  const choose = (o: PickOption | undefined) => {
    if (!o || o.disabled) return;
    setOpen(false);
    button.current?.focus();
    if (o.value !== value) onChange(o.value);
  };
  const onKey = (e: React.KeyboardEvent) => {
    if (e.key === "Escape") { e.preventDefault(); setOpen(false); button.current?.focus(); }
    else if (e.key === "ArrowDown") { e.preventDefault(); setActive((i) => Math.min(shown.length - 1, i + 1)); }
    else if (e.key === "ArrowUp") { e.preventDefault(); setActive((i) => Math.max(0, i - 1)); }
    else if (e.key === "Enter") { e.preventDefault(); choose(shown[active]); }
  };

  return (
    <>
      <button ref={button} type="button" aria-label={ariaLabel} aria-haspopup="listbox" aria-expanded={open}
        title={[selected.title, selected.right, selected.detail].filter(Boolean).join(" · ")}
        onClick={() => (open ? setOpen(false) : show())}
        onKeyDown={(e) => { if (!open && (e.key === "ArrowDown" || e.key === "Enter" || e.key === " ")) { e.preventDefault(); show(); } }}
        className={`flex min-w-0 items-center gap-2 rounded border border-line bg-panel px-2 py-1 text-left ${className}`}>
        <span className="min-w-0 flex-1 truncate">
          {selected.title}
          {selected.right && <span className={`num ml-2 ${selected.tone === "up" ? "text-up" : selected.tone === "down" ? "text-down" : ""}`}>{selected.right}</span>}
        </span>
        <span aria-hidden className="text-muted">▾</span>
      </button>
      {open && pos && (
        <div ref={panel} onKeyDown={onKey} style={{ position: "fixed", top: pos.top, left: pos.left, width: pos.width, maxHeight: pos.maxHeight }}
          className="z-50 flex flex-col overflow-hidden rounded-lg border border-line bg-panel text-text shadow-xl">
          <input autoFocus value={query} placeholder="Search (e.g. sbr, a711, bars, risk v69)"
            onChange={(e) => { setQuery(e.target.value); setActive(0); }}
            className="m-2 rounded border border-line bg-bg px-2 py-1.5 text-sm" aria-label={`Search ${ariaLabel.toLowerCase()}`} />
          <ul ref={list} role="listbox" aria-label={ariaLabel} className="min-h-0 flex-1 overflow-y-auto pb-1">
            {shown.length === 0 && <li className="px-3 py-2 text-sm text-muted">No match</li>}
            {shown.map((o, i) => (
              <li key={o.value || "__all"} role="option" aria-selected={o.value === value} aria-disabled={o.disabled}
                data-index={i} onMouseEnter={() => setActive(i)} onMouseDown={(e) => e.preventDefault()} onClick={() => choose(o)}
                className={`cursor-pointer border-t border-line/50 px-3 py-2 first:border-t-0 ${i === active ? "bg-panel-2" : ""} ${o.disabled ? "cursor-default opacity-60" : ""}`}>
                <div className="flex items-baseline gap-3">
                  <span className={`min-w-0 flex-1 break-words text-sm ${o.value === value ? "font-semibold" : "font-medium"}`}>
                    {o.value === value && <span aria-hidden className="mr-1">✓</span>}{o.title}
                  </span>
                  {o.right && <span className={`num shrink-0 text-sm font-semibold ${o.tone === "up" ? "text-up" : o.tone === "down" ? "text-down" : ""}`}>{o.right}</span>}
                </div>
                {o.detail && <div className="mt-0.5 whitespace-normal break-words text-xs leading-snug text-muted">{o.detail}</div>}
              </li>
            ))}
          </ul>
        </div>
      )}
    </>
  );
}
