# Tomato Live: order dispatch and live tracking backend

Spring Boot 3 (Java 21) backend for a food delivery city doing 50,000 orders a day: order API with a strict state machine, signed payment webhook, high-frequency rider location ingestion, a queue-driven dispatch worker that never double-assigns, live tracking over Server-Sent Events with an updating ETA, and an AI support endpoint that answers only from real order data.

- **Live app:** https://tomato-live1.up.railway.app
- **GitHub repository:** https://github.com/abhijeetkumar07/tomato-live
- **Architecture, data model and trade-offs:** [ARCHITECTURE.md](ARCHITECTURE.md)
- **Live API docs:** https://tomato-live1.up.railway.app/docs (Swagger UI), OpenAPI JSON at `/v3/api-docs`
- **Dispatch console (frontend):** `/` — demo city, customer ordering and live tracking, restaurant, rider and ops views
- **Live tracking demo page:** `/track.html?order=<order id>&token=<customer jwt>`
- **Tests:** 42 unit, integration and race tests (`cd backend && ./mvnw test`)
- **Load result:** 100 riders, 300 orders in 2 minutes, zero double assignment, zero capacity breaches (details below)

## Feature status

Every mandatory item works on the live link. Evidence is the test or script that proves it.

| Item | Status | Where | Evidence |
| --- | --- | --- | --- |
| M1 Auth and roles (customer, restaurant, rider, admin JWT), validation, one error format | Done | `auth/`, `common/` | `OrderFlowIT.errorsUseOneFormat`, smoke test 401/403/400 checks |
| M2 State machine with cancellation rules, idempotent order creation | Done | `orders/` | `OrderStateMachineTest`, `OrderFlowIT.concurrentCreatesWithSameKeyMakeOneOrder` |
| M3 Rider locations in Redis GEO, offline after 60 s | Done | `riders/` | `DispatchConcurrencyIT.offlineRidersAreNotOffered` |
| M4 Dispatch: nearest rider in radius, 30 s accept window, no double assignment, capacity respected | Done | `dispatch/` | `DispatchConcurrencyIT` (8 race tests), simulator: 0 violations |
| M5 Live tracking over SSE with updating ETA | Done | `tracking/` | smoke test SSE checks, console tracking |
| M6 Signed payment webhook, idempotent, accept only after payment | Done | `payments/` | `WebhookVerifierTest`, `OrderFlowIT.stateMachineAndPaymentGate` |
| M7 AI support from real data via tool calls, delay classification for ops | Done | `support/` | `SupportGuardTest`, `DelayClassifierTest`, `OrderFlowIT.supportNeverInventsStatus` |
| G1 Integration tests for dispatch races | Done | `backend/src/test` | `DispatchConcurrencyIT` |
| G2 Simulator: 200 orders, 100 moving riders | Done | `scripts/simulate.py` | `--riders 100 --orders 200` (default 300) |
| Bonus: batching 2 orders on one route | Done | `DispatchService.batchCandidates` | `batched: true` on order and offer |
| Bonus: surge-aware assignment | Done | `DispatchService.surgeRatio` | `GET /api/admin/surge` |
| Bonus: rate limiting | Done | `ratelimit/` | 429 `RATE_LIMITED` with `Retry-After` |
| Frontend (optional) | Done | `frontend/` | console at `/` |

## Test logins

No accounts need to be created by hand.

| Role | How to log in |
| --- | --- |
| Customer, restaurant, rider | `POST /api/eval/actors` returns ready-made JWTs for each actor (send as `Authorization: Bearer <token>`). In the console, click **Create demo city**. |
| Admin (ops) | `POST /api/auth/login` with `{"email": "<ADMIN_EMAIL>", "password": "<ADMIN_PASSWORD>"}`. Judges' demo login on the live app: **email** `judge@tomato.live`, **password** `TomatoJudge-2026` |
| Local runs | Admin `admin@tomato.live` / `admin12345` (development defaults) |

