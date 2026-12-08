# Upstox LIVE: from DRY_RUN to real orders (8 Dec 2026)

User, 8 Dec 2026: "Lets prepare live adaptor - would like to trade from upstox account also".

The Upstox order path (module `broker-upstox-orders`, `UpstoxDryRunAdapter.live()`) was built on 8 Nov 2026 and hardened
on 16 Nov, but `offersLive()` is false and no real Upstox order has been sent. This plan takes it to LIVE the way Kotak
went (20 Nov 2026): static IP, read-only days, one canary order, then the switch. One step at a time, each on the
user's word.

## Account

- Account 49 "My Upstox" (tenant family-ravi), Upstox user BM6462, app 8 "My Upstox app" (key ...0cb7, callback
  auto-trade's), PAPER, Rs 50,000, risk file `follower-risk.v9` (old; no LIVE limits), no strategies.
- BM6462 is also the Upstox user zt-tiger-v2 reads its market-data token from (user 25 Nov 2026: trade BM6462 from a
  new app; zt's app key stays denied).
- Static IP 34.93.77.57 (egress slot 3) provisioned 8 Dec, calls verified leaving from it; not registered at Upstox.

## Code (branch feature/upstox-live, from 9d96bed5 = GCP)

Review of 8 Dec 2026 (gap review against Upstox's current docs and the Kotak path), fixed here:

| # | Gap | Fix |
|---|-----|-----|
| 1 | The venue reads the book every 250 ms (plus an order-history call while the tag is absent); Upstox allows 2,000 reads per 30 min per user per API: gone in ~8 min, then 429s, book unreadable, the venue cancels | `UpstoxGateway`: a real Upstox's book and each tag look-up read at most once per 1.1 s (<= 1,637 per 30 min), shared per Upstox user |
| 2 | Upstox's 10 orders/s is per user; the limiter was per account | one limiter per Upstox user for LIVE connections |
| 3 | `is_amo` is ignored; an order after 15:30 would wait as an after-market order for the next session | a place that would reach Upstox is refused (NOT_SENT) outside 09:15-15:30 IST, Mon-Fri (holidays: no session runs) |
| 4 | Three 429s / refused connections ended as plain RETRYABLE: an exit became BROKER_REJECTED | `BrokerException.notSent` (the exit path retries it) |
| 5 | A sell stop's trigger (nearest tick) and limit (rounded down) could land on one tick | the limit moves one tick further (`UpstoxGateway.prices`) |
| 6 | A partly filled resize was a plain TERMINAL | `PartlyFilledModifyRefused` (the exit chase cancels and sells the rest anew, as Kotak) |
| 8 | Moving a partly filled stop sent its total as `quantity`; if Upstox reads it as what remains, the stop oversells by the filled part (found by the ported venue tests' review) | an unchanged quantity is never sent; a real resize re-reads the book fresh and is refused on a partly filled order (cancel and re-place) |
| 7 | Brokers page said the IP is per app | per Upstox user, one change a week, a change logs every session of the user out |

Tests: `UpstoxVenueIT` 12 -> 19 (Kotak's stop and partly filled exit cases ported), new `UpstoxTargetLiveIT`,
`UpstoxLiveConfigTest` + a full minute refuses buys never exits, `UpstoxGatewayTest` + 4, `LiveGuardTest` + 1.

Checked and not a gap: the reviewer's blocker "the canary's READ_BY_TAG can pass through the order-history search while
the book drops the tag" does not hold: the canary runs through `LiveGuard`, whose `orderByTag` reads the day's book
only (now pinned by `LiveGuardTest.anOrderIsFoundByItsTagOnlyInTheDaysBookNeverByTheGatewaysSearch`). A book that drops
our tag fails the canary at READ_BY_TAG.

Not proven until a real account is read (step 2): the order book's envelope (`{status, data}` vs a bare array), the
`exchange_timestamp` format, the `tag` field in `retrieve-all`, whether modify's quantity is the total or the rest (a
partly filled order is never resized; cancel and re-place instead), `tick_size` units.

## Steps

0. Host config (after 15:50, user's word): `AUTOTRADE_UPSTOX_DENIED_API_KEYS` = zt-tiger-v2's Upstox app key (the user
   supplies it; empty today), then `AUTOTRADE_UPSTOX_ZT_USER_ACCOUNTS=49` (empty today: BM6462's login is refused for
   every account). Restart execution.
1. Static IP: the holder registers 34.93.77.57 as BM6462's primary static IP on the Upstox developer console in the
   evening (it is per user, every app of BM6462; one change a week; it logs every session of BM6462 out, zt-tiger-v2
   included, which logs in again next morning as every day), then "I registered it" on Brokers.
2. Read-only days: the holder logs in with "My Upstox app" each morning; account 49 added to
   `AUTOTRADE_READ_LIVE_PROBE_ACCOUNTS` and `AUTOTRADE_READ_LIVE_RECORD_ACCOUNTS` (reads only, every 5 min). Settles
   the unproven shapes above against real answers. Needs at least one hand order on BM6462 that day to see a tagged
   row (the canary is that order).
3. Canary (admin page, typed phrase, 09:20-15:00): 1 lot LIMIT BUY at bid x 0.5, read back by tag from the book,
   modified, cancelled, nothing filled. Also wanted before LIVE: a stop (SL) placed, modified and cancelled the same way
   (not in the canary today).
4. The switch (after the canary passes, user's word, after 15:50): `UpstoxDryRunAdapter.offersLive()` true,
   `AUTOTRADE_LIVE_BROKERS` adds UPSTOX, account 49 on a current follower-risk file with LIVE limits, then the owner's
   LIVE switch and strategies.
