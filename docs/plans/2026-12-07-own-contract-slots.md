# Hand trades take no LIVE contract slot (7 Dec 2026)

User, 7 Dec 2026: "there was some issue zerodha-1 live kite account why some trades didnt happen max 3". The user chose
option 1 (count only our own orders).

Branch `feature/own-contract-slots`, from `feature/concurrent-exits` (d13a641d). No schema or config change.

## What happened (GCP, read only)

Before every LIVE buy, the LIVE guard refuses a new contract when `maxOpenPositions` contracts are already held or
being bought. ZERODHA-1 runs `follower-risk.v23`, where that limit is 3. The guard counted **every** MIS derivative in
the Kite order book. Four contracts bought by hand in Kite filled the slots:

- SENSEX 84000 CE
- NIFTY 25700 PE
- NIFTY 25750 CE
- NIFTY 25800 PE

So the guard refused 5 ma-cross entries. Results on the PAPER accounts (26/27), scaled to ZERODHA-1's size, gross:

| Time | Refused | Result on PAPER (26/27) | Scaled to Z1 |
|---|---|---|---|
| 11:42 | NIFTY 25750 PE ×1560 | TIME_60 | ≈ +0.1K |
| 11:45 | SENSEX 83900 PE ×280 | TARGET | ≈ +39.7K |
| 13:27 | NIFTY 25750 PE ×1495 | EARLY_FAIL_15 | ≈ −14.4K |
| 13:39 | SENSEX 83900 PE ×280 | STOP | ≈ −8.0K |
| 14:21 | SENSEX 83900 PE ×160 | STOP | ≈ −8.4K |

Net ≈ +9K gross. The same hand trades also stopped the account on a reconciliation difference 5 times, at 09:34, 10:17,
10:36, 11:52 and 15:10. This change does not affect those stops.

## Change

`LiveGuard.ourContracts`: a contract takes a slot only through our own OMS's orders. Those are the ones tagged
`F<intent><role><attempt>…`, the same tag every gateway (Kite, Kotak, Upstox, Groww) returns. A contract counts when:

- one of our buys there is still working; or
- our filled buys less our filled sells there are still held, counting at most what the account holds in our product.
  So our contract sold by hand frees its slot.

A hand trade (no tag) or another app's order (a different tag) takes no slot. A hand NRML trade already took none
(16 Nov 2026). The never-short check and the short-across-products check still read every order. The refusal now reads
"max N contracts of ours held or being bought".

Trade-off: the account can now hold our N contracts plus any number of hand contracts. Kite's own margin check still
applies.

## Tests

- `LiveGuardTest.handMisTradesTakeNoSlotOursStill`: hand MIS trades and another app's orders take no slot. Our held
  contract and our working buy each take one. A contract already ours takes no new slot. Our contract sold by hand frees
  its slot.
- `aThirdContractIsRefused`: updated to real tags (`F1E1`). `F1` was never a tag our OMS sends.
