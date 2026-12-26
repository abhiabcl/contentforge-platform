# contentforge-platform — Implementation, Verification & AI Agent Guide

## Overview
`contentforge-platform` is a multi-agent content orchestration service built with **Java 21**, **Spring Boot**, **Spring AI**, **PostgreSQL** (`JdbcClient` + JSONB), and **Flyway**. It executes a typed agent pipeline with human-in-the-loop (HITL) decisions, immutable per-revision artifacts, and idempotent publishing:

`ResearchAgent` → `WriterAgent` → `CriticAgent` → `PENDING_APPROVAL` → `POST /api/runs/{runId}/decision` (`APPROVE` | `REQUEST_CHANGES` | `REJECT`) → `PUBLISHED` / `REJECTED`

This README is structured to serve as both a verification summary and an operational context brief for AI coding agents implementing future features without breaking existing invariants.

---

## AI Agent Quick-Start & Invariants

Before modifying code, assume these invariants hold unless a Flyway migration and service refactor explicitly change them:

1. **State machine discipline:** Never invent ad-hoc states like `REVISION_REQUESTED`. Revision loops transition `PENDING_APPROVAL` → `RUNNING` → `PENDING_APPROVAL` using `RunState`.
2. **Row-level locking:** Mutations to `workflow_runs` and publish leasing (`PublishingService`, `RevisionService`) must acquire locks (`SELECT ... FOR UPDATE`) inside `@Transactional` boundaries.
3. **Artifact immutability:** `workflow_artifacts` is append-only per `(run_id, step_name, revision)`. During `REQUEST_CHANGES`, keep `ResearchAgent` at `revision = 1` and write new artifacts for `REVISION_STEPS` (`WriterAgent`, `CriticAgent`).
4. **Context separation:** Pass `priorArtifacts` via `WorkflowContext`, not nested inside `input_payload`.
5. **Audit accuracy:** Always record `approval_events.revision` using the run's actual `active_revision` (never hardcoded `1`).
6. **Single decision route:** Keep a single `@PostMapping("/{runId}/decision")` handler on `WorkflowController` returning `ResponseEntity>`.
7. **Registry lookups:** Resolve steps through `AgentRegistry.find(stepName).orElseThrow(...)`.
8. **Shell test portability:** Keep CLI scripts compatible with environments lacking `jq`; use `python3` and separate body/status temp files.

---

## Repository Map & Component Responsibilities

| Layer / Package | Component | Responsibility & Notes |
| :--- | :--- | :--- |
| **SPI** | `AgentStep<I, O>` | Typed contract: `agentName()`, `inputType()`, `schemaVersion()`, `execute(ctx, input)`. |
| **SPI** | `RunState` | Lifecycle states: `CREATED`, `PENDING_APPROVAL`, `RUNNING`, `APPROVED`, `SCHEDULED`, `PARTIAL_FAILURE`, `PUBLISHING`, `PUBLISHED`, `FAILED_PUBLISH`, `REJECTED`. |
| **SPI** | `PublisherAdapter` | Publishing adapter contract (e.g., `MockPublisherAdapter` for `MOCK_BLOG`) + `PublishRequest` / `PublishResult`. |
| **Orchestrator** | `AgentRegistry` | Bean registry lookup via `find(String agentName)` returning `Optional<AgentStep<?, ?>>`. |
| **Orchestrator** | `ArtifactStore` | Persists JSONB artifacts with content hashes; loads prior artifacts via `loadPriorArtifacts(runId, revision)`. |
| **Orchestrator** | `PipelineRunner` | Resolves typed inputs (`resolveStepInput`), invokes `invokeStepExecute` (no raw `Map` cast), saves artifacts, records `agent_executions`. |
| **Orchestrator** | `RevisionService` | Locks run row, transitions `PENDING_APPROVAL` → `RUNNING`, bumps `active_revision`, loads `priorArtifacts`, runs `REVISION_STEPS`, returns to `PENDING_APPROVAL`. |
| **Agents** | `ResearchAgent` / `ResearchOutput` | Produces research output; `ResearchOutput` normalizes `topic` and defensively copies `sources` (`List.copyOf`), with `SourceItem` citation support. |
| **Agents** | `WriterAgent` | Drafts `title`, `bodyMarkdown`, `socialCopy` using `activeRevision`, research context, prior artifacts, and `reviewerNotes`. |
| **Agents** | `CriticAgent` | Critiques draft artifacts before HITL review. |
| **Publishers** | `PublishingService` | Transactional `publishNow(UUID runId, String platform)` with `FOR UPDATE`, state guards (`APPROVED`, `SCHEDULED`, `PARTIAL_FAILURE`), deterministic idempotency key `<runId>:<PLATFORM>` in `publish_attempts` (`LEASED` → `PUBLISHED` \| `FAILED`). |
| **Web** | `WorkflowController` | `POST /api/runs`, `GET /api/runs/{runId}`, `POST /api/runs/{runId}/decision` (`DEFAULT_BRAND_ID = 11111111-1111-1111-1111-111111111111`, `DEFAULT_STEPS`). |

### Applied Integration Fixes (Do Not Regress)
- **`PipelineRunner`:** Removed a stale `step.execute(ctx, inputPayload)` call that triggered `ClassCastException` (`ImmutableCollections$Map1` cannot cast to `ResearchInput`).
- **`WorkflowController`:** Removed duplicate `@PostMapping("/{runId}/decision")` methods, fixed malformed `ResponseEntity>` generic syntax to `ResponseEntity>`, unified `JdbcClient` usage, and replaced hardcoded `revision = 1` in `approval_events`.

---

## Database Schema & Environment Notes

- **Tables (`public`):** `workflow_runs`, `workflow_artifacts`, `agent_executions`, `publish_attempts`, `approval_events`, `brand_profiles`, `brand_profile_versions`.
- **Seed migration:** `V2__seed_default_brand.sql` (`11111111-1111-1111-1111-111111111111`).
- **Local smoke-test caveat:** Target DB (`editor_db.public`) lacked `pgvector` (`pg_available_extensions` had 0 rows for `vector`), so `CREATE EXTENSION IF NOT EXISTS vector` and `voice_embedding vector(1536)` were temporarily omitted locally. Gate vector queries behind capability checks or migration profiles until standardized.

---

## API Contracts (Current v1)

- `POST /api/runs`
  - Request: `{"topicDescription": "...", "contentType": "BOTH" | "BLOG" | "SOCIAL"}`
  - Response (`200`): `{"runId": "<uuid>", "state": "PENDING_APPROVAL"}`
- `GET /api/runs/{runId}`
  - Response (`200`): Run summary (`id`, `state`, `active_revision`, `updated_at`).
- `POST /api/runs/{runId}/decision`
  - Request: `{"action": "APPROVE" | "REQUEST_CHANGES" | "REJECT", "actorId": "...", "notes": "...", "platform": "MOCK_BLOG"}`
  - Response (`200`): Updated run summary or revision result (`runId`, `activeRevision`, `state`).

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