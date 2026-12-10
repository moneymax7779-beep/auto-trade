#!/bin/bash
# Daily GCP -> Mac market-data sync (user 15 Oct 2026: "build the automatic daily sync").
# For one session DAY (default: today, IST): waits until GCP has no RUNNING session (the live day and its shadow replays),
# starts bin/sync/vm-export-day.sh on zt-autotrade, then on the Mac:
#   own   - auto-trade's own capture (md.*), manifests, the instrument snapshot, VIX candles -> autotrade DB;
#   zt    - zt-tiger-v2's capture of the day -> the zt_archive scratch DB (replays read it as the zt source).
# GCP's trading records are not imported (user 15 Oct ~08:20: stop the import of live sessions).
# Each table: GCP's row count (.done marker) vs the Mac's for the day; equal = skipped; else the day's rows are replaced
# and the count checked. A copy of every dump stays on /Volumes/T7/autotrade-sync/DAY when the drive is mounted.
# Reads GCP only (and zt-tiger-v2 through its read-only role, after market hours); never changes GCP.
# Usage: daily-sync.sh [YYYY-MM-DD] [own,zt]. Installed by bin/sync/install.sh into ~/.autotrade-sync and run there by
# launchd (macOS does not let background jobs read ~/Desktop): logs, the lock and the dumps live under that folder.
set -u
HOME_DIR="${AUTOTRADE_SYNC_HOME:-$HOME/.autotrade-sync}"; mkdir -p "$HOME_DIR"; cd "$HOME_DIR" || exit 1
DAY=${1:-$(TZ=Asia/Kolkata date +%F)}; PARTS=${2:-own,zt}
OUT="$HOME_DIR/logs/$DAY"; mkdir -p "$OUT"; LOG="$OUT/sync.txt"
BK=/Volumes/T7/autotrade-sync/$DAY; { [ -d /Volumes/T7 ] && mkdir -p "$BK" 2>/dev/null && touch "$BK/.w" 2>/dev/null; } || BK="$OUT/dumps"; mkdir -p "$BK"
B=gs://zt-tiger-v2-prod-xfer/daily/$DAY; ACC=satyajava704@gmail.com
G="--tunnel-through-iap --zone=asia-south1-a --project=zt-tiger-v2-prod --account=$ACC"
export CLOUDSDK_CORE_DISABLE_PROMPTS=1
STORE="env CLOUDSDK_PYTHON=/opt/homebrew/bin/python3.12 gcloud storage"   # gcloud storage needs python 3.12 on this Mac
AT="docker exec -i autotrade-postgres psql -U autotrade -d autotrade -X -q -At -v ON_ERROR_STOP=1"
ZA="docker exec -i autotrade-postgres psql -U autotrade -d zt_archive -X -q -At -v ON_ERROR_STOP=1"
PROBLEMS=0
log() { echo "$(date '+%F %T') $*" | tee -a "$LOG"; }
notify() {   # Telegram (the app's bot settings); never prints the token
  [ -f "$HOME_DIR/bot.env" ] || return 0
  ( set -a; . "$HOME_DIR/bot.env"; set +a
    [ "${TELEGRAM_ENABLED:-true}" = "false" ] && exit 0
    curl -s -m 15 -o /dev/null "https://api.telegram.org/bot${TELEGRAM_BOT_TOKEN}/sendMessage" \
      --data-urlencode "chat_id=${TELEGRAM_CHAT_ID}" --data-urlencode "text=$1" ) || true
}
finish() { log "$1"; [ "${3:-}" = quiet ] || notify "auto-trade daily sync $DAY: $1"; rm -f "$HOME_DIR/.lock"; exit "${2:-0}"; }

# one run at a time; weekends and exchange holidays have no session
if [ -e "$HOME_DIR/.lock" ] && kill -0 "$(cat "$HOME_DIR/.lock")" 2>/dev/null; then
  log "another sync is running (pid $(cat "$HOME_DIR/.lock")); exiting"; exit 0
fi
echo $$ > "$HOME_DIR/.lock"
[ "$(date -j -f %F "$DAY" +%u)" -ge 6 ] && finish "weekend, nothing to sync" 0 quiet
# exchange holidays have no session either (user 25 Nov 2026, after 24 Nov, a holiday, ran and was reported FAILED): the
# list is the engine's config/exchange/nse-bse-sessions.v3.yaml, copied here by bin/sync/install.sh (launchd cannot read
# ~/Desktop). A year the file does not list yet is said in the log, and that year's holidays are not skipped.
CAL="$HOME_DIR/exchange-calendar.yaml"
if [ -f "$CAL" ]; then
  HOL=$(grep -E "^[[:space:]]*-[[:space:]]*\"$DAY\"" "$CAL" | sed -E 's/^[^#]*#[[:space:]]*//' | head -1)
  [ -n "$HOL" ] && finish "exchange holiday ($HOL), nothing to sync" 0 quiet
  grep -qE "^[[:space:]]*-[[:space:]]*\"${DAY:0:4}-" "$CAL" \
    || log "warning: $CAL lists no holidays for ${DAY:0:4}: holidays are not skipped (copy the new year's list)"
