#!/bin/bash
# prune-decisions.sh [days, default 21] [--dry-run]
# 5 Dec 2026 (user: "go ahead with 3"): research replays write every decision snapshot to trade.decision (22 GB). Deletes
# the trade.decision rows of PAPER_REPLAY sessions started more than N days ago, in batches of 200 sessions, then VACUUM
# ANALYZE so the space is reused (the table stops growing; it does not shrink on disk). Keeps everything else: the
# sessions, orders, fills, positions, candidates and rejections of every replay, and every PAPER_LIVE row.
set -u
DAYS=${1:-21}; DRY=0; [ "${2:-}" = "--dry-run" ] && DRY=1
P="docker exec -i autotrade-postgres psql -U autotrade -d autotrade -At -v ON_ERROR_STOP=1"
log() { echo "$(date '+%F %T') $*"; }
ids=$($P -c "select s.id from trade.session s where s.mode = 'PAPER_REPLAY' and s.status <> 'RUNNING'
             and s.started_at < now() - interval '$DAYS days'
             and exists (select 1 from trade.decision d where d.session_id = s.id) order by s.id") || { log "prune: query failed"; exit 1; }
n=$(echo "$ids" | grep -c . || true)
if [ "$n" = 0 ]; then log "prune: no PAPER_REPLAY session older than $DAYS days has decision rows"; exit 0; fi
log "prune: $n PAPER_REPLAY sessions older than $DAYS days have decision rows (dry-run=$DRY)"
[ $DRY = 1 ] && exit 0
total=0
while read -r batch; do
  [ -z "$batch" ] && continue
  d=$($P -c "with x as (delete from trade.decision where session_id = any('{$batch}'::bigint[]) returning 1) select count(*) from x") || { log "prune: delete failed"; exit 1; }
  total=$((total + d))
done < <(echo "$ids" | paste -sd, - | tr ',' '\n' | awk '{b = b (b ? "," : "") $0} NR % 200 == 0 {print b; b = ""} END {if (b) print b}')
log "prune: deleted $total decision rows"
$P -c "vacuum (analyze) trade.decision" >/dev/null && log "prune: vacuum done, trade.decision $($P -c "select pg_size_pretty(pg_total_relation_size('trade.decision'))")"
