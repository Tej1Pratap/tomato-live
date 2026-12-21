#!/usr/bin/env python3
"""
End-to-end manual verification script for a local or deployed Tomato Live instance.
Tests every required contract, security guard, live SSE stream, and AI support endpoint.

Usage:
  python scripts/manual_check.py --base-url http://localhost:8000
  python scripts/manual_check.py --base-url https://your-app.onrender.com
"""
import argparse
import hashlib
import hmac
import json
import sys
import time
import urllib.error
import urllib.request
import uuid


def req_json(method: str, url: str, payload=None, headers=None, timeout=20):
    hdrs = {"Content-Type": "application/json"}
    if headers:
        hdrs.update(headers)
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, dict(resp.headers), json.loads(raw) if raw else {}
    except urllib.error.HTTPError as err:
        raw = err.read().decode("utf-8")
        try:
            return err.code, dict(err.headers), json.loads(raw)
        except Exception:
            return err.code, dict(err.headers), {"raw": raw}


def sign(secret: str, raw_body: bytes, ts: int | None = None) -> str:
    t = str(int(time.time()) if ts is None else ts)
    sig = hmac.new(secret.encode("utf-8"), f"{t}.".encode("utf-8") + raw_body, hashlib.sha256).hexdigest()
    return f"t={t},v1={sig}"


