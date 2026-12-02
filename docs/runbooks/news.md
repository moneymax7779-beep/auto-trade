# News awareness: operations

Awareness only: no strategy, risk, kill-switch or order code reads news (`NewsBoundaryTest`). Plan and design:
`docs/plans/2026-12-02-news-awareness-plan.md`.

## Where it runs

- The execution worker (`app-execution`) on GCP, with `AUTOTRADE_NEWS=true` (docker-compose.gcp.yml). Off everywhere
  else by default, so two workers never send the same alerts.
- It waits for the `news` schema (V68, applied by trading-core at its start) and checks again every 5 minutes.
- Its own threads (`news-timer`, `news-reader`, `news-sender`) and its own database pool (`news`, 3 connections, 10 s
  query timeout): a slow site, a slow query or a slow Telegram never delays the worker's trading ticks or takes a
  connection a trading lane waits for. A failure to start news is logged and never stops the worker.

## Files

| File | What |
|---|---|
| `config/news/news-sources.vN.yaml` | feeds, tier, poll interval; a change is a new version (and `autotrade.news.sources-file`) |
| `config/events/market-events.vN.yaml` | scheduled events (RBI, Fed, US CPI, Budget); update monthly from the official calendars |

## What is kept

Only items of importance 2 or 3 are stored (user 2 Dec 2026: "keep only the important ones"); on the 2 Dec live feeds that
was 18 of 496 in 30 hours. Never kept: stock tips and picks, outlooks and "bias above" levels, previews, questions,
speculation and brokerage forecasts, commentary ("faces", "warns", "concerns"), other countries' markets, gold / silver
prices, ETFs and funds, and market wraps (the chart shows how the index moved).

- **3:** an RBI / Fed policy decision from the institution itself; a market-wide halt; results or a major event (deal,
  regulator, management, rating, accident, ban, block deal) at a NIFTY 50 stock of 4 %+ weight (HDFC Bank, ICICI Bank,
  Reliance, Bharti Airtel, L&T).
- **2:** other official releases (not routine notices); macro prints (US / India data, Budget, SEBI F&O rules) and
  policy decisions in the press; real shocks to crude, the rupee, trade or geopolitics; sharp global sell-offs; FII / DII
  flow figures; any event at the other NIFTY 50 stocks (all are F&O stocks), including orders and dividends.

NIFTY 50 names: `config/news/nifty-stocks.vN.yaml`; weights: the newest `config/reference/weights/nifty-50-*.csv`. When
the rules change, the stored items are re-tagged at the next start (what no longer qualifies is removed).

## What gets sent

To the owner's admin chat (`autotrade.news.owner-chat`, default true; it never goes to the admin phone push, which carries
kill-switch and exit alerts) and to each subscriber's own chat and phone by their level (a subscriber whose chat is the
admin chat is not sent it twice).

| Kind | When | Level |
|---|---|---|
| OFFICIAL | RBI / Fed release of importance 2+, not routine, with its own summary | ALL |
| IMPORTANT | importance 3: a policy decision, a market-wide halt | ALL, IMPORTANT |
| DETAIL | the first Reuters report on an official story sent in the last 15 min (says what was decided) | ALL, IMPORTANT |
| DEVELOPING | importance 2+ story carried by 3+ outlets within the hour (2+ for a NIFTY 50 stock's event) | ALL |
| MOVE | NIFTY / SENSEX future, VIX or volume beyond its usual for that minute; both indices in one message; what came out just before | ALL, IMPORTANT |
| BRIEF | 07:00 overnight digest (only if something was held), 08:45 pre-open (GIFT Nifty implied gap, today's events, stories), 15:45 post-close; event reminders 15 min before | ALL, IMPORTANT |
| SOURCE | a feed unreadable for 30 min in market hours (once a day per feed) | owner only |

Each message is sent once (`news.alert_log` key). Only MOVE and DEVELOPING share the hourly cap (10): an official
decision is never capped. Nothing 22:00–07:00 IST: held messages are logged as QUIET and sent together at 07:00. A move
or developing story that could not be sent within 5 minutes (Telegram down) is not sent late; others are marked
"(delayed n min)". The News page shows what was sent and what was held back.

## Checks

```sql
select source_id, last_ok, failures, last_error from news.source_state order by source_id;
select kind, count(*) from news.alert_log where sent_at > now() - interval '1 day' group by 1;
select underlying, session_date, minute, kind from news.move_flag order by created_at desc limit 10;
select underlying, count(distinct session_date) from news.minute_bar group by 1;   -- detector history (wants 20)
```

The News page (`/news`) shows the same: sources, sent today, moves, events.

## Turning it off

Set `AUTOTRADE_NEWS=false` for the execution service and restart it. Trading is unaffected either way.
