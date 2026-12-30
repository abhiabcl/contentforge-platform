# ContentForge Platform: Setup and Use Guide

## Prerequisites

- Java 21
- PostgreSQL compatible with the project's Flyway migrations (PostgreSQL 15+ recommended)
- Network access to Maven Central for the first Maven Wrapper build
- An LLM provider credential only when using live AI mode

## 1. Prepare PostgreSQL

Create a database and a dedicated role, then grant the role access to the database and `public` schema. Choose a unique local password and keep it outside source control.

Example SQL (run as a PostgreSQL administrator; replace the placeholders):

```sql
CREATE ROLE contentforge LOGIN PASSWORD '<local-password>';
CREATE DATABASE contentforge OWNER contentforge;
\c contentforge
GRANT ALL ON SCHEMA public TO contentforge;
```

Flyway applies `src/main/resources/db/migration` on startup. The application uses `ddl-auto=validate`; do not use Hibernate schema generation to modify deployed databases.

## 2. Configure and run locally

The default profile is `local`, which disables live OpenAI chat calls. Export database settings before starting:

```bash
export SPRING_PROFILES_ACTIVE=local
export DB_URL='jdbc:postgresql://localhost:5432/contentforge'
export DB_USER='contentforge'
export DB_PASSWORD='<local-password>'

./mvnw test
./mvnw spring-boot:run
```

The API listens on port 8080 by default. The management endpoints listen on `127.0.0.1:8081` by default:

- `GET http://localhost:8081/actuator/health`
- `GET http://localhost:8081/actuator/health/readiness`
- `GET http://localhost:8081/actuator/metrics`

Local logs are written to `logs/contentforge-platform.log` and the console. Override the active file with `LOG_FILE`.

## 3. Use the workflow

Publisher credentials are encrypted at rest using AES-GCM. Before entering credentials, provide a base64-encoded 32-byte key through a protected deployment environment or secret manager:

```bash
export PUBLISHER_CREDENTIALS_ENCRYPTION_KEY='<base64-encoded-32-byte-key>'
export LLM_CREDENTIALS_ENCRYPTION_KEY='<different-base64-encoded-32-byte-key>'
```

Do not commit either key, put them in `application.properties`, or reuse them across unrelated environments. Back them up securely: losing a key makes the corresponding saved credentials undecryptable. Settings pages never redisplay saved credential values. Protect the pages and workflow APIs behind authentication and TLS; this application does not currently provide a user/tenant authorization boundary.

Open **Publisher settings** from Recent Runs and enable the desired publishers. Configure the site/API base URL and enter the matching credential fields:

- **X:** OAuth 2.0 user access token with post-writing permission (`tweet.write`).
- **LinkedIn:** OAuth 2.0 access token with `w_member_social`, plus the publishing member or organization URN. The REST API version defaults to `202612`; set `LINKEDIN_API_VERSION` to a currently supported version when deploying.
- **WordPress:** site root URL, username, and a WordPress Application Password.
- **Ghost:** site root URL and Ghost Admin API key in `key-id:hex-secret` format.

Tokens are provisioned outside ContentForge; interactive OAuth authorization and token refresh are not implemented. Leave credential fields blank to retain saved credentials; use **Delete saved credentials** to remove them. WordPress/Ghost Markdown drafts are converted to HTML before posting. Media uploads are not implemented.

On the run form, select one or more enabled destinations before starting. The WriterAgent creates a separate, capped draft for each. Approval publishes all selected destinations concurrently, with provider-specific attempt records. Failed or partially failed runs can be retried with `POST /api/runs/{runId}/publish/retry`. Provider-side duplicate posts remain possible if a provider accepts a request but the application crashes before persisting its response; providers do not all support idempotency keys.

### Pending before production use

1. Put the publisher and LLM settings pages, approval/retry APIs, and database behind authenticated administration access and TLS. ContentForge currently has no built-in authorization or tenant boundary.
2. Run Flyway migrations against the target PostgreSQL version, including V7 publisher credential encryption, V8 legacy failed-state normalization, and V9 versioned LLM settings; the automated test context does not run the migrations.
3. Configure provider accounts and credentials, then verify each adapter in a provider-approved sandbox or test account. The automated HTTP tests use mocked responses and do not validate live provider entitlements.
4. Decide how to manage encryption-key rotation and recovery. Publisher and LLM ciphertext use separate external 32-byte keys; losing or changing either key makes its existing credentials unusable. Keep the LLM key available while any run references an older settings version.
5. Add an authenticated OAuth authorization/refresh flow for X and LinkedIn if manually renewing access tokens is not acceptable.
6. Add scheduled outbox recovery, provider-specific retry/backoff and rate-limit handling, and reconciliation for ambiguous timeouts before relying on multi-instance publishing.
7. Configure provider/model pricing before relying on the optional run-cost field; automatic cost enforcement is not implemented.

