#!/usr/bin/env bash
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"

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

b1=$(mktemp); c1=$(mktemp); b2=$(mktemp); c2=$(mktemp)
b3=$(mktemp); c3=$(mktemp); b4=$(mktemp); c4=$(mktemp)
b5=$(mktemp); c5=$(mktemp); b6=$(mktemp); c6=$(mktemp)

cleanup() {
  rm -f "$b1" "$c1" "$b2" "$c2" "$b3" "$c3" "$b4" "$c4" "$b5" "$c5" "$b6" "$c6"
}

on_err() {
  local rc=$?
  echo "FAIL (exit=$rc) at line ${BASH_LINENO[0]}: ${BASH_COMMAND}" >&2
  for f in "$b1" "$c1" "$b2" "$c2" "$b3" "$c3" "$b4" "$c4" "$b5" "$c5" "$b6" "$c6"; do
    if [[ -s "$f" ]]; then
      echo "--- $f ---" >&2
      cat "$f" >&2
      echo "" >&2
    fi
  done
  exit "$rc"
}

trap cleanup EXIT
trap on_err ERR

request_with_status() {
  local method="$1" path="$2" body="$3" idem_key="$4" out_body="$5" out_code="$6"
  local -a args=(
    -sS --max-time 30
    -o "$out_body"
    -w "%{http_code}"
    -X "$method" "${BASE_URL}${path}"
    -H "Content-Type: application/json"
  )
  [[ -n "$idem_key" ]] && args+=(-H "Idempotency-Key: ${idem_key}")
  [[ -n "$body" ]] && args+=(-d "$body")
  curl "${args[@]}" > "$out_code"
}

assert_same_decision_payload() {
  local f1="$1" f2="$2"
  [[ -s "$f1" && -s "$f2" ]]
  python3 - "$f1" "$f2" <<'PY'
import json, sys
from datetime import datetime, timezone

with open(sys.argv[1], encoding="utf-8") as fh1, open(sys.argv[2], encoding="utf-8") as fh2:
    d1 = json.load(fh1)
    d2 = json.load(fh2)

def norm_ts(val):
    if isinstance(val, (int, float)):
        return int(val)
    if isinstance(val, str):
        dt = datetime.fromisoformat(val.replace("Z", "+00:00")).astimezone(timezone.utc)
        return int(round(dt.timestamp() * 1000))
    return val

for k in ("runId", "state", "activeRevision"):
    assert d1.get(k) == d2.get(k), f"mismatch on {k}: {d1.get(k)} != {d2.get(k)}"

assert norm_ts(d1.get("updatedAt")) == norm_ts(d2.get("updatedAt")), (
    f"mismatch on updatedAt: {d1.get('updatedAt')} != {d2.get('updatedAt')}"
)
PY
}

create_run() {
  local topic="$1"
  local payload create_resp
  payload=$(python3 -c 'import json, sys; print(json.dumps({"topicDescription": sys.argv[1], "contentType": "BLOG"}))' "$topic")
  create_resp=$(curl -sS --max-time 30 -X POST "${BASE_URL}/api/runs" \
    -H "Content-Type: application/json" \
    -d "$payload")
  printf '%s' "$create_resp" | python3 -c "import sys, json; print(json.load(sys.stdin)['runId'])"
}

create_and_approve_run() {
  local topic="$1" idem_key="$2" out_run_var="$3" out_body_file="$4" out_code_file="$5"
  local run_id approve_body

  run_id=$(create_run "$topic")
  approve_body='{"action":"APPROVE","actorId":"reviewer-1","notes":"Phase 4 publish check","platform":"MOCK_BLOG","expectedRevision":1}'

  request_with_status "POST" "/api/runs/${run_id}/decision" "$approve_body" "$idem_key" "$out_body_file" "$out_code_file"
  [[ "$(cat "$out_code_file")" == "200" ]]
  printf -v "$out_run_var" '%s' "$run_id"
}

# 1. Approve + publish idempotency replay (same Idempotency-Key)
IDEM_PUB_1="pub-idem-$(python3 -c 'import uuid; print(uuid.uuid4())')"
create_and_approve_run "Phase 4 idempotent publish replay" "$IDEM_PUB_1" RUN_1 "$b1" "$c1"

APPROVE_BODY_1='{"action":"APPROVE","actorId":"reviewer-1","notes":"Phase 4 publish check","platform":"MOCK_BLOG","expectedRevision":1}'
request_with_status "POST" "/api/runs/${RUN_1}/decision" "$APPROVE_BODY_1" "$IDEM_PUB_1" "$b2" "$c2"
[[ "$(cat "$c2")" == "200" ]]
assert_same_decision_payload "$b1" "$b2"
echo "PASS 1: publish replay returned identical 200 payload (run=${RUN_1})"

