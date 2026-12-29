#!/usr/bin/env bash
set -euo pipefail

# --- PostgreSQL / DB setup ---
PG_BIN="${PG_BIN:-/Users/abhishek/Tools/pgsql/bin}"
if [[ -d "$PG_BIN" && ":${PATH}:" != *":${PG_BIN}:"* ]]; then
  export PATH="${PG_BIN}:${PATH}"
fi

DB_HOST="${DB_HOST:-localhost}"
DB_PORT="${DB_PORT:-5432}"
DB_NAME="${DB_NAME:-editor_db}"
DB_USER="${DB_USER:-editor}"
DB_PASS="${DB_PASS:-editor_dev_password}"

if [[ -z "${DB_URL:-}" ]]; then
  if [[ -n "${DB_PASS:-}" ]]; then
    DB_URL="postgresql://${DB_USER}:${DB_PASS}@${DB_HOST}:${DB_PORT}/${DB_NAME}"
  else
    DB_URL="postgresql://${DB_USER}@${DB_HOST}:${DB_PORT}/${DB_NAME}"
  fi
fi
export DB_URL

# --- API & smoke-test config ---
BASE_URL="${BASE_URL:-http://localhost:8080}"
RUNS_ENDPOINT="${RUNS_ENDPOINT:-/api/runs}"
POLL_INTERVAL_SEC="${POLL_INTERVAL_SEC:-3}"
MAX_WAIT_SEC="${MAX_WAIT_SEC:-300}"
TOPIC="${TOPIC:-Production RAG pipelines: chunking, retrieval, evaluation, and observability}"
EXPECTED_RESEARCH_MODEL="${EXPECTED_RESEARCH_MODEL:-nvidia/nemotron-3.5-super-vl:free}"
EXPECTED_WRITER_MODEL="${EXPECTED_WRITER_MODEL:-nvidia/nemotron-3.5-super-vl:free}"
EXPECTED_CRITIC_MODEL="${EXPECTED_CRITIC_MODEL:-nvidia/nemotron-3.5-super-vl:free}"
LOG_FILE="${LOG_FILE:-}"

need_cmd() {
  command -v "$1" >/dev/null 2>&1 || {
    echo "ERROR: missing required command '$1'" >&2
    exit 1
  }
}

need_cmd curl
need_cmd psql

if command -v jq >/dev/null 2>&1; then
  HAS_JQ=1
else
  HAS_JQ=0
fi

export PGPASSWORD="${DB_PASS}"

echo "=== 1. Health & DB Connectivity Check ==="
curl -sf "${BASE_URL}/actuator/health" >/dev/null && echo "OK: actuator/health reachable" || echo "WARN: /actuator/health not reachable (continuing)"
psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -c "SELECT 1;" >/dev/null
echo "OK: PostgreSQL reachable (${DB_USER}@${DB_HOST}:${DB_PORT}/${DB_NAME})"

echo "=== 2. Submit POST ${RUNS_ENDPOINT} ==="
PAYLOAD=$(cat <<EOF
{
  "topicDescription": "${TOPIC}"
}
EOF
)

RESP_FILE="$(mktemp)"
trap 'rm -f "$RESP_FILE"' EXIT

HTTP_CODE=$(curl -sS -o "$RESP_FILE" -w "%{http_code}" \
  -X POST "${BASE_URL}${RUNS_ENDPOINT}" \
  -H "Content-Type: application/json" \
  -d "$PAYLOAD")

echo "HTTP ${HTTP_CODE}"
cat "$RESP_FILE"
echo ""

if [[ "$HTTP_CODE" -lt 200 || "$HTTP_CODE" -ge 300 ]]; then
  echo "FAIL: POST ${RUNS_ENDPOINT} returned HTTP ${HTTP_CODE}" >&2
  exit 1
fi

if [[ "$HAS_JQ" -eq 1 ]]; then
  RUN_ID=$(jq -r '.runId // .id // .run_id // empty' "$RESP_FILE")
else
  RUN_ID=$(grep -oE '"(runId|id|run_id)"[[:space:]]*:[[:space:]]*"[^"]+"' "$RESP_FILE" | head -n1 | sed -E 's/.*:[[:space:]]*"([^"]+)"/\1/')
fi

if [[ -z "$RUN_ID" ]]; then
  echo "FAIL: Could not extract runId from response" >&2
  exit 1
fi
echo "RUN_ID=${RUN_ID}"

echo "=== 3. Poll Run Status ==="
DEADLINE=$((SECONDS + MAX_WAIT_SEC))
FINAL_STATUS=""