X weighted character counting, provider-specific media uploads, arbitrary custom platforms, and per-tenant publisher settings are not implemented.

Create a run:

```bash
curl -sS -X POST http://localhost:8080/api/runs \
  -H 'Content-Type: application/json' \
  -d '{"topicDescription":"A practical guide to workflow observability","contentType":"BLOG"}'
```

The response contains a `runId`. Poll `GET /api/runs/{runId}` until the run reaches `PENDING_APPROVAL`. Then submit one of these actions to `POST /api/runs/{runId}/decisions`:

- `REQUEST_CHANGES` with `expectedRevision` and optional reviewer `notes`
- `APPROVE` with `expectedRevision`; all destinations selected for the run are published
- `REJECT` with `expectedRevision`

The selected destination list, generation settings, active LLM configuration version, and revision limit are snapshotted into the run input. Updating an LLM or publisher generation profile later affects new runs, not revisions of existing runs. Publisher API URL and credential settings are read from the current publisher configuration at publish time.

Send a stable `Idempotency-Key` for decision requests that may be retried. Reuse the same key only for the same request body. Stale revisions or conflicting updates return HTTP 409.

To remove a run, use **Delete** next to it in **Recent Runs** and confirm the prompt. The application deletes the run, artifacts, approvals, execution/LLM audit, publishing attempts, and decision-idempotency data in one database transaction. Active runs (`CREATED`, `RUNNING`, `SCHEDULED`, or `PUBLISHING`) cannot be deleted; wait until the workflow finishes. Deleting a run does not delete content already published to an external platform.

Example review:

```bash
curl -sS -X POST http://localhost:8080/api/runs/<run-id>/decisions \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: review-<run-id>-rev1' \
  -d '{"action":"REQUEST_CHANGES","actorId":"reviewer","expectedRevision":1,"notes":"Add a concrete example"}'
```

## 4. Configure LLM settings

Open **LLM settings** from Recent Runs. Configure an OpenAI-compatible endpoint, API key, per-role Research/Writer/Critic models, generation options, request timeout, retries, and revision limit. HTTPS is required except for localhost development. The API key is write-only in the UI and encrypted at rest using `LLM_CREDENTIALS_ENCRYPTION_KEY`.

Save settings to create an immutable configuration version. New runs use the active version; in-flight runs and later revisions keep the version selected when the run started. Changes take effect immediately without restarting the app. **Test connection** sends a real short prompt through the active Writer model and may incur provider charges.

The optional maximum-run-cost value is stored with each version but is not currently enforced because ContentForge does not have reliable provider/model price data. Do not use it as a spending cap. Token counts are recorded for observability.

The first release supports OpenAI-compatible chat-completions endpoints. Interactive provider authorization, provider-specific model discovery, and automatic API key rotation are not included.

## 5. Legacy startup AI configuration

Existing deployments can continue to use startup-bound environment settings through the `live` profile:

```bash
export SPRING_PROFILES_ACTIVE=live
export DB_URL='jdbc:postgresql://<db-host>:5432/contentforge'
export DB_USER='contentforge'
export DB_PASSWORD='<secret-from-your-secret-manager>'
export OPENAI_API_KEY='<secret-from-your-secret-manager>'
export SPRING_AI_OPENAI_BASE_URL='<provider-base-url>'
export CONTENTFORGE_AI_PROVIDER=openai
export MODEL_RESEARCH='<research-model>'
export MODEL_WRITER='<writer-model>'
export MODEL_CRITIC='<critic-model>'
export MAX_REVISIONS=2
export MAX_RUN_COST_USD=1.00

./mvnw spring-boot:run
```

Do not put credentials in tracked properties files, shell scripts, or documentation. Supply them through a secret manager or protected deployment environment. Review `application-live.properties` for the currently required settings and timeouts. These startup values are used only for runs without a saved GUI configuration version and as initial UI defaults.

## 6. Concurrency, logs, and operations

The workflow executor defaults to 2 core workers, 8 maximum workers, and a 100-task queue. Tune together using:

- `WORKFLOW_CORE_POOL_SIZE`
- `WORKFLOW_MAX_POOL_SIZE`
- `WORKFLOW_QUEUE_CAPACITY`

These are per-instance in-memory limits, not a distributed queue. Monitor Actuator health/metrics and `contentforge.workflow.steps` / `contentforge.workflow.step.duration`. Keep the management port private; the default bind address is loopback.

Rolling log defaults are 10 MB per file, 30 days, and a 1 GB total cap. Change rotation with Spring Boot's `logging.logback.rollingpolicy.*` settings; do not log prompts or secrets to improve debugging.

## 7. Build and tests

```bash
./mvnw test
./mvnw -DskipTests package
```

The application-context test uses an in-memory H2 database and does not apply production migrations. Database integration/smoke tests require a reachable PostgreSQL database and valid `DB_URL`, `DB_USER`, and `DB_PASSWORD`. For a live profile, external provider credentials and connectivity are also required.
