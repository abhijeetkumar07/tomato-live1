# Walkthrough script

The walkthrough is a **20-minute AI interview about your code** and is **50% of the Round 2 score**. It starts from your 3-line summary (`docs/SUBMISSION.md`) and the brief says it will ask how you prevent double assignment, what happens when a rider accepts after the timeout, and how location writes scale. You must understand every line you ship, so for each answer be ready to open the exact file and method.

Keep the live console, `/docs` and the repo open in three tabs.

## Where each answer lives in the code

| Topic | File and method |
| --- | --- |
| Offer and reserve a slot | `backend/.../dispatch/DispatchService.java` → `tryOffer` |
| Accept (three conditional updates) | `DispatchService.accept` |
| Timeout and late accept | `DispatchService.expire`, `closeOffer`, and the `PENDING` branch in `accept` |
| Job queue and worker | `dispatch/JobQueue.java`, `dispatch/JobWorker.java` → `drain` |
| Constraints | `backend/src/main/resources/db/migration/V1__init.sql` (`riders_capacity_ck`, `offers_one_*_per_order`) |
| Location ping path | `riders/LocationService.record`, `riders/RiderLocationStore.write`, `findNearby` |
| Idempotent create | `orders/OrderService.create` |
| State machine | `orders/OrderStateMachine.java`, `OrderService.transition` and `apply` |
| Webhook | `payments/WebhookVerifier.verify`, `PaymentWebhookController.webhook` |
| SSE and ETA | `tracking/TrackingHub`, `TrackingService`, `EtaService.compute` |
| AI grounding | `support/SupportService.ask`, `SupportGuard.consistent`, `DelayClassifier.analyse` |

## 1. What it is (1 minute)

- One Spring Boot deployable: order API, queue-driven dispatch worker, Redis location store, SSE tracking gateway, AI support.
- Postgres holds orders, offers and the job queue. Redis holds rider locations and fans out tracking events.
- The frontend is optional in the brief; the console is there to make the demo visible.

## 2. Live demo (3 minutes)

1. **Setup:** click **Create demo city** (Gurugram, 10 riders). Point out riders pinging on the map.
2. **Customer:** place an order. Narrate the log: payment webhook signed and accepted, kitchen marks READY, dispatch offers the nearest free rider, rider accepts, ETA updates as the rider moves.
3. **Customer → Ask support:** "Where is my order?" Show that `facts.status` comes from the database and the answer matches it.
4. **Setup → Load burst** 20 orders, then **Ops**: all six invariants read 0.
5. Optional: tick **Riders sometimes ignore offers** to show an offer expiring after 30 s and moving to the next rider.

## 3. The three questions they will ask

### How do you prevent double assignment?

- Dispatch never runs in the HTTP request. READY inserts a job in the same transaction (outbox); workers claim jobs with `FOR UPDATE SKIP LOCKED`.
- Every transaction locks the order row first, so dispatch, accept, timeout and cancel are serialised per order and cannot deadlock.
- Offering reserves a capacity slot: `UPDATE riders SET reserved_count = reserved_count + 1 WHERE active_count + reserved_count < capacity`.
- Accept is one transaction of three conditional updates: offer PENDING and unexpired, reservation becomes active, order `rider_id IS NULL`. Any zero-row step rolls back.
- Database backstops: partial unique indexes (one PENDING and one ACCEPTED offer per order) and a CHECK on capacity.
- Proof: `DispatchConcurrencyIT` (50 parallel accepts, 20 parallel dispatchers) and the simulator: 100 riders, 300 orders, 0 violations.

### What happens when a rider accepts after the timeout?

- Accept checks `expires_at > now()` on the database clock, so it fails even if the timeout job has not run yet: 409 `OFFER_EXPIRED`.
- In the same transaction the offer is expired, the slot released, and the order re-dispatched to the next rider.
- If accept and the timeout job race, both update the same row `WHERE status = 'PENDING'`; exactly one wins. Test: `timeoutAndAcceptRaceHaveOneWinner`.

### How do location writes scale?

- A ping is one Redis read and one pipelined write (`GEOADD`, `ZADD lastseen`, `HSET`). No Postgres write per ping.
- 50,000 riders every 5 s is 10,000 pings/s, about 40,000 Redis operations/s: one Redis node handles it. Ingestion is stateless, so app instances scale out.
- Offline: a sweep every 5 s drops riders silent for 60 s; dispatch also filters by last-seen at query time.
- Next step: shard the GEO key by city or geohash cell.

## 4. What broke and how I fixed it (1 minute)

- The saturated load test left 22 rider slots unused while orders waited: dispatch looked only at the 25 nearest riders, all full. Fix: fetch riders in range, filter free capacity in one SQL query. Regression test added.
- Orders left waiting by one test competed for riders in the next. Fix: a freed rider wakes only nearby waiting orders, and orders with no rider for 10 minutes are cancelled with `NO_RIDER_AVAILABLE`.
- A concurrent SSE unregister could drop a fresh subscriber. Fix: atomic `compute` in `TrackingHub`, with a test.

## 5. Where AI was used

Read from `AI_USAGE.md`: design discussion, scaffolding, tests and docs were AI-assisted; every conditional update, constraint and test result was checked by hand.

## Also be ready for

- **Why a Postgres queue, not Kafka?** Transactional enqueue with the state change, delayed jobs for timeouts, simple at this scale. Past about 1,000 jobs/s: Redis Streams or Kafka, keeping the outbox.
- **Webhook replay?** HMAC over `t.body` in constant time, 300 s timestamp window, event id as primary key.
- **AI inventing status?** Facts come from the database; a guard rejects answers that imply another status and falls back to a template.
