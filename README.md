# Tomato Live — Order Dispatch & Live Tracking Backend (Java 21 + Spring Boot)

High-concurrency food delivery dispatch, rider location ingestion, live SSE/WebSocket tracking, signed payment webhooks, and tool-grounded AI support built with **Java 21** and **Spring Boot 3.2.5**.

- **OpenAPI / Swagger UI**: `GET /docs` (JSON spec at `GET /openapi.json`)
- **Health / Metrics**: `GET /health`, `GET /ready`, `GET /api/metrics`

## Architecture

```
                         ┌──────────────────────────────┐
  Customer / Restaurant  │      Spring Boot REST API    │  Payment Provider
  Rider / Eval Client ──►│  JWT Auth · RBAC · RateLimit │◄── HMAC-SHA256 Webhook
                         └───────┬──────┬───────┬───────┘
                                 │      │       │
          enqueue on READY       │      │       │ location pings (every 5s)
          (never in HTTP thread) │      │       ▼
                                 ▼      │  ┌─────────────────────────────┐
                   ┌──────────────────┐ │  │ InMemoryGeoGridLocationStore│
                   │  DispatchQueue   │ │  │  O(1) ~2.2km cell index     │
                   │ (Priority Queue) │ │  │  60s offline cutoff         │
                   └────────┬─────────┘ │  │  Write-behind batch DB flush│
                            ▼           │  └──────────────┬──────────────┘
                   ┌──────────────────┐ │                 │
                   │  DispatchWorker  │ │                 │ recalculated ETA
                   │  4 worker threads│ │                 ▼
                   │  Batching + Surge│ │  ┌─────────────────────────────┐
                   │  30s Timeout     │ │  │        RealtimeHub          │
                   └────────┬─────────┘ │  │ SSE: GET /api/orders/:id/track
                            ▼           ▼  │ WS:  /ws/orders/:id/track   │
                   ┌──────────────────────┐└─────────────────────────────┘
                   │ Relational DB        │
                   │ H2 (PG mode) / PG    │
                   │ Atomic locks & UKs   │
                   └──────────────────────┘
```

### Core & Bonus Features

| Requirement | Implementation |
|---|---|
| **M1 Auth & Roles** | Stateless HS256 JWT (`customer`, `restaurant`, `rider`, `admin`), BCrypt password hashing, ownership checks, Jakarta validation, single consistent error format `{"error": {"code", "message", "details"}}`. |
| **M2 State Machine & Idempotency** | Legal transitions `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED` + role-aware cancellation rules. Idempotent `POST /api/orders` enforced by `UNIQUE(customer_id, idempotency_key)` + SHA-256 payload hash (`409` on key reuse with different payload). |
| **M3 Rider Locations** | `LocationStore` interface backed by an O(1) spatial hash-grid (~2.2 km cells) with a write-behind batch flush to the DB every 1s. Riders silent >60s are filtered out on reads immediately and evicted by a periodic sweep. |
| **M4 Async Dispatch** | Decoupled priority `DispatchQueue` + multi-threaded `DispatchWorker` pool. Nearest-available selection with expanding radius, 30s offer timeout + automatic escalation, atomic acceptance with zero double assignment and strict capacity enforcement. |
| **M5 Live Tracking & ETA** | SSE (`GET /api/orders/:id/track`) and WebSocket (`WS /ws/orders/:id/track`) broadcasting `snapshot`, `status`, `payment`, `rider_assigned`, and `location` events with road-adjusted, phase-aware ETA updates. |
| **M6 Payment Webhooks** | Raw-body `HMAC-SHA256` verification (`X-Signature: t=<unix>,v1=<hex>`), constant-time digest compare, 5-minute replay window, event-ID idempotency via `UNIQUE(event_id)`, amount check, and payment gate before `PLACED → ACCEPTED`. |
| **M7 AI Support** | `POST /api/support/ask` answers strictly via 4 real tool calls (`get_order_status`, `get_rider_location_and_eta`, `get_dispatch_history`, `classify_delay_reason`). Never invents a status for unknown orders. Includes `GET /api/ops/delays` for admin ops triage. |
| **Bonus: Route Batching** | Riders with spare capacity (`active_order_count < capacity`) carrying an order on a matching corridor (pickup ≤ 1.0 km, dropoff ≤ 1.5 km) get a dispatch score bonus and automatic `batch_id` linking. |
| **Bonus: Surge-Aware Dispatch** | Real-time zone demand/supply ratio produces a `surge_multiplier` (`1.0`–`2.0`) that prioritizes waiting orders in busy zones. |
| **Bonus: Rate Limiting** | Sliding-window per-token/IP rate limiter with `X-RateLimit-*` headers and `429 RATE_LIMIT_EXCEEDED` JSON responses. |

## API Contract

