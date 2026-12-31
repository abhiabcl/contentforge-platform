# contentforge-platform — Implementation, Verification & AI Agent Guide

## Overview
`contentforge-platform` is a multi-agent content orchestration service built with **Java 21**, **Spring Boot**, **Spring AI**, **PostgreSQL** (`JdbcClient` + JSONB), and **Flyway**. It executes a typed agent pipeline with human-in-the-loop (HITL) decisions, immutable per-revision artifacts, isolated failure telemetry, and idempotent publishing:

`ResearchAgent` → `WriterAgent` → `CriticAgent` → `PENDING_APPROVAL` → `POST /api/runs/{runId}/decisions` (`APPROVE` | `REQUEST_CHANGES` | `REJECT`) → `PUBLISHED` / `REJECTED`

This README serves as both a verification summary and an operational context brief for AI coding agents implementing future features without breaking existing invariants.

## Architecture and setup

- [Project context (HLD, LLD, invariants, and extension guidance)](./docs/PROJECT_CONTEXT.md)
- [Setup and use guide](./docs/SETUP.md)

---

## AI Agent Quick-Start & Invariants

Before modifying code, assume these invariants hold unless a Flyway migration and service refactor explicitly change them:

1. **State machine discipline:** Never invent ad-hoc states like `REVISION_REQUESTED`. Revision loops transition `PENDING_APPROVAL` → `RUNNING` → `PENDING_APPROVAL` using `RunState`.
2. **Row-level locking:** Mutations to `workflow_runs` and publish leasing (`PublishingService`, `RevisionService`) must acquire locks (`SELECT ... FOR UPDATE`) inside `@Transactional` boundaries.
3. **Artifact immutability & lineage:** `workflow_artifacts` is append-only per `(run_id, step_name, revision)`. During `REQUEST_CHANGES`, keep `ResearchAgent` at `revision = 1` and write new artifacts for `REVISION_STEPS` (`WriterAgent`, `CriticAgent`) with `source_revision` and `parent_artifact_id` pointing back to the prior revision.
4. **Context separation:** Pass `priorArtifacts` via `WorkflowContext`, not nested inside `input_payload`.
5. **Audit accuracy:** Always record `approval_events.revision` using the run's actual `active_revision` (never hardcoded `1`).
6. **Telemetry deduplication & rollback safety:** Persist failure telemetry via `ExecutionTelemetryService` (`REQUIRES_NEW`, 7-arg signatures, `revision` populated) and throw `TelemetryRecordedException` so outer rollbacks do not produce duplicate `PIPELINE` failure rows.
7. **Single decision route:** Keep a single `@PostMapping("/{runId}/decisions")` handler on `WorkflowController` returning `ResponseEntity<?>` (no separate `/api/runs/{runId}/run` endpoint).
8. **Registry lookups:** Resolve steps through `AgentRegistry.find(stepName).orElseThrow(...)`.
9. **Shell test portability:** Keep CLI scripts compatible with environments lacking `jq`; use `python3` and separate body/status temp files.
10. **Credential hygiene:** Do not commit hardcoded database credentials or connection strings in tracked scripts; source local overrides from untracked `.env.local` or CI secrets.

---

## Repository Map & Component Responsibilities

