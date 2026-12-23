#!/usr/bin/env python3
"""Load simulator: N moving riders and M orders over a time window, then checks the safety invariants.

    pip install httpx
    python scripts/simulate.py --base-url http://localhost:8080 --riders 100 --orders 300 --duration 120

What it does
- Creates riders, restaurants and customers through POST /api/eval/actors.
- Every rider task pings its location every --ping-interval seconds, polls its offers every second,
  accepts them (firing --accept-burst concurrent accept calls to provoke races), drives to the restaurant,
  picks up, drives to the customer and delivers. Movement is time-compressed with --speed (m/s).
- Orders are spread evenly across the window: create (Idempotency-Key) -> signed payment webhook
  (auto-accepts) -> restaurant marks READY.
- At the end it verifies, from the API and the admin stats endpoint, that no order had two riders
  and no rider ever carried more than its capacity. Exits non-zero on any violation.
"""
import argparse
import asyncio
import hashlib
import hmac
import json
import math
import random
import statistics
import sys
import time
import uuid

import httpx

SECRET = "whsec_aiopen_r2_test"


def sign(body: str) -> str:
    t = int(time.time())
    return f"t={t},v1=" + hmac.new(SECRET.encode(), f"{t}.{body}".encode(), hashlib.sha256).hexdigest()


def dist(a, b):
    dlat = (b[0] - a[0]) * 111_320
    dlng = (b[1] - a[1]) * 111_320 * math.cos(math.radians(a[0]))
    return math.hypot(dlat, dlng)


def step_towards(a, b, meters):
    d = dist(a, b)
    if d <= meters or d == 0:
        return b, True
    f = meters / d
    return (a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f), False


class Stats:
    def __init__(self):
        self.created = 0
        self.ready = 0
        self.assigned = {}          # order_id -> rider_id (from successful accepts)
        self.double = []            # orders that two different riders "won"
        self.over_capacity = []     # (rider, load) observed above capacity
        self.accept_codes = {}
        self.ready_at = {}
        self.assign_latency = []
        self.delivered = 0
        self.errors = {}

    def err(self, what):
        self.errors[what] = self.errors.get(what, 0) + 1


async def rider_loop(c, rd, stats, args, deadline, orders_info):
    H = {"Authorization": f"Bearer {rd['token']}"}
    pos = (rd["lat"], rd["lng"])
    cap = rd["capacity"]
    jobs = []           # list of dicts: order_id, phase, target
    last_ping = 0
    wander = (pos[0] + random.uniform(-0.01, 0.01), pos[1] + random.uniform(-0.01, 0.01))
    hard_stop = deadline + args.drain_timeout
    while (time.time() < deadline or jobs) and time.time() < hard_stop:
        now = time.time()
        # move
        meters = args.speed * 1.0
        if jobs:
            j = jobs[0]
            pos, arrived = step_towards(pos, j["target"], meters)
            if arrived:
                if j["phase"] == "to_restaurant":
                    r = await c.post(f"/api/orders/{j['order_id']}/status", headers=H, json={"status": "PICKED_UP"})
                    if r.status_code == 200:
                        j["phase"], j["target"] = "to_customer", orders_info[j["order_id"]]["drop"]
                    elif r.status_code == 409 and "ILLEGAL" in r.text:
                        jobs.pop(0)
                    else:
                        stats.err(f"pickup {r.status_code}")
                        await asyncio.sleep(0.5)
                else:
                    r = await c.post(f"/api/orders/{j['order_id']}/status", headers=H, json={"status": "DELIVERED"})
                    if r.status_code == 200:
                        stats.delivered += 1
                    else:
                        stats.err(f"deliver {r.status_code}")
                    jobs.pop(0)
        else:
            pos, arrived = step_towards(pos, wander, meters / 4)
            if arrived:
                wander = (pos[0] + random.uniform(-0.01, 0.01), pos[1] + random.uniform(-0.01, 0.01))
        # ping
        if now - last_ping >= args.ping_interval:
            last_ping = now
            try:
                r = await c.post(f"/api/riders/{rd['id']}/location", headers=H, json={"lat": pos[0], "lng": pos[1]})
                if r.status_code != 202:
                    stats.err(f"ping {r.status_code}")
            except httpx.HTTPError as e:
                stats.err("ping " + type(e).__name__)
        # offers
        if len(jobs) < cap and time.time() < deadline + 60:
            try:
                r = await c.get(f"/api/riders/{rd['id']}/offers", headers=H)
                offers = r.json().get("offers", []) if r.status_code == 200 else []
            except httpx.HTTPError:
                offers = []
            for off in offers:
                if len(jobs) >= cap:
                    break
                if random.random() < args.ignore_rate:
                    continue  # let some offers time out to exercise re-dispatch
                url = f"/api/riders/{rd['id']}/offers/{off['offer_id']}/accept"
                burst = await asyncio.gather(*[c.post(url, headers=H) for _ in range(args.accept_burst)], return_exceptions=True)
                ok = [b for b in burst if isinstance(b, httpx.Response) and b.status_code == 200]
                for b in burst:
                    if isinstance(b, httpx.Response):
                        stats.accept_codes[b.status_code] = stats.accept_codes.get(b.status_code, 0) + 1
                if ok:
                    oid = off["order_id"]
                    prev = stats.assigned.get(oid)
                    if prev and prev != rd["id"]:
                        stats.double.append(oid)
                    stats.assigned[oid] = rd["id"]
                    if oid in stats.ready_at:
                        stats.assign_latency.append(time.time() - stats.ready_at[oid])
                    rl, dl = off.get("restaurant_location"), off.get("delivery_location")
                    if oid not in orders_info and rl and dl:
                        orders_info[oid] = {"rest": (rl["lat"], rl["lng"]), "drop": (dl["lat"], dl["lng"])}
                    if oid not in orders_info:
                        continue
                    jobs.append({"order_id": oid, "phase": "to_restaurant", "target": orders_info[oid]["rest"]})
                    if len(jobs) > cap:
                        stats.over_capacity.append((rd["id"], len(jobs)))
        await asyncio.sleep(1.0)