```bash
# Example: get tokens and place an order on the live app
curl -s -X POST https://tomato-live1.up.railway.app/api/eval/actors -H 'Content-Type: application/json' \
  -d '{"riders": 3, "restaurants": 1, "customers": 1, "near": {"lat": 28.4595, "lng": 77.0266}, "rider_capacity": 2}'
```

## AI usage log

Any AI tools were allowed; where and why they were used is recorded in [AI_USAGE.md](AI_USAGE.md). Summary: design discussion, code scaffolding, test and simulator drafts, and docs were AI-assisted. Every conditional update, constraint and test result was checked by hand, and the load simulator caught a real dispatch bug that was then fixed with a regression test.

## Project layout

```text
tomato-live/
├── backend/                 Spring Boot 3 API (Java 21) — the deployable
│   ├── pom.xml              also bundles ../frontend into the jar as static files
│   └── src/
│       ├── main/java/com/tomato/live/
│       │   ├── auth/        JWT, roles, security
│       │   ├── orders/      order API, state machine, idempotency
│       │   ├── payments/    signed webhook
│       │   ├── riders/      location ingestion, offers endpoints
│       │   ├── dispatch/    job queue, worker, offer/accept/timeout, batching, surge
│       │   ├── tracking/    SSE gateway, ETA
│       │   ├── support/     AI support, delay classifier, grounding guard
│       │   ├── admin/       ops stats and live invariant checks
│       │   ├── eval/        POST /api/eval/actors test hook
│       │   ├── ratelimit/   Redis rate limits
│       │   └── common/      errors, transactions, geo helpers
│       ├── main/resources/  application.yml, Flyway migrations
│       └── test/            unit, integration and race tests
├── frontend/                dispatch console (index.html) and tracking page (track.html)
├── scripts/                 smoke_test.py, simulate.py (load test), init-test-db.sql
├── docs/                    walkthrough script, submission checklist and form text, screenshots
├── Dockerfile               builds backend + frontend into one image (context: repo root)
├── docker-compose.yml       app + Postgres + Redis for local runs
├── .env.example             every environment variable for Railway
├── .github/workflows/ci.yml runs the test suite with Postgres and Redis
├── ARCHITECTURE.md          diagrams, data model, concurrency model, trade-offs
├── AI_USAGE.md              where and why AI tools were used
└── CLAUDE.md                project rules for coding agents
```

## Frontend: dispatch console

The brief makes a frontend optional, so the API stays the product. The console at `/` is a single static page (`frontend/index.html`, plain JavaScript and Leaflet, no build step; Maven bundles `frontend/` into the jar) that exercises the real API, for demos and the walkthrough.

| Tab | What it shows |
| --- | --- |
| Setup | Creates a demo city through `POST /api/eval/actors`; simulates rider GPS and behaviour; a load burst places, pays and readies many orders in parallel |
| Customer | Menu and cart, idempotent order placement, mock payment provider (the browser signs the webhook with HMAC-SHA256), live tracking on the map over SSE with the updating ETA, support chat with the answer's source and database facts |
| Restaurant | Incoming orders with Accept, Mark ready and Cancel; rejected moves show the API's error code |
| Rider | Offers with the 30 s countdown, Accept and Decline, current deliveries, and a switch that stops pings to show the 60 s offline rule |
| Ops | Admin login, dispatch KPIs and assignment latency, the six safety invariants as live SQL checks, late and at-risk orders with classified reasons |

The console needs `EVAL_HOOKS_ENABLED=true` to create demo actors. The webhook secret field defaults to the test secret from the brief.

## Architecture

```mermaid
flowchart TB
  C[Customers and restaurants] --> API
  R[Riders, ping every 5 s] --> API
  P[Payment provider, signed webhook] --> API
  subgraph APP[One Spring Boot deployable]
    API[Order API + state machine] -->|READY inserts job in same tx| Q[(jobs table)]
    W[Dispatch worker, SKIP LOCKED] --> Q
    L[Location ingest] -->|GEOADD, ZADD, PUBLISH| RD
    SSE[SSE gateway] <-->|pub/sub track:order:*| RD
    AI[AI support, tool calls]
  end
  API --- PG[(PostgreSQL)]
  W --- PG
  W -->|GEOSEARCH| RD[(Redis)]
  AI --> G[Gemini]
```

