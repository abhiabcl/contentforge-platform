# ContentForge Platform: Project Context

This document is the architectural and code-level orientation for developers and AI coding agents. Treat existing database migrations as immutable once applied; schema changes belong in new Flyway migrations.

## Purpose and current scope

ContentForge is a Java 21 / Spring Boot service that generates content through a typed agent pipeline, persists each step as an immutable versioned artifact, pauses for human review, and can publish through a `PublisherAdapter`. PostgreSQL stores workflow state, artifacts, decisions, publishing attempts, and execution telemetry.

Current agent flow:

```text
POST /api/runs
  -> persist CREATED run and queue bounded background work
  -> ResearchAgent -> WriterAgent -> CriticAgent
       -> WriterAgent emits per-platform drafts using saved generation profiles
  -> PENDING_APPROVAL
  -> POST /api/runs/{runId}/decisions
       -> REQUEST_CHANGES: claim a revision, run WriterAgent -> CriticAgent, return to review
       -> APPROVE: publish via configured adapter
       -> REJECT: terminal rejection
```

The workflow executor is process-local and bounded; it is not a durable job queue. A process restart can lose queued work. Use an external durable broker/outbox before claiming crash-safe or multi-instance job delivery.

## HLD — high-level design

```text
Browser / API client
       |
       +-- /ui/* (Thymeleaf UI)
       |
       +-- /api/runs (WorkflowController)
                |
         PostgreSQL: workflow_runs
                |
       Bounded workflowTaskExecutor
                |
         PipelineRunner
          /    |     \
 Research  Writer  Critic
    |        |       |
    +-- StructuredLlmGateway -- versioned provider clients -- OpenAI-compatible / Gemini Interactions
                                      |
                           encrypted LLM config versions
                |
         ArtifactStore + execution telemetry
                |
      PENDING_APPROVAL / decisions
                |
        PublishingService
                |
        PublisherAdapter
```

### Main architectural boundaries

- **Web** (`web`, `ui`): request parsing, HTTP/UI responses, and workflow entry points.
- **Orchestration** (`orchestrator`): state transitions, step dispatch, artifacts, revisions, execution metadata.
- **Agent SPI** (`spi`): typed `AgentStep<I,O>` and publisher contracts; implementations should depend on these contracts rather than concrete adapters.
- **Agents** (`agents`): content generation and review; no direct persistence or HTTP controller responsibilities.
- **AI integration** (`ai`, `config`): provider clients for OpenAI-compatible chat completions and Google Gemini Interactions, structured calls, estimated input prompt budgets, timeouts, retry policy, correlation, and LLM telemetry.
- **LLM settings** (`LlmSettingsController`, `LlmSettingsService`, `LlmRuntimeClientRegistry`): global provider/endpoint, encrypted credential, per-role models, generation options, estimated input token budget, retry/timeout settings, and revision/cost budgets; routes require `ADMIN`. `application.properties` and environment variables supply defaults until the first saved database version.
- **Security** (`security`): database-backed accounts, BCrypt password hashes, session-based login, CSRF protection, `ADMIN`/`EDITOR`/`REVIEWER` authorization, and first-admin bootstrap through deployment environment variables.
- **Publishing** (`publishers`): X, LinkedIn, WordPress, Ghost, and mock adapters; bounded parallel dispatch; per-destination leases and attempt persistence.
- **Publisher configuration** (`PublisherConfigurationService`): app-wide platform profiles, generation constraints, API metadata, encrypted credentials, and available adapter status.
- **Database**: PostgreSQL JSONB and Flyway migrations. Runtime schema is validated by Hibernate, not generated from entities.

## LLD — implementation notes and invariants

### Workflow execution and concurrency