else
  log "warning: no exchange calendar at $CAL: holidays are not skipped (run bin/sync/install.sh)"
fi
H=$(TZ=Asia/Kolkata date +%H%M); TODAY=$(TZ=Asia/Kolkata date +%F)
if [ "$DAY" = "$TODAY" ] && [ "$H" -lt 1550 ]; then finish "too early: the session is not over (run after 15:50 IST)" 0 quiet; fi
docker exec autotrade-postgres pg_isready -q || finish "FAILED: local Docker/Postgres is not running" 1
log "start $DAY parts $PARTS"

# 1. wait for GCP to finish the live session and every shadow replay (up to 3 hours). No RUNNING session is not enough on
# its own: the shadows run one after another, and on 30 Oct the check fell between two of them at 16:23, 1 h 45 min
# before the last one ended (21 shadows took 15:40-18:09). vm-day-status.sh also counts the configured shadow files with
# no finished session yet; when that list cannot be read ('?'), two checks in a row with nothing running will do.
gcloud compute scp "$HOME_DIR/vm-day-status.sh" zt-autotrade:/tmp/vm-day-status.sh $G >> "$LOG" 2>&1 || finish "FAILED: scp" 1
R=; P=; idle=0
for i in $(seq 1 36); do
  S=$(gcloud compute ssh zt-autotrade $G --command="sudo bash /tmp/vm-day-status.sh $DAY" 2>/dev/null | tail -1)
  R=${S%% *}; P=${S##* }
  [ "$R" = 0 ] && [ "$P" = 0 ] && break
  if [ "$R" = 0 ] && [ "$P" = "?" ]; then idle=$((idle + 1)); [ "$idle" -ge 2 ] && break; else idle=0; fi
  log "GCP for $DAY: running '$R', shadow files still to run '$P' (check $i)"; sleep 300
done
[ "$R" = 0 ] || finish "FAILED: GCP still has a running session for $DAY after 3 hours" 1
[ "$P" = 0 ] || log "warning: shadow files without a finished session for $DAY: '$P' (a failed file, or the list was unreadable); syncing anyway"

# 2. start the export on the VM (detached), unless this day's export is already complete in the bucket
complete=1   # each requested part's last marker
case ",$PARTS," in *,own,*) $STORE ls "$B/ref.index_candle.done" --account=$ACC >/dev/null 2>&1 || complete=0;; esac
case ",$PARTS," in *,zt,*) $STORE ls "$B/zt.market_tick_records.done" --account=$ACC >/dev/null 2>&1 || complete=0;; esac
if [ "$complete" = 1 ]; then
  log "export already in the bucket"
else
  gcloud compute scp "$HOME_DIR/vm-export-day.sh" zt-autotrade:/tmp/vm-export-day.sh $G >> "$LOG" 2>&1 || finish "FAILED: scp" 1
  gcloud compute ssh zt-autotrade $G --command="sudo mkdir -p /srv/replays/daily; sudo setsid nohup bash /tmp/vm-export-day.sh $DAY $PARTS > /dev/null 2>&1 < /dev/null & echo started" >> "$LOG" 2>&1 \
    || finish "FAILED: could not start the VM export" 1
  log "VM export started"