| Module | Package | Responsibility |
| --- | --- | --- |
| Auth | `auth` | JWT (HS256), roles CUSTOMER, RESTAURANT, RIDER, ADMIN; one error format for 401/403 |
| Orders | `orders` | Order API, idempotent create, state machine, status history |
| Payments | `payments` | HMAC webhook verification, replay defence, exactly-once processing |
| Riders | `riders` | Location ingestion into Redis GEO, offline sweep, offers and accept endpoints |
| Dispatch | `dispatch` | Postgres job queue, worker, offer/accept/timeout logic, batching, surge |
| Tracking | `tracking` | SSE gateway, Redis pub/sub fan-out, ETA |
| Support | `support` | Delay classifier, tool-calling LLM client, grounding guard |
| Eval | `eval` | `POST /api/eval/actors` test hook (only with `EVAL_HOOKS_ENABLED=true`) |
| Admin | `admin` | Dispatch stats and live invariant checks, surge view |

## Setup and run

Every environment variable is listed with a safe example in [.env.example](.env.example) and explained in the Railway table below.

Local, with Docker:

```bash
docker compose up --build          # app on :8080, Postgres, Redis
python3 -m pip install httpx
python3 scripts/smoke_test.py --base-url http://localhost:8080      # 49 contract checks
python3 scripts/simulate.py  --base-url http://localhost:8080      # 100 riders, 300 orders, 2 minutes
```

Without Docker for the app: start Postgres 16 (database `tomato`, plus `tomato_test` for tests) and Redis 7, then `cd backend && ./mvnw spring-boot:run` with `EVAL_HOOKS_ENABLED=true`. Open http://localhost:8080 for the console.

Tests (need Postgres and Redis running, for example `docker compose up -d db redis`):

```bash
cd backend
./mvnw test
```

### Deploy on Railway

1. New project → Deploy from GitHub repo (the Dockerfile is detected).
2. Add PostgreSQL and Redis to the same project.
3. Copy the variables from `.env.example` into the app service. Railway reference variables such as `${{Postgres.PGHOST}}` link the databases.
4. Settings → Networking → Generate domain. Health check path: `/actuator/health`.

| Variable | Purpose | Default |
| --- | --- | --- |
| `SPRING_DATASOURCE_URL`, `_USERNAME`, `_PASSWORD` | Postgres | local |
| `REDIS_URL` | Redis | `redis://localhost:6379` |
| `JWT_SECRET` | JWT signing secret | dev value, change it |
| `PAYMENT_WEBHOOK_SECRET` | Webhook HMAC secret | `whsec_aiopen_r2_test` |
| `EVAL_HOOKS_ENABLED` | Enables `POST /api/eval/actors` | `false` |
| `AUTO_ACCEPT_ON_PAYMENT` | Successful payment accepts the order | `true` |
| `ADMIN_EMAIL`, `ADMIN_PASSWORD` | Seeded admin login | change in production |
| `GEMINI_API_KEY`, `GEMINI_MODEL` | AI support model | template answers if unset |
| `OFFER_TIMEOUT_SECONDS` | Offer window | `30` |
| `DISPATCH_MAX_WAIT_MINUTES` | Cancel orders with no rider after this long | `10` |
| `RATE_LIMIT_*_PER_MIN` | Rate limits (orders, location, support) | 600, 120, 30 |

## API

All JSON is snake_case. Every error, including 401, 403, 404, 405 and validation errors, has one shape:

```json
{"error": {"code": "ILLEGAL_TRANSITION", "message": "Cannot move order from PLACED to DELIVERED", "details": {"from": "PLACED", "to": "DELIVERED", "allowed": ["ACCEPTED", "CANCELLED"]}, "request_id": "4f0c…"}}
```

