# Gamma panel (10 Dec 2026)

User, 10 Dec: "add the GEX chip", then "make it a useful feature, show me how can you share UI".
Prototype on real data: https://claude.ai/artifact/VqovKNPomSZHcoBusz35if (private to the owner; NIFTY 8 Dec expiry
and 9 Dec, 5-minute snapshots from md.option_tick / md.index_tick, script `gex_days.py` in the session scratchpad).

**A-862 FAIL (10 Dec): the full panel below is NOT built.** On 98 tick index-days short-gamma minutes moved no more, gamma walls held no better than other strikes, and the expiry close was no nearer the pin. Only the chip ships, as context.

Context only. No strategy reads anything new. The obc-v31 veto keeps reading `OptionsFeatures.gexShare` as today.

## What the prototype showed

- Vendor gamma in md.option_tick is rounded to 4 decimals (0.0002): useless for GEX. Gamma is re-derived from IV, as
  `OptionChainState.quote()` already does.
- "₹ per 1 % move" (the US convention) is meaningless on expiry day (8 Dec: tens of thousands of crore). Show
  ₹ cr per 0.1 % and label it an upper bound: the naive convention assumes dealers hold every call long and every
  put short, which is doubtful on NSE.
- The flip sat 20-80 pts from spot all day on both days, and the ATM ± 10 share was negative in 71 % / 84 % of
  snapshots (A-164 at 09:44 with the futures as forward: 16 % of days). The sign alone is unstable: the distance
  to the flip is the useful number.

## Build (one branch, feature/gex-chip)

1. **Engine, `features`**: `GammaProfile` record (time, spot, expiry, share, flip, callWall, putWall, pin,
   pinShare, netCrPer01, strikes[k, ceCr, peCr]) built once a minute in `OptionChainState` next to `gexShare`
   (same contracts, same IV-derived gamma; flip by re-pricing gamma on spot ± 3 % in 0.1 % steps). Unit tests:
   a hand-built chain with a known flip; a chain with no OI gives an empty profile, never NaN in JSON.
2. **API, `app-trading-core`**: `TradingSession` keeps the day's profiles per underlying (≈ 375 a day, small);
   `GET /api/gamma?underlying=&until=` returns the latest profile plus the day's series (t, spot, share, flip,
   walls). `until` (replay clock) cuts the series, like the tape and PCR. The volatility panel keeps `gexShare`.
3. **UI**: tape chip becomes "long/short γ · flip 26,125 (+35 pts)", click opens the panel; `GammaPanel` in the
   side column (ladder, read, obc veto state, evidence line); chart levels toggle gains flip / call wall /
   put wall / pin beside VWAP and EMA20. Playwright: the chip, the panel, a replay hides later minutes, phone width.
4. **Not in this build, needs the user's word**: a forward scorecard (registered as a ledger row first): each
   session stores the 09:45 regime, flip and walls; at the close, range vs straddle and whether each wall held.
   Trackers are off in the nightly sync unless asked.

## Checks before merge

`mvn -q install` (UpstoxTargetLiveIT fails on main too: it mixes `Instant.now()` with a fixed clock);
`npx playwright test e2e/cockpit.spec.ts --project=small-375`; one replay of a tick day with the panel open to
confirm the profile matches the prototype's numbers at the same minutes.
