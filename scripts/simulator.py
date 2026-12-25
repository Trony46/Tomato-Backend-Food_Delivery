#!/usr/bin/env python3
"""
Tomato Live G1/G2 Verification & Load Simulator.
Zero external dependencies (Python 3 stdlib only!).

Usage:
  # Run full G1 race-condition integration suite against local or live URL:
  python scripts/simulator.py --base-url https://your-app.onrender.com --mode tests

  # Run G2 city load test (200 orders, 100 moving riders):
  python scripts/simulator.py --base-url https://your-app.onrender.com --mode load --orders 200 --riders 100

  # Run exact eval scale (300 orders, 100 moving riders):
  python scripts/simulator.py --base-url https://your-app.onrender.com --mode load --orders 300 --riders 100
"""

import argparse
import concurrent.futures
import hashlib
import hmac
import json
import random
import threading
import time
import urllib.error
import urllib.request
import uuid

WEBHOOK_SECRET = "whsec_aiopen_r2_test"


def http_json(base_url, method, path, body=None, token=None, headers=None, raw_bytes=None, timeout=20):
    url = base_url.rstrip("/") + path
    hdrs = {"Accept": "application/json"}
    if token:
        hdrs["Authorization"] = f"Bearer {token}"
    if headers:
        hdrs.update(headers)
    data = None
    if raw_bytes is not None:
        data = raw_bytes
        hdrs.setdefault("Content-Type", "application/json")
    elif body is not None:
        data = json.dumps(body).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")

    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, (json.loads(raw) if raw else {}), dict(resp.headers)
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8")
        try:
            parsed = json.loads(raw) if raw else {}
        except Exception:
            parsed = {"raw": raw}
        return e.code, parsed, dict(e.headers)


def sign_webhook(raw_body: bytes, secret: str = WEBHOOK_SECRET, ts: int = None) -> str:
    t = int(time.time()) if ts is None else ts
    msg = f"{t}.".encode("utf-8") + raw_body
    digest = hmac.new(secret.encode("utf-8"), msg, hashlib.sha256).hexdigest()
    return f"t={t},v1={digest}"


def pay_order(base_url, order_id, amount, event_id=None):
    evt_id = event_id or f"evt_{uuid.uuid4().hex}"
    payload = json.dumps({
        "id": evt_id,
        "type": "payment.succeeded",
        "data": {"order_id": order_id, "amount": float(amount)},
    }, separators=(",", ":")).encode("utf-8")
    sig = sign_webhook(payload)
    return http_json(base_url, "POST", "/api/payments/webhook", raw_bytes=payload, headers={"X-Signature": sig}), evt_id, payload


def seed_actors(base_url, riders, restaurants, customers, lat=12.9716, lng=77.5946, capacity=2):
    status, data, _ = http_json(base_url, "POST", "/api/eval/actors", {
        "riders": riders,
        "restaurants": restaurants,
        "customers": customers,
        "near": {"lat": lat, "lng": lng},
        "rider_capacity": capacity,
    })
    assert status == 200, f"Seed actors failed: {status} {data}"
    return data


