# contentforge-platform — Implementation & Verification Summary

## Overview
`contentforge-platform` is an open-source multi-agent content pipeline built with **Java 21**, **Spring Boot**, **Spring AI**, **PostgreSQL** (`JdbcClient` + JSONB), and **Flyway**. It supports an end-to-end flow:

`ResearchAgent` → `WriterAgent` → `CriticAgent` → `PENDING_APPROVAL` → Human-in-the-Loop (HITL) Decision (`APPROVE` / `REJECT`) → Mock Publication (`PUBLISHED`).

---

## Architecture & Implemented Components

### 1. Core SPI & Domain Model
- **`AgentStep<I, O>`**: Strongly-typed agent contract (`agentName()`, `inputType()`, `schemaVersion()`, `execute(ctx, input)`).
- **`RunState`**: Workflow lifecycle state machine (`CREATED`, `PENDING_APPROVAL`, `APPROVED`, `SCHEDULED`, `PARTIAL_FAILURE`, `PUBLISHING`, `PUBLISHED`, `FAILED_PUBLISH`, `REJECTED`).
- **`PublisherAdapter`**: Target-platform publishing SPI (e.g., `MockPublisherAdapter` for `MOCK_BLOG`), paired with `PublishRequest` and `PublishResult`.

### 2. Orchestration (`com.av.contentforge.orchestrator`)
- **`AgentRegistry`**: Resolves registered agent steps by name.
- **`ArtifactStore`**: Persists immutable step outputs as JSONB with SHA-256/content-hash tracking and loads prior revision artifacts (`loadPriorArtifacts(runId, revision)`).
- **`PipelineRunner`**: Executes agent sequences, converts raw input maps/payloads into typed step inputs via `resolveStepInput(...)` and `invokeStepExecute(...)`, saves artifacts, and records execution telemetry (`agent_executions`).
  - **Fix applied during integration:** Removed a duplicate/stale `step.execute(ctx, inputPayload)` call that caused a `ClassCastException` (`java.util.ImmutableCollections$Map1 cannot be cast to ResearchInput`), ensuring typed deserialization runs before execution and timing wraps the actual typed invocation.

### 3. Agents (`com.av.contentforge.agents`)
- **`ResearchAgent`**: Produces research output from strongly-typed input (`ResearchInput`).
- **`WriterAgent`**: Drafts content (`title`, `bodyMarkdown`, `socialCopy`) from prior artifacts.
- **`CriticAgent`**: Evaluates/critiques the draft prior to HITL review.

### 4. Publishing & REST Integration
- **`PublishingService`** (`src/main/java/com/av/contentforge/publishers/PublishingService.java`):
  - Transactional `publishNow(UUID runId, String platform)` using `JdbcClient` and row locking (`FOR UPDATE`).
  - Enforces publishable state guards (`APPROVED`, `SCHEDULED`, `PARTIAL_FAILURE`).
  - Uses deterministic idempotency keys (`<runId>:<PLATFORM>`) against `publish_attempts` (`LEASED` → `PUBLISHED` or `FAILED`).
  - Updates `workflow_runs` state to `PUBLISHED` or `FAILED_PUBLISH`.
- **`WorkflowController`** (`src/main/java/com/av/contentforge/web/WorkflowController.java`):
  - `POST /api/runs`: Creates a `workflow_runs` record (`DEFAULT_BRAND_ID = 11111111-1111-1111-1111-111111111111`), executes `DEFAULT_STEPS`, and returns `runId` + `PENDING_APPROVAL`.
  - `GET /api/runs/{runId}`: Reads run state, active revision, and `updated_at`.
  - `POST /api/runs/{runId}/decision`: Records `approval_events`, transitions state (`APPROVE` → `APPROVED` + `PublishingService.publishNow(...)`; `REJECT` → `REJECTED`), and returns updated run info.

### 5. Database Schema & Seed Data (`public`)
- Core tables: `workflow_runs`, `workflow_artifacts`, `agent_executions`, `publish_attempts`, `approval_events`, `brand_profiles`, `brand_profile_versions`.
- Seed migration: `V2__seed_default_brand.sql` (default brand profile `11111111-1111-1111-1111-111111111111`).
- **Local smoke-test note:** The target PostgreSQL instance (`editor_db.public`) did not have `pgvector` installed (`pg_available_extensions` returned 0 rows for `vector`), so `CREATE EXTENSION IF NOT EXISTS vector` and `voice_embedding vector(1536)` were temporarily omitted for the local smoke test.

---

## End-to-End Verification Log

1. **Create & Run Pipeline**
   ```bash
   curl -sS -w "\n%{http_code}" -X POST http://localhost:8080/api/runs \
     -H "Content-Type: application/json" \
     -d '{
       "topicDescription": "Idempotent publishing with PostgreSQL and Spring AI",
       "contentType": "BOTH"
     }'
   ```
   - Result: `200` with `{"runId":"acf8bd80-5ab3-43c1-be59-ec5be8dc9f7a","state":"PENDING_APPROVAL"}`.

2. **Persistence & Telemetry Checks**
   - Verified rows in `public.workflow_artifacts` and `public.agent_executions` for `acf8bd80-5ab3-43c1-be59-ec5be8dc9f7a`.

3. **HITL Approval & Mock Publish**
   ```bash
   RUN_ID="acf8bd80-5ab3-43c1-be59-ec5be8dc9f7a"
   curl -sS -w "\n%{http_code}" -X POST "http://localhost:8080/api/runs/${RUN_ID}/decision" \
     -H "Content-Type: application/json" \
     -d '{
       "action": "APPROVE",
       "actorId": "abhishek",
       "notes": "Looks good",
       "platform": "MOCK_BLOG"
     }'
   ```
   - Result: Run state transitioned to `PUBLISHED`.

---

## Remaining Follow-Ups
- Restore `pgvector` support on the target PostgreSQL instance (or switch to a `pgvector`-enabled Postgres image) and align Flyway migration locations (`src/main/resources/db/migration/` vs. `spring.flyway.locations`).
- Verify `publish_attempts` idempotency on duplicate `APPROVE` calls and check `approval_events` audit rows.
- Add automated integration tests (e.g., Testcontainers with `pgvector` once available).