# 2. Concurrent burst APPROVE with same Idempotency-Key -> single publish
RUN_2=$(create_run "Phase 4 burst publish guard")
BURST_KEY="pub-burst-$(python3 -c 'import uuid; print(uuid.uuid4())')"
BURST_BODY='{"action":"APPROVE","actorId":"reviewer-1","notes":"Burst approve","platform":"MOCK_BLOG","expectedRevision":1}'

request_with_status "POST" "/api/runs/${RUN_2}/decision" "$BURST_BODY" "$BURST_KEY" "$b3" "$c3" &
p1=$!
request_with_status "POST" "/api/runs/${RUN_2}/decision" "$BURST_BODY" "$BURST_KEY" "$b4" "$c4" &
p2=$!
wait "$p1" "$p2"

CODE_B1=$(cat "$c3")
CODE_B2=$(cat "$c4")
[[ "$CODE_B1" == "200" && "$CODE_B2" == "200" ]]
assert_same_decision_payload "$b3" "$b4"

STATE_2=$(curl -sS --max-time 30 "${BASE_URL}/api/runs/${RUN_2}" | python3 -c "import sys, json; d=json.load(sys.stdin); print(d.get('state',''))")
[[ "$STATE_2" == "APPROVED" || "$STATE_2" == "PUBLISHED" ]]
echo "PASS 2: concurrent publish burst settled cleanly (run=${RUN_2}, state=${STATE_2})"

# 3. Second APPROVE without idempotency key on already-approved/published run -> 409
request_with_status "POST" "/api/runs/${RUN_1}/decision" \
  '{"action":"APPROVE","actorId":"reviewer-1","notes":"Duplicate approve","platform":"MOCK_BLOG"}' \
  "" "$b5" "$c5"
DUP_CODE=$(cat "$c5")
[[ "$DUP_CODE" == "409" || "$DUP_CODE" == "400" ]]
echo "PASS 3: re-approve rejected safely (status=${DUP_CODE})"

# 4. Payload hash mismatch on reused Idempotency-Key -> 409/422/400
request_with_status "POST" "/api/runs/${RUN_1}/decision" \
  '{"action":"APPROVE","actorId":"reviewer-1","notes":"Mutated notes","platform":"MOCK_BLOG","expectedRevision":1}' \
  "$IDEM_PUB_1" "$b6" "$c6"
MISMATCH_CODE=$(cat "$c6")
[[ "$MISMATCH_CODE" == "409" || "$MISMATCH_CODE" == "422" || "$MISMATCH_CODE" == "400" ]]
echo "PASS 4: reused Idempotency-Key with different payload rejected (status=${MISMATCH_CODE})"

# 5. Local PostgreSQL ledger & integrity checks
if [[ -n "$DB_URL" ]] && command -v psql >/dev/null 2>&1; then
  IDEM_COUNT_1=$(psql "$DB_URL" -v ON_ERROR_STOP=1 -tAc "SELECT count(*) FROM decision_idempotency WHERE run_id = '${RUN_1}'::uuid AND idempotency_key = '${IDEM_PUB_1}';")
  IDEM_COUNT_2=$(psql "$DB_URL" -v ON_ERROR_STOP=1 -tAc "SELECT count(*) FROM decision_idempotency WHERE run_id = '${RUN_2}'::uuid AND idempotency_key = '${BURST_KEY}';")
  [[ "$IDEM_COUNT_1" -eq 1 && "$IDEM_COUNT_2" -eq 1 ]]

  NULL_SHA_COUNT=$(psql "$DB_URL" -v ON_ERROR_STOP=1 -tAc "SELECT count(*) FROM workflow_artifacts WHERE run_id IN ('${RUN_1}'::uuid, '${RUN_2}'::uuid) AND sha256 IS NULL;")
  [[ "$NULL_SHA_COUNT" -eq 0 ]]

  PUB_TABLE=$(psql "$DB_URL" -v ON_ERROR_STOP=1 -tAc "SELECT COALESCE(to_regclass('public.publish_attempts')::text, '');")
  if [[ -n "$PUB_TABLE" ]]; then
    PUB_COUNT_1=$(psql "$DB_URL" -v ON_ERROR_STOP=1 -tAc "SELECT count(*) FROM publish_attempts WHERE run_id = '${RUN_1}'::uuid;")
    PUB_COUNT_2=$(psql "$DB_URL" -v ON_ERROR_STOP=1 -tAc "SELECT count(*) FROM publish_attempts WHERE run_id = '${RUN_2}'::uuid;")
    [[ "$PUB_COUNT_1" -eq 1 && "$PUB_COUNT_2" -eq 1 ]]
    echo "PASS 5: DB idempotency=1, sha256 complete, publications=1 per run (run1=${PUB_COUNT_1}, run2=${PUB_COUNT_2})"
  else
    echo "PASS 5: DB idempotency=1 and sha256 complete (publish_attempts table not present; skipped ledger count)"
  fi
else
  echo "SKIP 5: set DB_URL (or DATABASE_URL) with psql installed to run local DB checks"
fi