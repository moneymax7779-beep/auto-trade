# News awareness: know what is happening, never trade on it

2 Dec 2026. Request (user): "How can we make best news analysis and from where we get the latest accurate news that
impacts market — idea is not to trade based on the news, but to be aware for my understanding, cautious about."

## 1. Scope and the one hard rule

- **Goal:** the user knows, at a glance and on Telegram, what scheduled events are due, when something has moved the
  market, and the most likely reason, with a source and a time for every claim.
- **Never:** news is not an input to any strategy, risk rule, kill switch or order. No code in `features/`, `strategy-*`,
  `risk/`, `oms/` or `execution/` reads the news tables. Any later wish to act on it is a separate, registered ledger
  test (A-number), not part of this plan.
- **No direction calls.** No UP/DOWN arrow on any headline.

## 2. What we already know (evidence)

From zt-mcp-forecast (old app), measured, not designed:

| What it tried | Result | Source |
|---|---|---|
| Rule-based headline direction (rate cut → UP, tariffs → DOWN …) | 14 of 28 matched NIFTY's next move (p 0.58): a coin flip | `zt-mcp-forecast/docs/reviews/2026-10-30-market-news-impact-preregistration.md` |
| "MAJOR" headline → bigger move | median 30-min move 0.47× normal; 1 of 5 above normal | same |
| Same headline, minutes apart | tagged UP and DOWN | `2026-10-01-system-post-mortem.md` §5 |
| "Tradable" items | Shein results, a SIP-returns opinion piece | same |
| LLM advisor using news | −₹173/lot, t −2.78 | same, §4 |

Lesson: **importance cannot be judged from headline text.** The market decides what mattered; news explains why.

What auto-trade already has:

- Scheduled events: `events:` in `config/exchange/nse-bse-sessions.v3.yaml` (RBI MPC, FOMC, US CPI, Budget).
- Overnight cues: GIFT Nifty and participant OI (`V20__gift_nifty_and_participant_oi.sql`, `CueFeatures`).
- Live NIFTY/SENSEX index, futures (price, volume, OI), India VIX, options ticks.
- Telegram: `TelegramNotifier`, the audit-row → alert pattern (`ExecutionAlerts`), per-member chats.
- Claude without an API key: the AI shadow trader's `claude -p` (no tools, `--json-schema`) pattern.

## 3. Design: four layers

### Layer 1: scheduled events (accurate by definition)

- New versioned file `config/events/market-events.v1.yaml` (events move out of the exchange-sessions file; that file
  keeps sessions and holidays only, in its next version).
- Each event: date, IST time (or window), name, kind, source URL, `confirmed: true|false`.
- Kinds and examples:
  - India: RBI MPC decision (10:00) and minutes, CPI, GDP, Union Budget, election results, SEBI board / F&O rule changes.
  - US: FOMC decision and press conference, CPI, jobs report, US market holidays (thin overnight cues).
  - Index weights' results: Reliance, HDFC Bank, ICICI Bank, Infosys, TCS, Bharti Airtel, L&T, ITC (date and before /
    after market).
  - Index mechanics: NIFTY / SENSEX expiries, MSCI and FTSE rebalance days (closing-auction flows).
- Updated by hand once a month from the official calendars (RBI, Fed, MoSPI, BLS, NSE corporate-results calendar), each
  change a new version.

### Layer 2: official sources (slow, never wrong)

| Source | What | How (verify each in N1) |
|---|---|---|
| RBI | press releases, policy statements | RSS / press-release page |
| SEBI | circulars, press releases | RSS |
| PIB (Government of India) | policy, tax, tariff announcements | RSS, Finance / Commerce ministries only |
| NSE | circulars (margins, F&O bans, halts), corporate announcements of the top 8 weights | announcements pages |
| BSE | corporate announcements (SENSEX weights) | announcements page |
| US Fed, BLS | FOMC statement, CPI and jobs releases | RSS |
| NSE FII/DII provisional | daily cash flows (evening) | the daily report |

Polled every 1–5 minutes in market hours (slower outside), politely, within each site's terms. Official beats media
when they disagree.

