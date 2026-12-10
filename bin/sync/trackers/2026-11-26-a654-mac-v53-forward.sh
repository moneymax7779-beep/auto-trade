#!/bin/bash
# A-654 (user 26 Nov 2026: "yes, set up the mac-v53 PAPER shadow"): forward record of A-653. Each new own-capture tick
# day the daily sync loads, two shared-capital replays exactly as A-653's arms: LFH = the deployed live set (etr-v1,
# mac-v34, obc-v31, wbr-v29, sbr-v27, mco-v8, F1 obc-v31lvoirhh; risk v64, features v15, Rs 5 L, NIFTY + SENSEX) and
# MT4 = the same with mac-v34 replaced in place by mac-v53 (setup.min_target_atr 4.0). Image
# autotrade-trading-core:a654-frozen (= a653: worktree ../auto-trade-a653, branch research/a653-mac-min-target,
# uncommitted), config frozen in $A654/config. Days from 26 Nov 2026. Read ONCE at 10 days where the two arms'
# ma-cross trade lists differ, or at 40 forward days. Usage: 2026-11-26-a654-mac-v53-forward.sh YYYY-MM-DD
set -u
DAY=$1
A654="${A654_OUT:-$HOME/.autotrade-sync/a654}"; IMG=a654-frozen
CONF="${A654_CONFIG:-$HOME/.autotrade-sync/a654/config}"
GATE=/Users/satyasiripuram/.autotrade-sync/bin/replay-slot   # launchd may not run scripts under ~/Desktop
CSV="$A654/forward.csv"; TRADES="$A654/trades.csv"; mkdir -p "$A654/logs"
S=config/strategy
POST=$S/oi-burst-cross.v31.yaml,$S/wall-break-rider.v29.yaml,$S/session-break-retest.v27.yaml,$S/ma-cross-open.v8.yaml,$S/oi-burst-cross.v31lvoirhh.yaml
F_LFH=$S/expiry-trend-rider.v1.yaml,$S/ma-cross.v34.yaml,$POST
F_MT4=$S/expiry-trend-rider.v1.yaml,$S/ma-cross.v53.yaml,$POST
[[ "$DAY" < "${A654_FROM:-2026-11-26}" ]] && { echo "A-654 forward: $DAY is before the first forward day (26 Nov); not recorded"; exit 0; }
[ -f "$CSV" ] || echo "day,arm,session,positions,wins,net,costs,kill_switches,mac_net" > "$CSV"
[ -f "$TRADES" ] || echo "day,arm,strategy,underlying,side,symbol,opened,closed,exit_reason,lots,quantity,entry,exit,net" > "$TRADES"
if grep -q "^$DAY,LFH," "$CSV"; then
  echo "A-654 forward: $DAY already recorded"; exit 0
