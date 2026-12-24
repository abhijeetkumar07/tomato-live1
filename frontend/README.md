# Frontend

Two static pages, plain HTML and JavaScript with Leaflet from a CDN. There is no build step.

| File | Served at | Purpose |
| --- | --- | --- |
| `index.html` | `/` | Dispatch console: Setup, Customer, Restaurant, Rider and Ops tabs on a live map |
| `track.html` | `/track.html?order=<id>&token=<customer jwt>` | Minimal live tracking page for one order |

Maven copies this folder into the backend jar (`static/`), so the pages are served by the same app as the API, with no CORS and one deployment.

## Editing

1. Change the HTML here.
2. Rebuild and run the backend: `cd backend && ./mvnw spring-boot:run` (with `EVAL_HOOKS_ENABLED=true`).
3. Open http://localhost:8080.

## Using the console

1. **Setup:** choose a city and counts, then click **Create demo city**. Riders start moving and sending GPS pings.
2. **Customer:** add items, click **Place order**. The browser signs the payment webhook, the order is accepted, the kitchen marks it ready, and the map tracks the rider live with the ETA.
3. **Restaurant:** accept, mark ready or cancel orders by hand.
4. **Rider:** accept or decline offers within 30 s, mark picked up and delivered, or stop pings to show the 60 s offline rule.
5. **Ops:** log in with `ADMIN_EMAIL` and `ADMIN_PASSWORD` to see dispatch numbers, the six safety invariants and late orders.

The **Load burst** button on Setup places, pays and readies many orders at once.