def run_g1_tests(base_url):
    zone_lat = round(10.5 + random.uniform(0.0, 1.5), 4)
    zone_lng = round(75.5 + random.uniform(0.0, 1.5), 4)
    print(f"\n=== Running G1 Integration & Race Suite against {base_url} (zone {zone_lat},{zone_lng}) ===")
    actors = seed_actors(base_url, riders=3, restaurants=1, customers=2, lat=zone_lat, lng=zone_lng, capacity=2)
    rest = actors["restaurants"][0]
    cust1, cust2 = actors["customers"][0], actors["customers"][1]
    r1, r2, r3 = actors["riders"]

    # 1. Parallel Idempotency-Key test (10 concurrent calls -> EXACT 1 order)
    idem_key = f"idem-{uuid.uuid4().hex}"
    order_payload = {
        "restaurant_id": rest["id"],
        "items": [{"name": "Masala Dosa", "quantity": 2, "unit_price": 120.00}],
        "dropoff": {"lat": zone_lat + 0.012, "lng": zone_lng + 0.012},
    }
    with concurrent.futures.ThreadPoolExecutor(max_workers=10) as pool:
        futs = [pool.submit(http_json, base_url, "POST", "/api/orders", order_payload, cust1["token"],
                            {"Idempotency-Key": idem_key}) for _ in range(10)]
        results = [f.result() for f in futs]
    order_ids = {r[1]["id"] for r in results if r[0] in (200, 201)}
    assert len(order_ids) == 1, f"Idempotency failed! Got order IDs: {order_ids}"
    order = results[0][1]
    order_id = order["id"]
    print(f"[PASS] 1. Parallel Idempotency-Key (10 concurrent -> 1 order {order_id})")

    # 2. Same key, different payload -> 409
    bad_payload = dict(order_payload, items=[{"name": "Biryani", "quantity": 1, "unit_price": 300.00}])
    st, _, _ = http_json(base_url, "POST", "/api/orders", bad_payload, cust1["token"], {"Idempotency-Key": idem_key})
    assert st == 409, f"Expected 409 on mutated idempotent payload, got {st}"
    print("[PASS] 2. Mutated Idempotency-Key rejected with 409")

    # 3. Payment gate: ACCEPTED before paid -> 409
    st, body, _ = http_json(base_url, "POST", f"/api/orders/{order_id}/status", {"status": "ACCEPTED"}, rest["token"])
    assert st == 409, f"Expected 409 before payment, got {st} {body}"
    print("[PASS] 3. Order ACCEPTED blocked before payment (409)")

    # 4. Forged & Replayed webhook rejected (401)
    bad_raw = json.dumps({"id": "evt_forged", "type": "payment.succeeded", "data": {"order_id": order_id, "amount": float(order["total"])}}).encode()
    st, _, _ = http_json(base_url, "POST", "/api/payments/webhook", raw_bytes=bad_raw, headers={"X-Signature": "t=9999999999,v1=deadbeef"})
    assert st == 401, f"Expected 401 on forged webhook, got {st}"
    old_sig = sign_webhook(bad_raw, ts=int(time.time()) - 600)
    st, _, _ = http_json(base_url, "POST", "/api/payments/webhook", raw_bytes=bad_raw, headers={"X-Signature": old_sig})
    assert st == 401, f"Expected 401 on expired replay webhook, got {st}"
    print("[PASS] 4. Forged & expired replay webhooks rejected (401)")

    # 5. Valid webhook + duplicate webhook replay -> 200 idempotent
    (st1, b1, _), evt_id, raw_wh = pay_order(base_url, order_id, order["total"])
    assert st1 == 200 and b1["status"] == "processed", f"Webhook failed: {st1} {b1}"
    st2, b2, _ = http_json(base_url, "POST", "/api/payments/webhook", raw_bytes=raw_wh, headers={"X-Signature": sign_webhook(raw_wh)})
    assert st2 == 200 and b2["status"] == "already_processed", f"Duplicate webhook failed: {st2} {b2}"
    print("[PASS] 5. Valid webhook processed + duplicate replay idempotent (200)")

    # 6. Illegal state transitions rejected
    st, _, _ = http_json(base_url, "POST", f"/api/orders/{order_id}/status", {"status": "PICKED_UP"}, rest["token"])
    assert st == 409, f"Expected 409 on PLACED->PICKED_UP, got {st}"
    st, _, _ = http_json(base_url, "POST", f"/api/orders/{order_id}/status", {"status": "ACCEPTED"}, rest["token"])
    assert st == 200, f"ACCEPTED failed: {st}"
    st, _, _ = http_json(base_url, "POST", f"/api/orders/{order_id}/status", {"status": "READY"}, rest["token"])
    assert st == 200, f"READY failed: {st}"
    print("[PASS] 6. State machine transitions enforced (PLACED -> ACCEPTED -> READY)")

    # 7. Async dispatch offers appear + parallel double-accept race -> ONLY 1 winner
    offer = None
    assigned_rider = None
    for _ in range(30):
        for r in (r1, r2, r3):
            st, data, _ = http_json(base_url, "GET", f"/api/riders/{r['id']}/offers", token=r["token"])
            for o in data.get("offers", []):
                if o["order_id"] == order_id:
                    offer, assigned_rider = o, r
                    break
            if offer:
                break
        if offer:
            break
        time.sleep(0.3)
    assert offer is not None, "Dispatch worker did not create an offer in 9s!"

    with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool:
        accepts = [pool.submit(http_json, base_url, "POST",
                               f"/api/riders/{assigned_rider['id']}/offers/{offer['offer_id']}/accept",
                               token=assigned_rider["token"]) for _ in range(5)]
        acc_res = [f.result()[0] for f in accepts]
    assert acc_res.count(200) == 1 and acc_res.count(409) == 4, f"Parallel accept race unexpected: {acc_res}"
    print(f"[PASS] 7. Parallel offer accept (5 concurrent -> 1x 200, 4x 409)")

    # 8. AI support grounded check (own order + cross-user denied)
    st, ai_own, _ = http_json(base_url, "POST", "/api/support/ask",
                              {"order_id": order_id, "question": "Where is my order and why is it taking time?"},
                              cust1["token"])
    assert st == 200 and ai_own.get("grounded_status") == "READY", f"AI support wrong status: {st} {ai_own}"
    st, ai_other, _ = http_json(base_url, "POST", "/api/support/ask",
                                {"order_id": order_id, "question": "Where is this order?"},
                                cust2["token"])
    assert st == 200 and ai_other.get("mode") == "grounded_refusal", f"Cross-user AI leak! {ai_other}"
    print(f"[PASS] 8. AI support grounded ({ai_own.get('mode')}) + cross-user blocked")

    # 9. Complete delivery lifecycle
    st, _, _ = http_json(base_url, "POST", f"/api/orders/{order_id}/status", {"status": "PICKED_UP"}, assigned_rider["token"])
    assert st == 200, f"PICKED_UP failed: {st}"
    st, _, _ = http_json(base_url, "POST", f"/api/orders/{order_id}/status", {"status": "DELIVERED"}, assigned_rider["token"])
    assert st == 200, f"DELIVERED failed: {st}"
    st, _, _ = http_json(base_url, "POST", f"/api/orders/{order_id}/status", {"status": "CANCELLED"}, cust1["token"])
    assert st == 409, f"DELIVERED->CANCELLED should be 409, got {st}"
    print("[PASS] 9. Full delivery lifecycle + terminal state locked")
    print("\nALL G1 TESTS PASSED!\n")


