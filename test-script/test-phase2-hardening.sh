#!/usr/bin/env bash
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"

request_with_status() {
  local method="$1" path="$2" body="$3" idem_key="$4" out_body="$5" out_code="$6"
  local -a args=(-sS -o "$out_body" -w "\%{http_code}" -X "$method" "${BASE_URL}${path}" -H "Content-Type: application/json")
  [[ -n "$idem_key" ]] && args+=(-H "Idempotency-Key: ${idem_key}")
  [[ -n "$body" ]] && args+=(-d "$body")
  curl "${args[@]}" > "$out_code"
}

CREATE_RESP=$(curl -sS -X POST "${BASE_URL}/api/runs" \
  -H "Content-Type: application/json" \
  -d '{"topicDescription":"Idempotent revision loops in Spring Boot","contentType":"BLOG"}')
RUN_ID=$(python3 -c "import sys, json; print(json.load(sys.stdin)['runId'])")

IDEM_KEY="idem-$(python3 -c 'import uuid; print(uuid.uuid4())')"
PAYLOAD='{"action":"REQUEST_CHANGES","actorId":"reviewer-1","notes":"Add DB locking note","platform":"MOCK_BLOG","expectedRevision":1}'

b1=$(mktemp); c1=$(mktemp); b2=$(mktemp); c2=$(mktemp)
b3=$(mktemp); c3=$(mktemp); bb1=$(mktemp); bc1=$(mktemp)
bb2=$(mktemp); bc2=$(mktemp); bt=$(mktemp); ct=$(mktemp)
trap 'rm -f "$b1" "$c1" "$b2" "$c2" "$b3" "$c3" "$bb1" "$bc1" "$bb2" "$bc2" "$bt" "$ct"' EXIT

# 1. Replay idempotency
request_with_status "POST" "/api/runs/${RUN_ID}/decision" "$PAYLOAD" "$IDEM_KEY" "$b1" "$c1"
request_with_status "POST" "/api/runs/${RUN_ID}/decision" "$PAYLOAD" "$IDEM_KEY" "$b2" "$c2"

REV1=$(python3 -c "import sys, json; print(json.load(open(sys.argv[1]))['activeRevision'])" "$b1")
REV2=$(python3 -c "import sys, json; print(json.load(open(sys.argv[1]))['activeRevision'])" "$b2")
[[ "$REV1" == "$REV2" ]]

# 2. Stale expectedRevision -> 409 Conflict
request_with_status "POST" "/api/runs/${RUN_ID}/decision" \
  '{"action":"REQUEST_CHANGES","actorId":"reviewer-1","notes":"Stale edit","platform":"MOCK_BLOG","expectedRevision":1}' \
  "" "$b3" "$c3"
[[ "$(cat "$c3")" == "409" ]]

# 3. Concurrent burst with same Idempotency-Key
BURST_KEY="burst-$(python3 -c 'import uuid; print(uuid.uuid4())')"
BURST_BODY="{\"action\":\"REQUEST_CHANGES\",\"actorId\":\"reviewer-1\",\"notes\":\"Burst check\",\"platform\":\"MOCK_BLOG\",\"expectedRevision\":${REV2}}"
request_with_status "POST" "/api/runs/${RUN_ID}/decision" "$BURST_BODY" "$BURST_KEY" "$bb1" "$bc1" &
p1=$!
request_with_status "POST" "/api/runs/${RUN_ID}/decision" "$BURST_BODY" "$BURST_KEY" "$bb2" "$bc2" &
p2=$!
wait "$p1" "$p2"

REV_AFTER_BURST=$(curl -sS "${BASE_URL}/api/runs/${RUN_ID}" | python3 -c "import sys, json; print(json.load(sys.stdin)['active_revision'])")
[[ "$REV_AFTER_BURST" == "$((REV2 + 1))" ]]

# 4. Approve then reject terminal REQUEST_CHANGES
curl -sS -X POST "${BASE_URL}/api/runs/${RUN_ID}/decision" \
  -H "Content-Type: application/json" \
  -d '{"action":"APPROVE","actorId":"reviewer-1","notes":"Ship it","platform":"MOCK_BLOG"}' > /dev/null

request_with_status "POST" "/api/runs/${RUN_ID}/decision" \
  '{"action":"REQUEST_CHANGES","actorId":"reviewer-1","notes":"Too late","platform":"MOCK_BLOG"}' \
  "" "$bt" "$ct"
TERM_CODE=$(cat "$ct")
[[ "$TERM_CODE" == "409" \vert{}\vert{} "$TERM_CODE" == "400" ]]