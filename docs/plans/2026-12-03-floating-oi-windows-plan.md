# Floating OI tape and strike ladder on the expanded chart (3 Dec 2026)

User ask (screenshot of both floating over the NIFTY 1-min chart): on the index chart's Expanded (full-screen) view, the
OI tape and the strike ladder float over the candles at 80 % opacity, each moved on its own. Follow-up the same day:
"just the ± 7 strikes in the ladders, no need of anything else", and "add opacity buttons to these to make the chart
visible".

## What it does

- Expanded view, screens 768 px and wider: two floating windows over the chart.
  - **OI tape** (left-centre): OI added since 09:15, OI change per step, PCR, futures OI, futures volume, with its own
    bar / strike-band controls. Shares the chart's time window, hover and pinned moment as the page's tape does.
  - **Strikes** (right, clear of the price tags): the ladder alone, ATM ± 7 strikes, at the pinned (else latest) step.
    No header, window buttons, display options, built/unwound lines, heads-up, structure read, walls, gamma, ±1σ or
    notes. The bars keep the trader's saved ladder choices (layout, units, who traded, 1 min–open changes).
- Opacity buttons on each window's title bar: ◌ more see-through, ● less (10 % steps, 20–100 %), and the % button
  toggles between 40 % and 100 %. Default 80 %. Only the content fades; the title bar stays at least 80 % opaque so its
  buttons stay readable. Kept per window, and ↺ / reset puts it back to 80 %.
- Each window: drag by its title bar; resize from the corner grip; fold to its bar (▾ or double-click the bar);
  ↺ back to its default place; ✕ closes. The chart toolbar's `float · OI tape · strikes · reset windows` reopens or hides
  them and resets both.
- A window can't be lost off screen or hide the chart's controls: at least 120 px of its title bar stays on screen
  sideways, its top never goes above the bottom of the expanded chart's toolbar (marked `data-float-top`, measured as it
  wraps), so Close and the window toggles are never covered, and its size is held between 260 × 140 and the room below
  the toolbar.
- Keyboard: the title (a button) and the resize grip are focusable; arrow keys move or resize by 10 px, Shift + arrow
  by 50 px.
- Kept per browser in `localStorage` (`float-panel-v1:oi-tape`, `float-panel-v1:oi-strikes`): place, size, folded,
  open, opacity. Every read and write is wrapped in try/catch; with no storage the default places are used.
- Pointer events: the windows cover only their own rectangles; the chart takes everything else (hover, pan, wheel
  zoom). A wheel over a window scrolls the window and does not zoom the chart.
- Unchanged: the normal (not expanded) page, the page's own OI tape and ladder, the phone layout (no windows or
  toggles below 768 px), members' plain chart.

## Code

- `ui/src/components/FloatingPanel.tsx`: a generic floating window (drag, clamp, resize, fold, close, reset,
  keyboard, a z-order where the last touched window is on top, and a small shared store so the toolbar toggles and
  the windows read the same state).
- `ui/src/components/FloatingOi.tsx`: the two OI windows and their toolbar toggles.
- `OiTapePanel`: `part="tape" | "strikes"` draws one half with no card (a floating tape uses narrow margins of its own
  and leaves out the how-to-read note). `Strikes`: `flush` (no rule above) and `band` (the ladder alone, ATM ± band).
- `SurgePanel`: a `floating` prop (`{ panels, tools }`) shown only while expanded; `IndexPage` passes it for the
  live day and earlier days.

## Verified

- `tsc --noEmit` clean.
- Browser pane against a mock API (scratchpad Node server on 8797 + Vite on 5181; never 8095 or zt-tiger-v2) at
  1600 × 900: the windows match the screenshot layout at opacity 0.8. Checked: drag, the clamp at the bottom-left
  corner, Shift / plain arrow nudges (exact pixels), fold / unfold, close and reopen from the toolbar, corner resize,
  the place kept across a reload, reset, wheel over a window not zooming the chart, chart hover driving the tape's
  crosshair, ladder = 15 rows (ATM ± 7) with no controls and no scrolling; opacity 80 → 50 → 20 % (◌ disabled at 20 %),
  the 40 % / 100 % toggle, the bar held at 80 %, the chart visible through both windows. At 375 px: no windows, no toggles. Normal
  layout: no windows.
