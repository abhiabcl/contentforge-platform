#!/usr/bin/env bash
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"
DB_URL="${DB_URL:-}"

assert_json_field() {
  local json="$1"
  local expr="$2"
  local expected="$3"
  local actual
  actual=$(python3 -c "import sys, json; d=json.loads(sys.argv[1]); print(${expr})" "$json")
  if [[ "$actual" != "$expected" ]]; then
    echo "FAIL: expected ${expr}=='${expected}', got '${actual}' in: $json" >&2
    exit 1
  fi
  echo "PASS: ${expr} == '${actual}'"
}

echo "=== Phase 1.1: Create & Run (rev 1) ==="
CREATE_RESP=$(curl -sf -X POST "${BASE_URL}/api/runs" \
  -H "Content-Type: application/json" \
  -d '{"topicDescription":"Spring Boot 3 orchestration patterns","contentType":"BOTH"}')
echo "$CREATE_RESP" | python3 -m json.tool

RUN_ID=$(python3 -c "import sys, json; print(json.load(sys.stdin)['runId'])")
echo "RUN_ID=${RUN_ID}"

echo "=== Phase 1.2: Verify Initial Run State ==="
RUN_RESP=$(curl -sf "${BASE_URL}/api/runs/${RUN_ID}")
echo "$RUN_RESP" | python3 -m json.tool
assert_json_field "$RUN_RESP" "d['state']" "PENDING_APPROVAL"
assert_json_field "$RUN_RESP" "str(d['active_revision'])" "1"

echo "=== Phase 1.3: REQUEST_CHANGES (rev 1 -> 2) ==="
REV2_RESP=$(curl -sf -X POST "${BASE_URL}/api/runs/${RUN_ID}/decision" \
  -H "Content-Type: application/json" \
  -d '{"action":"REQUEST_CHANGES","actorId":"reviewer-1","notes":"Tighten intro and add concrete JDBC example","platform":"MOCK_BLOG"}')
echo "$REV2_RESP" | python3 -m json.tool
assert_json_field "$REV2_RESP" "str(d['activeRevision'])" "2"
assert_json_field "$REV2_RESP" "d['state']" "PENDING_APPROVAL"

echo "=== Phase 1.4: REQUEST_CHANGES (rev 2 -> 3) ==="
REV3_RESP=$(curl -sf -X POST "${BASE_URL}/api/runs/${RUN_ID}/decision" \
  -H "Content-Type: application/json" \
  -d '{"action":"REQUEST_CHANGES","actorId":"reviewer-1","notes":"Include citation links in conclusion","platform":"MOCK_BLOG"}')
echo "$REV3_RESP" | python3 -m json.tool
assert_json_field "$REV3_RESP" "str(d['activeRevision'])" "3"
assert_json_field "$REV3_RESP" "d['state']" "PENDING_APPROVAL"

echo "=== Phase 1.5: APPROVE (rev 3) ==="
APP_RESP=$(curl -sf -X POST "${BASE_URL}/api/runs/${RUN_ID}/decision" \
  -H "Content-Type: application/json" \
  -d '{"action":"APPROVE","actorId":"reviewer-1","notes":"Looks good","platform":"MOCK_BLOG"}')
echo "$APP_RESP" | python3 -m json.tool
assert_json_field "$APP_RESP" "d['state']" "APPROVED"

if [[ -n "$DB_URL" ]] && command -v psql >/dev/null 2>&1; then
  echo "=== Phase 1.6: DB Audit Checks ==="
  psql "$DB_URL" -v ON_ERROR_STOP=1 -c "
    SELECT id, state, active_revision FROM workflow_runs WHERE id = '${RUN_ID}';
  " -c "
    SELECT step_name, revision, count(*) AS rows
    FROM workflow_artifacts
    WHERE run_id = '${RUN_ID}'
    GROUP BY step_name, revision
    ORDER BY step_name, revision;
  " -c "
    SELECT revision, action, actor_id, notes, created_at
    FROM approval_events
    WHERE run_id = '${RUN_ID}'
    ORDER BY created_at;
  "
fi

echo "Phase 1 PASSED for RUN_ID=${RUN_ID}"