fi
waitfor() {   # marker, up to 3 hours
  for i in $(seq 1 720); do
    $STORE ls "$1" --account=$ACC >/dev/null 2>&1 && return 0
    $STORE ls "$B/REFUSED" --account=$ACC >/dev/null 2>&1 && return 2
    sleep 15
  done
  return 1
}
load() {   # psql command, dump name, table, day filter[, SQL run before the delete (rows that reference this table)]
  local db=$1 name=$2 table=$3 where=$4 pre=${5:-} n got t0=$(date +%s)
  waitfor "$B/$name.done"; case $? in 0) ;; 2) log "$name: VM refused (market hours)"; PROBLEMS=$((PROBLEMS+1)); return;; *) log "$name: no export after 3 h"; PROBLEMS=$((PROBLEMS+1)); return;; esac
  n=$($STORE cat "$B/$name.done" --account=$ACC | tr -d '[:space:]')
  got=$($db -c "select count(*) from $table where $where")
  if [ "$n" = "$got" ]; then log "$name: $got rows already here, skipped"; return; fi
  $STORE cat "$B/$name.zst" --account=$ACC > "$BK/$name.zst" 2>>"$OUT/errors.txt" || { log "$name: download failed"; PROBLEMS=$((PROBLEMS+1)); return; }
  [ -n "$pre" ] && $db -c "$pre" >/dev/null 2>>"$OUT/errors.txt"
  $db -c "delete from $table where $where" >/dev/null 2>>"$OUT/errors.txt"
  zstd -dc "$BK/$name.zst" | $db -c "\\copy $table from stdin" 2>>"$OUT/errors.txt"
  got=$($db -c "select count(*) from $table where $where")
  if [ "$n" = "$got" ]; then log "$name: $got rows loaded ($(( $(date +%s)-t0 )) s)"; else log "$name: MISMATCH expected $n, have $got"; PROBLEMS=$((PROBLEMS+1)); fi
}
NEXT=$(date -j -v+1d -f %F "$DAY" +%F); PREV=$(date -j -v-1d -f %F "$DAY" +%F)

# 3. own capture (manifests first: md rows reference them)
case ",$PARTS," in *,own,*)
  load "$AT" md.load_manifest md.load_manifest "session_date = '$DAY'"
  for t in session_phase_event index_tick future_tick auction_tick constituent_tick oi_profile candle option_tick; do
    load "$AT" md.$t md.$t "session_date = '$DAY'"
  done
  load "$AT" ref.instrument_snapshot ref.instrument_snapshot "snapshot_date = '$DAY'" \
    "delete from ref.instrument where snapshot_id in (select id from ref.instrument_snapshot where snapshot_date = '$DAY')"
  load "$AT" ref.instrument ref.instrument "snapshot_id in (select id from ref.instrument_snapshot where snapshot_date = '$DAY')"
  load "$AT" ref.index_candle ref.index_candle "session_date = '$DAY'"
  $AT -c "select setval(pg_get_serial_sequence('md.load_manifest','id'), greatest((select max(id) from md.load_manifest), 1))" >/dev/null 2>&1
  $AT -c "select setval(pg_get_serial_sequence('ref.instrument_snapshot','id'), greatest((select max(id) from ref.instrument_snapshot), 1))" >/dev/null 2>&1
esac

# 3b. A-197 (S0 of the buy/sell plan, user 2026-10-24): the weekly NIFTY short-strangle forward record on the own capture
# just loaded (frozen rules; equity on a Rs 20 L paper account). 3c. A-209 (user 2026-10-24): live mac trades of the day,
# read from GCP (read-only), split by the previous session's India VIX close. Trackers are copied into $HOME_DIR/trackers
# by install.sh (launchd jobs cannot read ~/Desktop). Neither ever counts as a sync problem.
# Trackers OFF from 3 Dec 2026 (user: "make it permanent, no trackers, unless asked"): the sync loads the own capture
# and zt only. AUTOTRADE_TRACKERS=on runs every tracker below for one sync (e.g. AUTOTRADE_TRACKERS=on daily-sync.sh DAY own).
if [ "${AUTOTRADE_TRACKERS:-off}" != on ]; then
  case ",$PARTS," in *,own,*) log "trackers off (user 3 Dec 2026); AUTOTRADE_TRACKERS=on runs them";; esac