- e2e `floatingOi` (new) passes. Earlier, `cockpit`, `proChart` and `phase3` gave 29 passed, 1 failed once (`proChart`
  glide timing), which passed 3 of 3 on a re-run; this change doesn't touch the glide code.
- After the review fixes: `cockpit`, `proChart`, `a11y` and `floatingOi` pass. `phase3`'s phone chart test failed once
  because it uses no route stubs and the mock API behind Vite's proxy was down; with it up, `phase3` passes 12 of 12.

## Review (3 Dec 2026, after the first build) — found and fixed

1. **Windows could cover the expanded chart's toolbar** (Close, `reset`, the window toggles): clamp only kept `y ≥ 0`.
   A window dragged to the top hid ✕ Close. Fixed: windows stay below the toolbar's measured bottom edge.
2. **A release could store a stale position**: the pointer-up handler read the last *rendered* drag step, so a fast
   flick could snap back a few pixels. Fixed: the latest rectangle is kept in a ref; `lostpointercapture` also ends a
   drag (alt-tab mid-drag left it stuck).
3. **Folding, fading or closing pinned the default place**: every save wrote the current (possibly screen-clamped)
   rectangle, so after one fade the window never followed the screen-size defaults again, and a small window could
   overwrite a bigger layout. Fixed: only moves and resizes store a rectangle; other actions merge their one field.
4. **Two buttons named "reset" in one toolbar** (the chart's zoom reset and the windows'). Renamed `reset windows`.
5. **Dead code**: `Strikes.flush` was no longer used once the floating ladder became `band` only. Removed.
6. **Wasted fetch**: the bare ladder still fetched max pain when the saved "structure read" option was on. Skipped.
7. **Empty-state text** in a window said "the price chart above". A floating window now says less.
8. **The resize grip sat on the content's bottom-right corner**: the body now has bottom padding.
9. **Accessibility**: the handle and grip get `aria-roledescription` and `aria-keyshortcuts`; the bare ladder is a
   named `group` (an `aria-label` on a plain `div` is not announced).
10. **No automated test**: added `ui/e2e/floatingOi.spec.ts` (drag, clamp under the toolbar, keyboard, opacity,
    fold, close / reopen, persistence across a reload, reset, wheel not zooming the chart, ATM ± 7 rows only, phone
    has none, no page errors).

Known and left as is:

- The floating ladder's window is fixed at 5 minutes and shows no "at" time (the user asked for the strikes alone). Its
  moment is the tape's pinned minute, else the latest.
- The resize grip is a `role="button"` that does nothing on Enter or Space. ARIA has no exact role for a resize handle;
  arrow keys work.
- Window places are per browser, not per index (NIFTY and SENSEX share them, as one screen layout).
- From 768 px to about 1100 px the two default windows overlap a little; they can be moved.
- The page's own OI tape stays mounted behind the expanded view, as before. The windows share its queries (same keys);
  only a different ATM ± 3/5 choice in the floating tape adds one more query.
- Verified against mocks only, never against live data. CLAUDE.md rules out 8095, and zt-tiger-v2 must not be read
  during market hours. The live 30-second refresh and a replay's clock reach the windows through the same props as the
  page's tape, but have not been watched running.
- No Java / Spring code changed; nothing server-side to review.

## Round 3 (3 Dec 2026): line orders and manual buy float too; a colour per line trade

User: "also add line strategy and manual buy too, for line strategy think about having different colors for each trade".

