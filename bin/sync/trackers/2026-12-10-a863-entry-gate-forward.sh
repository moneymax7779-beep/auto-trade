#!/bin/bash
# A-863 (user 10 Dec 2026: "yes set up the two shadow versions"): forward PAPER shadow of the two A-861 entry-moment
# leads. Each new own-capture tick day the daily sync loads, the PAPER-1 live set (etr-v1, mac-v53, obc-v31, wbr-v47,
# sbr-v28, mco-v8t4, obc-v31lvoirhe, swr-v15h; paper-risk v78, Rs 5 L, features v15, exchange v3+v4, NIFTY + SENSEX) is
# replayed three times on image autotrade-trading-core:a863-gate (branch research/a863-entry-gates, ../auto-trade-a863):
#   C  = no gate (control)
#   F1 = --autotrade.trading.entry-gate=range_pos::0.613      (skip entries low in the day's range for the trade's side)
#   F4 = --autotrade.trading.entry-gate=move60:0.041:0.142    (skip entries after a small 60-min move with the trade)
# Config frozen in $A863/config. Days from 10 Dec 2026. Read ONCE at 25 forward days (rule in the ledger row A-863).
# Usage: 2026-12-10-a863-entry-gate-forward.sh YYYY-MM-DD      (a day already recorded is skipped)
set -u
DAY=$1
A863="${A863_OUT:-$HOME/.autotrade-sync/a863}"; IMG=a863-gate
CONF="${A863_CONFIG:-$A863/config}"
GATE=/Users/satyasiripuram/.autotrade-sync/bin/replay-slot   # launchd may not run scripts under ~/Desktop
CSV="$A863/forward.csv"; TRADES="$A863/trades.csv"; REFUSED="$A863/refused.csv"; mkdir -p "$A863/logs"
S=config/strategy
FILES=$S/expiry-trend-rider.v1.yaml,$S/ma-cross.v53.yaml,$S/oi-burst-cross.v31.yaml,$S/wall-break-rider.v47.yaml,$S/session-break-retest.v28.yaml,$S/ma-cross-open.v8t4.yaml,$S/oi-burst-cross.v31lvoirhe.yaml,$S/sweep-reclaim.v15h.yaml
EX=config/exchange/nse-bse-sessions.v3.yaml,config/exchange/nse-bse-sessions.v4.yaml
[[ "$DAY" < "${A863_FROM:-2026-12-10}" ]] && { echo "A-863 forward: $DAY is before the first forward day (10 Dec); not recorded"; exit 0; }
[ -f "$CSV" ] || echo "day,arm,session,positions,wins,net,costs,kill_switches,refused_entries" > "$CSV"
[ -f "$TRADES" ] || echo "day,arm,strategy,underlying,side,symbol,opened,closed,exit_reason,lots,quantity,entry,exit,net" > "$TRADES"
[ -f "$REFUSED" ] || echo "day,arm,time,strategy,underlying,intent,reason" > "$REFUSED"
if grep -q "^$DAY,C," "$CSV"; then
  echo "A-863 forward: $DAY already recorded"; exit 0
