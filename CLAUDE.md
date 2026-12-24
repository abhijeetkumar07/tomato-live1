# Tomato Live: project rules

Backend for food order dispatch and live rider tracking (India AI Open Round 2, Backend, Build level).
Automated tests hit the live API. Route names, JSON field names and the test hooks are FIXED: never rename them.

## Layout
- `backend/` Spring Boot API (the deployable); `frontend/` static console bundled into the jar by Maven; `scripts/` smoke and load tests; `docs/` walkthrough material
- The Dockerfile at the repo root builds everything; keep the build context at the root

## Stack
- Java 21, Spring Boot 3.4, Maven, virtual threads
- PostgreSQL 16 + Flyway (`backend/src/main/resources/db/migration`), Spring `JdbcClient` (no JPA)
- Redis 7 (GEO, pub/sub, rate limits)
- springdoc: Swagger UI at `/docs`
- Stateless JWT (HS256)

## Conventions
- snake_case JSON everywhere; UUID ids; ISO-8601 UTC timestamps
- One error format for every non-2xx: `{"error": {"code", "message", "details", "request_id"}}` via `ApiException`
- Every state change is a conditional UPDATE checked for rows affected, inside `Tx.run`, locking the order row first
- Invariants are also enforced by database constraints
- Dispatch never runs inside an HTTP request; requests enqueue jobs (`JobQueue`) in the same transaction
- Side effects that leave the database (Redis, SSE) go in `Tx.afterCommit`

## Fixed contract
- `POST /api/orders` (Idempotency-Key), `POST /api/orders/{id}/status`, `GET /api/orders/{id}`, `GET /api/orders/{id}/track` (SSE)
- `POST /api/riders/{id}/location`, `GET /api/riders/{id}/offers`, `POST /api/riders/{id}/offers/{offerId}/accept`
- `POST /api/payments/webhook` (X-Signature HMAC, secret `whsec_aiopen_r2_test`)
- `POST /api/eval/actors` (only when `EVAL_HOOKS_ENABLED=true`)
- `POST /api/support/ask`

## Checks before every commit
- `cd backend && ./mvnw test` green (needs `docker compose up -d db redis`)
- `python3 scripts/smoke_test.py` passes against a running app
- Add a line to `AI_USAGE.md` for AI-assisted changes