async def place_order(c, cust, rest, stats, orders_info):
    H = {"Authorization": f"Bearer {cust['token']}", "Idempotency-Key": str(uuid.uuid4())}
    drop = (cust["lat"], cust["lng"])
    body = {"restaurant_id": rest["id"], "items": [{"name": "Thali", "quantity": random.randint(1, 3), "unit_price": 149}],
            "delivery_location": {"lat": drop[0], "lng": drop[1]}}
    try:
        r = await c.post("/api/orders", headers=H, json=body)
        if r.status_code != 201:
            stats.err(f"create {r.status_code}")
            return
        o = r.json()
        stats.created += 1
        orders_info[o["id"]] = {"rest": (rest["lat"], rest["lng"]), "drop": drop}
        evt = json.dumps({"id": "evt_" + uuid.uuid4().hex, "type": "payment.succeeded",
                          "data": {"order_id": o["id"], "amount": o["total"]}})
        r = await c.post("/api/payments/webhook", content=evt, headers={"Content-Type": "application/json", "X-Signature": sign(evt)})
        if r.status_code != 200:
            stats.err(f"webhook {r.status_code}")
            return
        RH = {"Authorization": f"Bearer {rest['token']}"}
        r = await c.post(f"/api/orders/{o['id']}/status", headers=RH, json={"status": "ACCEPTED"})
        r = await c.post(f"/api/orders/{o['id']}/status", headers=RH, json={"status": "READY"})
        if r.status_code == 200:
            stats.ready += 1
            stats.ready_at[o["id"]] = time.time()
        else:
            stats.err(f"ready {r.status_code}")
    except httpx.HTTPError as e:
        stats.err("order " + type(e).__name__)


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base-url", default="http://localhost:8080")
    ap.add_argument("--riders", type=int, default=100)
    ap.add_argument("--orders", type=int, default=300)
    ap.add_argument("--restaurants", type=int, default=25)
    ap.add_argument("--duration", type=float, default=120, help="seconds over which orders are placed")
    ap.add_argument("--capacity", type=int, default=2)
    ap.add_argument("--speed", type=float, default=120, help="rider speed in m/s (time-compressed)")
    ap.add_argument("--ping-interval", type=float, default=5)
    ap.add_argument("--accept-burst", type=int, default=3, help="concurrent accept calls per offer")
    ap.add_argument("--ignore-rate", type=float, default=0.1, help="share of offers riders let time out")
    ap.add_argument("--drain-timeout", type=float, default=150, help="max seconds riders keep delivering after the window")
    ap.add_argument("--admin-email", default="admin@tomato.live")
    ap.add_argument("--admin-password", default="admin12345")
    ap.add_argument("--lat", type=float, default=None, help="centre (default: random point in India per run)")
    ap.add_argument("--lng", type=float, default=None)
    args = ap.parse_args()
    if args.lat is None or args.lng is None:
        args.lat, args.lng = round(random.uniform(12.0, 28.0), 4), round(random.uniform(73.0, 88.0), 4)

    limits = httpx.Limits(max_connections=400, max_keepalive_connections=200)
    async with httpx.AsyncClient(base_url=args.base_url, timeout=30, limits=limits) as c:
        r = await c.post("/api/eval/actors", json={"riders": args.riders, "restaurants": args.restaurants,
                                                   "customers": args.orders, "near": {"lat": args.lat, "lng": args.lng},
                                                   "rider_capacity": args.capacity})
        r.raise_for_status()
        actors = r.json()
        stats, orders_info = Stats(), {}
        t0 = time.time()
        deadline = t0 + args.duration
        print(f"actors ready: {args.riders} riders, {args.restaurants} restaurants, {args.orders} customers")

        rider_tasks = [asyncio.create_task(rider_loop(c, rd, stats, args, deadline + 30, orders_info)) for rd in actors["riders"]]
        order_tasks = []
        gap = args.duration / max(1, args.orders)
        for i, cust in enumerate(actors["customers"]):
            rest = random.choice(actors["restaurants"])
            order_tasks.append(asyncio.create_task(place_order(c, cust, rest, stats, orders_info)))
            await asyncio.sleep(gap)
            if i % 50 == 49:
                print(f"t={time.time() - t0:5.1f}s created={stats.created} ready={stats.ready} assigned={len(stats.assigned)} delivered={stats.delivered}")
        await asyncio.gather(*order_tasks)
        print(f"all orders placed at t={time.time() - t0:.1f}s; letting riders finish ...")
        await asyncio.gather(*rider_tasks)
        elapsed = time.time() - t0

        # ---- verify from the API
        ok = True
        tok = None
        try:
            r = await c.post("/api/auth/login", json={"email": args.admin_email, "password": args.admin_password})
            tok = r.json().get("token") if r.status_code == 200 else None
        except httpx.HTTPError:
            pass
        server = None
        if tok:
            r = await c.get("/api/admin/dispatch/stats", headers={"Authorization": f"Bearer {tok}"})
            server = r.json()

        print("\n================ RESULT ================")
        print(f"elapsed               {elapsed:.1f}s")
        print(f"orders created        {stats.created}/{args.orders}")
        print(f"orders READY          {stats.ready}")
        print(f"orders assigned       {len(stats.assigned)}")
        print(f"orders delivered      {stats.delivered}")
        print(f"accept status codes   {dict(sorted(stats.accept_codes.items()))}")
        if stats.assign_latency:
            q = sorted(stats.assign_latency)
            print(f"READY->assigned (s)   p50={statistics.median(q):.2f} p95={q[int(len(q) * 0.95) - 1]:.2f}")
        print(f"client errors         {stats.errors or 'none'}")
        print(f"double assignments    {len(stats.double)}  (client view)")
        print(f"over-capacity events  {len(stats.over_capacity)}  (client view)")
        if stats.double or stats.over_capacity:
            ok = False
        if server:
            print(f"server invariants     {json.dumps(server['invariants'])}")
            print(f"server orders         {server['orders_by_status']}")
            print(f"server offers         {server['offers_by_status']}")
            print(f"server latency (ms)   assign={server['assignment_latency_ms']} first_offer={server['first_offer_latency_ms']}")
            if not server["ok"]:
                ok = False
        else:
            print("server invariants     (admin login failed; pass --admin-email/--admin-password)")
        print("PASS" if ok else "FAIL")
        sys.exit(0 if ok else 1)


if __name__ == "__main__":
    asyncio.run(main())