fi
AT="docker exec -i autotrade-postgres psql -U autotrade -d autotrade -X -q -At"
docker image inspect "autotrade-trading-core:$IMG" >/dev/null 2>&1 || { echo "A-863 forward: image $IMG missing"; exit 1; }
run() {   # arm gate-rule -> sets ROW; appends trades / refusals to the day's tmp files
  local arm=$1 rule=$2 LOGF="$A863/logs/$DAY-$1.log" GATEARG=""
  [ -n "$rule" ] && GATEARG="--autotrade.trading.entry-gate=$rule"
  for i in 1 2 3; do
    REPLAY_SLOT_LABEL=a863fwd-$arm-$DAY $GATE docker run --rm --network autotrade_default -e TZ=Asia/Kolkata \
      -e AUTOTRADE_DB_URL=jdbc:postgresql://postgres:5432/autotrade -e AUTOTRADE_DB_PASSWORD=autotrade \
      -e ZT_SOURCE_URL=jdbc:postgresql://postgres:5432/zt_archive -e ZT_SOURCE_USER=autotrade -e ZT_SOURCE_PASSWORD=autotrade \
      -e ZT_SOURCE_PASSWORD_FILE=/nonexistent -e AUTOTRADE_CODE_VERSION=a863fwd-$arm -v "$CONF:/app/config:ro" \
      -e AUTOTRADE_REPLAY_CACHE_DIR=/cache -v /Volumes/T7/autotrade-replay-cache:/cache \
      "autotrade-trading-core:$IMG" --mode=replay --session="$DAY" --autotrade.trading.replay-source=own \
      --autotrade.trading.underlyings=NIFTY,SENSEX --autotrade.trading.replay-equity=500000 \
      --autotrade.trading.risk-file=config/risk/paper-risk.v78.yaml \
      --autotrade.trading.features-file=config/features/features.v15.yaml --autotrade.trading.exchange-file=$EX \
      --autotrade.trading.strategy-files=$FILES --spring.flyway.enabled=false --autotrade.trading.regime-snapshots=true \
      $GATEARG > "$LOGF" 2>&1 < /dev/null
    grep -q "Cannot connect to the Docker daemon" "$LOGF" || break; sleep 20
  done
  local SUMMARY SID KS NREF
  SUMMARY=$(grep -h "session summary" "$LOGF" | tail -1 | sed 's/.*session summary: //')
  SID=$(grep -ho "trading session [0-9]* (PAPER_REPLAY" "$LOGF" | awk '{print $3}')
  case "$SUMMARY" in
    ""|*"events=0,"*) echo "A-863 forward: $DAY $arm replay incomplete (${SUMMARY:-no summary}); day NOT recorded, see $LOGF"; exit 1;;
  esac
  if [ -n "$rule" ] && ! grep -q "entry gate ON" "$LOGF"; then
    echo "A-863 forward: $DAY $arm ran without its gate (no 'entry gate ON' in the log); day NOT recorded"; exit 1
  fi
  KS=$(echo "$SUMMARY" | sed -n 's/.*killSwitches=\[\([^]]*\)\].*/\1/p' | tr -d ' ' | tr ',' ';')
  # log line: "<time> <underlying> <strategy> ENTER CE REJECTED: entry gate (A-863): ..."
  grep -ho "[0-9:.]* [A-Z]* [^ ]* ENTER [CP]E REJECTED: entry gate (A-863).*" "$LOGF" \
    | awk -v d="$DAY" -v a="$arm" '{r=$0; sub(/.*REJECTED: /,"",r); gsub(/,/,";",r); print d","a","$1","$3","$2","$4" "$5","r}' >> "$REFUSED.$DAY.tmp"
  NREF=$(grep -c "REJECTED: entry gate (A-863)" "$LOGF" | tr -d ' ')
  ROW="$DAY,$arm,$SID,$($AT -F, -c "select count(*), count(*) filter (where net > 0), coalesce(round(sum(net)), 0), coalesce(round(sum(costs)), 0) from trade.position where session_id = $SID and quantity > 0"),$KS,$NREF"
  $AT -F, -c "select '$DAY', '$arm', strategy_id, underlying, option_side, symbol, to_char(opened_at at time zone 'Asia/Kolkata','HH24:MI'), to_char(closed_at at time zone 'Asia/Kolkata','HH24:MI'), exit_reason, quantity / lot_size, quantity, round(average_cost::numeric,2), round(average_exit::numeric,2), round(net) from trade.position where session_id = $SID and quantity > 0 order by opened_at, id" >> "$TRADES.$DAY.tmp"
}
rm -f "$TRADES.$DAY.tmp" "$REFUSED.$DAY.tmp"
run C "";                      R_C=$ROW
run F1 "range_pos::0.613";     R_F1=$ROW
run F4 "move60:0.041:0.142";   R_F4=$ROW
printf '%s\n%s\n%s\n' "$R_C" "$R_F1" "$R_F4" >> "$CSV"
cat "$TRADES.$DAY.tmp" >> "$TRADES" 2>/dev/null; cat "$REFUSED.$DAY.tmp" >> "$REFUSED" 2>/dev/null
rm -f "$TRADES.$DAY.tmp" "$REFUSED.$DAY.tmp"
NC=$(echo "$R_C" | cut -d, -f6); N1=$(echo "$R_F1" | cut -d, -f6); N4=$(echo "$R_F4" | cut -d, -f6)
D=$(awk -F, 'NR>1 && $2=="C"' "$CSV" | wc -l | tr -d ' ')
echo "A-863 forward $DAY: C $NC | F1 $N1 ($((N1 - NC)) vs C) | F4 $N4 ($((N4 - NC)) vs C); forward days $D of 25 (read once at 25)"
