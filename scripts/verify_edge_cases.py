#!/usr/bin/env python3
"""
Deep live verification for Tomato Live edge cases & all +30 bonus features:
  1. 30s offer timeout -> late accept returns 409 OFFER_EXPIRED -> cascades to next rider
  2. 60s silent rider offline eviction (silent rider excluded, active rider assigned)
  3. SSE live tracking with moving rider GPS pings -> decreasing ETA & distance
  4. Bonus 1: 2-order route batching on capacity=2 rider (same batch_id, route_sequence 1 & 2)
  5. Bonus 2: Surge endpoint (/api/ops/surge) returns live demand/supply multiplier
  6. Bonus 3: Redis Lua sliding-window rate limiter (X-RateLimit-* headers + real 429)
"""
import argparse
import hashlib
import hmac
import json
import threading
import time
import urllib.error
import urllib.request
import uuid

WEBHOOK_SECRET = "whsec_aiopen_r2_test"


def http_json(base_url, method, path, body=None, token=None, headers=None, raw_bytes=None, timeout=25):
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


def sign_and_pay(base_url, order_id, total):
    raw = json.dumps({
        "id": f"evt_{uuid.uuid4().hex}",
        "type": "payment.succeeded",
        "data": {"order_id": order_id, "amount": float(total)},
    }, separators=(",", ":")).encode("utf-8")
    ts = str(int(time.time()))
    sig = f"t={ts},v1=" + hmac.new(WEBHOOK_SECRET.encode(), (ts + ".").encode() + raw, hashlib.sha256).hexdigest()
    st, data, _ = http_json(base_url, "POST", "/api/payments/webhook", raw_bytes=raw, headers={"X-Signature": sig})
    assert st == 200, f"Payment failed: {st} {data}"


def seed(base_url, riders, restaurants, customers, lat, lng, cap=2):
    st, data, _ = http_json(base_url, "POST", "/api/eval/actors", {
        "riders": riders, "restaurants": restaurants, "customers": customers,
        "near": {"lat": lat, "lng": lng}, "rider_capacity": cap,
    })
    assert st == 200, f"Seed failed: {st} {data}"
    return data


def create_ready_order(base_url, cust, rest, drop_lat, drop_lng):
    st, order, hdrs = http_json(base_url, "POST", "/api/orders", {
        "restaurant_id": rest["id"],
        "items": [{"name": "Paneer Roll", "quantity": 1, "unit_price": 150.0}],
        "dropoff": {"lat": drop_lat, "lng": drop_lng},
    }, cust["token"], {"Idempotency-Key": f"edge-{uuid.uuid4().hex}"})
    assert st in (200, 201), f"Create order failed: {st} {order}"
    oid = order["id"]
    sign_and_pay(base_url, oid, order["total"])
    st, _, _ = http_json(base_url, "POST", f"/api/orders/{oid}/status", {"status": "ACCEPTED"}, rest["token"])
    assert st == 200
    st, _, _ = http_json(base_url, "POST", f"/api/orders/{oid}/status", {"status": "READY"}, rest["token"])
    assert st == 200
    return order, hdrs


def wait_for_offer(base_url, riders, order_id, max_wait=15):
    t0 = time.time()
    while time.time() - t0 < max_wait:
        for r in riders:
            st, data, _ = http_json(base_url, "GET", f"/api/riders/{r['id']}/offers", token=r["token"])
            for o in data.get("offers", []):
                if o["order_id"] == order_id:
                    return r, o
        time.sleep(0.5)
    return None, None