| Method and path | Who | Notes |
| --- | --- | --- |
| `POST /api/orders` | customer | `Idempotency-Key` header required. Body `{"restaurant_id", "items": [{"name", "quantity", "unit_price"}], "delivery_location": {"lat", "lng"}}` |
| `GET /api/orders/{id}` | owner, restaurant, rider, admin | Includes `id`, `status`, `total`, `payment_status`, `rider_id`, `dispatch_status`, `eta_seconds` |
| `GET /api/orders` | any | My orders (admin: all) |
| `POST /api/orders/{id}/status` | per state machine | Body `{"status", "reason"?}` |
| `GET /api/orders/{id}/track` | owner, admin | SSE; `?token=` accepted for browser EventSource |
| `POST /api/riders/{id}/location` | that rider | Body `{"lat", "lng", "speed_mps"?}`, returns 202 |
| `GET /api/riders/{id}/offers` | that rider | `{"offers": [{"offer_id", "order_id", "expires_at", …}]}` |
| `POST /api/riders/{id}/offers/{offerId}/accept` | that rider | 200, or 409 `OFFER_EXPIRED` / `ORDER_NO_LONGER_AVAILABLE` |
| `POST /api/riders/{id}/offers/{offerId}/decline` | that rider | Order moves to the next rider at once |
| `POST /api/payments/webhook` | provider | `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>` |
| `POST /api/support/ask` | customer, admin | Body `{"question", "order_id"?}` |
| `GET /api/support/orders/{id}/delay` | owner, admin | Delay classification for one order |
| `GET /api/admin/delays` | admin | Late or at-risk orders with reasons and counts |
| `GET /api/admin/dispatch/stats` | admin | Live invariant checks and assignment latency |
| `GET /api/admin/surge` | admin | Surge readings and batched-order counts |
| `POST /api/eval/actors` | none (flag) | Test hook, exact shape from the brief |
| `POST /api/auth/login` | admin | `{"email", "password"}` → JWT |

### Live tracking events (SSE)

Connect: `GET /api/orders/{id}/track` with `Authorization: Bearer <jwt>` or `?token=<jwt>`.

| Event | Data |
| --- | --- |
| `snapshot` | Sent on connect: `order_id`, `status`, `rider_id`, `rider_location`, `eta_seconds`, `phase`, restaurant and delivery locations |
| `status` | `order_id`, `status`, `rider_id`, `at` |
| `assigned` | `order_id`, `rider_id`, `at` |
| `dispatch` | `order_id`, `state: OFFERED`, `at` |
| `location` | `order_id`, `rider_id`, `lat`, `lng`, `ts`, on every rider ping |
| `eta` | `order_id`, `eta_seconds`, `distance_m`, `phase` (`TO_RESTAURANT` or `TO_CUSTOMER`), `speed_mps` |

Each event has an increasing `id`. A `: ping` comment is sent every 15 seconds. The stream closes after `DELIVERED` or `CANCELLED`.

### State machine

| From | To | Who |
| --- | --- | --- |
| PLACED | ACCEPTED | restaurant, only after payment (or automatically on payment) |
| ACCEPTED | READY | restaurant; starts dispatch |
| READY | PICKED_UP | the assigned rider |
| PICKED_UP | DELIVERED | the assigned rider |
| PLACED | CANCELLED | customer, restaurant, admin |
| ACCEPTED, READY | CANCELLED | restaurant, admin (system after 10 minutes without a rider) |
| PICKED_UP | CANCELLED | admin |

Illegal moves return 409 `ILLEGAL_TRANSITION`; a legal move by the wrong role returns 403. Every move is a conditional `UPDATE … WHERE status = <expected>` and is written to `order_status_history`.

**Payment and acceptance.** The restaurant cannot accept an unpaid order (409 `PAYMENT_PENDING`). With `AUTO_ACCEPT_ON_PAYMENT=true` (the default), a verified `payment.succeeded` webhook accepts the order; a restaurant confirming it afterwards gets a harmless 200.

## Design decisions

