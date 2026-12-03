# Index page side column: market read on top, strategies at the bottom (3 Dec 2026)

User (screenshot of GCP /index/NIFTY after the close): "move things marked in red to the top and align it properly,
also marked in green move to the bottom, also arrange the UI in more professional manner". Red = Market read and the
day-context tiles (Expiry, Gap, VIX, Expected move…); green = "How each strategy ended on NIFTY".

## Done

- One **Market read** card at the top of the side column (live day and earlier day): the four gauges, then a rule and
  "Day context" with the tiles inside the card, two a row, each pair level and the same height, notes cut to two
  lines (whole note in the tooltip), the day-shape tile across the row. "Expected move (VIX ÷ √252)" is "Expected
  move" in the column (the formula in its tooltip). The page-wide tile row (Sessions page) is unchanged.
- Order, live day: Market read · Position · manual buy · closing auction (15:00–15:31) · details (volatility regime,
  auction, PCR) · Strategies on NIFTY. Earlier day: Market read · Session · PCR through the day · How each strategy
  ended.
- **Bug fixed:** the read came from the first strategy's state. chart-line (`ChartLine.java`) writes NaN gauges with
  the regime `CHART_LINE`, so the screenshot's card said "15:40 IST · CHART_LINE" with four dashes. The read is now
  the first strategy with a numeric direction; with none, "No strategy has read the market yet."

## Verified

tsc clean; e2e `cockpit` (two new tests: column order on a live and an earlier day, chart-line listed first, the
read from ma-cross, tile pairs level), `floatingOi`, `mobile`, `phase3`, `overview`: 84 passed. Not checked against
real GCP data (the local 8095 has no December live session, and it was busy with another session's replays).

## Round 2: no side column (3 Dec, ~23:10 IST)

User (local 8095 screenshot): "I don't want right panel, adjust it and make it full size on the screen". The chart
now spans the page (1372 of 1440 px). The cards that were the side column follow it, same order, in a grid
(two across from `lg`, three from `2xl`): the market read card across the page (gauges in one row, the seven
day-context tiles in one row), then position, manual buy, closing auction, details, strategies (live) or session,
PCR, how each strategy ended (earlier day). Then the OI tape with the strike ladder, then (earlier day) the trades.
Nothing was removed. Phone: the same single column as before.

Verified: e2e cockpit (layout assertions updated: chart ≥ 85 % of the width, cards below it, gauges and tiles each in
one row), floatingOi, mobile, phase3, overview, proChart: 97 passed. Mac 8095 = `348e6f5b-fullwidth-local` (this UI
layered on the main 348e6f5b image); not committed.

## Round 3: day context on top, market read and PCR at the bottom (3 Dec, ~23:40 IST)

User (screenshots marked): "keep the day context at the top and 2 others marked in red to the bottom", then "even
session and How each strategy also should come later after OI tape and OI ladder". Page order now:

- Live day: tape · Day context · chart · Position, manual buy, closing auction (grid) · OI tape and ladder ·
  Strategies · Market read | details (volatility regime, auction, PCR).
- Earlier day: tape · Day context · chart · OI tape and ladder · Session | How each strategy ended · Trades ·
  Market read | PCR through the day.
- Day context is its own card (seven tiles in one row); the market read card has only the gauges. On a phone the
  day context is a "Day context" button until tapped, so the chart stays first (mobile phase 3 rule).

Verified: cockpit (order asserted on both days), phase3, mobile, floatingOi, overview, proChart: 97 passed. Mac 8095
= `348e6f5b-fullwidth-local` (checked: Day context, chart, OI tape, Trades, Market read, PCR); not committed.