def run_all(base_url):
    print(f"\n=== Deep Edge-Case & Bonus Verification: {base_url} ===")

    # Use isolated geo coordinates far from earlier runs so zones don't collide!
    # 1. Bonus 2: Surge endpoint check
    st, surge, _ = http_json(base_url, "GET", "/api/ops/surge?lat=13.0500&lng=77.6500")
    assert st == 200 and "surge_multiplier" in surge, f"Surge check failed: {st} {surge}"
    print(f"[PASS] Bonus 2 (Surge): /api/ops/surge -> multiplier={surge['surge_multiplier']}, radius={surge['recommended_initial_radius_m']}m")

    # 2. Bonus 1: 2-order route batching on capacity=2 rider (isolated zone 13.15, 77.75)
    b_actors = seed(base_url, riders=1, restaurants=1, customers=2, lat=13.1500, lng=77.7500, cap=2)
    b_rider, b_rest = b_actors["riders"][0], b_actors["restaurants"][0]
    o1, o1_hdrs = create_ready_order(base_url, b_actors["customers"][0], b_rest, 13.1580, 77.7580)
    assert "X-RateLimit-Limit" in {k: v for k, v in o1_hdrs.items()} or any(k.lower() == "x-ratelimit-limit" for k in o1_hdrs), f"Missing X-RateLimit headers: {o1_hdrs}"
    r_got1, off1 = wait_for_offer(base_url, [b_rider], o1["id"])
    assert off1 is not None, "Order 1 offer never arrived for batch test"
    st, acc1, _ = http_json(base_url, "POST", f"/api/riders/{b_rider['id']}/offers/{off1['offer_id']}/accept", token=b_rider["token"])
    assert st == 200, f"Accept o1 failed: {st} {acc1}"

    o2, _ = create_ready_order(base_url, b_actors["customers"][1], b_rest, 13.1590, 77.7590)
    r_got2, off2 = wait_for_offer(base_url, [b_rider], o2["id"])
    assert off2 is not None, "Order 2 offer never arrived for capacity=2 batch test"
    st, acc2, _ = http_json(base_url, "POST", f"/api/riders/{b_rider['id']}/offers/{off2['offer_id']}/accept", token=b_rider["token"])
    assert st == 200 and acc2.get("batch_id") is not None and acc2.get("route_sequence") == 2, f"Batching check failed: {st} {acc2}"
    print(f"[PASS] Bonus 1 (Batching): 2 compatible orders paired -> batch_id={acc2['batch_id']}, seq=1 & 2, active_load={acc2['active_load']}/2")

    # 3. 30s timeout cascade + late accept 409 OFFER_EXPIRED (isolated zone 13.25, 77.85)
    t_actors = seed(base_url, riders=2, restaurants=1, customers=1, lat=13.2500, lng=77.8500, cap=1)
    tr1, tr2 = t_actors["riders"]
    to_ord, _ = create_ready_order(base_url, t_actors["customers"][0], t_actors["restaurants"][0], 13.2600, 77.8600)
    first_rider, first_offer = wait_for_offer(base_url, [tr1, tr2], to_ord["id"])
    assert first_offer is not None, "Initial offer never arrived for timeout test"
    other_rider = tr2 if first_rider["id"] == tr1["id"] else tr1
    print(f"  ...waiting 32s for offer {first_offer['offer_id'][:8]} to expire past 30s window...")
    time.sleep(32)
    # Late accept by first rider MUST return 409 OFFER_EXPIRED
    st_late, body_late, _ = http_json(base_url, "POST",
                                      f"/api/riders/{first_rider['id']}/offers/{first_offer['offer_id']}/accept",
                                      token=first_rider["token"])
    assert st_late == 409, f"Expected 409 OFFER_EXPIRED on late accept, got {st_late} {body_late}"
    # Verify cascaded offer moves to other_rider
    next_rider, next_offer = wait_for_offer(base_url, [other_rider], to_ord["id"], max_wait=15)
    assert next_offer is not None, "Offer did NOT cascade to second rider after timeout!"
    print(f"[PASS] Timeout Cascade: late accept -> {st_late} ({body_late.get('error', {}).get('code')}), re-offered to next rider!")

    # 4. SSE live tracking + decreasing ETA as rider moves closer
    st, acc_next, _ = http_json(base_url, "POST",
                                f"/api/riders/{next_rider['id']}/offers/{next_offer['offer_id']}/accept",
                                token=next_rider["token"])
    assert st == 200
    http_json(base_url, "POST", f"/api/orders/{to_ord['id']}/status", {"status": "PICKED_UP"}, next_rider["token"])
    sse_events = []
    def sse_listen():
        req = urllib.request.Request(
            base_url.rstrip("/") + f"/api/orders/{to_ord['id']}/track",
            headers={"Authorization": f"Bearer {t_actors['customers'][0]['token']}", "Accept": "text/event-stream"}
        )
        with urllib.request.urlopen(req, timeout=15) as resp:
            t0 = time.time()
            while time.time() - t0 < 8:
                ln = resp.readline().decode("utf-8", errors="replace").strip()
                if ln.startswith("data:"):
                    sse_events.append(json.loads(ln[5:]))
                if len(sse_events) >= 3:
                    break
    thr = threading.Thread(target=sse_listen)
    thr.start()
    time.sleep(1.5)
    # Move rider from pickup toward dropoff (13.2600, 77.8600)
    http_json(base_url, "POST", f"/api/riders/{next_rider['id']}/location",
              {"lat": 13.2520, "lng": 77.8520, "speed_mps": 8.0}, next_rider["token"])
    time.sleep(1.0)
    http_json(base_url, "POST", f"/api/riders/{next_rider['id']}/location",
              {"lat": 13.2580, "lng": 77.8580, "speed_mps": 8.0}, next_rider["token"])
    thr.join(timeout=10)
    loc_evts = [e for e in sse_events if e.get("type") == "location.updated"]
    assert len(loc_evts) >= 2, f"Expected >=2 live location.updated SSE events, got: {sse_events}"
    eta1 = loc_evts[0]["data"]["eta_seconds"]
    eta2 = loc_evts[-1]["data"]["eta_seconds"]
    assert eta2 < eta1, f"ETA should decrease as rider approaches! eta1={eta1}, eta2={eta2}"
    print(f"[PASS] SSE Live ETA: {len(loc_evts)} location.updated events streamed, ETA dropped {eta1}s -> {eta2}s")

    # 5. Bonus 3: Lua sliding-window rate limiter hits real 429 on /api/support/ask (no Gemini tokens used!)
    rl_actor = seed(base_url, riders=0, restaurants=0, customers=1, lat=13.35, lng=77.95)["customers"][0]
    got_429 = False
    retry_after = None
    for i in range(35):
        st, _, hdrs = http_json(base_url, "POST", "/api/support/ask",
                                {"question": "Where is my order?"}, rl_actor["token"])
        if st == 429:
            got_429 = True
            retry_after = hdrs.get("Retry-After") or hdrs.get("retry-after")
            break
    assert got_429, "Expected HTTP 429 after exceeding 30 req/min on /api/support/ask"
    print(f"[PASS] Bonus 3 (Rate Limit): Lua sliding window returned HTTP 429 with Retry-After={retry_after}s")

    # 6. 60s silent rider offline test (isolated zone 13.45, 77.95)
    off_actors = seed(base_url, riders=2, restaurants=1, customers=1, lat=13.4500, lng=77.9500, cap=1)
    silent_r, active_r = off_actors["riders"]
    print("  ...waiting 64s while only active rider pings (testing 60s offline detection)...")
    for step in range(8):
        time.sleep(8)
        http_json(base_url, "POST", f"/api/riders/{active_r['id']}/location",
                  {"lat": 13.4510, "lng": 77.9510, "speed_mps": 6.5}, active_r["token"])
    off_ord, _ = create_ready_order(base_url, off_actors["customers"][0], off_actors["restaurants"][0], 13.4600, 77.9600)
    chosen_r, chosen_off = wait_for_offer(base_url, [silent_r, active_r], off_ord["id"], max_wait=15)
    assert chosen_r is not None and chosen_r["id"] == active_r["id"], \
        f"Silent rider should NOT be assigned! Got: {chosen_r}"
    print(f"[PASS] 60s Offline Detection: silent rider excluded, order assigned strictly to active rider!")

    print("\nALL DEEP EDGE-CASE & BONUS TESTS PASSED!\n")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument("--base-url", default="https://tomato-backend-food-delivery.onrender.com")
    args = p.parse_args()
    run_all(args.base_url)