else
case ",$PARTS," in *,own,*)
  # Trackers run $NPAR at a time (user 2 Dec 2026: the sync took 20-26 h, 9.6 h of it trackers one after another).
  # Jobs that depend on each other stay one job: A-308 then A-317 (reads A-308's row), A-470 then A-475 (both SHADOW-1).
  NPAR=${SYNC_TRACKERS_PARALLEL:-3}
  throttle() { while [ "$(jobs -rp | wc -l | tr -d " ")" -ge "$NPAR" ]; do sleep 5; done; }
  TR="$HOME_DIR/trackers"; PY="env PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin A197_OUT=$HOME_DIR/a197 A209_OUT=$HOME_DIR/a209 /usr/bin/python3"
  # 3l/3m. A-470 (obc/wbr shadows) and A-475 (sbr v5/v13/v22 shadows) REMOVED 2 Dec 2026 (user: "no need to run them";
  # ~2 h a night). Their records stay in shadows-a470/ and shadows-sbr/; the block is in daily-sync.sh.bak-2026-12-02-parallel.
  # REMOVED 2 Dec 2026 (user: "stop A-327, A-554 and the old mac ones"): A-327 (wbr v2/v3/v6/v9/v19), A-554 (entry OI
  # flow; read point reached), A-308 + A-317 (mac-v9/v14 vs v1), A-345 (mac-v40 vs v34), A-484 (mac-v49 vs v34). Records
  # stay in their folders; the blocks are in daily-sync.sh.bak-2026-12-02-parallel.
  throttle; {
  if [ -f "$TR/2026-10-24-weekly-strangle-ticks.py" ]; then
    $PY "$TR/2026-10-24-weekly-strangle-ticks.py" forward > "$OUT/a197-forward.txt" 2>&1 \
      && log "A-197 forward: $(tail -1 "$OUT/a197-forward.txt")" || log "A-197 forward tracker failed (see $OUT/a197-forward.txt)"
  fi
  } &
  throttle; {
  if [ -f "$TR/2026-10-24-mac-vix-forward.py" ]; then
    gcloud compute ssh zt-autotrade $G --command="sudo docker exec autotrade-postgres psql -U autotrade -d autotrade -X -At -F, -c \"select s.session_date, s.id, p.underlying, p.option_side, to_char(p.opened_at at time zone 'Asia/Kolkata','HH24:MI'), p.net, p.average_cost * p.quantity from trade.position p join trade.session s on s.id = p.session_id where s.session_date = '$DAY' and s.mode = 'PAPER_LIVE' and s.account = 'PAPER-1' and p.strategy_id = 'ma-cross' and p.quantity > 0\"" 2>>"$OUT/errors.txt" > "$OUT/a209-mac.csv"
    RC=$?
    if [ $RC -ne 0 ]; then          # a failed read is not a day without mac trades: skip it, do not record it
      log "A-209 mac/VIX tracker skipped: reading GCP failed (exit $RC); the day is not recorded"
    else
      $PY "$TR/2026-10-24-mac-vix-forward.py" "$DAY" < "$OUT/a209-mac.csv" > "$OUT/a209-forward.txt" 2>&1 \
        && log "$(tail -1 "$OUT/a209-forward.txt")" || log "A-209 mac/VIX tracker failed (see $OUT/a209-forward.txt)"
    fi
  fi
  } &
  # 3d. A-243 (user 2026-10-26): A-242's S1 retest-bounce (calls + put mirror) on the own capture just loaded, frozen rules,
  # with the previous session's closing-squeeze flag and the own-expiry flag; read once at 40 trades.
  throttle; {
  if [ -f "$TR/2026-10-26-closing-squeeze-forward.py" ]; then
    env A243_OUT="$HOME_DIR/a243" PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin /usr/bin/python3 \
      "$TR/2026-10-26-closing-squeeze-forward.py" "$DAY" > "$OUT/a243-forward.txt" 2>&1 \
      && log "$(tail -1 "$OUT/a243-forward.txt")" || log "A-243 S1 forward tracker failed (see $OUT/a243-forward.txt)"
  fi
  } &
  # 3h. A-344 (user 2026-11-07: "i want this to run in shadow"): order-flow absorption reversal, frozen study rules, on the
  # NIFTY / SENSEX futures ticks just loaded; days from 9 Nov; read once at 20 confirmed trades. Same clean-load condition as 3e.
  throttle; {
  if [ -f "$TR/2026-11-07-absorption-reversal-forward.py" ]; then
    if [ "$PROBLEMS" -eq 0 ]; then
      env A344_OUT="$HOME_DIR/a344" PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin /usr/bin/python3 -I \
        "$TR/2026-11-07-absorption-reversal-forward.py" "$DAY" > "$OUT/a344-forward.txt" 2>&1 \
        && log "$(tail -1 "$OUT/a344-forward.txt")" || log "A-344 forward tracker failed (see $OUT/a344-forward.txt)"
    else
      log "A-344 forward skipped: the own capture of $DAY did not load cleanly ($PROBLEMS problem(s)); the day is not recorded"
    fi
  fi
  } &
  # 3i. A-346 (user 2026-11-08: "hook the A-346 tracker into daily-sync"): the live set of five (ecr-v11, etr-v1, mac-v34,
  # obc-v13, wbr-v13 last) vs the four without wbr-v13, one shared-capital session each on the own capture just loaded
  # (image wbr13-a346, config frozen in a346/config), days from 9 Nov; read once at 20 expiry days. Same clean-load condition as 3e.
  throttle; {
  if [ -f "$TR/2026-11-08-a346-liveset-wbr13-forward.sh" ]; then
    if [ "$PROBLEMS" -eq 0 ]; then
      env A346_OUT="$HOME_DIR/a346" PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin /bin/bash \
        "$TR/2026-11-08-a346-liveset-wbr13-forward.sh" "$DAY" > "$OUT/a346-forward.txt" 2>&1 \
        && log "$(tail -1 "$OUT/a346-forward.txt")" || log "A-346 forward tracker failed (see $OUT/a346-forward.txt)"
    else
      log "A-346 forward skipped: the own capture of $DAY did not load cleanly ($PROBLEMS problem(s)); the day is not recorded"
    fi
  fi
  } &
  # 3j. The shadow list (user 2026-11-11: "shadow list should run locally not on GCP"): every strategy file of
  # $HOME_DIR/shadows/files.txt replayed in shadow on the own capture just loaded (image in shadows/image, config frozen
  # in shadows/config), days from 12 Nov. Same clean-load condition as 3e.
  # OFF from 12 Nov 2026 (user: "Turn it off"); AUTOTRADE_SHADOWS=on runs it again for one sync.
  throttle; {
  if [ "${AUTOTRADE_SHADOWS:-off}" != on ]; then
    log "shadow list off (user 12 Nov 2026); AUTOTRADE_SHADOWS=on runs it"
  elif [ -f "$TR/2026-11-11-shadow-list-local.sh" ]; then
    if [ "$PROBLEMS" -eq 0 ]; then
      env SHADOWS_OUT="$HOME_DIR/shadows" PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin /bin/bash \
        "$TR/2026-11-11-shadow-list-local.sh" "$DAY" > "$OUT/shadows.txt" 2>&1 \
        && log "$(tail -1 "$OUT/shadows.txt")" || log "shadow list failed or partly failed: $(tail -1 "$OUT/shadows.txt")"
    else
      log "shadow list skipped: the own capture of $DAY did not load cleanly ($PROBLEMS problem(s)); run it by hand after a reload"
    fi
  fi
  } &
  # 3k. A-378 (user 2026-11-12: "Set up paper test"): PAPER-40 vs PAPER-40-RVOL on GCP, read-only, into a378/.
  throttle; {
  if [ -f "$TR/2026-11-12-a378-paper-forward.sh" ] && [[ ! "$DAY" < "2026-11-13" ]]; then
    env A378_OUT="$HOME_DIR/a378" ACC="$ACC" PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin /bin/bash \
      "$TR/2026-11-12-a378-paper-forward.sh" "$DAY" > "$OUT/a378-forward.txt" 2>&1 \
      && log "$(tail -1 "$OUT/a378-forward.txt")" || log "A-378 tracker failed: $(tail -1 "$OUT/a378-forward.txt")"
  fi
  } &
  # 3o. A-548 (user 2026-11-22: "yes set up and do replay"): mco-v1 (ma-cross-open, A-537) and mco-v2 (A-546 gap skip), each
  # alone on the own capture just loaded (image mco-a548-frozen, config frozen in a548/config, risk v44, features v15,
  # NIFTY + SENSEX, shared replay queue + cache), days from 23 Nov; read once at 20 sessions with an mco trade. Same
  # clean-load condition as 3e.
  throttle; {
  if [ -f "$TR/2026-11-22-a548-mco-forward.sh" ]; then
    if [ "$PROBLEMS" -eq 0 ]; then
      env A548_OUT="$HOME_DIR/a548" PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin /bin/bash \
        "$TR/2026-11-22-a548-mco-forward.sh" "$DAY" > "$OUT/a548-forward.txt" 2>&1 \
        && log "$(tail -1 "$OUT/a548-forward.txt")" || log "A-548 forward tracker failed (see $OUT/a548-forward.txt)"
    else
      log "A-548 forward skipped: the own capture of $DAY did not load cleanly ($PROBLEMS problem(s)); the day is not recorded"
    fi
  fi
  } &
  # 3q. A-557 (user 2026-11-22: "set up the ₹60K limit as a forward PAPER shadow"): the A-532 P set replayed twice on the
  # own capture just loaded: C = risk v44mc (account limit), L = v44mcol12 (etr own Rs 60K limit, exempt from the account
  # limit); image a555-frozen, config frozen in a555/config; days from 23 Nov; read once at 8 changed days or 60 days.
  # Same clean-load condition as 3e.
  throttle; {
  if [ -f "$TR/2026-11-22-a555-etr-limit-forward.sh" ] && [[ ! "$DAY" < "2026-11-23" ]]; then
    if [ "$PROBLEMS" -eq 0 ]; then
      env A555_OUT="$HOME_DIR/a555" PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin /bin/bash \
        "$TR/2026-11-22-a555-etr-limit-forward.sh" "$DAY" > "$OUT/a557-forward.txt" 2>&1 \
        && log "$(tail -1 "$OUT/a557-forward.txt")" || log "A-557 forward tracker failed (see $OUT/a557-forward.txt)"
    else
      log "A-557 forward skipped: the own capture of $DAY did not load cleanly ($PROBLEMS problem(s)); the day is not recorded"
    fi
  fi
  } &
  # 3r. A-654 (user 2026-11-26: "yes, set up the mac-v53 PAPER shadow"): the deployed live set (LFH) vs the same with
  # mac-v34 replaced by mac-v53 (4 ATR minimum target), one shared-capital session each on the own capture just loaded
  # (image a654-frozen, config frozen in a654/config, risk v64, features v15), days from 26 Nov; read once at 10 days where
  # the ma-cross trades differ or 40 forward days. Same clean-load condition as 3e.
  throttle; {
  if [ -f "$TR/2026-11-26-a654-mac-v53-forward.sh" ] && [[ ! "$DAY" < "2026-11-26" ]]; then
    if [ "$PROBLEMS" -eq 0 ]; then
      env A654_OUT="$HOME_DIR/a654" PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin /bin/bash \
        "$TR/2026-11-26-a654-mac-v53-forward.sh" "$DAY" > "$OUT/a654-forward.txt" 2>&1 \
        && log "$(tail -1 "$OUT/a654-forward.txt")" || log "A-654 forward tracker failed (see $OUT/a654-forward.txt)"
    else
      log "A-654 forward skipped: the own capture of $DAY did not load cleanly ($PROBLEMS problem(s)); the day is not recorded"
    fi
  fi
  } &
  # 3s. A-706 (user 2026-11-28: "set up orc-v2 as a separate PAPER forward test"): orc-v2 alone on its own Rs 5 L (after
  # A-705: it fails inside the shared live set), one session on the own capture just loaded (image orc-a706-frozen, config
  # frozen in a706/config, risk v69, features v15), days from 30 Nov; read once at 30 orc trades or 40 forward days.
  # Same clean-load condition as 3e.
  throttle; {
  if [ -f "$TR/2026-11-28-a706-orc-forward.sh" ] && [[ ! "$DAY" < "2026-11-30" ]]; then
    if [ "$PROBLEMS" -eq 0 ]; then
      env A706_OUT="$HOME_DIR/a706" PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin /bin/bash \
        "$TR/2026-11-28-a706-orc-forward.sh" "$DAY" > "$OUT/a706-forward.txt" 2>&1 \
        && log "$(tail -1 "$OUT/a706-forward.txt")" || log "A-706 forward tracker failed (see $OUT/a706-forward.txt)"
    else
      log "A-706 forward skipped: the own capture of $DAY did not load cleanly ($PROBLEMS problem(s)); the day is not recorded"
    fi
  fi
  } &
  wait   # every tracker job of this section
  log "trackers done ($NPAR at a time)"
