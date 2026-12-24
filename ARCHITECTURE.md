# Architecture

Tomato Live is one Spring Boot deployable with clear modules, backed by PostgreSQL (source of truth, job queue) and Redis (rider locations, live event fan-out, rate limits). The frontend console is static files bundled into the same jar.

## System diagram

```mermaid
flowchart TB
  subgraph Clients
    CU[Customer app / console]
    RE[Restaurant app / console]
    RI[Rider app, GPS ping every 5 s]
    PP[Payment provider, signed webhook]
  end

  subgraph APP[Spring Boot app, one deployable]
    AUTH[auth: JWT + roles]
    ORD[orders: API, state machine, idempotency]
    PAY[payments: HMAC verify, dedupe]
    LOC[riders: location ingest, offers API]
    DSP[dispatch: job worker, offer / accept / timeout]
    TRK[tracking: SSE gateway, ETA]
    SUP[support: tool-calling AI, delay classifier]
    OPS[admin: stats, invariants, delays]
  end

  PG[(PostgreSQL: orders, offers, jobs, history)]
  RD[(Redis: GEO set, last-seen, pub/sub, rate limits)]
  LLM[Gemini, OpenAI-compatible API]

  CU --> AUTH --> ORD
  RE --> ORD
  RI --> LOC
  PP --> PAY --> ORD
  ORD -- "READY: insert job in same tx" --> PG
  DSP -- "claim jobs FOR UPDATE SKIP LOCKED" --> PG
  DSP -- GEOSEARCH --> RD
  LOC -- "GEOADD / ZADD / HSET (no DB write)" --> RD
  LOC -- "PUBLISH track:order:id" --> RD
  RD -- "PSUBSCRIBE track:order:*" --> TRK --> CU
  SUP --> LLM
  SUP --> PG
  OPS --> PG
```

## Order lifecycle and dispatch

```mermaid
sequenceDiagram
  participant C as Customer
  participant API as Order API
  participant P as Payment provider
  participant DB as Postgres
  participant W as Dispatch worker
  participant R as Redis
  participant Rd as Rider

  C->>API: POST /api/orders (Idempotency-Key)
  API->>DB: insert idempotency key + order (PLACED)
  P->>API: POST /api/payments/webhook (X-Signature)
  API->>DB: verify HMAC, dedupe event id, PAID, ACCEPTED
  Note over API,DB: restaurant marks READY
  API->>DB: status READY + DISPATCH_ORDER job (same transaction)
  W->>DB: claim job (SKIP LOCKED)
  W->>R: GEOSEARCH nearest online riders
  W->>DB: lock order, reserve rider slot, insert PENDING offer, OFFER_TIMEOUT job
  Rd->>API: GET /api/riders/{id}/offers
  Rd->>API: POST .../offers/{offerId}/accept
  API->>DB: offer ACCEPTED (if unexpired), slot active, order.rider_id (one tx)
  API->>R: PUBLISH assigned + location + eta
  R-->>C: SSE events on /api/orders/{id}/track
  Note over W,DB: no accept in 30 s: timeout job expires offer, releases slot, re-dispatches
```

## Data model

### PostgreSQL (Flyway: `backend/src/main/resources/db/migration`)

| Table | Key columns | Constraints that protect correctness |
| --- | --- | --- |
| `customers` | `id`, `name`, `lat`, `lng` | |
| `restaurants` | `id`, `name`, `lat`, `lng` | |
| `riders` | `id`, `capacity`, `active_count`, `reserved_count`, `online`, `last_seen_at` | `CHECK (active_count + reserved_count <= capacity)` and both counts ≥ 0 |
| `admins` | `id`, `email`, `password_hash` (BCrypt) | `email` unique |
| `orders` | `id`, `customer_id`, `restaurant_id`, `rider_id`, `status`, `payment_status`, `total`, `items` (jsonb), delivery lat/lng, `batched`, `surge`, timestamps per step, `version` | `status` and `payment_status` CHECK lists; every transition is `UPDATE … WHERE status = <expected>` |
| `order_status_history` | `order_id`, `from_status`, `to_status`, `actor_role`, `actor_id`, `reason`, `at` | append-only audit trail |
| `idempotency_keys` | `customer_id`, `key`, `request_hash`, `order_id` | primary key `(customer_id, key)` |
| `offers` | `id`, `order_id`, `rider_id`, `status`, `distance_m`, `batched`, `expires_at` | partial unique indexes: one `PENDING` and one `ACCEPTED` offer per order |
| `jobs` | `id`, `type`, `payload`, `run_at`, `status`, `attempts`, `locked_until` | claimed with `FOR UPDATE SKIP LOCKED`; lease via `locked_until` |
| `dispatch_attempts` | `order_id`, `radius_m`, `candidates`, `surge_ratio`, `outcome` | feeds delay classification and surge view |
| `payment_events` | `id` (provider event id), `order_id`, `type`, `amount`, `result` | primary key on `id` makes processing exactly-once |

