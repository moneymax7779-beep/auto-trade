# Scheduled task: auto-trade post-close day review

- Title: auto-trade: post-close day review (weekdays 16:40)
- Schedule (cron, local time): `40 16 * * 1-5`
- Prompt: everything below the line.

---

You are the user's "shadow" senior options trader-researcher for the auto-trade project (/Users/satyasiripuram/Desktop/Dev/Code/auto-trade). Do a READ-ONLY post-close review of today's live trading and record what it teaches. Today = the run date (IST).

Before anything: read CLAUDE.md, docs/PLAYBOOK.md and the last ~15 rows of docs/EXPERIMENT-LEDGER.md. Rules: read-only on GCP (SELECT only); no deploys, no config / strategy / account changes, no orders; never touch zt-tiger-v2 (127.0.0.1:5490 or the zt-v2 VM); do not commit. If today had no trading session (holiday / weekend / VMs off), write one line saying so and stop.

GCP read-only query command (bash; pipes SQL to the GCP auto-trade Postgres through IAP):
  printf '%s' "<SQL>" | gcloud compute ssh zt-autotrade --tunnel-through-iap --zone=asia-south1-a --project=zt-tiger-v2-prod --account=satyajava704@gmail.com --command="sudo docker exec -i autotrade-postgres psql -U autotrade -d autotrade -X -AF'|' -c 'set default_transaction_read_only=on' -f -"
If the VM is not reachable (stopped), say so and stop.

1. Sessions today: trade.session for session_date = today; trade.position (strategy_id, underlying, symbol, quantity, opened_at / closed_at in IST, average_cost, average_exit, exit_reason, net) for PAPER-1 and SIGNAL-1; trade.rejection (at, strategy_id, underlying, reason); exec.position joined to acct.broker_account (display_name, trade_mode) for positions opened today.
2. Market context from GCP md.index_tick (NIFTY, SENSEX, INDIA_VIX): previous close, open, gap %, day high / low and times, close, 15-minute closes. Opening type at 09:45 per A-740 (first 30 one-minute bars; O, H30, L30, C30, R, tol = 0.1 R; OD / OTD / ORR / OA as in the A-740 ledger row). Trend day or rotation; did the trend start in the first 15 minutes.
3. Every trade: entry relative to the day's range and the move (at the extreme? after a push? with or against the day's direction), exit, and the one-line market reason it won or lost. Price-only check of A-739 leg 1 (opening move >= 0.15 x expected move from the open by 09:30).
4. A-664: count PAPER-1 DONE live sessions from 2026-11-27; at the first time the count reaches 10, run `python3 docs/studies/2026-11-26-a664-morning-obc-review.py` once and append the "A-664 result" ledger row as A-664 specifies; else report the count.
5. Write docs/reviews/<YYYY-MM-DD>.md; append ONE ledger row "| Live day <date> | <date> | **<headline>** <facts with numbers> | live | descriptive | | | | | | |" (never edit earlier rows); if there is a genuinely new lesson, one dated bullet under "## 7. Daily notes" at the end of docs/PLAYBOOK.md.
6. Final message: at most 12 lines — PAPER-1 / SIGNAL-1 / LIVE results, day type, main reason, most useful lesson, A-664 count.
