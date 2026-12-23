#!/usr/bin/env python3
"""End-to-end check of the required contract against a running deployment.

Usage: python scripts/smoke_test.py --base-url http://localhost:8080
Needs: pip install httpx
"""
import argparse
import hashlib
import hmac
import json
import sys
import threading
import time
import uuid

import httpx

SECRET = "whsec_aiopen_r2_test"
FAILS = []


def check(name, cond, detail=""):
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else f"  -> {detail}"))
    if not cond:
        FAILS.append(name)


def sign(body: str, t: int | None = None, secret: str = SECRET) -> str:
    t = t or int(time.time())
    sig = hmac.new(secret.encode(), f"{t}.{body}".encode(), hashlib.sha256).hexdigest()
    return f"t={t},v1={sig}"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base-url", default="http://localhost:8080")
    a = ap.parse_args()
    c = httpx.Client(base_url=a.base_url, timeout=20)
    H = lambda tok: {"Authorization": f"Bearer {tok}"}

    # --- actors
    import random
    near = {"lat": round(random.uniform(12.0, 28.0), 4), "lng": round(random.uniform(73.0, 88.0), 4)}  # isolated area per run
    r = c.post("/api/eval/actors", json={"riders": 3, "restaurants": 1, "customers": 2, "near": near, "rider_capacity": 2})
    check("eval actors 200", r.status_code == 200, r.text)
    actors = r.json()
    check("eval actors shape", set(actors) >= {"riders", "restaurants", "customers"}
          and {"id", "token", "capacity"} <= set(actors["riders"][0]), actors)
    riders, rest, cust, cust2 = actors["riders"], actors["restaurants"][0], actors["customers"][0], actors["customers"][1]
    # put all riders right next to the restaurant
    for i, rd in enumerate(riders):
        c.post(f"/api/riders/{rd['id']}/location", headers=H(rd["token"]),
               json={"lat": rest["lat"] + 0.001 * (i + 1), "lng": rest["lng"]})

    # --- auth and errors
    r = c.get("/api/orders/" + str(uuid.uuid4()))
    check("no token -> 401 standard error", r.status_code == 401 and "error" in r.json(), r.text)
    r = c.post("/api/orders", headers=H(riders[0]["token"]) | {"Idempotency-Key": "x"}, json={})
    check("rider cannot place order -> 403", r.status_code == 403, r.text)
    r = c.post("/api/orders", headers=H(cust["token"]), json={"restaurant_id": rest["id"], "items": [{"name": "a", "quantity": 1, "unit_price": 10}]})
    check("missing Idempotency-Key -> 400", r.status_code == 400, r.text)
    r = c.post("/api/orders", headers=H(cust["token"]) | {"Idempotency-Key": str(uuid.uuid4())}, json={"restaurant_id": rest["id"], "items": [{"quantity": 0, "unit_price": -1}]})
    check("validation -> 400 with details", r.status_code == 400 and r.json()["error"]["details"], r.text)

    # --- idempotent create (concurrent)
    key = str(uuid.uuid4())
    body = {"restaurant_id": rest["id"], "items": [{"name": "Paneer roll", "quantity": 2, "unit_price": 120}],
            "delivery_location": {"lat": near["lat"] + 0.01, "lng": near["lng"] + 0.01}}
    results = []
    def create():
        results.append(httpx.post(a.base_url + "/api/orders", headers=H(cust["token"]) | {"Idempotency-Key": key}, json=body, timeout=20))
    ts = [threading.Thread(target=create) for _ in range(10)]
    [t.start() for t in ts]; [t.join() for t in ts]
    ids = {x.json().get("id") for x in results if x.status_code in (200, 201)}
    check("10 concurrent creates, same key -> 1 order", len(ids) == 1 and all(x.status_code in (200, 201) for x in results),
          [x.status_code for x in results])
    order = results[0].json()
    oid = order["id"]
    check("order json has id/status/total", order["status"] == "PLACED" and float(order["total"]) == 240.0, order)
    r = c.post("/api/orders", headers=H(cust["token"]) | {"Idempotency-Key": key}, json=body | {"items": [{"name": "x", "quantity": 1, "unit_price": 1}]})
    check("same key, different body -> 422", r.status_code == 422, r.text)
    r = c.get(f"/api/orders/{oid}", headers=H(cust2["token"]))
    check("other customer cannot see order -> 404", r.status_code == 404, r.text)

    # --- state machine before payment
    r = c.post(f"/api/orders/{oid}/status", headers=H(rest["token"]), json={"status": "DELIVERED"})
    check("PLACED -> DELIVERED illegal -> 409", r.status_code == 409 and r.json()["error"]["code"] == "ILLEGAL_TRANSITION", r.text)
    r = c.post(f"/api/orders/{oid}/status", headers=H(rest["token"]), json={"status": "READY"})
    check("PLACED -> READY illegal -> 409", r.status_code == 409, r.text)
    r = c.post(f"/api/orders/{oid}/status", headers=H(rest["token"]), json={"status": "ACCEPTED"})
    check("accept before payment rejected", r.status_code == 409 and r.json()["error"]["code"] == "PAYMENT_PENDING", r.text)

    # --- webhook
    evt = {"id": "evt_" + uuid.uuid4().hex, "type": "payment.succeeded", "data": {"order_id": oid, "amount": order["total"]}}
    raw = json.dumps(evt)
    r = c.post("/api/payments/webhook", content=raw, headers={"Content-Type": "application/json", "X-Signature": sign(raw, secret="wrong")})
    check("forged webhook -> 401", r.status_code == 401, r.text)
    r = c.post("/api/payments/webhook", content=raw, headers={"Content-Type": "application/json", "X-Signature": sign(raw, t=int(time.time()) - 3600)})
    check("stale (replayed) webhook -> 401", r.status_code == 401, r.text)
    tampered = raw.replace(str(order["total"]), "1")
    r = c.post("/api/payments/webhook", content=tampered, headers={"Content-Type": "application/json", "X-Signature": sign(raw)})
    check("tampered body -> 401", r.status_code == 401, r.text)
    r = c.post("/api/payments/webhook", content=raw, headers={"Content-Type": "application/json", "X-Signature": sign(raw)})
    check("valid webhook -> 200", r.status_code == 200 and not r.json()["duplicate"], r.text)
    r = c.post("/api/payments/webhook", content=raw, headers={"Content-Type": "application/json", "X-Signature": sign(raw)})
    check("same event again -> duplicate, no effect", r.status_code == 200 and r.json()["duplicate"], r.text)

    o = c.get(f"/api/orders/{oid}", headers=H(cust["token"])).json()
    check("paid order is ACCEPTED", o["payment_status"] == "PAID" and o["status"] == "ACCEPTED", o)
    r = c.post(f"/api/orders/{oid}/status", headers=H(rest["token"]), json={"status": "ACCEPTED"})
    check("restaurant confirm after auto-accept is a no-op 200", r.status_code == 200, r.text)
    r = c.post(f"/api/orders/{oid}/status", headers=H(cust["token"]), json={"status": "READY"})
    check("customer cannot mark READY -> 403", r.status_code == 403, r.text)

    # --- SSE subscribe before READY
    events = []
    stop = threading.Event()
    def listen():
        with httpx.stream("GET", f"{a.base_url}/api/orders/{oid}/track?token={cust['token']}", timeout=None) as s:
            ev = None
            for line in s.iter_lines():
                if line.startswith("event:"):
                    ev = line[6:].strip()
                elif line.startswith("data:"):
                    events.append((ev, json.loads(line[5:])))
                if stop.is_set():
                    break
    th = threading.Thread(target=listen, daemon=True)
    th.start()
    time.sleep(0.5)

    r = c.post(f"/api/orders/{oid}/status", headers=H(rest["token"]), json={"status": "READY"})
    check("ACCEPTED -> READY", r.status_code == 200, r.text)

    # --- dispatch: wait for an offer
    offer, holder = None, None
    for _ in range(50):
        for rd in riders:
            offs = c.get(f"/api/riders/{rd['id']}/offers", headers=H(rd["token"])).json()["offers"]
            if offs:
                offer, holder = offs[0], rd
                break
        if offer:
            break
        time.sleep(0.2)
    check("offer created within seconds", offer is not None)
    check("offer shape", offer and {"offer_id", "order_id"} <= set(offer), offer)
    other = next(rd for rd in riders if rd["id"] != holder["id"])
    r = c.post(f"/api/riders/{other['id']}/offers/{offer['offer_id']}/accept", headers=H(other["token"]))
    check("another rider cannot accept someone else's offer", r.status_code in (403, 404), r.text)

    # 20 parallel accepts by the holder -> exactly one assignment
    codes = []
    def acc():
        codes.append(httpx.post(f"{a.base_url}/api/riders/{holder['id']}/offers/{offer['offer_id']}/accept", headers=H(holder["token"]), timeout=20))
    ts = [threading.Thread(target=acc) for _ in range(20)]
    [t.start() for t in ts]; [t.join() for t in ts]
    check("parallel accepts all succeed idempotently", all(x.status_code == 200 for x in codes), [x.status_code for x in codes])
    o = c.get(f"/api/orders/{oid}", headers=H(cust["token"])).json()
    check("order assigned to that rider", o["rider_id"] == holder["id"] and o["dispatch_status"] == "ASSIGNED", o)

    # move rider, expect location + eta events
    for i in range(3):
        c.post(f"/api/riders/{holder['id']}/location", headers=H(holder["token"]),
               json={"lat": rest["lat"] + 0.0005 * (2 - i), "lng": rest["lng"]})
        time.sleep(0.3)
    r = c.post(f"/api/orders/{oid}/status", headers=H(other["token"]), json={"status": "PICKED_UP"})
    check("non-assigned rider cannot pick up", r.status_code in (403, 404), r.text)
    r = c.post(f"/api/orders/{oid}/status", headers=H(holder["token"]), json={"status": "PICKED_UP"})
    check("READY -> PICKED_UP by assigned rider", r.status_code == 200, r.text)
    for i in range(3):
        c.post(f"/api/riders/{holder['id']}/location", headers=H(holder["token"]),
               json={"lat": rest["lat"] + 0.003 * (i + 1), "lng": rest["lng"] + 0.003 * (i + 1)})
        time.sleep(0.3)

    # --- AI support
    r = c.post("/api/support/ask", headers=H(cust["token"]), json={"question": "Where is my order?", "order_id": oid})
    ans = r.json()
    check("support answers from real status", r.status_code == 200 and ans["facts"]["status"] == "PICKED_UP"
          and "PICKED_UP" in ans["answer"].upper().replace(" ", "_") or ans.get("source") == "llm", ans)
    r = c.post("/api/support/ask", headers=H(cust["token"]), json={"question": "Why is it late?"})
    check("support why-late works with latest order", r.status_code == 200 and r.json()["intent"] == "WHY_LATE", r.text)

    r = c.post(f"/api/orders/{oid}/status", headers=H(holder["token"]), json={"status": "DELIVERED"})
    check("PICKED_UP -> DELIVERED", r.status_code == 200 and r.json()["status"] == "DELIVERED", r.text)
    r = c.post(f"/api/orders/{oid}/status", headers=H(holder["token"]), json={"status": "CANCELLED"})
    check("DELIVERED -> CANCELLED illegal", r.status_code in (403, 409), r.text)
    time.sleep(1)
    stop.set()
    names = [e for e, _ in events]
    check("SSE: snapshot first", names[:1] == ["snapshot"], names)
    check("SSE: status events", names.count("status") >= 3, names)
    check("SSE: location events", "location" in names, names)
    etas = [d["eta_seconds"] for e, d in events if e == "eta"]
    check("SSE: eta events, sensible", len(etas) >= 2 and all(0 <= x < 7200 for x in etas), etas)
    check("SSE: final DELIVERED", any(e == "status" and d["status"] == "DELIVERED" for e, d in events), names)

    # --- docs
    r = c.get("/v3/api-docs")
    paths = r.json().get("paths", {})
    for p in ["/api/orders", "/api/orders/{id}/status", "/api/riders/{riderId}/location",
              "/api/riders/{riderId}/offers/{offerId}/accept", "/api/orders/{id}", "/api/orders/{id}/track",
              "/api/eval/actors", "/api/riders/{riderId}/offers", "/api/payments/webhook", "/api/support/ask"]:
        check(f"openapi has {p}", p in paths)
    check("/docs serves swagger", c.get("/docs", follow_redirects=True).status_code == 200)

    print(f"\n{len(FAILS)} failures")
    sys.exit(1 if FAILS else 0)


if __name__ == "__main__":
    main()