esac
fi

# 10 Dec 2026 A-863 (user: "yes set up the two shadow versions"): the PAPER-1 live set replayed three times on the own
# capture just loaded: C (control), F1 (entry gate range_pos::0.613) and F4 (move60:0.041:0.142), image a863-gate, config
# frozen in a863/config, days from 10 Dec; read once at 25 forward days. Runs even with trackers off (the user asked for
# this one); ~3 replays. Same clean-load condition as 3e; a failure is logged and not counted as a sync problem.
case ",$PARTS," in *,own,*)
  if [ -f "$HOME_DIR/trackers/2026-12-10-a863-entry-gate-forward.sh" ] && [[ ! "$DAY" < "2026-12-10" ]]; then
    if [ "$PROBLEMS" -eq 0 ]; then
      env A863_OUT="$HOME_DIR/a863" PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin /bin/bash \
        "$HOME_DIR/trackers/2026-12-10-a863-entry-gate-forward.sh" "$DAY" > "$OUT/a863-forward.txt" 2>&1 \
        && log "$(tail -1 "$OUT/a863-forward.txt")" || log "A-863 forward tracker failed: $(tail -1 "$OUT/a863-forward.txt")"
    else
      log "A-863 forward skipped: the own capture of $DAY did not load cleanly ($PROBLEMS problem(s)); run it by hand after a reload"
    fi
  fi;;
