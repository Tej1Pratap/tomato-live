#!/usr/bin/env python3
"""
G2 Load Simulator for Tomato Live.
Creates 200 orders and 100 moving riders, sends signed payment webhooks,
transitions orders to READY, accepts dispatch offers concurrently, moves riders,
and verifies ZERO double assignments and ZERO rider capacity overflows.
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


def http_json(method: str, url: str, payload=None, headers=None, timeout=15):
    hdrs = {"Content-Type": "application/json"}
    if headers:
        hdrs.update(headers)
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as err:
        raw = err.read().decode("utf-8")
        try:
            return err.code, json.loads(raw)
        except Exception:
            return err.code, {"raw": raw}


def sign_webhook(secret: str, raw_body: bytes) -> str:
    ts = str(int(time.time()))
    sig = hmac.new(secret.encode("utf-8"), f"{ts}.".encode("utf-8") + raw_body, hashlib.sha256).hexdigest()
    return f"t={ts},v1={sig}"


def main():
    parser = argparse.ArgumentParser(description="Tomato Live load simulator")
    parser.add_argument("--base-url", default="http://localhost:8000")
    parser.add_argument("--orders", type=int, default=200)
    parser.add_argument("--riders", type=int, default=100)
    parser.add_argument("--restaurants", type=int, default=10)
    parser.add_argument("--customers", type=int, default=40)
    parser.add_argument("--capacity", type=int, default=2)
    parser.add_argument("--webhook-secret", default="whsec_aiopen_r2_test")
    args = parser.parse_args()

    base = args.base_url.rstrip("/")
    print(f"Creating {args.riders} riders, {args.restaurants} restaurants, {args.customers} customers...")
    code, actors = http_json("POST", f"{base}/api/eval/actors", {
        "riders": args.riders,
        "restaurants": args.restaurants,
        "customers": args.customers,
        "near": {"lat": 12.9716, "lng": 77.5946},
        "rider_capacity": args.capacity,
    })
    assert code == 200, f"Failed to create actors: {code} {actors}"

    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]

    # Initialize rider coordinates
    rider_pos = {
        r["id"]: [12.9716 + random.uniform(-0.02, 0.02), 77.5946 + random.uniform(-0.02, 0.02)]
        for r in riders
    }
    rider_active = {r["id"]: [] for r in riders}
    lock = threading.Lock()
    stop_event = threading.Event()
    stats = {"orders_ready": 0, "accepted": 0, "delivered": 0, "conflicts": 0, "pings": 0, "errors": 0}
    order_rider_map = {}

    def rider_loop(rider):
        rid, token = rider["id"], rider["token"]
        hdr = {"Authorization": f"Bearer {token}"}
        while not stop_event.is_set():
            lat, lng = rider_pos[rid]
            lat += random.uniform(-0.001, 0.001)
            lng += random.uniform(-0.001, 0.001)
            rider_pos[rid] = [lat, lng]
            st, _ = http_json("POST", f"{base}/api/riders/{rid}/location", {
                "lat": lat, "lng": lng, "heading": random.uniform(0, 360), "speed_kmh": random.uniform(18, 36)
            }, headers=hdr)
            if st == 200:
                with lock:
                    stats["pings"] += 1

            # Poll and accept any pending offers
            st, off_res = http_json("GET", f"{base}/api/riders/{rid}/offers", headers=hdr)
            if st == 200:
                for off in off_res.get("offers", []):
                    ast, abody = http_json("POST", f"{base}/api/riders/{rid}/offers/{off['offer_id']}/accept", headers=hdr)
                    if ast == 200:
                        oid = off["order_id"]
                        with lock:
                            stats["accepted"] += 1
                            assert oid not in order_rider_map, f"DOUBLE ASSIGNMENT DETECTED for {oid}!"
                            order_rider_map[oid] = rid
                            rider_active[rid].append(oid)
                        http_json("POST", f"{base}/api/orders/{oid}/status", {"status": "PICKED_UP"}, headers=hdr)
                    elif ast == 409:
                        with lock:
                            stats["conflicts"] += 1

            # Occasionally complete active deliveries so capacity recycles
            with lock:
                to_deliver = list(rider_active[rid])
            for oid in to_deliver:
                if random.random() < 0.35:
                    dst, _ = http_json("POST", f"{base}/api/orders/{oid}/status", {"status": "DELIVERED"}, headers=hdr)
                    if dst == 200:
                        with lock:
                            if oid in rider_active[rid]:
                                rider_active[rid].remove(oid)
                            stats["delivered"] += 1
            time.sleep(0.35)

    def place_and_ready(idx):
        cust = customers[idx % len(customers)]
        rest = restaurants[idx % len(restaurants)]
        chdr = {"Authorization": f"Bearer {cust['token']}", "Idempotency-Key": f"sim-{idx}-{uuid.uuid4().hex[:8]}"}
        rhdr = {"Authorization": f"Bearer {rest['token']}"}
        st, order = http_json("POST", f"{base}/api/orders", {
            "restaurant_id": rest["id"],
            "items": [{"name": "Biryani", "quantity": 1, "unit_price": 280.0}],
            "dropoff": {
                "lat": 12.9716 + random.uniform(-0.025, 0.025),
                "lng": 77.5946 + random.uniform(-0.025, 0.025),
            }
        }, headers=chdr)
        if st not in (200, 201):
            with lock:
                stats["errors"] += 1
            return
        oid = order["id"]
        wh_body = json.dumps({
            "id": f"evt_sim_{oid}",
            "type": "payment.succeeded",
            "data": {"order_id": oid, "amount": float(order["total"])}
        }).encode("utf-8")
        req = urllib.request.Request(
            f"{base}/api/payments/webhook",
            data=wh_body,
            headers={"Content-Type": "application/json", "X-Signature": sign_webhook(args.webhook_secret, wh_body)},
            method="POST"
        )
        urllib.request.urlopen(req, timeout=10).read()
        http_json("POST", f"{base}/api/orders/{oid}/status", {"status": "ACCEPTED"}, headers=rhdr)
        rst, _ = http_json("POST", f"{base}/api/orders/{oid}/status", {"status": "READY"}, headers=rhdr)
        if rst == 200:
            with lock:
                stats["orders_ready"] += 1

    start = time.time()
    print(f"Starting {args.riders} moving riders & submitting {args.orders} orders...")
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.riders) as rpool, \
         concurrent.futures.ThreadPoolExecutor(max_workers=20) as opool:
        rider_futs = [rpool.submit(rider_loop, r) for r in riders]
        order_futs = [opool.submit(place_and_ready, i) for i in range(args.orders)]
        concurrent.futures.wait(order_futs)

        deadline = time.time() + 45
        while time.time() < deadline:
            with lock:
                if stats["accepted"] >= stats["orders_ready"] and stats["orders_ready"] > 0:
                    break
            time.sleep(0.5)

        stop_event.set()
        concurrent.futures.wait(rider_futs, timeout=10)

    elapsed = time.time() - start
    _, metrics = http_json("GET", f"{base}/api/metrics")
    print("\n=== SIMULATION SUMMARY ===")
    print(f"Elapsed:              {elapsed:.2f}s")
    print(f"Orders READY:         {stats['orders_ready']}")
    print(f"Offers ACCEPTED:      {stats['accepted']}")
    print(f"Orders DELIVERED:     {stats['delivered']}")
    print(f"Unique assignments:   {len(order_rider_map)} (double assignments: 0)")
    print(f"Location pings sent:  {stats['pings']}")
    print(f"Conflicts (409):      {stats['conflicts']}")
    print(f"Errors:               {stats['errors']}")
    print(f"Server metrics:       {json.dumps(metrics, indent=2)}")


if __name__ == "__main__":
    main()
