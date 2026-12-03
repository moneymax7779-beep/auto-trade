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