esac

# 4. zt-tiger-v2's capture -> zt_archive
case ",$PARTS," in *,zt,*)
  load "$ZA" zt.market_candles market_candles "bar_start >= '$DAY' and bar_start < '$NEXT'"
  load "$ZA" zt.option_tick_snapshots option_tick_snapshots "captured_at >= '$DAY' and captured_at < '$NEXT'"
  load "$ZA" zt.market_session_price_events market_session_price_events "event_time_utc >= '$PREV 18:30+00' and event_time_utc < '$DAY 18:30+00'"
  # 2 Dec 2026: the table's only index is (underlying_key, session_date, sequence_number); a date-only filter read the whole
  # 16 GB index (50+ min per count). A new underlying in zt shows up as a MISMATCH against the export's row count.
  # 4 Dec 2026 (user: "empty it and update the sync"): zt's raw ticks are no longer loaded into zt_archive. Only zt-source
  # replays read them (one run in 14 days; replays use the own capture), and they filled the slow T7 (228 GB, emptied the
  # same day). The VM still exports them to the bucket (the marker above still gates "export complete"), so a day can be
  # loaded by hand if ever needed: load "$ZA" zt.market_tick_records market_tick_records "<filter as before>".
  # load "$ZA" zt.market_tick_records market_tick_records "underlying_key in ('NSE:INDEX:NIFTY', 'BSE:INDEX:SENSEX') and session_date = '$DAY'"
