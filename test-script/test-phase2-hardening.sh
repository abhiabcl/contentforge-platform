#!/usr/bin/env bash
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"

request_with_status() {
  local method="$1"
  local path="$2"
  local body="${3:-}"
  local idem_key="${4:-}"

  local tmp_body
  tmp_body=$(mktemp)
  local -a args=(-s -o "$tmp_body" -w "%{http_code}" -X "$method" "${BASE_URL}${path}" -H "Content-Type: application/json")
  if [[ -n "$idem_key" ]]; then
    args+=(-H "Idempotency-Key: ${idem_key}")
  fi
  if [[ -n "$body" ]]; then
    args+=(-d "$body")
  fi

  local code
  code=$(curl "${args[@]}")
  echo "HTTP ${code} <- ${method} ${path} (key=${idem_key:-none})"
  cat "$tmp_body"
  echo ""
  rm -f "$tmp_body"
  return 0
}

echo "=== Phase 2.1: Create Run ==="
CREATE_RESP=$(curl -sf -X POST "${BASE_URL}/api/runs" \
  -H "Content-Type: application/json" \
  -d '{"topicDescription":"Idempotent revision loops in Spring Boot","contentType":"BLOG"}')
RUN_ID=$(python3 -c "import sys, json; print(json.load(sys.stdin)['runId'])")
echo "RUN_ID=${RUN_ID}"

IDEM_KEY="idem-$(uuidgen 2>/dev/null || python3 -c 'import uuid; print(uuid.uuid4())')"
PAYLOAD='{"action":"REQUEST_CHANGES","actorId":"reviewer-1","notes":"Add DB locking note","platform":"MOCK_BLOG","expectedRevision":1}'

echo "=== Phase 2.2: First REQUEST_CHANGES with Idempotency-Key ==="
RESP1=$(request_with_status "POST" "/api/runs/${RUN_ID}/decision" "$PAYLOAD" "$IDEM_KEY")
REV_AFTER_1=$(echo "$RESP1" | tail -n 1 | python3 -c "import sys, json; print(json.load(sys.stdin)['activeRevision'])")

echo "=== Phase 2.3: Replay Same Idempotency-Key (Must NOT Bump Revision) ==="
RESP2=$(request_with_status "POST" "/api/runs/${RUN_ID}/decision" "$PAYLOAD" "$IDEM_KEY")
REV_AFTER_2=$(echo "$RESP2" | tail -n 1 | python3 -c "import sys, json; print(json.load(sys.stdin)['activeRevision'])")

if [[ "$REV_AFTER_1" != "$REV_AFTER_2" ]]; then
  echo "FAIL: Idempotency replay bumped revision from ${REV_AFTER_1} to ${REV_AFTER_2}" >&2
  exit 1
fi
echo "PASS: Replay preserved activeRevision=${REV_AFTER_2}"

echo "=== Phase 2.4: Stale expectedRevision Guard (Expect 409) ==="
STALE_OUT=$(request_with_status "POST" "/api/runs/${RUN_ID}/decision" \
  '{"action":"REQUEST_CHANGES","actorId":"reviewer-1","notes":"Stale edit","platform":"MOCK_BLOG","expectedRevision":1}')
STALE_CODE=$(echo "$STALE_OUT" | head -n 1 | awk '{print $2}')
if [[ "$STALE_CODE" != "409" ]]; then
  echo "FAIL: Expected 409 Conflict for stale expectedRevision, got ${STALE_CODE}" >&2
  exit 1
fi
echo "PASS: Stale expectedRevision rejected with 409"

echo "=== Phase 2.5: Concurrent Burst With Same Idempotency-Key ==="
BURST_KEY="burst-$(python3 -c 'import uuid; print(uuid.uuid4())')"
BURST_BODY="{\"action\":\"REQUEST_CHANGES\",\"actorId\":\"reviewer-1\",\"notes\":\"Burst check\",\"platform\":\"MOCK_BLOG\",\"expectedRevision\":${REV_AFTER_2}}"
request_with_status "POST" "/api/runs/${RUN_ID}/decision" "$BURST_BODY" "$BURST_KEY" > /tmp/burst1.out &
PID1=$!
request_with_status "POST" "/api/runs/${RUN_ID}/decision" "$BURST_BODY" "$BURST_KEY" > /tmp/burst2.out &
PID2=$!
wait "$PID1" "$PID2"
cat /tmp/burst1.out /tmp/burst2.out
rm -f /tmp/burst1.out /tmp/burst2.out

RUN_NOW=$(curl -sf "${BASE_URL}/api/runs/${RUN_ID}")
REV_NOW=$(python3 -c "import sys, json; print(json.load(sys.stdin)['active_revision'])")
echo "Current active_revision=${REV_NOW}"

echo "=== Phase 2.6: Approve & Verify Terminal State Rejects REQUEST_CHANGES ==="
curl -sf -X POST "${BASE_URL}/api/runs/${RUN_ID}/decision" \
  -H "Content-Type: application/json" \
  -d '{"action":"APPROVE","actorId":"reviewer-1","notes":"Ship it","platform":"MOCK_BLOG"}' > /dev/null

TERM_OUT=$(request_with_status "POST" "/api/runs/${RUN_ID}/decision" \
  '{"action":"REQUEST_CHANGES","actorId":"reviewer-1","notes":"Too late","platform":"MOCK_BLOG"}')
TERM_CODE=$(echo "$TERM_OUT" | head -n 1 | awk '{print $2}')
if [[ "$TERM_CODE" != "409" && "$TERM_CODE" != "400" ]]; then
  echo "FAIL: Expected 400/409 on approved run, got ${TERM_CODE}" >&2
  exit 1
fi
echo "PASS: Approved run rejected REQUEST_CHANGES with ${TERM_CODE}"