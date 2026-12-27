#!/usr/bin/env bash
set -euo pipefail

BASE_URL="${BASE_URL:-http://localhost:8080}"

CREATE_RESP=$(curl -sS -X POST "${BASE_URL}/api/runs" \
  -H "Content-Type: application/json" \
  -d '{"topicDescription":"Spring Boot 3 orchestration basics","contentType":"BLOG"}')
echo "$CREATE_RESP" | python3 -m json.tool

RUN_ID=$(python3 -c "import sys, json; print(json.load(sys.stdin)['runId'])")
curl -sS "${BASE_URL}/api/runs/${RUN_ID}" | python3 -m json.tool

curl -sS -X POST "${BASE_URL}/api/runs/${RUN_ID}/decision" \
  -H "Content-Type: application/json" \
  -d '{"action":"APPROVE","actorId":"reviewer-1","notes":"Approved on first pass","platform":"MOCK_BLOG"}' \
  | python3 -m json.tool

REJECT_RUN_ID=$(curl -sS -X POST "${BASE_URL}/api/runs" \
  -H "Content-Type: application/json" \
  -d '{"topicDescription":"Draft to reject","contentType":"SOCIAL"}' \
  | python3 -c "import sys, json; print(json.load(sys.stdin)['runId'])")

curl -sS -X POST "${BASE_URL}/api/runs/${REJECT_RUN_ID}/decision" \
  -H "Content-Type: application/json" \
  -d '{"action":"REJECT","actorId":"reviewer-1","notes":"Off-topic draft"}' \
  | python3 -m json.tool