#!/usr/bin/env bash
# Verifies the retention behaviour (README "Storage and retention") without waiting 30 days:
# expired-but-unswept artifacts answer 410 Gone, and a sweep removes both files and rows.
#
#   test/retention_test.sh <base-url> <sql-cmd> <storage-dir> <reap-cmd> [dir-test-cmd]
#
# <sql-cmd> runs the SQL given as its last argument against the metadata file and prints bare rows.
# The timeout lets it wait out a write the running server holds.
#
# local (scripts/run_local.sh):
#   test/retention_test.sh http://localhost:18080 "sqlite3 -cmd '.timeout 10000' /tmp/qdata-store/metadata.db" \
#       /tmp/qdata-store "./scripts/run_local.sh --reap-once"
#
# docker compose (the files volume is not on the host, so everything runs inside the container):
#   test/retention_test.sh http://localhost:8080 \
#       "docker compose exec -T qfarm-mcp sqlite3 -cmd '.timeout 10000' /data/metadata.db" \
#       /data "docker compose exec -T qfarm-mcp java -jar /opt/qfarm-mcp.jar --reap-once" \
#       "docker compose exec -T qfarm-mcp test -d"

set -uo pipefail

BASE="${1:-http://localhost:18080}"
SQL_CMD="${2:-sqlite3 -cmd '.timeout 10000' /tmp/qdata-store/metadata.db}"
STORAGE="${3:-/tmp/qdata-store}"
REAP="${4:-./scripts/run_local.sh --reap-once}"
DIRTEST="${5:-test -d}"   # returns 0 when the directory given as its last argument exists

fail=0
check() { # name, condition-result
  if [ "$2" = "0" ]; then echo "[PASS] $1"; else echo "[FAIL] $1"; fail=1; fi
}

# eval: SQL_CMD carries its own quoting (the -cmd argument), which plain word splitting would break.
sql() { eval "$SQL_CMD" '"$1"'; }

# Times are epoch milliseconds; this is "one day ago" in SQLite's own clock.
DAY_AGO="(CAST(strftime('%s', 'now') AS INTEGER) - 86400) * 1000"

echo "== retention check against $BASE"

UPLOAD=$(sql "SELECT upload_uuid FROM uploads ORDER BY created_at DESC LIMIT 1" | tr -d '[:space:]')
SEARCH=$(sql "SELECT search_uuid FROM search_runs WHERE status='completed' ORDER BY created_at DESC LIMIT 1" | tr -d '[:space:]')
if [ -z "$UPLOAD" ] || [ -z "$SEARCH" ]; then
  echo "No upload/search rows found — run the acceptance test first."
  exit 2
fi
echo "   upload=$UPLOAD search=$SEARCH"

# --- 1. expired but not yet swept -> 410 Gone --------------------------------
sql "UPDATE uploads SET expires_at = $DAY_AGO WHERE upload_uuid = '$UPLOAD'" >/dev/null
sql "UPDATE search_runs SET expires_at = $DAY_AGO WHERE search_uuid = '$SEARCH'" >/dev/null

CODE=$(curl -s -o /tmp/ret_body.json -w '%{http_code}' "$BASE/v1/uploads/$UPLOAD/profile.json")
BODY=$(cat /tmp/ret_body.json)
[ "$CODE" = "410" ] && echo "$BODY" | grep -q UPLOAD_EXPIRED
check "expired upload answers 410 Gone with UPLOAD_EXPIRED (got $CODE)" $?

CODE=$(curl -s -o /tmp/ret_body.json -w '%{http_code}' "$BASE/v1/results/$SEARCH/archive.zip")
BODY=$(cat /tmp/ret_body.json)
[ "$CODE" = "410" ] && echo "$BODY" | grep -q SEARCH_EXPIRED
check "expired search archive answers 410 Gone with SEARCH_EXPIRED (got $CODE)" $?

# --- 2. sweep removes files and rows -----------------------------------------
$DIRTEST "$STORAGE/uploads/$UPLOAD" && $DIRTEST "$STORAGE/results/$SEARCH"
check "artifact directories exist before the sweep" $?

echo "   running: $REAP"
$REAP >/tmp/reaper.log 2>&1
grep -q "Single sweep removed" /tmp/reaper.log
check "reaper reported a sweep" $?
grep "Single sweep removed" /tmp/reaper.log | tail -1 | sed 's/^/   /'

! $DIRTEST "$STORAGE/uploads/$UPLOAD" && ! $DIRTEST "$STORAGE/results/$SEARCH"
check "artifact directories deleted from the files volume" $?

ROWS=$(sql "SELECT (SELECT count(*) FROM uploads WHERE upload_uuid='$UPLOAD') + (SELECT count(*) FROM search_runs WHERE search_uuid='$SEARCH')" | tr -d '[:space:]')
[ "$ROWS" = "0" ]
check "metadata rows deleted (remaining=$ROWS)" $?

# --- 3. after the sweep the id is simply unknown ------------------------------
CODE=$(curl -s -o /tmp/ret_body.json -w '%{http_code}' "$BASE/v1/uploads/$UPLOAD/profile.json")
[ "$CODE" = "404" ]
check "swept upload answers 404 Not Found (got $CODE)" $?

echo
[ "$fail" = "0" ] && echo "retention: all checks passed" || echo "retention: FAILURES"
exit $fail