fi
AT="docker exec -i autotrade-postgres psql -U autotrade -d autotrade -X -q -At"
run() {   # arm strategy-files -> sets ROW, appends trades to the day's tmp file
  local arm=$1 files=$2 LOGF="$A654/logs/$DAY-$1.log"
  docker image inspect "autotrade-trading-core:$IMG" >/dev/null 2>&1 || { echo "A-654 forward: image $IMG missing"; exit 1; }
  REPLAY_SLOT_LABEL=a654fwd-$arm-$DAY $GATE docker run --rm --network autotrade_default -e TZ=Asia/Kolkata \
    -e AUTOTRADE_DB_URL=jdbc:postgresql://postgres:5432/autotrade -e AUTOTRADE_DB_PASSWORD=autotrade \
    -e ZT_SOURCE_URL=jdbc:postgresql://postgres:5432/zt_archive -e ZT_SOURCE_USER=autotrade -e ZT_SOURCE_PASSWORD=autotrade \
    -e ZT_SOURCE_PASSWORD_FILE=/nonexistent -e AUTOTRADE_CODE_VERSION=a654fwd-$arm -v "$CONF:/app/config:ro" \
    -e AUTOTRADE_REPLAY_CACHE_DIR=/cache -v /Volumes/T7/autotrade-replay-cache:/cache \
    "autotrade-trading-core:$IMG" --mode=replay --session="$DAY" --autotrade.trading.replay-source=own \
    --autotrade.trading.underlyings=NIFTY,SENSEX \
    --autotrade.trading.replay-equity=500000 --autotrade.trading.risk-file=config/risk/paper-risk.v64.yaml \
    --autotrade.trading.features-file=config/features/features.v15.yaml \
    --autotrade.trading.strategy-files=$files --spring.flyway.enabled=false > "$LOGF" 2>&1 < /dev/null
  local SUMMARY SID KS
  SUMMARY=$(grep -h "session summary" "$LOGF" | tail -1 | sed 's/.*session summary: //')
  SID=$(grep -ho "trading session [0-9]* (PAPER_REPLAY" "$LOGF" | awk '{print $3}')
  case "$SUMMARY" in
    ""|*"events=0,"*) echo "A-654 forward: $DAY $arm replay incomplete (${SUMMARY:-no summary}); day NOT recorded, see $LOGF"; exit 1;;
  esac
  KS=$(echo "$SUMMARY" | sed -n 's/.*killSwitches=\[\([^]]*\)\].*/\1/p' | tr -d ' ' | tr ',' ';')
  ROW="$DAY,$arm,$SID,$($AT -F, -c "select count(*), count(*) filter (where net > 0), coalesce(round(sum(net)), 0), coalesce(round(sum(costs)), 0) from trade.position where session_id = $SID and quantity > 0"),$KS,$($AT -c "select coalesce(round(sum(net)), 0) from trade.position where session_id = $SID and strategy_id = 'ma-cross' and quantity > 0")"
  $AT -F, -c "select '$DAY', '$arm', strategy_id, underlying, option_side, symbol, to_char(opened_at at time zone 'Asia/Kolkata','HH24:MI'), to_char(closed_at at time zone 'Asia/Kolkata','HH24:MI'), exit_reason, quantity / lot_size, quantity, round(average_cost::numeric,2), round(average_exit::numeric,2), round(net) from trade.position where session_id = $SID and quantity > 0 order by opened_at, id" >> "$TRADES.$DAY.tmp"
}
rm -f "$TRADES.$DAY.tmp"
run LFH "$F_LFH"; R_B=$ROW
run MT4 "$F_MT4"; R_M=$ROW
echo "$R_B" >> "$CSV"; echo "$R_M" >> "$CSV"
cat "$TRADES.$DAY.tmp" >> "$TRADES" 2>/dev/null; rm -f "$TRADES.$DAY.tmp"
NB=$(echo "$R_B" | cut -d, -f6); NM=$(echo "$R_M" | cut -d, -f6)
MB=$(echo "$R_B" | cut -d, -f9); MM=$(echo "$R_M" | cut -d, -f9)
# a day "differs" when the two arms' ma-cross trade lists differ (not only their nets)
DIFF=$(awk -F, -v d="$DAY" 'NR>1 && $1==d && $3=="ma-cross" {k=$4 FS $5 FS $6 FS $7 FS $8 FS $9 FS $10 FS $11 FS $12 FS $13 FS $14; if ($2=="LFH") c[k]++; else l[k]++}
  END {for (k in c) if (c[k]!=l[k]) {print "yes"; exit} for (k in l) if (c[k]!=l[k]) {print "yes"; exit} print "no"}' "$TRADES")
echo "$DAY,$DIFF" >> "$A654/differs.csv"
N=$(grep -c ",yes$" "$A654/differs.csv" | tr -d ' '); D=$(cut -d, -f1 "$A654/differs.csv" | sort -u | wc -l | tr -d ' ')
echo "A-654 forward $DAY: LFH net $NB (mac $MB) | MT4 net $NM (mac $MM; $((NM - NB)) total, $((MM - MB)) mac vs LFH); mac differs: $DIFF; changed days $N of 10, forward days $D of 40 (read once at either)"
