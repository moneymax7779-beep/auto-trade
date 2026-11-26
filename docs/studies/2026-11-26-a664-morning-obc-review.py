#!/usr/bin/env python3
"""A-664 forward review of the morning obc family (registered 26 Nov 2026, user: "set the review rule, commit").

Counts PAPER-1's live sessions on GCP from 27 Nov 2026 (status DONE). Trades = PAPER-1 positions of oi-burst-cross and
oi-burst-cross@obc-v31lvoirhe (FE) opened before 10:00 IST. After the 10th session the rule is read ONCE:
TRIGGERED when (sum of those trades' net) minus (the best single day's net, if positive) <= 0.
Triggered = put the morning obc-family budget cut / PAPER-only decision to the user; not triggered = no change.
Read-only: one SELECT over IAP ssh. Usage: python3 docs/studies/2026-11-26-a664-morning-obc-review.py
"""
import subprocess
import sys
from collections import defaultdict

FROM = '2026-11-27'
SESSIONS = 10
STRATS = ("oi-burst-cross", "oi-burst-cross@obc-v31lvoirhe")
SQL = f"""select s.session_date, coalesce(p.strategy_id, ''), coalesce(to_char(p.opened_at at time zone 'Asia/Kolkata','HH24:MI'), ''),
  coalesce(p.underlying, ''), coalesce(p.option_side, ''), coalesce(p.exit_reason, ''), coalesce(round(p.net)::text, '')
  from trade.session s left join trade.position p on p.session_id = s.id and p.quantity > 0
  where s.account = 'PAPER-1' and s.status = 'DONE' and s.session_date >= '{FROM}' order by 1, 3"""
cmd = ['gcloud', 'compute', 'ssh', 'zt-autotrade', '--tunnel-through-iap', '--zone=asia-south1-a', '--project=zt-tiger-v2-prod',
       '--account=satyajava704@gmail.com', '--command',
       'sudo docker exec autotrade-postgres psql -U autotrade -d autotrade -At -F"|" -c "' + SQL.replace('"', '\\"') + '"']
out = subprocess.run(cmd, capture_output=True, text=True)
rows = [l.split('|') for l in out.stdout.splitlines() if l.count('|') == 6]
if out.returncode and not rows:
    sys.exit(out.stderr[-400:])

days = sorted({r[0] for r in rows})[:SESSIONS]
morning, later, other = defaultdict(float), defaultdict(float), defaultdict(float)
trades = []
for day, strat, opened, und, side, why, net in rows:
    if day not in days or not strat:
        continue
    n = float(net or 0)
    if strat in STRATS and opened < '10:00':
        morning[day] += n
        trades.append(f'  {day} {opened} {strat[:30]:<30} {und:<6} {side} {why:<16} {n:>+10,.0f}')
    elif strat in STRATS:
        later[day] += n
    else:
        other[day] += n
total = sum(morning.values())
best = max(morning.items(), key=lambda kv: kv[1]) if morning else (None, 0.0)
without_best = total - max(best[1], 0.0)
print(f'A-664 morning obc-family review: {len(days)} of {SESSIONS} PAPER-1 sessions from {FROM}')
print('\n'.join(trades) or '  no morning obc-family trades yet')
print(f'morning obc-family {total:+,.0f} | best day {best[0]} {best[1]:+,.0f} | without it {without_best:+,.0f}')
print(f'(for context: obc-family from 10:00 {sum(later.values()):+,.0f}; rest of the set {sum(other.values()):+,.0f})')
if len(days) < SESSIONS:
    print('not read yet: waiting for 10 sessions')
else:
    print('RULE READ: ' + ('TRIGGERED - put the morning budget cut / PAPER-only decision to the user' if without_best <= 0
                           else 'not triggered - no change'))
