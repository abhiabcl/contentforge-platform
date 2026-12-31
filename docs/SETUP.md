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

Do not commit either key, put them in `application.properties`, or reuse them across unrelated environments. Back them up securely: losing a key makes the corresponding saved credentials undecryptable. Settings pages never redisplay saved credential values. The application enforces user authentication and roles, but does not provide tenant isolation; use TLS in deployment.

## 4. Authentication and access control

The application uses database-backed accounts, BCrypt password hashes, server-side sessions, and CSRF protection. There is no public registration or default account. For the first deployment, set both environment variables before starting the application:

```bash
export AUTH_BOOTSTRAP_ADMIN_USERNAME='contentforge-admin'
export AUTH_BOOTSTRAP_ADMIN_PASSWORD='<unique-password-of-at-least-12-characters>'
export SESSION_COOKIE_SECURE=true
```

The bootstrap account is inserted only when the user table is empty. Restarting with these variables does not reset an existing password. Keep the bootstrap password in a secret manager and unset it after initial provisioning. If the variables are not configured, startup remains locked down but sign-in is unavailable until an administrator is provisioned. Passwords must be at least 12 characters and no more than 72 UTF-8 bytes.

Sign in at `/login`. Roles are:

- `ADMIN`: manage users and global LLM/publisher settings; delete runs and retry publishing; create runs and review decisions.
- `EDITOR`: create and view runs.
- `REVIEWER`: view runs and approve, reject, or request revisions.

Only an administrator can manage accounts through the authenticated, CSRF-protected `POST /api/admin/users`, `GET /api/admin/users`, and `PUT /api/admin/users/{username}` endpoints. The create request has `username`, `password`, and `role`; the update request can set `role`, `enabled`, and/or a new `password`. The last enabled administrator cannot be disabled or demoted. Account responses never include password hashes.

The API uses the same session authentication as the UI; state-changing browser/API requests must include a CSRF token. Use HTTPS in deployment and keep `SESSION_COOKIE_SECURE=true` when TLS terminates at the application or a correctly configured trusted proxy. Apply login rate limiting at the ingress/reverse proxy.

Open **Publisher settings** from Recent Runs and enable the desired publishers. Configure the site/API base URL and enter the matching credential fields:

- **X:** OAuth 2.0 user access token with post-writing permission (`tweet.write`).
- **LinkedIn:** OAuth 2.0 access token with `w_member_social`, plus the publishing member or organization URN. The REST API version defaults to `202612`; set `LINKEDIN_API_VERSION` to a currently supported version when deploying.
- **WordPress:** site root URL, username, and a WordPress Application Password.
- **Ghost:** site root URL and Ghost Admin API key in `key-id:hex-secret` format.

Tokens are provisioned outside ContentForge; interactive OAuth authorization and token refresh are not implemented. Leave credential fields blank to retain saved credentials; use **Delete saved credentials** to remove them. WordPress/Ghost Markdown drafts are converted to HTML before posting. Media uploads are not implemented.

On the run form, select one or more enabled destinations before starting. The WriterAgent creates a separate, capped draft for each. Ghost always publishes the full saved article body; other destinations use their platform-specific drafts when available. Approval publishes all selected destinations concurrently, with provider-specific attempt records. An administrator can retry failed or partially failed publishing from the run workbench; it reuses the saved approved draft and does not rerun AI. For a Ghost post that is already published, an administrator can update that existing post in place from the saved full article, without creating a duplicate or rerunning AI. The API alternatives are `POST /api/runs/{runId}/publish/retry` and `POST /api/runs/{runId}/publish/republish`. Provider-side duplicate posts remain possible if a provider accepts a request but the application crashes before persisting its response; providers do not all support idempotency keys.

### Pending before production use

1. Configure HTTPS, secure cookies, a secret manager, and ingress login rate limiting. The built-in roles are single-tenant; they are not tenant isolation.
2. Run Flyway migrations against the target PostgreSQL version, including V7 credential encryption, V8 legacy failed-state normalization, V9 versioned LLM settings, V10 user accounts, and V11 prompt input budgets; the automated application-context test does not run the migrations.
3. Configure provider accounts and credentials, then verify each adapter in a provider-approved sandbox or test account. The automated HTTP tests use mocked responses and do not validate live provider entitlements.
4. Decide how to manage encryption-key rotation and recovery. Publisher and LLM ciphertext use separate external 32-byte keys; losing or changing either key makes its existing credentials unusable. Keep the LLM key available while any run references an older settings version.
5. Add an authenticated OAuth authorization/refresh flow for X and LinkedIn if manually renewing access tokens is not acceptable.
6. Add scheduled outbox recovery, provider-specific retry/backoff and rate-limit handling, and reconciliation for ambiguous timeouts before relying on multi-instance publishing.
7. Configure provider/model pricing before relying on the optional run-cost field; automatic cost enforcement is not implemented.

X weighted character counting, provider-specific media uploads, arbitrary custom platforms, and per-tenant publisher settings are not implemented.