**The gap it closes.** On the expanded chart the chart-order desk (Draw Buy CE / PE, the ticket's Arm, Exit now) and a
replay's controls sat under the full-screen overlay, so lines could be seen and dragged but not drawn, armed or exited.
The manual buy was in the side column, also hidden.

- **Floating windows on a live day:** `lines` (the desk: the same `useChartDesk` object as the page, so a draft, the
  account pick and the orders are one state; in a replay the window is `replay` and holds the replay's controls too)
  and `buy` (the compact `ManualTradePanel`, its own confirmations and order path unchanged; the window exists only when
  some account may act, via `useManualTradeShown`, never as an empty frame). Defaults: lines bottom-left under the tape,
  buy bottom-right under the ladder, no overlap at 1600 × 900. Earlier days: OI tape and strikes only.
- **Windows are generic now:** `FloatingOi.tsx` exports `oiWindows`, `tradeWindows`, `FloatingWindows`,
  `FloatingTools` (one toggle per window, `reset windows` resets them all).
- **A colour per line trade** (`ChartOrdersPanel.tsx`: `TRADE_COLORS`, `tradeColors`, `nextTradeColor`):
  - Palette blue `#2563eb`, orange `#ea580c`, fuchsia `#c026d3`, ochre `#a16207`. Red and green are left out because they
    are the stop's and target's meaning and the candles' colours, and the EMAs', VWAP's and levels' hues are avoided.
  - The day's orders on an index take the palette in turn (finished trades stay on the chart as boxes, so trades one
    after another still differ), skipping any colour held by an earlier order that overlaps in time. Lines working
    together (up to three waiting and their trade) never share a colour. An order keeps its colour all day (it depends
    only on earlier orders, and those that overlapped it go on overlapping it). A draft is drawn in the colour it will
    keep once armed, and the ticket shows that swatch.
  - On the chart: all three lines, their labels and price-axis tags in the trade's colour; the stop and target keep their
    meaning through a red / green mark at the line's left end and a red / green drag handle; a finished trade's box lines
    in its colour with green profit and red risk zones; each row in the order list has the colour swatch.
  - My first rule (time overlap only) would have given a normal day's back-to-back trades the same blue. Caught and
    replaced before it shipped.
- **Expanded view is modal now.** Before, the page behind the overlay stayed in the Tab order, so focus could land on
  the page's hidden copies of Arm, Exit now and Buy. While expanded, every subtree outside the chart is `inert` and
  the chart is a labelled `role="dialog"` with `aria-modal`; all of it is restored on Close.
- **Fixed in passing (it was already on `main`):** on a live day a phone page was 417 px wide because the long account
  name in the Account `<select>` (chart orders and manual trade) would not shrink. `min-w-0 max-w-full` on the select,
its label and the header row that holds them (the select alone was not enough). Checked
  against unmodified `main` in a throwaway worktree: the same 417 px failure there.
- A traded finished box's chip in the trades row had an empty label (an empty button); it now reads `#id`.

Verified: `tsc` clean; browser pane against the live-day mock (four windows, colours as designed, Draw Buy CE from the
window then a chart click gives an orange draft with the ticket in the window, inert background, nothing focusable
outside the dialog, restored on Close); e2e `floatingOi` 3 of 3 including the new live-day test; full e2e against the
live-day mock 212 passed, 7 failed: 6 `pwa.spec` (they need a production `vite preview` on 5175, not the dev server)
and one `phase1` Positions sheet test on small-375 that passed 9 of 9 when rerun (a flake).

Left as is: four open windows cover much of the chart at 1600 × 900; fold, fade or close them, and the choice is kept.
A line's text label sits at the right end of the price pane, so it can be under the strikes window (its price tag in the
gutter and the line itself stay visible, and a line can be dragged anywhere along its length). The palette repeats
after four trades; the `#id` on every line tells them apart.

## Round 4: greyed buttons when there is no session

User 3 Dec, after the local deploy (Mac 8095 runs `serve`, no session, so the page shows 2 Dec as a past day and there
are no line orders or manual buy anywhere): "show greyed buttons with live session only note". On a past day the
expanded toolbar now keeps **lines** (operator, NIFTY / SENSEX) and **buy** (when a manual account may act) as greyed
`aria-disabled` buttons followed by "(live session only)"; in a replay, **buy** is greyed with "(not in a replay)".
They stay focusable, carry the note as their description and tooltip, and do nothing when clicked. e2e `floatingOi`
3 of 3 (asserts the greyed `lines`, its description, and that clicking opens nothing). Redeployed to Mac 8095
(`913fbd4f-floatui-local`) and checked there: `float OI tape strikes lines buy (live session only) reset windows`.

## Not done

- Not committed, not deployed (deploys only on the user's word, after 15:50 IST).
- The floating ladder has no "at HH:MM:SS" line (left out because the user asked for the strikes and nothing else).
  The moment it shows is the tape's pinned minute, else the latest.
