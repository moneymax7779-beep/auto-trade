#!/bin/bash
# A-706 (user 28 Nov 2026: "set up orc-v2 as a separate PAPER forward test"): forward record of opening-range-
# continuation v2 on its OWN capital, after A-705 (in the shared live set it FAILS: capital-bound). Each new own-capture
# tick day the daily sync loads, one replay of orc-v2 alone, Rs 5 L, NIFTY + SENSEX, risk v69, features v15, exactly as
# A-701's screen. Image autotrade-trading-core:orc-a706-frozen (= 16c4205-local), config frozen in $A706/config.
# Days from 30 Nov 2026. Read ONCE at 30 orc trades or 40 forward days, whichever first.
# Usage: 2026-11-28-a706-orc-forward.sh YYYY-MM-DD
set -u
DAY=$1
A706="${A706_OUT:-$HOME/.autotrade-sync/a706}"; IMG=orc-a706-frozen
CONF="${A706_CONFIG:-$HOME/.autotrade-sync/a706/config}"
GATE=/Users/satyasiripuram/.autotrade-sync/bin/replay-slot   # launchd may not run scripts under ~/Desktop
CSV="$A706/forward.csv"; TRADES="$A706/trades.csv"; mkdir -p "$A706/logs"
[[ "$DAY" < "${A706_FROM:-2026-11-30}" ]] && { echo "A-706 forward: $DAY is before the first forward day (30 Nov); not recorded"; exit 0; }
[ -f "$CSV" ] || echo "day,session,positions,wins,net,costs,kill_switches" > "$CSV"
[ -f "$TRADES" ] || echo "day,strategy,underlying,side,symbol,opened,closed,exit_reason,lots,quantity,entry,exit,net" > "$TRADES"
grep -q "^$DAY," "$CSV" && { echo "A-706 forward: $DAY already recorded"; exit 0; }
docker image inspect "autotrade-trading-core:$IMG" >/dev/null 2>&1 || { echo "A-706 forward: image $IMG missing"; exit 1; }
AT="docker exec -i autotrade-postgres psql -U autotrade -d autotrade -X -q -At"
LOGF="$A706/logs/$DAY.log"
REPLAY_SLOT_LABEL=a706fwd-$DAY $GATE docker run --rm --network autotrade_default -e TZ=Asia/Kolkata \
  -e AUTOTRADE_DB_URL=jdbc:postgresql://postgres:5432/autotrade -e AUTOTRADE_DB_PASSWORD=autotrade \
  -e ZT_SOURCE_URL=jdbc:postgresql://postgres:5432/zt_archive -e ZT_SOURCE_USER=autotrade -e ZT_SOURCE_PASSWORD=autotrade \
  -e ZT_SOURCE_PASSWORD_FILE=/nonexistent -e AUTOTRADE_CODE_VERSION=a706fwd -v "$CONF:/app/config:ro" \
  -e AUTOTRADE_REPLAY_CACHE_DIR=/cache -v /Volumes/T7/autotrade-replay-cache:/cache \
  "autotrade-trading-core:$IMG" --mode=replay --session="$DAY" --autotrade.trading.replay-source=own \
  --autotrade.trading.underlyings=NIFTY,SENSEX \
  --autotrade.trading.replay-equity=500000 --autotrade.trading.risk-file=config/risk/paper-risk.v69.yaml \
  --autotrade.trading.features-file=config/features/features.v15.yaml \
  --autotrade.trading.strategy-files=config/strategy/opening-range-continuation.v2.yaml --spring.flyway.enabled=false > "$LOGF" 2>&1 < /dev/null
SUMMARY=$(grep -h "session summary" "$LOGF" | tail -1 | sed 's/.*session summary: //')
SID=$(grep -ho "trading session [0-9]* (PAPER_REPLAY" "$LOGF" | awk '{print $3}')
case "$SUMMARY" in
  ""|*"events=0,"*) echo "A-706 forward: $DAY replay incomplete (${SUMMARY:-no summary}); day NOT recorded, see $LOGF"; exit 1;;
esac
KS=$(echo "$SUMMARY" | sed -n 's/.*killSwitches=\[\([^]]*\)\].*/\1/p' | tr -d ' ' | tr ',' ';')
ROW="$DAY,$SID,$($AT -F, -c "select count(*), count(*) filter (where net > 0), coalesce(round(sum(net)), 0), coalesce(round(sum(costs)), 0) from trade.position where session_id = $SID and quantity > 0"),$KS"
$AT -F, -c "select '$DAY', strategy_id, underlying, option_side, symbol, to_char(opened_at at time zone 'Asia/Kolkata','HH24:MI'), to_char(closed_at at time zone 'Asia/Kolkata','HH24:MI'), exit_reason, quantity / lot_size, quantity, round(average_cost::numeric,2), round(average_exit::numeric,2), round(net) from trade.position where session_id = $SID and quantity > 0 order by opened_at, id" >> "$TRADES"
echo "$ROW" >> "$CSV"
read T N W <<< "$(awk -F, 'NR>1 {t+=$3; n+=$5; w+=$4} END {print t+0, n+0, w+0}' "$CSV")"
D=$(($(wc -l < "$CSV") - 1))
echo "A-706 forward $DAY: orc-v2 alone net $(echo "$ROW" | cut -d, -f5) ($(echo "$ROW" | cut -d, -f3) trades) | to date $T trades, $W won, net $N, $D of 40 days (read once at 30 trades or 40 days)"