def check(name: str, condition: bool, detail=""):
    status = "PASS" if condition else "FAIL"
    print(f"[{status}] {name}" + (f" — {detail}" if detail else ""))
    if not condition:
        sys.exit(1)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default="http://localhost:8000")
    parser.add_argument("--webhook-secret", default="whsec_aiopen_r2_test")
    args = parser.parse_args()
    base = args.base_url.rstrip("/")

    print(f"\nVerifying Tomato Live at: {base}\n")

    # 1. Health & OpenAPI docs
    st, _, body = req_json("GET", f"{base}/health")
    check("GET /health", st == 200 and body.get("status") == "ok", f"HTTP {st}")

    st, _, body = req_json("GET", f"{base}/openapi.json")
    check("GET /openapi.json", st == 200 and "paths" in body, f"{len(body.get('paths', {}))} paths")

    # 2. Auth enforcement
    st, _, body = req_json("GET", f"{base}/api/orders/ord_fake")
    check("Unauthenticated rejected (401 + error envelope)", st == 401 and "error" in body, f"HTTP {st}")

    # 3. Eval actors hook
    st, hdrs, actors = req_json("POST", f"{base}/api/eval/actors", {
        "riders": 2,
        "restaurants": 1,
        "customers": 1,
        "near": {"lat": 12.9716, "lng": 77.5946},
        "rider_capacity": 2,
    })
    check("POST /api/eval/actors", st == 200 and len(actors.get("riders", [])) == 2,
          f"HTTP {st}, X-RateLimit-Limit={hdrs.get('X-RateLimit-Limit')}")

    r1, r2 = actors["riders"][0], actors["riders"][1]
    rest = actors["restaurants"][0]
    cust = actors["customers"][0]
    cust_hdr = {"Authorization": f"Bearer {cust['token']}"}
    rest_hdr = {"Authorization": f"Bearer {rest['token']}"}
    r1_hdr = {"Authorization": f"Bearer {r1['token']}"}
    r2_hdr = {"Authorization": f"Bearer {r2['token']}"}

    # 4. Position r1 closer than r2
    st, _, _ = req_json("POST", f"{base}/api/riders/{r1['id']}/location",
                        {"lat": 12.9717, "lng": 77.5947, "speed_kmh": 28}, headers=r1_hdr)
    check("POST /api/riders/:id/location (r1 near)", st == 200)
    st, _, _ = req_json("POST", f"{base}/api/riders/{r2['id']}/location",
                        {"lat": 12.9900, "lng": 77.6100, "speed_kmh": 28}, headers=r2_hdr)
    check("POST /api/riders/:id/location (r2 far)", st == 200)

    # 5. Idempotent order creation
    idem_key = f"check-{uuid.uuid4().hex[:10]}"
    order_payload = {
        "restaurant_id": rest["id"],
        "items": [{"name": "Margherita Pizza", "quantity": 1, "unit_price": 320.0}],
        "dropoff": {"lat": 12.9850, "lng": 77.6080},
    }
    st, _, order = req_json("POST", f"{base}/api/orders", order_payload,
                             headers={**cust_hdr, "Idempotency-Key": idem_key})
    check("POST /api/orders created", st == 201 and order.get("status") == "PLACED" and order.get("total") == 320.0,
          f"id={order.get('id')}, total={order.get('total')}")
    oid = order["id"]

    st, hdrs, replay = req_json("POST", f"{base}/api/orders", order_payload,
                                headers={**cust_hdr, "Idempotency-Key": idem_key})
    check("Idempotency replay returns same order", st == 200 and replay.get("id") == oid, f"HTTP {st}")

    # 6. Payment gate + forged/stale webhook rejection + valid webhook
    st, _, err = req_json("POST", f"{base}/api/orders/{oid}/status", {"status": "ACCEPTED"}, headers=rest_hdr)
    check("Accept blocked before payment (409)", st == 409 and err["error"]["code"] == "PAYMENT_REQUIRED", f"HTTP {st}")

    raw_wh = json.dumps({
        "id": f"evt_check_{oid}",
        "type": "payment.succeeded",
        "data": {"order_id": oid, "amount": 320.0},
    }).encode("utf-8")

    # Forged signature
    forged_req = urllib.request.Request(
        f"{base}/api/payments/webhook", data=raw_wh,
        headers={"Content-Type": "application/json", "X-Signature": f"t={int(time.time())},v1=deadbeef"},
        method="POST",
    )
    try:
        urllib.request.urlopen(forged_req, timeout=10)
        check("Forged webhook rejected (401)", False)
    except urllib.error.HTTPError as e:
        check("Forged webhook rejected (401)", e.code == 401, f"HTTP {e.code}")

    # Stale timestamp replay
    stale_req = urllib.request.Request(
        f"{base}/api/payments/webhook", data=raw_wh,
        headers={"Content-Type": "application/json", "X-Signature": sign(args.webhook_secret, raw_wh, int(time.time()) - 600)},
        method="POST",
    )
    try:
        urllib.request.urlopen(stale_req, timeout=10)
        check("Stale webhook replay rejected (401)", False)
    except urllib.error.HTTPError as e:
        check("Stale webhook replay rejected (401)", e.code == 401, f"HTTP {e.code}")

    # Valid webhook
    valid_req = urllib.request.Request(
        f"{base}/api/payments/webhook", data=raw_wh,
        headers={"Content-Type": "application/json", "X-Signature": sign(args.webhook_secret, raw_wh)},
        method="POST",
    )
    with urllib.request.urlopen(valid_req, timeout=10) as resp:
        wh_body = json.loads(resp.read().decode("utf-8"))
        check("Valid signed webhook processed", resp.status == 200 and wh_body.get("payment_status") == "SUCCEEDED")

    # Duplicate webhook event ID
    dup_req = urllib.request.Request(
        f"{base}/api/payments/webhook", data=raw_wh,
        headers={"Content-Type": "application/json", "X-Signature": sign(args.webhook_secret, raw_wh)},
        method="POST",
    )
    with urllib.request.urlopen(dup_req, timeout=10) as resp:
        dup_body = json.loads(resp.read().decode("utf-8"))
        check("Duplicate webhook ignored idempotently", resp.status == 200 and dup_body.get("duplicate") is True)

    # 7. State machine -> ACCEPTED -> READY -> async offer to nearest rider (r1)
    st, _, _ = req_json("POST", f"{base}/api/orders/{oid}/status", {"status": "ACCEPTED"}, headers=rest_hdr)
    check("PLACED -> ACCEPTED", st == 200)

    st, _, _ = req_json("POST", f"{base}/api/orders/{oid}/status", {"status": "READY"}, headers=rest_hdr)
    check("ACCEPTED -> READY (enqueues dispatch)", st == 200)

    offer = None
    deadline = time.time() + 10
    while time.time() < deadline:
        st, _, res = req_json("GET", f"{base}/api/riders/{r1['id']}/offers", headers=r1_hdr)
        if st == 200 and res.get("offers"):
            offer = res["offers"][0]
            break
        time.sleep(0.25)
    check("Nearest rider (r1) received offer", offer is not None and offer["order_id"] == oid,
          f"offer_id={offer['offer_id'] if offer else 'none'}")

    st, _, acc = req_json("POST", f"{base}/api/riders/{r1['id']}/offers/{offer['offer_id']}/accept", headers=r1_hdr)
    check("Offer accepted atomically", st == 200 and acc.get("order_id") == oid)

    # Duplicate accept blocked
    st, _, err = req_json("POST", f"{base}/api/riders/{r1['id']}/offers/{offer['offer_id']}/accept", headers=r1_hdr)
    check("Double accept rejected (409)", st == 409, f"code={err.get('error', {}).get('code')}")

    # 8. Live tracking SSE snapshot check
    sse_req = urllib.request.Request(
        f"{base}/api/orders/{oid}/track",
        headers={"Authorization": f"Bearer {cust['token']}", "Accept": "text/event-stream"},
    )
    with urllib.request.urlopen(sse_req, timeout=10) as resp:
        chunk = resp.read(512).decode("utf-8", errors="ignore")
        check("GET /api/orders/:id/track streams SSE snapshot", "event:snapshot" in chunk or "event: snapshot" in chunk,
              f"bytes={len(chunk)}")

    # 9. ETA decreases as rider moves closer
    st, _, _ = req_json("POST", f"{base}/api/orders/{oid}/status", {"status": "PICKED_UP"}, headers=r1_hdr)
    check("READY -> PICKED_UP", st == 200)
    _, _, before = req_json("GET", f"{base}/api/orders/{oid}", headers=cust_hdr)
    req_json("POST", f"{base}/api/riders/{r1['id']}/location",
             {"lat": 12.9840, "lng": 77.6070, "speed_kmh": 28}, headers=r1_hdr)
    _, _, after = req_json("GET", f"{base}/api/orders/{oid}", headers=cust_hdr)
    check("ETA decreases as rider approaches dropoff",
          after["eta_seconds"] < before["eta_seconds"],
          f"{before['eta_seconds']}s -> {after['eta_seconds']}s")

    # 10. AI Support grounded answer
    st, _, sup = req_json("POST", f"{base}/api/support/ask",
                          {"order_id": oid, "question": "Where is my order and why is it late?"},
                          headers=cust_hdr)
    check("POST /api/support/ask grounded response",
          st == 200 and sup.get("status") == "PICKED_UP" and sup.get("grounded") is True and len(sup.get("tool_calls", [])) == 4,
          f"category={sup.get('delay_classification', {}).get('category')}")

    # Complete delivery
    st, _, _ = req_json("POST", f"{base}/api/orders/{oid}/status", {"status": "DELIVERED"}, headers=r1_hdr)
    check("PICKED_UP -> DELIVERED", st == 200)

    print("\nALL MANUAL CHECKS PASSED!\n")
    print(f"Swagger UI: {base}/docs")
    print(f"Metrics:    {base}/api/metrics")


if __name__ == "__main__":
    main()