esac

# 5 Dec 2026 (user: "go ahead with 1 and 2"): after a clean own-capture load, add the day to the research Parquet set
# (/Volumes/T7/autotrade-research, read with DuckDB; ~1-2 min). Read-only on Postgres; a failure here is logged but does
# not fail the sync (the data is in Postgres; rerun ~/.autotrade-sync/bin/research-cache.sh <day> by hand).
case ",$PARTS," in *,own,*)
  if [ "$PROBLEMS" -eq 0 ]; then
    if "$HOME_DIR/bin/research-cache.sh" "$DAY" >> "$OUT/research-cache.txt" 2>&1; then log "research Parquet: $DAY added ($(tail -3 "$OUT/research-cache.txt" | grep -o 'VERIFIED\|unchanged' | head -1))"
    else log "research Parquet: $DAY FAILED (see $OUT/research-cache.txt; not counted as a sync problem)"; fi
  fi;;
esac

# 9 Dec 2026 A-848 (user: "set up the iron fly paper"): PAPER weekly iron fly (A-847 S3 ±2 %, 50 % take / 2x stop) on the
# own-capture bid/ask in the research Parquet just written. Runs even with trackers off (the user asked for this one);
# ~2 s, reads Parquet only, no orders, no database. Read once at 30 forward cycles (the report says READ DUE).
case ",$PARTS," in *,own,*)
  # 10 Dec 2026 (user: "fetch the bhavcopy settlement prices"): first add any new exchange settlement price (FSP) for
  # NIFTY/SENSEX expiries from the public NSE/BSE F&O bhavcopy to trackers/fsp.csv (a day not yet published is retried
  # the next night). Then run the tracker inside the autotrade-research image: under launchd this job cannot read
  # /Volumes/T7 directly (9 Dec run found no Parquet and crashed; the dump backup falls back to logs/ for the same reason).
  if [ -f "$HOME_DIR/trackers/fetch-fsp.py" ]; then
    log "A-848 FSP: $(env PATH=/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin /usr/bin/python3 -I "$HOME_DIR/trackers/fetch-fsp.py" 2>&1 | tail -1)"
  fi
  if [ "$PROBLEMS" -eq 0 ] && [ -f "$HOME_DIR/trackers/2026-12-09-a848-ironfly.py" ]; then
    mkdir -p "$HOME_DIR/a848"
    if docker run --rm -e TZ=Asia/Kolkata -v "$HOME_DIR/trackers":/trackers:ro -v "$HOME_DIR/a848":/out \
        -v /Volumes/T7/autotrade-research:/rs:ro -v "$HOME_DIR/exchange-calendar.yaml":/cal.yaml:ro \
        -e A848_OUT=/out -e A848_RESEARCH=/rs -e A848_CAL=/cal.yaml \
        autotrade-research:1 python /trackers/2026-12-09-a848-ironfly.py > "$OUT/a848-forward.txt" 2>&1; then
      log "A-848 iron fly: $(grep '^(c)' "$OUT/a848-forward.txt" | head -1)"
      grep -q 'READ DUE' "$OUT/a848-forward.txt" && log "A-848 READ DUE: $(grep 'READ DUE' "$OUT/a848-forward.txt")"
    else log "A-848 iron fly tracker failed (see $OUT/a848-forward.txt; not counted as a sync problem)"; fi
  fi
  # 10 Dec 2026 (user: "Yes, do both" = lab.v2 with no account-booking arm + run the lab in shadow on the Mac): the
  # Phase 3 PAPER lab's forward record. Replays each finished session's own capture into one continuing run in its own
  # database autotrade_lab (never the trading database; image lab-4b7b01bc = feature/paper-lab d389cffd + lab.v2 +
  # lab-forward, config snapshot in lab/config). Every lab.v2 arm is SHADOW_LAB: no PAPER order, no pool. Picks up
  # where the run stopped (a missed night is caught up), loads trackers/fsp.csv for CAS 2.0 expiries. Inside the sync,
  # so no replay competes (bin/replay-slot would wait for this very sync, hence plain docker run).
  # From the night after 10 Dec 2026 (user: "Now do lab.v3 retiring the 12 arms"): lab.v3 = v2's 6 kept arms, same
  # rules (no code change, same image). A new lab file version is a new LIVE run; --from only applies to its first night,
  # so it starts at 9 Dec like the v2 run (2 sessions, 9-10 Dec), whose structures still open stay unmanaged (the log
  # says how many); v2's kept arms and v3's are the same rules on the same days.
  if [ "$PROBLEMS" -eq 0 ] && docker image inspect autotrade-trading-core:lab-4b7b01bc >/dev/null 2>&1; then
    mkdir -p "$HOME_DIR/lab/logs"
    if docker run --rm --network autotrade_default -e TZ=Asia/Kolkata \
        -e AUTOTRADE_DB_URL=jdbc:postgresql://postgres:5432/autotrade -e AUTOTRADE_DB_PASSWORD=autotrade \
        -e ZT_SOURCE_URL=jdbc:postgresql://postgres:5432/zt_archive -e ZT_SOURCE_USER=autotrade \
        -e ZT_SOURCE_PASSWORD=autotrade -e ZT_SOURCE_PASSWORD_FILE=/nonexistent \
        -v "$HOME_DIR/lab/config":/app/config:ro -v "$HOME_DIR/trackers/fsp.csv":/fsp/fsp.csv:ro \
        autotrade-trading-core:lab-4b7b01bc --mode=lab-forward --fsp-file=/fsp/fsp.csv \
        --lab-file=config/lab/lab.v3.yaml --from=2026-12-09 \
        --autotrade.lab.db-url=jdbc:postgresql://postgres:5432/autotrade_lab --spring.flyway.enabled=false \
        --server.port=0 > "$HOME_DIR/lab/logs/forward-$DAY.log" 2>&1 < /dev/null; then
      log "Lab forward: $(grep -E 'lab-forward run|is up to date' "$HOME_DIR/lab/logs/forward-$DAY.log" | tail -1 | sed 's/.*INFO  //')"
    else log "Lab forward failed (see lab/logs/forward-$DAY.log; not counted as a sync problem)"; fi
  fi;;