### Core Endpoints
- `POST /api/auth/register` — Register (`customer`, `restaurant`, `rider`, `admin`)
- `POST /api/auth/login` — Login and get JWT
- `GET /api/auth/me` — Current actor info
- `POST /api/orders` — Create order (requires `Idempotency-Key` header)
- `GET /api/orders` — List visible orders
- `GET /api/orders/{id}` — Get order JSON (always includes `id`, `status`, `total`, `eta_seconds`, `events`, etc.)
- `POST /api/orders/{id}/status` — Transition status (`ACCEPTED`, `READY`, `PICKED_UP`, `DELIVERED`, `CANCELLED`)
- `GET /api/orders/{id}/track` — Live SSE tracking (`Authorization: Bearer <jwt>` or `?token=<jwt>`)
- `WS /ws/orders/{id}/track?token=<jwt>` — Live WebSocket tracking
- `POST /api/riders/{id}/location` — Rider GPS ping (`lat`, `lng`, `heading`, `speed_kmh`)
- `GET /api/riders/{id}/offers` — Pending non-expired offers (`{"offers": [{"offer_id", "order_id", ...}]}`)
- `POST /api/riders/{id}/offers/{offerId}/accept` — Atomically accept offer
- `POST /api/riders/{id}/offers/{offerId}/reject` — Reject offer and immediately escalate to next rider
- `POST /api/payments/webhook` — Signed payment webhook (`X-Signature: t=<unix>,v1=<hex>`)
- `POST /api/support/ask` — Tool-grounded AI support answer
- `GET /api/ops/delays` — Active order delay classifications (admin only)

### Evaluation Test Hooks
- `POST /api/eval/actors` (enabled via `ENABLE_EVAL_HOOKS=true`)
  ```json
  { "riders": 5, "restaurants": 2, "customers": 2, "near": {"lat": 12.9716, "lng": 77.5946}, "rider_capacity": 2 }
  ```
  Returns:
  ```json
  {
    "riders": [{"id": "...", "token": "...", "capacity": 2}],
    "restaurants": [{"id": "...", "token": "..."}],
    "customers": [{"id": "...", "token": "..."}]
  }
  ```
- Webhook secret on deployment: `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test`.

## Walkthrough Q&A

### 1. How do you prevent double assignment and capacity overflow?
1. **Single active offer per order**: `dispatch_offers.active_order_key` has a portable `UNIQUE` constraint (set to `order_id` while `PENDING`, cleared to `NULL` once resolved). Parallel workers racing to offer the same order cannot create two active offers.
2. **Deadlock-free canonical lock order**: `OfferService.acceptOffer` locks the `Order` row (`PESSIMISTIC_WRITE`) before inspecting/updating the offer and rider.
3. **Atomic conditional SQL updates inside one `@Transactional` boundary**:
   - Capacity guard: `UPDATE riders SET active_order_count = active_order_count + 1 WHERE id = :riderId AND active_order_count < capacity`
   - Single-assignment guard: `UPDATE orders SET rider_id = :riderId, dispatch_status = 'ASSIGNED' WHERE id = :orderId AND status = 'READY' AND rider_id IS NULL`
   - If either returns `0` rows, the entire transaction rolls back cleanly and returns `409 Conflict`.
4. **Post-commit events**: Realtime SSE/WebSocket notifications fire strictly in `afterCommit()`.

### 2. What happens when a rider accepts after the 30-second timeout?
- A background sweeper marks expired `PENDING` offers as `EXPIRED`, clears `active_order_key`, and re-enqueues the order into `DispatchQueue` so it immediately moves to the next nearest rider.
- Even if a late accept request races *ahead* of the sweeper, `acceptOffer` explicitly checks `offer.getExpiresAt().isAfter(now)` inside the lock. If expired, it flips the offer to `EXPIRED`, re-enqueues escalation, and rejects the rider with `409 OFFER_EXPIRED`.

### 3. How do high-frequency location writes scale?
- Incoming pings hit `InMemoryGeoGridLocationStore` (O(1) spatial hash-grid update in ~2.2 km cells — no database write on the hot HTTP path).
- Latest positions and history rows are buffered in memory and **batch-flushed to the DB every 1 second** (write-behind buffer), cutting DB write amplification dramatically.
- Every read filters `last_seen_at >= now - 60s`, and a periodic sweeper evicts stale riders from memory and marks them offline in the DB.
- The `LocationStore` interface is designed for a drop-in swap to **Redis GEO** (`GEOADD`/`GEOSEARCH`) + sorted set `ZADD riders:last_seen` when scaling horizontally across multiple stateless API replicas.

## Running Locally

### Maven (Java 21)
```bash
mvn spring-boot:run
```
API starts at `http://localhost:8000` with Swagger UI at `http://localhost:8000/docs`.

### Tests
```bash
mvn test
```

### Load Simulator (200 orders, 100 moving riders)
```bash
python scripts/simulate.py --base-url http://localhost:8000 --orders 200 --riders 100
```

### Docker Compose (API + PostGIS + Redis)
```bash
docker compose up --build
```