while (( SECONDS < DEADLINE )); do
  STATUS_JSON=$(curl -sf "${BASE_URL}${RUNS_ENDPOINT}/${RUN_ID}" || true)
  if [[ -n "$STATUS_JSON" ]]; then
    if [[ "$HAS_JQ" -eq 1 ]]; then
      STATUS=$(echo "$STATUS_JSON" | jq -r '.status // .state // empty')
    else
      STATUS=$(echo "$STATUS_JSON" | grep -oE '"(status|state)"[[:space:]]*:[[:space:]]*"[^"]+"' | head -n1 | sed -E 's/.*:[[:space:]]*"([^"]+)"/\1/')
    fi
    echo "$(date -u +%H:%M:%S) status=${STATUS:-unknown}"
    case "${STATUS}" in
      COMPLETED|SUCCEEDED|FAILED|CANCELLED|NEEDS_REVIEW|WAITING_DECISION)
        FINAL_STATUS="$STATUS"
        break
        ;;
    esac
  fi
  sleep "$POLL_INTERVAL_SEC"
done

echo "FINAL_STATUS=${FINAL_STATUS:-TIMEOUT}"

echo "=== 4. Inspect agent_executions in PostgreSQL ==="
psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -P pager=off <<SQL
SELECT
    revision,
    step_name,
    attempt,
    model_name,
    status,
    tokens_in,
    tokens_out,
    cost_usd,
    latency_ms,
    error_code
FROM agent_executions
WHERE run_id = '${RUN_ID}'::uuid
ORDER BY revision, step_name, attempt;
SQL

echo "=== 5. Verify Live Model & Non-Stub Assertions ==="
FAILURES=0

FAILED_COUNT=$(psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -t -A -c \
  "SELECT COUNT(*) FROM agent_executions WHERE run_id = '${RUN_ID}'::uuid AND status = 'FAILED';")
if [[ "${FAILED_COUNT:-0}" -gt 0 ]]; then
  echo "FAIL: ${FAILED_COUNT} failed step(s) in agent_executions"
  FAILURES=$((FAILURES + 1))
else
  echo "OK: 0 FAILED steps in agent_executions"
fi

FALLBACK_MODELS=$(psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -t -A -c \
  "SELECT COUNT(*) FROM agent_executions WHERE run_id = '${RUN_ID}'::uuid AND (model_name IS NULL OR model_name LIKE '%deterministic%' OR model_name LIKE '%mock%');")
if [[ "${FALLBACK_MODELS:-0}" -gt 0 ]]; then
  echo "FAIL: Detected ${FALLBACK_MODELS} deterministic/mock/null model_name row(s)"
  FAILURES=$((FAILURES + 1))
else
  echo "OK: All recorded model_name values look live"
fi

ACTUAL_MODELS=$(psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -t -A -c \
  "SELECT step_name || '=' || COALESCE(model_name,'<null>') FROM agent_executions WHERE run_id = '${RUN_ID}'::uuid ORDER BY step_name, attempt;")
echo "Recorded models: ${ACTUAL_MODELS//$'\n'/, }"

# Check artifact table if present (non-fatal if schema differs)
ARTIFACT_TABLE=$(psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -t -A -c \
  "SELECT table_name FROM information_schema.tables WHERE table_schema='public' AND table_name IN ('artifacts','run_artifacts') LIMIT 1;")

if [[ -n "$ARTIFACT_TABLE" ]]; then
  echo "=== 6. Check Artifacts (${ARTIFACT_TABLE}) for Stub Markers ==="
  STUB_HITS=$(psql -h "$DB_HOST" -p "$DB_PORT" -U "$DB_USER" -d "$DB_NAME" -t -A -c \
    "SELECT COUNT(*) FROM ${ARTIFACT_TABLE} WHERE run_id = '${RUN_ID}'::uuid AND content::text ILIKE '%example.local%';" 2>/dev/null || echo "0")
  if [[ "${STUB_HITS:-0}" -gt 0 ]]; then
    echo "FAIL: Found ${STUB_HITS} artifact(s) containing example.local"
    FAILURES=$((FAILURES + 1))
  else
    echo "OK: No example.local stub markers found in ${ARTIFACT_TABLE}"
  fi
fi

if [[ -n "$LOG_FILE" && -f "$LOG_FILE" ]]; then
  echo "=== 7. Log Diagnostics (${LOG_FILE}) ==="
  grep -E "missing recorded telemetry|NotFoundException|404|ERROR" "$LOG_FILE" | tail -n 30 || echo "OK: No matching error/telemetry warnings in log slice"
fi

if [[ "$FAILURES" -gt 0 ]]; then
  echo "E2E SMOKE TEST FAILED (${FAILURES} check(s) failed)"
  exit 1
fi

echo "E2E SMOKE TEST PASSED for run_id=${RUN_ID}"