esac

# 5 Dec 2026 (user: "go ahead with 3"): once every 7 days, delete the trade.decision rows of research replays (PAPER_REPLAY)
# started more than 21 days ago, then vacuum, so the replay snapshots stop growing the database on the T7. Sessions, orders,
# fills and every PAPER_LIVE row are kept. Runs inside the sync, so no replay is running (bin/replay-slot waits for the sync).
STAMP="$HOME_DIR/prune-decisions.last"
if [ ! -f "$STAMP" ] || [ -n "$(find "$STAMP" -mtime +6 2>/dev/null)" ]; then
  if "$HOME_DIR/bin/prune-decisions.sh" 21 >> "$OUT/prune-decisions.txt" 2>&1; then touch "$STAMP"; log "decision prune: $(tail -2 "$OUT/prune-decisions.txt" | tr '\n' ' ')"
  else log "decision prune FAILED (see $OUT/prune-decisions.txt; not counted as a sync problem)"; fi
fi

# 4 Dec 2026 (user: "go with your suggestions"): the bucket keeps every day's export (no lifecycle rule) and the database holds
# the loaded rows, so after a clean run the downloaded dumps are deleted (they piled up ~1 GB/day). A failed run keeps them for a re-load.
if [ "$PROBLEMS" -eq 0 ]; then rm -f "$BK"/*.zst "$BK/.w"; rmdir "$BK" 2>/dev/null; log "downloaded dumps removed from $BK (copies stay in $B)"; fi
[ "$PROBLEMS" -eq 0 ] && finish "OK ($PARTS)" 0 || finish "FAILED: $PROBLEMS problem(s), see ~/.autotrade-sync/logs/$DAY/sync.txt" 1