### How double assignment is prevented

1. **Dispatch never runs in a request.** Marking an order READY inserts a `DISPATCH_ORDER` job in the same transaction (transactional outbox). Workers claim jobs with `FOR UPDATE SKIP LOCKED`, so any number of instances can run.
2. **Every transaction locks the order row first** (`SELECT … FOR UPDATE`). Dispatch, accept, timeout, cancel and the webhook all follow the same lock order, which also prevents deadlocks.
3. **Offering reserves a capacity slot:** `UPDATE riders SET reserved_count = reserved_count + 1 WHERE id = ? AND active_count + reserved_count < capacity`. Zero rows means the rider is full.
4. **Accept is one transaction of three conditional updates:** the offer must be PENDING and unexpired, the rider's reservation becomes active, and the order must still have `rider_id IS NULL`. Any zero-row step rolls back.
5. **The database refuses bad states:** partial unique indexes allow one PENDING and one ACCEPTED offer per order, and `CHECK (active_count + reserved_count <= capacity)` guards capacity.

`GET /api/admin/dispatch/stats` runs these invariants live against the data.

### What happens when a rider accepts after the timeout

The accept SQL checks `expires_at > now()` on the database clock, so a late accept fails even if the timeout job has not run yet. The rider gets 409 `OFFER_EXPIRED`. In that same transaction the offer is expired, the slot is released and the order is re-dispatched to the next rider. If the accept and the timeout job race, both update the same row `WHERE status = 'PENDING'` and exactly one wins. Repeating a successful accept returns 200 with the same result.

### How location writes scale

- A ping is one Redis read plus one pipelined write (`GEOADD riders:geo`, `ZADD riders:lastseen`, `HSET rider:{id}:loc`). Postgres is touched only when a rider comes back online.
- If the rider carries orders, the ping publishes `location` and `eta` events to `track:order:{id}`. Order geometry is cached in Redis, so this path makes no database calls.
- Offline: a sweep every 5 seconds removes riders silent for 60 seconds from the GEO set. Dispatch also filters by last-seen at query time, so detection is exact between sweeps.
- Nearest search: `GEOSEARCH … BYRADIUS 3 km ASC`, widening to 5 and 8 km. One SQL query then keeps only riders with a free slot, so riders beyond the nearest full ones are still reached.
- 50,000 riders pinging every 5 seconds is 10,000 pings/s, about 40,000 Redis operations/s, which one Redis node handles. Ingestion is stateless, so app instances scale horizontally. The next step is sharding the GEO key per city or geohash cell.

### Idempotent order creation

`idempotency_keys (customer_id, key)` is the primary key. `INSERT … ON CONFLICT DO NOTHING` picks the winner; concurrent duplicates block on the index until it commits, then read the stored order. The same key with the same body returns the same order (header `Idempotent-Replayed: true`). The same key with a different body returns 422 `IDEMPOTENCY_KEY_REUSED`.

### Payment webhook

The raw body is verified before it is parsed: HMAC-SHA256 with the secret's UTF-8 bytes over `"<t>.<raw body>"`, compared in constant time. A wrong signature returns 401 `INVALID_SIGNATURE`. A timestamp more than 300 seconds away returns 401 `STALE_SIGNATURE`, which stops replays of captured requests. `payment_events.id` is the primary key, so a re-sent event id returns 200 `{"duplicate": true}` with no side effects. An amount that does not match the order total returns 422.

### ETA

Road distance is straight-line distance × 1.3. Speed is an exponentially weighted average of the rider's observed speed between pings, clamped to 3–12 m/s, with a 5.5 m/s (about 20 km/h) default. Before pickup, the ETA covers rider → restaurant → customer plus a 60 second handover; after pickup, rider → customer.

### AI support (grounded)

