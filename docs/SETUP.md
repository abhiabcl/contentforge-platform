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

Create a run:

```bash
curl -sS -X POST http://localhost:8080/api/runs \
  -H 'Content-Type: application/json' \
  -d '{"topicDescription":"A practical guide to workflow observability","contentType":"BLOG"}'
```

The response contains a `runId`. Poll `GET /api/runs/{runId}` until the run reaches `PENDING_APPROVAL`. Then submit one of these actions to `POST /api/runs/{runId}/decisions`:

- `REQUEST_CHANGES` with `expectedRevision` and optional reviewer `notes`
- `APPROVE` with `expectedRevision` and optional `platform`
- `REJECT` with `expectedRevision`

Send a stable `Idempotency-Key` for decision requests that may be retried. Reuse the same key only for the same request body. Stale revisions or conflicting updates return HTTP 409.

Example review:

```bash
curl -sS -X POST http://localhost:8080/api/runs/<run-id>/decisions \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: review-<run-id>-rev1' \
  -d '{"action":"REQUEST_CHANGES","actorId":"reviewer","expectedRevision":1,"notes":"Add a concrete example"}'
```

## 4. Live AI configuration

Use the `live` profile only when provider secrets and model configuration are available:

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

Do not put credentials in tracked properties files, shell scripts, or documentation. Supply them through a secret manager or protected deployment environment. Review `application-live.properties` for the currently required settings and timeouts.

## 5. Concurrency, logs, and operations

The workflow executor defaults to 2 core workers, 8 maximum workers, and a 100-task queue. Tune together using:

- `WORKFLOW_CORE_POOL_SIZE`
- `WORKFLOW_MAX_POOL_SIZE`
- `WORKFLOW_QUEUE_CAPACITY`

These are per-instance in-memory limits, not a distributed queue. Monitor Actuator health/metrics and `contentforge.workflow.steps` / `contentforge.workflow.step.duration`. Keep the management port private; the default bind address is loopback.

Rolling log defaults are 10 MB per file, 30 days, and a 1 GB total cap. Change rotation with Spring Boot's `logging.logback.rollingpolicy.*` settings; do not log prompts or secrets to improve debugging.

## 6. Build and tests

```bash
./mvnw test
./mvnw -DskipTests package
```

The application-context test uses an in-memory H2 database and does not apply production migrations. Database integration/smoke tests require a reachable PostgreSQL database and valid `DB_URL`, `DB_USER`, and `DB_PASSWORD`. For a live profile, external provider credentials and connectivity are also required.