### Layer 3: market-move detector (decides what is important)

Inputs we already capture. A **flag** fires when any of these is unusual **for that minute of the day**:

- NIFTY or SENSEX future: |1-min return| or |5-min return| above its 99.5th percentile for that clock minute.
- India VIX: 5-min change above its 99.5th percentile.
- Futures volume: 1-min volume above its 99.5th percentile for that minute (RVOL).
- Pre-open (08:30–09:15): GIFT Nifty move vs previous NIFTY close, crude, USDINR, US futures beyond set bands.

Rules:

- Percentiles are computed **after the close** from stored tick days (never heavy reads in market hours, CLAUDE.md), and
  frozen in a versioned file `config/news/move-detector.v1.yaml`.
- One flag per 10 minutes per index (no storms). Target: 0–3 flags on an ordinary day.
- A flag pulls the headlines and official items of the last 15 minutes and asks "why?" (Layer 5).
- A big headline with no market move is shown in the feed, never alerted.

### Layer 4: headline wire (fast, noisy: context only)

- Free: Google News RSS restricted to an allowlist of publishers (Reuters, Business Standard, Mint, Economic Times
  Markets, Moneycontrol, CNBC-TV18), plus their own section RSS feeds.
- Paid (optional, later): Reuters / Bloomberg feeds. Not needed for awareness.
- Not used: X/Twitter, Telegram channels, forums (rumours are what we want to avoid acting on).
- Relevance filter: keep an item only if it names something that moves the index: RBI, Fed, SEBI, Budget, tax, tariff,
  crude, rupee, FII/DII, war / ceasefire, US yields / US indices, the top 8 index weights. Everything else dropped.
- Every item tagged **OFFICIAL / WIRE / MEDIA**, de-duplicated (same story from five outlets is one item with five
  links), corrections and retractions kept linked to the original.
- Stored: headline, publisher, link, published time, seen time. **No article bodies** (copyright; we link out).

### Layer 5: Claude summaries (explain, never predict)

Three kinds, each a `claude -p` call with no tools and a JSON schema:

1. **Pre-open brief, 08:45:** overnight US, GIFT Nifty vs close, crude, rupee, today's Layer-1 events with times, top 5
   relevant items.
2. **Move explanation, on a Layer-3 flag:** "NIFTY fut −0.6 % in 4 min, VIX +8 %. Likely cause: <item, source, time>.
   Not confirmed." If nothing in the window explains it: "cause unknown".
3. **Post-close review, 15:45:** what moved the day (flags and their causes), FII/DII once published, tomorrow's events.

Rules:

- Every claim cites an item id from the input; a claim without a citation is dropped by code before sending.
- No direction, no "buy / sell / avoid", no confidence numbers.
- Headline text is **untrusted data**: control characters stripped, length-capped, wrapped as data in the prompt; the
  model has no tools and its output is plain text for a human.
- Budget: about 5–10 calls a day (2 scheduled + flags). If a call fails, the brief goes out without the summary
  (facts still listed); a billing / limit failure is one Telegram line, not a dark system.

## 4. Where it shows