| Layer / Package | Component | Responsibility & Notes |
| :--- | :--- | :--- |
| **SPI** | `AgentStep<I, O>` | Typed contract: `agentName()`, `inputType()`, `schemaVersion()`, `execute(ctx, input)`. |
| **SPI** | `RunState` | Lifecycle states: `CREATED`, `PENDING_APPROVAL`, `RUNNING`, `APPROVED`, `SCHEDULED`, `PARTIAL_FAILURE`, `PUBLISHING`, `PUBLISHED`, `FAILED_PUBLISH`, `REJECTED`. |
| **SPI** | `PublisherAdapter` | Publishing adapter contract (e.g., `MockPublisherAdapter` for `MOCK_BLOG`) + `PublishRequest` / `PublishResult`. |
| **Orchestrator** | `AgentRegistry` | Bean registry lookup via `find(String agentName)` returning `Optional<AgentStep<?, ?>>`. |
| **Orchestrator** | `ArtifactStore` | Persists JSONB artifacts with content hashes and lineage (`source_revision`, `parent_artifact_id`); loads prior artifacts via `loadPriorArtifacts(runId, revision)`. |
| **Orchestrator** | `PipelineRunner` | Resolves typed inputs (`resolveStepInput` via `mapper.convertValue`), invokes `invokeStepExecute` (no raw `Map` cast), saves artifacts, maps failures to safe telemetry recording. |
| **Orchestrator** | `ExecutionTelemetryService` | Records step and pipeline executions with 7-arg signatures, `revision` context, and `REQUIRES_NEW` isolation; paired with `TelemetryRecordedException`. |
| **Orchestrator** | `RevisionService` | Locks run row, transitions `PENDING_APPROVAL` → `RUNNING`, bumps `active_revision`, loads `priorArtifacts`, runs `REVISION_STEPS`, returns to `PENDING_APPROVAL`. |
| **Agents** | `ResearchAgent` / `ResearchOutput` | Produces research output; `ResearchOutput` normalizes `topic` and defensively copies `sources` (`List.copyOf`), with `SourceItem` citation support. |
| **Agents** | `WriterAgent` | Drafts `title`, `bodyMarkdown`, `socialCopy` using `activeRevision`, research context, prior artifacts, and `reviewerNotes`. |
| **Agents** | `CriticAgent` | Critiques draft artifacts before HITL review (note: current stub/deterministic evaluation may produce identical hashes across revisions). |
| **Publishers** | `PublishingService` | Transactional `publishNow(UUID runId, String platform)` with `FOR UPDATE`, state guards (`APPROVED`, `SCHEDULED`, `PARTIAL_FAILURE`), idempotency tracking in `publish_attempts` (`LEASED` → `PUBLISHED` \| `FAILED`). |
| **Web** | `WorkflowController` | `POST /api/runs`, `GET /api/runs/{runId}`, `POST /api/runs/{runId}/decisions` (`DEFAULT_BRAND_ID = 11111111-1111-1111-1111-111111111111`, `DEFAULT_STEPS`). |

### Applied Integration Fixes (Do Not Regress)
- **`PipelineRunner`:** Removed a stale `step.execute(ctx, inputPayload)` call that triggered `ClassCastException` (`ImmutableCollections$Map1` cannot cast to `ResearchInput`); wired failure paths through `recordFailureSafe` and `TelemetryRecordedException`.
- **`ExecutionTelemetryService`:** Enforced `REQUIRES_NEW` failure persistence and 7-arg signatures so `agent_executions` captures `revision` without duplicate `PIPELINE` rows.
- **`WorkflowController`:** Removed duplicate `@PostMapping("/{runId}/decisions")` methods, fixed `ResponseEntity<?>` generic syntax, unified `JdbcClient` usage, and replaced hardcoded `revision = 1` in `approval_events`.

---

## Database Schema & Environment Notes

- **Tables (`public`):** `workflow_runs`, `workflow_artifacts`, `agent_executions`, `publish_attempts`, `approval_events`, `brand_profiles`, `brand_profile_versions`.
- **Publishing lineage note:** `publish_attempts` enforces uniqueness via `publish_attempts_idempotency_key_key` and does **not** store a `revision` column directly; audit published revisions by joining `publish_attempts.run_id` to `workflow_runs.active_revision` and `approval_events`.
- **Seed migration:** `V2__seed_default_brand.sql` (`11111111-1111-1111-1111-111111111111`).
- **Local smoke-test caveat:** Target DB (`editor_db.public`) lacked `pgvector` (`pg_available_extensions` had 0 rows for `vector`), so `CREATE EXTENSION IF NOT EXISTS vector` and `voice_embedding vector(1536)` were temporarily omitted locally. Gate vector queries behind capability checks or migration profiles until standardized.

---

## API Contracts (Current v1)

- All API routes require an authenticated session. Browser and API state-changing requests require a CSRF token. Use `/login`; decisions are attributed to the authenticated account, not to an `actorId` supplied by the caller.
- `POST /api/runs`
  - Request: `{"topicDescription": "...", "contentType": "BOTH" | "BLOG" | "SOCIAL"}`
  - Response (`200`): `{"runId": "<uuid>", "state": "PENDING_APPROVAL"}`
- `GET /api/runs/{runId}`
  - Response (`200`): Run summary (`id`, `state`, `active_revision`, `updated_at`).
- `POST /api/runs/{runId}/decisions`
  - Request: `{"action": "APPROVE" | "REQUEST_CHANGES" | "REJECT", "notes": "...", "platform": "MOCK_BLOG", "expectedRevision": 2}`
  - Authorization: `ADMIN` or `REVIEWER`; actor is derived from the signed-in session.
  - Response (`200`): Updated run summary or revision result (`runId`, `activeRevision`, `state`, `updatedAt`).

---

## End-to-End Verification Log