- `DelayClassifier` is deterministic. From the status history, offers, dispatch attempts and rider pings it produces one of `PAYMENT_PENDING`, `RESTAURANT_SLOW_TO_ACCEPT`, `KITCHEN_PREP_DELAY`, `NO_RIDER_AVAILABLE`, `RIDER_OFFERS_TIMING_OUT`, `RIDER_OFFLINE`, `SLOW_IN_TRANSIT`, `DELIVERED_LATE` or `ON_TIME`. Ops see it at `GET /api/admin/delays`.
- The model (Gemini through its OpenAI-compatible endpoint) gets four tools: `get_order`, `get_tracking`, `get_delay_analysis` and `list_my_recent_orders`. Each tool re-checks access with the caller's identity.
- The `facts` block in every response comes from the database, never from the model. A grounding guard rejects any model answer that implies a different status; the response then uses a template built from the same facts (`source: template_guarded`). Without an API key, or on error or timeout, the template is used.

### Bonus features

- **Batching:** a rider already carrying a READY order from a restaurant within 1 km, with a drop-off within 45° of bearing, is offered the second order first (`batched: true`).
- **Surge-aware:** when waiting orders outnumber free riders within 5 km by more than 1.5×, the search starts at the wider radius and the order is marked `surge: true`. `GET /api/admin/surge` shows the readings.
- **Rate limiting:** per-actor fixed windows in Redis, shared across instances, with 429 `RATE_LIMITED` and `Retry-After`. Eval hooks and the webhook are exempt.
- **No rider for 10 minutes:** the order is cancelled with reason `NO_RIDER_AVAILABLE`, the point where a real app refunds and notifies. A rider freeing a slot also wakes the oldest waiting orders near that rider.

## Verified results

| Scenario | Environment | Result |
| --- | --- | --- |
| `scripts/smoke_test.py --base-url https://tomato-live1.up.railway.app` | **Live** (Railway) | **49/49 contract checks pass** (`0 failures`) |
| `scripts/simulate.py`: 100 riders (capacity 2), 300 orders over 120 s, 3 concurrent accept calls per offer | **Live** (Railway) | 300/300 created & READY, 283 assigned, 276 delivered in 301.0 s (`PASS`), 849 × `200` + 27 × `409` accept calls, **0 double assignments, 0 capacity breaches, all 6 server invariants 0**, READY → assigned p50 19.14 s, p95 48.05 s, first offer p50 111.3 ms |
| `scripts/simulate.py` (G2): 100 riders (capacity 2), 200 orders over 120 s, 3 concurrent accept calls per offer | **Live** (Railway) | 200/200 created, READY & assigned, 199 delivered in 301.4 s (`PASS`), 600 × `200` accept calls, **0 double assignments, 0 capacity breaches, all 6 server invariants 0**, READY → assigned p50 13.03 s, p95 29.15 s, first offer p50 111.2 ms |
| `scripts/simulate.py`: 100 riders (capacity 2), 300 orders over 120 s, 3 concurrent accept calls per offer, full delivery | **Local** | 300/300 assigned and delivered, 900 accept calls, **0 double assignments, 0 capacity breaches**, READY → assigned p50 0.70 s, p95 1.87 s, first offer p50 64 ms |
| Same, riders never deliver (capacity saturates), 5 concurrent accepts, 30% of offers ignored | **Local** | Exactly 200/200 slots filled, 1,000 accept calls, all invariants 0 |
| `scripts/smoke_test.py` | **Local** | 49/49 contract checks pass |
| `cd backend && ./mvnw test` | **Local** + CI | 42 tests pass, including 20-way parallel dispatch, 50 parallel accepts, timeout vs accept races, 60 orders across 20 riders, `TrackingHub` concurrency, and `DelayClassifier` checks |

## Known limits and next steps

- One Postgres primary. The job queue suits this scale; past roughly 1,000 jobs/s, move to Redis Streams or Kafka and keep the outbox.
- ETA uses straight-line distance × 1.3, not a routing engine. The next step is OSRM or a maps API, plus per-zone speed models.
- The payment provider is a mock; a real one needs refunds and payment-failure flows.
- SSE connections are per instance, with fan-out through Redis pub/sub. With very many viewers per order, add a dedicated gateway.