### Redis

| Key | Type | Purpose |
| --- | --- | --- |
| `riders:geo` | GEO set | online rider positions for nearest search |
| `riders:lastseen` | sorted set (score = ping time ms) | offline detection after 60 s |
| `rider:{id}:loc` | hash `lat`, `lng`, `ts`, `speed` | last position and EWMA speed for ETA |
| `rider:{id}:orders` | set | orders a rider carries, for tracking fan-out |
| `order:{id}:geo` | hash | restaurant, drop-off and phase, so pings never touch Postgres |
| `track:order:{id}` | pub/sub channel | live events to every app instance's SSE connections |
| `rl:{bucket}:{actor}:{minute}` | counter | rate limits |

## Concurrency model

- **Lock order:** every multi-row transaction locks the `orders` row first, then touches `riders` and `offers`. Dispatch, accept, timeout, decline, cancel and the payment webhook all follow it, so they are serialised per order and cannot deadlock. A small retry in `Tx` covers lock failures.
- **Capacity:** an offer reserves a slot (`reserved_count + 1` only if `active + reserved < capacity`). Accept moves it to `active_count`; expiry, decline and cancel release it.
- **Exactly one winner:** accept is one transaction of three conditional updates (offer still `PENDING` and unexpired by the database clock, reservation becomes active, `orders.rider_id IS NULL`). The partial unique index on `ACCEPTED` offers is the backstop.
- **Side effects after commit:** Redis publishes and set updates run in `Tx.afterCommit`, so a rolled-back transaction never emits an event.

## Trade-offs

| Decision | Chosen | Alternative | Why |
| --- | --- | --- | --- |
| Dispatch queue | Postgres `jobs` table, `SKIP LOCKED` | Kafka, Redis Streams, RabbitMQ | Enqueue joins the state change's transaction (no lost dispatch), delayed jobs give the 30 s timeout for free, one less system to run. Past about 1,000 jobs/s, move to Redis Streams or Kafka and keep the outbox. |
| Location store | Redis GEO + last-seen sorted set | PostGIS | 10,000 pings/s at city scale is cheap in Redis and keeps write load off Postgres. History is not needed for dispatch; sample it to Postgres later if analytics want it. |
| Realtime | SSE + Redis pub/sub | WebSocket | Tracking is server → client only; SSE works through proxies, reconnects by itself and is simple to test with curl. |
| Correctness | Conditional updates + DB constraints | Distributed locks (Redlock) | The database is already the source of truth; constraints make bad states impossible to store even if code has a bug. |
| Rider capacity | Reserve on offer | Check only on accept | Reserving stops a rider being offered more orders than they can carry while offers are pending. |
| Payment → accept | Auto-accept on verified payment (`AUTO_ACCEPT_ON_PAYMENT`) | Restaurant accepts manually | The brief says accept only after payment; auto-accept removes a manual step, and the restaurant can still confirm (no-op 200). Unpaid accepts return 409 `PAYMENT_PENDING`. |
| ETA | Haversine × 1.3 road factor, EWMA speed | Routing engine (OSRM, maps API) | Sensible, cheap and testable now; a router is the next step. |
| AI support | Facts from the database, model only phrases them, grounding guard | Let the model answer freely | The brief forbids invented status; a deterministic template is the fallback. |
| Waiting orders | Cancel after 10 min with `NO_RIDER_AVAILABLE` | Retry forever | Real apps refund and notify; endless retries starve new orders of riders. |
| Frontend | Static console bundled in the jar | Separate React app | The API is what is graded; one deployable, no CORS, no build step. |

## Scaling path

1. More app instances: stateless HTTP, workers share the queue through `SKIP LOCKED`, and SSE fan-out goes through Redis pub/sub.
2. Shard `riders:geo` by city or geohash cell when one Redis node gets hot.
3. Move the queue to Redis Streams or Kafka past about 1,000 jobs/s, keeping the transactional outbox.
4. Read replicas for order history and ops dashboards.