- Workflow runs are submitted to a bounded `ThreadPoolTaskExecutor` (`contentforge.workflow.executor.*`). Queue saturation rejects new work; the API marks that new run terminal and surfaces the rejection.
- The executor propagates MDC values to worker threads and waits for active tasks during orderly shutdown.
- LLM calls must not hold a database transaction or row lock. `PipelineRunner` performs agent execution first, then writes its artifact and successful execution record together in a short transaction.
- State-changing decisions use `SELECT ... FOR UPDATE`, expected-revision checks, and idempotency records. Keep state transitions centralized in `RunState`/`PipelineRunner`.
- Persisted legacy state `FAILED` is interpreted as `FAILED_TERMINAL`; new failure paths must write the enum-backed state name. Flyway V8 normalizes existing rows.
- Deletion from Recent Runs uses `RunDeletionService`, locks the run row, and refuses while `CREATED`, `RUNNING`, `SCHEDULED`, or `PUBLISHING`. `workflow_runs` cascades to its dependent rows; `llm_usage_audit` is explicitly removed and has a database cascade constraint.
- Deleting a run removes local workflow history only. It cannot retract content already published to an external system.
- Executor limits are per application instance. Size aggregate concurrency against provider quotas and PostgreSQL pool capacity; this is not cross-instance coordination.

### Artifacts, revisions, and audit

- `ArtifactStore` persists JSONB artifacts with schema version, SHA-256, revision, and optional lineage.
- Artifacts are append-only and unique by `(run_id, step_name, revision)`. Do not update an existing artifact to represent a new revision.
- `WorkflowContext.priorArtifacts` carries previous output into later agent steps. Keep workflow inputs separate from generated artifacts.
- Selected destinations and prompt-safe platform profiles are snapshotted in the run input and `workflow_runs.target_platforms`; revisions reuse that snapshot so config edits do not silently change an in-progress run.
- A run snapshots the active LLM configuration version and revision budget at creation. `llm_configuration_versions` is append-only and stores independent provider profiles; the settings UI loads the latest version for the selected provider, while saving activates that version globally for new runs. Each revision resolves its exact snapshot, so existing runs remain unchanged. OpenAI-compatible ChatClients are cached by immutable version and role with a bounded cache; Gemini Interactions requests use that same immutable configuration snapshot.
- LLM API credentials are encrypted with AES-GCM in `llm_configuration_versions.encrypted_api_key`; set `LLM_CREDENTIALS_ENCRYPTION_KEY` to a base64-encoded 32-byte key. Never log or render the credential. The global settings page requires the built-in `ADMIN` role.
- A connection test performs a real provider request and can incur usage charges. Provider modes are OpenAI-compatible chat completions and Google's native Interactions API.
- Input prompt budgets are estimates derived from UTF-8 prompt size with reserved request overhead; they are not provider-tokenizer exact. Optional research, prior-draft, and editorial context is compacted before required topic/reviewer feedback is rejected.
- Writer revisions explicitly treat reviewer comments as acceptance criteria, preserve accurate unmentioned draft content, and keep comments protected during prompt compaction.
- `WriterOutput.platformPosts` contains one tailored draft per selected platform. Configured maximums are enforced as Unicode code-point limits; real adapters must additionally enforce provider-native length/format rules.
- Approval publishes every selected destination concurrently through a bounded executor. Each provider call runs outside a database transaction; `publish_attempts` uses a per-run/platform idempotency key and lease to prevent concurrent duplicate attempts.
- Failed or partially failed publishing can be retried through `POST /api/runs/{runId}/publish/retry`. A process crash after a provider accepts a post but before the result is persisted can still result in a duplicate on retry where the provider offers no idempotency support.
- `PublisherCredentialStore` is the credential-source boundary. The current implementation stores AES-GCM ciphertext in `publisher_configs.credential_ciphertext`; the 32-byte encryption key is supplied through `PUBLISHER_CREDENTIALS_ENCRYPTION_KEY`, never the database or source control.
- X and LinkedIn use manually provisioned OAuth access tokens; interactive OAuth authorization and refresh are not implemented. WordPress uses an application password and Ghost uses an Admin API key. Image/video uploads and other media-specific API features are not included.
- `approval_events` records reviewer decisions at the revision actually reviewed.
- Add additive Flyway migrations for schema changes. Do not edit deployed migrations or clear `flyway_schema_history`.

