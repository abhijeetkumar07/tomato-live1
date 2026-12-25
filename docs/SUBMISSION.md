# Submission form text

## What you built, in 3 lines (569 of 600 characters)

The AI walkthrough starts from this text, so every claim in it is something you can show.

```text
Tomato Live is a Spring Boot 3 (Java 21) backend that sends each ready order to the nearest free rider within seconds, streams the rider's position and an updating ETA over SSE, and answers support questions from real order data via AI tool calls.
A Postgres job queue (SKIP LOCKED, transactional outbox), conditional updates and database constraints prevent double assignment and over-capacity; Redis GEO stores rider pings. Load test: 100 riders, 300 orders, 0 violations.
Next: a routing engine for ETA, sharding rider locations by city, and Kafka past 1,000 jobs/s.
```

## Links

- GitHub repository: https://github.com/abhijeetkumar07/tomato-live
- Live link: https://tomato-live1.up.railway.app (Railway domain; the console opens at `/`, API docs at `/docs`)
