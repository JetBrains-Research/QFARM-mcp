#!/usr/bin/env bash
# Runs the server straight from the shadow jar, for development. Needs nothing else running: the
# metadata is an SQLite file, $STORAGE_DIR/metadata.db.
# Pass --reap-once to run a single retention sweep instead of starting the server.
export STORAGE_DIR=/tmp/qdata-store
export QFARM_JAR_PATH="$(cd "$(dirname "$0")/.." && pwd)/engine/qfarm.jar"   # see scripts/fetch-engine.sh
export PORT=18080
export BIND_HOST=127.0.0.1
export PUBLIC_BASE_URL="http://localhost:18080"
export MAX_CONCURRENT_JOBS=2
export JOB_TIMEOUT_SEC=600
export JOB_CPUS=2
export JOB_MEMORY=2g
export ALLOWED_ORIGINS="*"
exec java -jar "$(dirname "$0")/../build/libs/qfarm-mcp-all.jar" "$@"