- **Telegram:** pre-open brief, move explanations, post-close review; event-window reminders ("RBI policy 10:00 —
  expect a jump 09:55–10:30") 15 minutes before. One message per real event; nothing on quiet days.
- **Trading screen:** a thin banner during an event window or for 15 minutes after a flag, with the cause line and
  links. A "News" panel: today's events, flags, and the filtered feed by tier.
- **No automatic caution actions.** Strategy, risk, kill switch and order flow are unchanged. If the user later wants
  e.g. "no new manual entries in the 5 minutes after RBI", that is a separate decision and ledger test.

## 5. Build phases

| Phase | What | Done when |
|---|---|---|
| N0 | `market-events.v1.yaml` + event-window reminders and banner | December's RBI (4 Dec), FOMC (10 Dec), US CPI (10 Dec, 19:00 IST) each get a reminder at T−15 |
| N1 | Official-source and wire pollers, relevance filter, dedupe, tiers; Flyway tables `news.item`, `news.source` (next free version on main; V66/V67 are taken) | 5 market days of feed with no duplicate stories and every item linked |
| N2 | Move detector: after-close percentile job, frozen v1 file, live flags | Registered check below passes |
| N3 | Claude briefs and move explanations on Telegram | 5 market days: every claim cited; no direction words (code check) |
| N4 | News panel on the trading screen | user sign-off |

Each phase is its own branch and PR; nothing touches `execution/` or `strategy-*`.

## 6. Checks (registered before building, descriptive only)

The detector is a usefulness check, not a profit test:

- **Recall on known events:** on stored tick days that had a scheduled release in market hours (RBI MPC decisions,
  Budget day, large-weight results), the detector flags within 5 minutes of the release on at least 70 % of them.
- **Quiet on ordinary days:** median flags per ordinary day ≤ 2, and no day > 6.
- **Explanation quality (N3, by hand):** over the first 20 flags, the user marks each explanation right / wrong /
  unknown; the cited item must exist and predate the move.

If recall fails, thresholds change only as a new detector version, re-checked on the same days.

## 7. Risks

- **Over-trust:** a confident-sounding cause can be wrong. Every message says "likely" and shows the source and time.
- **Source outages / format changes:** each poller reports its last success; a source silent for 30 minutes in market
  hours is one Telegram line.
- **Prompt injection via headlines:** data-only prompts, no tools, citation check in code.
- **Copyright and terms:** headlines and links only; respect robots and rate limits; no scraping behind logins.
- **Scope creep into trading:** enforced by the module boundary in §1 (a test fails if a strategy or risk module
  depends on the news package).

## 8. Open decisions for the user

1. Which Telegram chat gets briefs: admin only, or members too?
2. Is a paid wire (Reuters / Bloomberg) worth it later, or free sources only?
3. Run on GCP (always on) or the Mac?

## 9. Built (2 Dec 2026, branch feature/news-n0)

N0–N4 in one change; the Claude summary layer (Layer 5) is replaced for now by deterministic texts (no API key on the
GCP workers): every alert lists facts with source and time, and "possible causes (not confirmed)" for a move.

| Plan | Built |
|---|---|
| Layer 1 events | `config/events/market-events.v1.yaml`, `MarketEvents`, `MarketEventReminders` (T−15 in market hours, 15:35 "before tomorrow's open"; the 08:40 list only when the news brief is off), banner |
| Layer 2/4 sources | `config/news/news-sources.v1.yaml`: RBI ×2, Fed (OFFICIAL), Reuters ×2 via Google News (WIRE), ET ×2, Business Standard, Mint, CNBC-TV18, Google News markets and SEBI-rules press (MEDIA). BLS (403), PIB (Hindi / redirect) and the SEBI feed (incomplete TLS chain for Java) left out |
| Relevance | `news` module `Topics`: 14 topics, noise list, importance 1–3; wraps, previews, questions and speculation capped at 1; routine official notices (auctions, directions, schedules) at 1. Checked on the 2 Dec live feeds: 230 of 635 items kept |
| Stories | `Stories`: word-set Jaccard ≥ 0.5 within 12 h |
| Layer 3 detector | `MoveDetector`: 1-/5-min future change, VIX 5-min change, volume, vs the 99th percentile of the last 20 sessions at minutes ±5, with floors; bars in `news.minute_bar` from `md.future_tick` / `md.index_tick` after 15:50 (and the last 25 sessions backfilled outside market hours) |
| Alerts | OFFICIAL (importance 2+), IMPORTANT (3), DEVELOPING (2+ and 3+ outlets in the hour), MOVE, BRIEF (08:45, 15:45), SOURCE (a feed down 30 min, owner only). Once per key across restarts, ≤ 10 an hour, none 22:00–07:00 |
| Audience | the owner's Telegram chat always; people who choose ALL or IMPORTANT on the News page (their linked chat and phone) |
| Screen | `/news` page (owner and members), banner for events and moves |
| Schema | `V68__news.sql` (V66/V67 are other branches'); the service waits for it |

On only where `AUTOTRADE_NEWS=true` (docker-compose.gcp.yml's execution worker), so the Mac and GCP never both send.
