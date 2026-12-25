# AI usage log

The contest allows any AI tools as long as I explain where and why. This file records it.

| Area | What AI did | Why | What I verified myself |
| --- | --- | --- | --- |
| Architecture | Discussed queue options (Postgres SKIP LOCKED vs Redis Streams) and the lock ordering | Faster exploration of trade-offs | Chose the transactional outbox; checked lock order across dispatch, accept, timeout, cancel and webhook |
| Code scaffolding | Generated modules, SQL and controllers from my design | Speed | Read every conditional UPDATE and constraint; ran the race tests |
| Tests | Drafted race tests and the load simulator | Coverage of concurrency cases | Ran them repeatedly; the simulator found a real bug (below) |
| Webhook | Wrote the HMAC check | Boilerplate | Checked a test vector computed independently with Python's `hmac` |
| Docs | Drafted README sections | Speed | Edited for accuracy against the code and measured results |
| Dockerfile | Added Maven IPv4 preference, retry count, and HTTP timeouts | `docker build` hit dropped Maven Central transfers and stalled without explicit timeouts | Verified `docker build -t tomato-live .` builds the image cleanly |
| Bug fixes & tests | Fixed `TrackingHub` concurrent unregister race, `JobWorker` batch timeout ordering, `DelayClassifier` late-ready fallback, `OrderService` offer visibility/bounds, `GeminiClient` null error message, and `track.html` referrer/close behavior; added unit tests | Hardened concurrency, security, and support accuracy | Verified all JUnit and smoke tests pass |
| Frontend console | Generated the single-page dispatch console (`index.html`) from my screen list | The brief makes a frontend optional; it makes the walkthrough demo visual | Drove it end to end in a headless browser: order placed, paid, dispatched, tracked to DELIVERED, 20-order burst, all invariants 0, no JS errors |
| Submission readiness | Mapped the portal checklist to the repo; drafted ARCHITECTURE.md, README feature status and test logins, the 3-line summary and walkthrough notes; added startup warnings for unset secrets | The portal requires these documents and counts only features that work live | Reviewed every claim against the code and test output |
| README update | Added public GitHub repo link and updated verified test count (`42`) | Keep docs aligned with the added unit tests | Verified test count matches `mvn -B -o test` output (`42` tests) |
| Build fix & live verification | Removed the stalling `dependency:go-offline` step in `Dockerfile` (kept `-ntp`, explicit HTTP timeouts, retry count, and `maven.artifact.threads=8` on `package -DskipTests`); updated `README.md` and `docs/SUBMISSION.md` with the live Railway URL and measured results | `docker build -t tomato-live .` stalled in `dependency:go-offline` with 2 threads and no timeouts; live submission docs needed verified Railway results | Built Docker image cleanly (`2m44s`), passed all 42 local/CI tests, passed 49/49 smoke checks locally and on `https://tomato-live1.up.railway.app`, passed live 300-order & 200-order simulations (`PASS`, 0 invariant violations), verified non-buffered SSE, Gemini `source: llm` tool calls, webhook security, rate limits, and fresh-browser E2E flow |
| Map tile referrer fix | Changed `<meta name="referrer">` from `no-referrer` to `strict-origin-when-cross-origin` in `frontend/index.html` and `frontend/track.html` | OpenStreetMap tile servers return a 403 "Access blocked" tile image when `Referer` is omitted, while `strict-origin-when-cross-origin` sends only the origin (without `?token=`) | Verified OSM returns real map tiles (29,781 B vs 6,725 B blocked tile) with `Referer`, and confirmed live map rendering on `https://tomato-live1.up.railway.app` after redeploy |

## Bug found during testing

The saturated-capacity simulation showed 22 rider slots unused while orders waited. Dispatch fetched only the 25 nearest riders at each radius; when those were all full, riders further out were never reached. Fix: fetch up to 300 riders in range, then filter for free capacity in one SQL query before offering. Regression test: `DispatchConcurrencyIT.ridersBeyondTheNearestFullOnesAreReached`.

The same run showed orders left waiting by one load test competing for riders in the next. Fix: a freed rider wakes only waiting orders near that rider, and orders with no rider for 10 minutes are cancelled with reason `NO_RIDER_AVAILABLE`.
