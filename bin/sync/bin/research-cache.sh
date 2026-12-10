#!/bin/bash
# research-cache.sh [YYYY-MM-DD[,..]|all] [--bars] [--force]
# Builds/updates the research Parquet set /Volumes/T7/autotrade-research from autotrade-postgres (read-only) inside
# the autotrade-research image (Dockerfile in ~/.autotrade-sync/research-image). See research_cache.py for the layout.
set -u
OUT=/Volumes/T7/autotrade-research
[ -d /Volumes/T7 ] || { echo "T7 not mounted"; exit 1; }
mkdir -p "$OUT"
docker image inspect autotrade-research:1 >/dev/null 2>&1 || docker build -q -t autotrade-research:1 "$HOME/.autotrade-sync/research-image" >/dev/null
exec docker run --rm --network autotrade_default -e TZ=Asia/Kolkata -e PGPASSWORD="${AUTOTRADE_DB_PASSWORD:-autotrade}" \
  -v "$OUT":/out -v "$HOME/.autotrade-sync/bin/research_cache.py":/work/research_cache.py:ro \
  autotrade-research:1 python /work/research_cache.py "$@"