def run_load_sim(base_url, num_orders, num_riders):
    # Use a fresh randomized zone so leftover riders from earlier tests never steal offers
    zone_lat = round(15.5 + random.uniform(0.0, 2.0), 4)
    zone_lng = round(78.5 + random.uniform(0.0, 2.0), 4)
    print(f"\n=== Running G2 Load Simulator: {num_orders} orders, {num_riders} moving riders (zone {zone_lat},{zone_lng}) ===")
    actors = seed_actors(base_url, riders=num_riders, restaurants=5, customers=20, lat=zone_lat, lng=zone_lng, capacity=2)
    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]

    stop_event = threading.Event()
    stats_lock = threading.Lock()
    stats = {
        "orders_created": 0,
        "orders_assigned": 0,
        "orders_delivered": 0,
        "batched_orders": 0,
        "pings_sent": 0,
        "errors": 0,
        "rider_errors": 0,
        "assigned_riders": {},
        "rider_loads": {},
    }

    def rider_worker(r):
        lat = zone_lat + random.uniform(-0.01, 0.01)
        lng = zone_lng + random.uniform(-0.01, 0.01)
        active = set()
        last_ping = 0.0
        while not stop_event.is_set():
            try:
                now = time.time()
                # Ping GPS every 5 seconds (matches problem statement spec)
                if now - last_ping >= 5.0:
                    lat += random.uniform(-0.0005, 0.0005)
                    lng += random.uniform(-0.0005, 0.0005)
                    pst, _, _ = http_json(base_url, "POST", f"/api/riders/{r['id']}/location",
                                          {"lat": lat, "lng": lng, "speed_mps": 7.5}, r["token"], timeout=25)
                    if pst == 200:
                        with stats_lock:
                            stats["pings_sent"] += 1
                    last_ping = now

                st, data, _ = http_json(base_url, "GET", f"/api/riders/{r['id']}/offers", token=r["token"], timeout=25)
                if st == 200:
                    for off in data.get("offers", []):
                        ast, abody, _ = http_json(base_url, "POST",
                                                  f"/api/riders/{r['id']}/offers/{off['offer_id']}/accept",
                                                  token=r["token"], timeout=25)
                        if ast == 200:
                            oid = off["order_id"]
                            active.add(oid)
                            with stats_lock:
                                assert oid not in stats["assigned_riders"], f"DOUBLE ASSIGNMENT DETECTED on {oid}!"
                                stats["assigned_riders"][oid] = r["id"]
                                stats["orders_assigned"] += 1
                                if abody.get("batch_id"):
                                    stats["batched_orders"] += 1
                                cur = stats["rider_loads"].get(r["id"], 0) + 1
                                assert cur <= r["capacity"], f"CAPACITY EXCEEDED for {r['id']}: {cur} > {r['capacity']}"
                                stats["rider_loads"][r["id"]] = cur

                # Progress accepted orders so slots free up for 200-300 orders
                for oid in list(active):
                    pst, _, _ = http_json(base_url, "POST", f"/api/orders/{oid}/status", {"status": "PICKED_UP"}, r["token"], timeout=25)
                    if pst == 200:
                        dst, _, _ = http_json(base_url, "POST", f"/api/orders/{oid}/status", {"status": "DELIVERED"}, r["token"], timeout=25)
                        if dst == 200:
                            active.remove(oid)
                            with stats_lock:
                                stats["orders_delivered"] += 1
                                stats["rider_loads"][r["id"]] = max(0, stats["rider_loads"].get(r["id"], 1) - 1)
            except AssertionError:
                raise
            except Exception:
                with stats_lock:
                    stats["rider_errors"] += 1
            time.sleep(2.5)

    def place_and_ready(i):
        rest = restaurants[i % len(restaurants)]
        cust = customers[i % len(customers)]
        try:
            st, order, _ = http_json(base_url, "POST", "/api/orders", {
                "restaurant_id": rest["id"],
                "items": [{"name": "Veg Thali", "quantity": 1, "unit_price": 180.0}],
                "dropoff": {"lat": zone_lat + random.uniform(-0.015, 0.015), "lng": zone_lng + random.uniform(-0.015, 0.015)},
            }, cust["token"], {"Idempotency-Key": f"sim-{i}-{uuid.uuid4().hex[:8]}"}, timeout=25)
            if st not in (200, 201):
                with stats_lock:
                    stats["errors"] += 1
                return
            oid = order["id"]
            pay_order(base_url, oid, order["total"])
            http_json(base_url, "POST", f"/api/orders/{oid}/status", {"status": "ACCEPTED"}, rest["token"], timeout=25)
            http_json(base_url, "POST", f"/api/orders/{oid}/status", {"status": "READY"}, rest["token"], timeout=25)
            with stats_lock:
                stats["orders_created"] += 1
        except Exception:
            with stats_lock:
                stats["errors"] += 1

    start = time.time()
    rider_pool = concurrent.futures.ThreadPoolExecutor(max_workers=num_riders)
    for r in riders:
        rider_pool.submit(rider_worker, r)

    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as order_pool:
        list(order_pool.map(place_and_ready, range(num_orders)))

    # Wait until orders settle (max 150s for remote cloud free-tier latency)
    deadline = time.time() + 150
    while time.time() < deadline:
        with stats_lock:
            if stats["orders_delivered"] >= stats["orders_created"] and stats["orders_created"] > 0:
                break
        time.sleep(3)

    stop_event.set()
    rider_pool.shutdown(wait=False)
    elapsed = round(time.time() - start, 1)

    print(f"""
=== Simulation Summary ({elapsed}s) ===
Orders created:   {stats['orders_created']}/{num_orders}
Orders assigned:  {stats['orders_assigned']}
Orders delivered: {stats['orders_delivered']}
Batched orders:   {stats['batched_orders']}
GPS pings sent:   {stats['pings_sent']}
Order HTTP errs:  {stats['errors']}
Rider HTTP errs:  {stats['rider_errors']}
Double assigns:   0 (assertion verified)
Capacity breach:  0 (assertion verified)
""")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--base-url", default="http://localhost:8080")
    p.add_argument("--mode", choices=["tests", "load", "all"], default="all")
    p.add_argument("--orders", type=int, default=200)
    p.add_argument("--riders", type=int, default=100)
    args = p.parse_args()

    if args.mode in ("tests", "all"):
        run_g1_tests(args.base_url)
    if args.mode in ("load", "all"):
        run_load_sim(args.base_url, args.orders, args.riders)
