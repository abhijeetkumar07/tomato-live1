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
| README update | Added public GitHub repo link and updated verified test count (`42`) | Keep docs aligned with the added unit tests | Verified test count matches `mvn -B -o test` output (`42` tests) |

## Bug found during testing

The saturated-capacity simulation showed 22 rider slots unused while orders waited. Dispatch fetched only the 25 nearest riders at each radius; when those were all full, riders further out were never reached. Fix: fetch up to 300 riders in range, then filter for free capacity in one SQL query before offering. Regression test: `DispatchConcurrencyIT.ridersBeyondTheNearestFullOnesAreReached`.

The same run showed orders left waiting by one load test competing for riders in the next. Fix: a freed rider wakes only waiting orders near that rider, and orders with no rider for 10 minutes are cancelled with reason `NO_RIDER_AVAILABLE`.