The following API examples require an authenticated session and CSRF token. For interactive use, sign in through `/login` and use the UI; API clients must retain the session cookie and submit the CSRF token returned by the login form.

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
  -d '{"action":"REQUEST_CHANGES","expectedRevision":1,"notes":"Add a concrete example"}'
```

## 5. Configure LLM settings

Open **LLM settings** from Recent Runs. Select either an OpenAI-compatible chat-completions provider or Google Gemini Interactions. Each provider keeps its own complete settings and encrypted API key; selecting a provider loads its latest saved profile. Saving creates a new immutable version and activates that provider for new runs. Configure the endpoint, per-role Research/Writer/Critic models, generation options, estimated input prompt budget, output token limit, request timeout, retries, and revision limit. HTTPS is required except for localhost development. The API key is write-only in the UI and encrypted at rest using `LLM_CREDENTIALS_ENCRYPTION_KEY`.

Save settings to create an immutable configuration version. New runs use the active version; in-flight runs and later revisions keep the version selected when the run started. Changes take effect immediately without restarting the app. **Test connection** sends a real short prompt through the active Writer model and may incur provider charges.

For Google AI Studio's native Interactions API, select **Google Gemini Interactions**, use the endpoint `https://generativelanguage.googleapis.com/v1beta/interactions`, enter the AI Studio API key, and select a model ID available to the account. Gemini calls use Google's official `google-genai` Java SDK with a JSON-schema response format derived from the agent output type; Research is instructed to return no more than five sources with summaries under 60 words. The configured endpoint's API version and timeout are passed to the SDK, and **Maximum response tokens** becomes `generation_config.max_output_tokens`. The SDK extracts text from the interaction's model-output steps.

Startup defaults can be set in `application.properties` or overridden with environment variables:

```properties
contentforge.llm.provider=${CONTENTFORGE_LLM_PROVIDER:openai-compatible}
contentforge.llm.endpoint-url=${CONTENTFORGE_LLM_ENDPOINT_URL:}
contentforge.llm.api-key=${CONTENTFORGE_LLM_API_KEY:${spring.ai.openai.api-key:}}
contentforge.llm.model=${CONTENTFORGE_LLM_MODEL:}
contentforge.llm.research-model=${CONTENTFORGE_LLM_RESEARCH_MODEL:${contentforge.llm.model}}
contentforge.llm.writer-model=${CONTENTFORGE_LLM_WRITER_MODEL:${contentforge.llm.model}}
contentforge.llm.critic-model=${CONTENTFORGE_LLM_CRITIC_MODEL:${contentforge.llm.model}}
contentforge.llm.max-input-tokens=${CONTENTFORGE_LLM_MAX_INPUT_TOKENS:500}
contentforge.llm.max-output-tokens=${CONTENTFORGE_LLM_MAX_OUTPUT_TOKENS:4096}
```

For Gemini, set `CONTENTFORGE_LLM_PROVIDER=gemini-interactions`, `CONTENTFORGE_LLM_ENDPOINT_URL=https://generativelanguage.googleapis.com/v1beta/interactions`, `CONTENTFORGE_LLM_API_KEY`, and `CONTENTFORGE_LLM_MODEL` (or role-specific model variables). These properties prefill settings before the first database-backed configuration is saved; a saved version in the LLM settings UI takes precedence. The input budget is an estimate based on UTF-8 prompt size with reserved request overhead, not a provider tokenizer. Optional research, previous-draft text, and editorial guidance are compacted first; topic, destination requirements, and reviewer comments are preserved. If required content alone exceeds the estimate, the run fails clearly instead of silently dropping the review request.

On revisions, WriterAgent treats each reviewer comment as an acceptance criterion, applies requested edits to the prior draft, and retains accurate unmentioned content and citations when it fits the configured budget.

The optional maximum-run-cost value is stored with each version but is not currently enforced because ContentForge does not have reliable provider/model price data. Do not use it as a spending cap. Token counts are recorded for observability.

Provider support includes OpenAI-compatible chat-completions and Google's native Gemini Interactions API. Interactive provider authorization, provider-specific model discovery, and automatic API key rotation are not included.

## 6. Legacy startup AI configuration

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

## 7. Concurrency, logs, and operations

The workflow executor defaults to 2 core workers, 8 maximum workers, and a 100-task queue. Tune together using:

- `WORKFLOW_CORE_POOL_SIZE`
- `WORKFLOW_MAX_POOL_SIZE`
- `WORKFLOW_QUEUE_CAPACITY`

These are per-instance in-memory limits, not a distributed queue. Monitor Actuator health/metrics and `contentforge.workflow.steps` / `contentforge.workflow.step.duration`. Keep the management port private; the default bind address is loopback.

Rolling log defaults are 10 MB per file, 30 days, and a 1 GB total cap. Change rotation with Spring Boot's `logging.logback.rollingpolicy.*` settings; do not log prompts or secrets to improve debugging.

## 8. Build and tests

```bash
./mvnw test
./mvnw -DskipTests package
```

The application-context test uses an in-memory H2 database and does not apply production migrations. Database integration/smoke tests require a reachable PostgreSQL database and valid `DB_URL`, `DB_USER`, and `DB_PASSWORD`. For a live profile, external provider credentials and connectivity are also required.