### Telemetry and observability

- Logs carry `correlationId` and `runId` MDC fields while an agent step executes. Keep prompts, credentials, and full generated content out of logs.
- Rolling file logs default to 10 MB per file, 30 days, and a 1 GB cap; console output remains enabled. Override `LOG_FILE` when deploying.
- Micrometer emits `contentforge.workflow.steps` counters and `contentforge.workflow.step.duration` timers tagged by the bounded agent name and outcome.
- Spring Actuator exposes health, readiness/liveness, info, and metrics on the management port (default `127.0.0.1:8081`). Bind it to a private interface and apply network/access controls before exposing it beyond localhost.
- Existing `agent_executions` and `llm_usage_audit` records are the database-level audit sources; maintain error status and run/revision/step context.

### SOLID and extension guidance

- Keep controller classes as transport adapters; move new workflow policy into orchestration services.
- Add agents by implementing `AgentStep<I,O>` and registering a Spring bean. Resolve steps through `AgentRegistry`; reject duplicate names.
- Add publishers through `PublisherAdapter`; do not embed vendor APIs in the workflow controller.
- Prefer constructor injection, immutable records for request/output data, explicit validation, and small services with one responsibility.
- Depend on interfaces at integration boundaries. Preserve typed input/output contracts; avoid passing unvalidated raw maps below the web boundary.
- Use explicit failure states and logs with identifiers; do not convert infrastructure failures into successful or empty results.

### Known boundaries to preserve or address in separate work

- Tenant and brand selection currently use default values in `WorkflowController`; built-in authentication and roles do not provide tenant isolation.
- The worker queue is in memory; startup recovery and distributed scheduling are not implemented.
- LLM estimated cost remains zero unless the provider supplies an explicit value; do not treat it as provider-billed cost without reconciliation.
- The optional maximum-run-cost field is persisted and snapshotted but is not enforced yet: current telemetry records token counts, not reliable provider pricing. Do not rely on it as a spending cap.
- Exposed Actuator metrics may reveal operational data; protect the management interface at the deployment/network layer.
- Publisher configuration and credentials are app-wide. The settings page requires `ADMIN`, but per-tenant settings and data isolation are not implemented.
- LLM configuration and credentials are also app-wide and require the `ADMIN` role. Older configuration versions depend on retaining the same decryption key until no runs reference them.
- OAuth tokens are manually entered and do not refresh automatically. X length enforcement remains subject to X's weighted character rules; the API is the final authority.
- Leases recover after expiry only when a retry request is made; there is no scheduled outbox worker or automatic startup recovery yet.
- Adapter HTTP tests use mocked provider responses. The current test context does not apply Flyway migrations or verify behavior with live provider accounts; validate both against the deployment PostgreSQL version and provider-approved test accounts before production.
- Define encryption-key rotation/recovery procedures before storing production credentials. `PUBLISHER_CREDENTIALS_ENCRYPTION_KEY` is external to the database, and losing it makes existing ciphertext unrecoverable.
- Follow-up publisher work includes interactive OAuth/token refresh, automatic outbox recovery and provider-specific retry/backoff, X weighted character validation, media uploads, and tenant-scoped publisher configuration.

## Safe change checklist

1. Trace affected callers, persistence boundaries, and state transitions before changing behavior.
2. Keep external LLM/publisher calls outside long-running database transactions.
3. Keep idempotency, revision checks, and immutable artifact lineage consistent.
4. Add focused tests for introduced concurrency, error, and boundary behavior.
5. Add a new Flyway migration for schema changes and update this context document when responsibilities or invariants change.
6. Run targeted tests and `./mvnw -DskipTests package`; run integration tests with an explicitly configured PostgreSQL database.
