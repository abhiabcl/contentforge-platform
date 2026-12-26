#!/usr/bin/env bash
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"
DB_URL="${DB_URL:-}"

CREATE_RESP=$(curl -sS -X POST "${BASE_URL}/api/runs" \
  -H "Content-Type: application/json" \
  -d '{"topicDescription":"Spring Boot 3 orchestration patterns","contentType":"BOTH"}')
RUN_ID=$(python3 -c "import sys, json; print(json.load(sys.stdin)['runId'])")

curl -sS -X POST "${BASE_URL}/api/runs/${RUN_ID}/decision" \
  -H "Content-Type: application/json" \
  -d '{"action":"REQUEST_CHANGES","actorId":"reviewer-1","notes":"Tighten intro and add concrete JDBC example","platform":"MOCK_BLOG"}' \
  | python3 -m json.tool

curl -sS -X POST "${BASE_URL}/api/runs/${RUN_ID}/decision" \
  -H "Content-Type: application/json" \
  -d '{"action":"REQUEST_CHANGES","actorId":"reviewer-1","notes":"Include citation links in conclusion","platform":"MOCK_BLOG"}' \
  | python3 -m json.tool

APP_RESP=$(curl -sS -X POST "${BASE_URL}/api/runs/${RUN_ID}/decision" \
  -H "Content-Type: application/json" \
  -d '{"action":"APPROVE","actorId":"reviewer-1","notes":"Looks good","platform":"MOCK_BLOG"}')
echo "$APP_RESP" | python3 -m json.tool

python3 -c "
import sys, json
d = json.loads(sys.argv[1])
assert d.get('state') in ('APPROVED', 'PUBLISHED'), f'Unexpected state: {d}'
" "$APP_RESP"

if [[ -n "$DB_URL" ]] && command -v psql >/dev/null 2>&1; then
  psql "$DB_URL" -v ON_ERROR_STOP=1 -v run_id="$RUN_ID" \
    -c "SELECT id, state, active_revision FROM workflow_runs WHERE id = :'run_id';" \
    -c "SELECT step_name, revision, count(*) AS rows FROM workflow_artifacts WHERE run_id = :'run_id' GROUP BY step_name, revision ORDER BY step_name, revision;" \
    -c "SELECT revision, action, actor_id, notes, created_at FROM approval_events WHERE run_id = :'run_id' ORDER BY created_at;"
fi