1. **Create Run & Revision 2 Lineage (`9e82881b-7187-4d2e-a2a4-031abc396156`)**
   ```bash
   API_BASE="${API_BASE:-http://localhost:8080}"

   RUN_ID=$(curl -sf -X POST "${API_BASE}/api/runs" \
     -H "Content-Type: application/json" \
     -d '{"topicDescription":"revision-2-lineage-check","contentType":"BLOG"}' \
     | python3 -c "import sys,json; d=json.load(sys.stdin); print(d.get('runId') or d.get('id'))")

   curl -sS -w "\n%{http_code}" -X POST "${API_BASE}/api/runs/${RUN_ID}/decisions" \
     -H "Content-Type: application/json" \
     -H "Idempotency-Key: req-changes-${RUN_ID}" \
     -d '{"action":"REQUEST_CHANGES","expectedRevision":1,"notes":"Tighten intro and add concrete DB example"}'
   

## Non-Breaking Implementation Protocol for Future Agents

Follow this sequence for every phase below so existing invariants stay intact:

1. **Additive schema first:** Introduce new Flyway migrations (`V{N}__...sql`) with nullable columns, check constraints, or separate tables before wiring runtime code; never rewrite applied migrations.
2. **Preserve contracts & keys:** Keep existing `RunState` names, `AgentStep<I, O>` signatures, `Idempotency-Key` semantics, and `expectedRevision` optimistic-locking guards backward-compatible.
3. **Isolate side effects:** Gate external network calls, CMS adapters, and vector features behind Spring profiles or feature flags (defaulting safely in local/test runs).
4. **Verify all 3 gates before closing a PR:**
   - Targeted unit/integration tests for the new phase.
   - `./test-phase4-publishing.sh` (5/5 pass).
   - One post-restart failure telemetry check (`agent_executions` single `FAILED` row, `revision` populated, no duplicate `PIPELINE` row).

---

## Pending Phases & Production Roadmap

### Phase 5 — Final Hardening & Release Hygiene (Immediate)
- **Scope:** Close remaining post-restart verification, secret hygiene, and CI guards.
- **Concrete changes:**
  - Trigger one controlled step failure on the running build and assert 1 `FAILED` row in `agent_executions` (`revision` populated, `attempt = 1`, no duplicate `PIPELINE` row, no partial `workflow_artifacts` row).
  - Verify tracked scripts contain no database URLs or password literals; keep local overrides untracked and inject production secrets via a secret manager or protected CI environment.
  - Add automated integration tests for `REQUEST_CHANGES` → revision-2 lineage (`source_revision`, `parent_artifact_id`, `active_revision`), `Idempotency-Key` replay/mismatch (`409`), and `expectedRevision` conflicts.
- **Acceptance criteria:** Zero secrets in tracked files; CI runs lineage + Phase 4 tests; fresh `FAILED` telemetry row verified.

### Phase 6 — Researcher: Live Grounding & Ingestion Security
- **Scope:** Upgrade `ResearchAgent` from static/stub inputs to auditable, safe retrieval.
- **Concrete changes:**
  - Add allowlisted search/fetch connectors returning canonical URLs, publication dates, domain trust scores, and immutable `SourceItem` snapshots in `workflow_artifacts`.
  - Strip HTML boilerplate/paywalls, deduplicate near-identical sources, block private/metadata IP ranges (SSRF protection), and wrap untrusted page text as data rather than system instructions.
  - Keep `ResearchOutput` defensive copying (`List.copyOf`) and preserve `revision = 1` skipping during `REQUEST_CHANGES` unless explicitly forced.
- **Acceptance criteria:** SSRF/injection unit tests pass; cited artifacts remain reproducible and append-only.

### Phase 7 — Analyzer & Critic: Revision-Aware Quality Gates
- **Scope:** Turn `CriticAgent` into a deterministic-yet-diff-aware evaluator across revisions.
- **Concrete changes:**
  - Include `revision`, prior `WriterAgent` artifact `sha256`, and `reviewerNotes` in `CriticAgent` inputs so revision `N` produces distinct, auditable critique metadata rather than silently matching revision `1` hashes.
  - Add structured rubric checks (factual grounding against `ResearchOutput`, readability, `BLOG` / `SOCIAL` / `BOTH` formatting, keyword/intent alignment, and duplicate/cannibalization checks against published runs).
  - Surface rubric scores/findings in artifacts without altering `RunState` transitions.
- **Acceptance criteria:** Revision-2 `CriticAgent` reflects `reviewerNotes` and draft diffs; `REQUEST_CHANGES` → `APPROVE` flow remains green.

### Phase 8 — Publisher: Production Adapters, Media & Lease Recovery
- **Scope:** Support real CMS/social targets, rich media, and self-healing publish leases.
- **Concrete changes:**
  - Implement production `PublisherAdapter` beans (e.g., WordPress, Ghost, headless CMS, social APIs) selected by `platform`, with scoped OAuth/API-key rotation, timeouts, and rate-limit handling.
  - Add cover/inline asset upload, alt-text generation, slugs, meta descriptions, and canonical URLs; optionally add a nullable `published_revision` / `artifact_id` column on `publish_attempts` via Flyway (keeping `workflow_runs.active_revision` as the source of truth).
  - Add a scheduled `FOR UPDATE SKIP LOCKED` sweeper for expired `LEASED` rows, bounded exponential backoff + jitter for `PARTIAL_FAILURE` / `FAILED_PUBLISH`, operator replay endpoints, and webhook/engagement ingestion.
- **Acceptance criteria:** Real adapter contract tests pass with mocked HTTP/rate limits; expired leases recover without duplicate `publish_attempts` rows.

### Phase 9 — FinOps, Schema Standardization & Observability
- **Scope:** Enforce spend guardrails, schema parity, and production telemetry.
- **Concrete changes:**
  - Add nullable cost/token columns (`prompt_tokens`, `completion_tokens`, `estimated_cost_usd`) on `agent_executions` and enforce per-run `max_revisions` caps in `RevisionService` / `WorkflowController` to prevent runaway `REQUEST_CHANGES` loops.
  - Gate `pgvector` and `voice_embedding` behind explicit Flyway profiles or capability checks so `editor_db` and staging/prod schemas stay aligned.
  - Propagate OpenTelemetry trace/span IDs across HTTP, `PipelineRunner`, `ExecutionTelemetryService`, and `PublishingService`; alert on stuck `LEASED` counts, `409` spikes, and `FAILED` telemetry anomalies.
- **Acceptance criteria:** Schema migrates cleanly with and without `pgvector`; budget caps return explicit errors; traces correlate API requests to `agent_executions` and `publish_attempts`.

---

## Live Mode (OpenRouter), Transport & Local Profile Hardening

### Added Components & Responsibilities

- **`ChatClientConfig`:** Configures HTTP/1.1 transport (`RestClientCustomizer` + `JdkClientHttpRequestFactory` with read/call timeouts and correlation interceptors), agent-specific `ChatClient` beans (`researchChatClient`, `writerChatClient`, `criticChatClient`), and profile-isolated fallback wiring.
- **`StructuredLlmGateway`:** Executes structured LLM calls, propagates `StepContext` correlation metadata (`X-Correlation-Id`, `X-Run-Id`, `X-Step-Name`), logs model slugs, and records execution telemetry into `LlmTelemetrySink`.
- **`LlmTelemetrySink`:** Thread-safe `(runId, revision, stepName)` store (`record(...)`, `consume(...)`, `clearRun(...)`) capturing `RecordedTelemetry` (`modelName`, `tokensIn`, `tokensOut`, `costUsd`, `latencyMs`).

### Applied Fixes & Guardrails (Do Not Regress)

- **Profile isolation (`local` vs. `live`):** Gate `openai` `ChatClient` beans behind `@Profile("!local")` and `@ConditionalOnProperty(name = "contentforge.ai.provider", havingValue = "openai")`. Keep `local` stub `ChatModel` fallback strictly on `@Profile("local")` (never `matchIfMissing = true` on `openai`) so `ChatClientAutoConfiguration` boots offline without making outbound OpenRouter calls.
- **Model configuration:** `contentforge.ai.models.critic` updated to `nvidia/nemotron-3.5-super-vl:free` (replacing the 404 slug `nvidia/nemotron-3-ultra-550b-a55b:free`).
- **HTTP/1.1 transport:** Enforce HTTP/1.1 via `RestClientCustomizer` / `JdkClientHttpRequestFactory` with `ClientHttpRequestInterceptor` correlation logging to avoid ~70s HTTP/2 `RST_STREAM` resets in `WriterAgent`.
- **Database column sizing:** `agent_executions.model_name` sized to `VARCHAR(120)` and `error_code` to `VARCHAR(80)`.
- **OpenRouter telemetry caveat:** `LlmTelemetrySink.record(...)` currently defaults `costUsd` to `BigDecimal.ZERO` until live generation-cost lookup is wired.

---

## Live Mode (OpenRouter), Transport & Local Profile Hardening

### Added Components & Responsibilities

- **`ChatClientConfig`:** Configures HTTP/1.1 transport (`RestClientCustomizer` + `JdkClientHttpRequestFactory` with read/call timeouts and correlation interceptors), agent-specific `ChatClient` beans (`researchChatClient`, `writerChatClient`, `criticChatClient`), and profile-isolated fallback wiring.
- **`StructuredLlmGateway`:** Executes structured LLM calls, propagates `StepContext` correlation metadata (`X-Correlation-Id`, `X-Run-Id`, `X-Step-Name`), logs model slugs, and records execution telemetry into `LlmTelemetrySink`.
- **`LlmTelemetrySink`:** Thread-safe `(runId, revision, stepName)` store (`record(...)`, `consume(...)`, `clearRun(...)`) capturing `RecordedTelemetry` (`modelName`, `tokensIn`, `tokensOut`, `costUsd`, `latencyMs`).

### Applied Fixes & Guardrails (Do Not Regress)

- **Profile isolation (`local` vs. `live`):** Gate `openai` `ChatClient` beans behind `@Profile("!local")` and `@ConditionalOnProperty(name = "contentforge.ai.provider", havingValue = "openai")`. Keep `local` stub `ChatModel` fallback strictly on `@Profile("local")` (never `matchIfMissing = true` on `openai`) so `ChatClientAutoConfiguration` boots offline without making outbound OpenRouter calls.
- **Model configuration:** `contentforge.ai.models.critic` updated to `nvidia/nemotron-3.5-super-vl:free` (replacing the 404 slug `nvidia/nemotron-3-ultra-550b-a55b:free`).
- **HTTP/1.1 transport:** Enforce HTTP/1.1 via `RestClientCustomizer` / `JdkClientHttpRequestFactory` with `ClientHttpRequestInterceptor` correlation logging to avoid ~70s HTTP/2 `RST_STREAM` resets in `WriterAgent`.
- **Database column sizing:** `agent_executions.model_name` sized to `VARCHAR(120)` and `error_code` to `VARCHAR(80)`.
- **OpenRouter telemetry caveat:** `LlmTelemetrySink.record(...)` currently defaults `costUsd` to `BigDecimal.ZERO` until live generation-cost lookup is wired.

### Pending / Updated Implementation Details (Agent Handoff)

- **`ChatClientConfig.buildAgentChatClient`:** Fix the `defaultOptions(...)` type mismatch in Spring AI 2.1.1 (pass `OpenAiChatOptions` or builder matching the exact overload so `./mvnw -DskipTests test-compile` passes), remove any duplicate `researchChatClient` definitions, and ensure local mode does not fail with `IllegalStateException: No CallAdvisors available to execute`.
- **`StructuredLlmGateway.recordTelemetryIfPresent`:** Replace the placeholder comment with `telemetrySink.record(ctx.runId(), ctx.revision(), ctx.stepName(), result)` (with null guards) and fix `[LLM] start` / `[LLM] failed` logging so `model=` prints the model slug rather than the prompt text.
- **`PipelineRunner` telemetry & retries:** Audit lines around `telemetrySink.consume(...)` so intermediate retries do not drain telemetry before final `FAILED` or completed `agent_executions` writes (avoiding premature `DEFAULT_MODEL = "deterministic-or-spring-ai"` fallbacks).
- **`WriterAgent` & `workflow_artifacts` hydration:** Fix deserialization/lookup of `ResearchOutput` from `workflow_artifacts` (checking wrapper keys, field names, and `revision <= ?` ordering) so prompts receive the real topic and sources instead of `ResearchOutput[topic=No topic provided, sources=[]]`.

### Configuration & Environment Reference

```properties
# application-live.properties (reference shape; keep secrets out of git)
contentforge.ai.provider=openai
contentforge.ai.models.research=<openrouter-research-slug>
contentforge.ai.models.writer=<openrouter-writer-slug>
contentforge.ai.models.critic=nvidia/nemotron-3.5-super-vl:free
contentforge.ai.connect-timeout=15s
contentforge.ai.read-timeout=180s
contentforge.ai.call-timeout=240s
contentforge.ai.force-http1=true
spring.ai.openai.base-url=[https://openrouter.ai/api](https://openrouter.ai/api)
spring.ai.openai.api-key=${OPENROUTER_API_KEY}

# application-local.properties (offline / no live LLM calls)
contentforge.ai.provider=local
spring.ai.openai.chat.enabled=false