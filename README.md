# Tomato Live — Order Dispatch & Real-Time Tracking Backend

> **India AI Open · Round 2 · Software Engineer (Backend) · Build**  
> Stack: **Java 17 / Spring Boot 3.4 · PostgreSQL 16 (Neon) · Redis 7 (Upstash TLS) · SSE · Google Gemini Tool Calling**

Tomato Live is a concurrency-safe food-delivery dispatch and live-tracking backend engineered for 50,000+ orders/day with **zero double assignments**, **strict rider capacity enforcement**, **idempotent orders & signed payment webhooks**, **high-frequency Redis GEO location ingestion**, **real-time SSE tracking with dynamic ETA**, and **grounded AI support via tool calls**.

---

## Architecture

```mermaid
flowchart LR
    C["Customer / Simulator"] --> API["Spring Boot API\n(JWT + Lua Rate Limit)"]
    R["Restaurant"] --> API
    D["Rider (ping / 5s)"] --> API
    P["Payment Webhook\n(Raw HMAC-SHA256)"] --> API

    API -->|"TX: Order + Outbox"| PG[("PostgreSQL 16\nSource of Truth")]
    API -->|"Pipeline: GEO + HB + TTL"| RD[("Redis 7\nGEO / Lua / PubSub")]
    API <-->|"SSE (order:track:id)"| C

    W["Async Dispatch Worker\n(FOR UPDATE SKIP LOCKED)"] <--> PG
    W <--> RD
    AI["Gemini Support Agent\n(Auth-Scoped Tools)"] --> PG & RD
```

### Why This Design Scales & Stays Rock-Solid
1. **Never dispatches inside HTTP:** `ACCEPTED → READY` writes a `DISPATCH_ORDER` row to `dispatch_jobs` in the **same PostgreSQL transaction**. Async background workers claim jobs using `FOR UPDATE SKIP LOCKED`.
2. **Double-Assignment Is Physically Impossible:**
   - Worker claim: `FOR UPDATE SKIP LOCKED`
   - Consistent global lock order across all transactions: `orders → riders → dispatch_offers`
   - Conditional SQL updates (`WHERE rider_id IS NULL AND status = 'READY'`)
   - **Hard DB invariants:**
     - `UNIQUE INDEX uq_one_pending_offer_per_order ON dispatch_offers(order_id) WHERE status = 'PENDING'`
     - `UNIQUE INDEX uq_one_accepted_offer_per_order ON dispatch_offers(order_id) WHERE status = 'ACCEPTED'`
     - `CHECK (active_load >= 0 AND reserved_load >= 0 AND active_load + reserved_load <= capacity)`
3. **Late Accept After 30s Timeout:**
   - `expires_at` is computed exclusively with PostgreSQL `NOW() + INTERVAL '30 seconds'` (immune to app clock skew).
   - Accepting an expired offer **commits** `status = 'EXPIRED'` and releases `reserved_load` *before* returning `409 OFFER_EXPIRED`, then re-enqueues dispatch for the next nearest rider.
4. **High-Frequency Location Scaling:**
   - **Hot path:** single pipelined Redis write (`GEOADD` + `HSET` + `ZADD heartbeat` + `SET EX 60`).
   - **Cold path:** throttled Postgres snapshot update (every 15s or >30m movement).
   - **60s offline detection:** atomic Lua script (`lua/evict_stale_riders.lua`) re-checks `ZSCORE` before `ZREM` so a racing ping is never evicted, plus query-time `MGET` TTL checks.
5. **Idle-Aware Smart Worker:** `ActivityTracker` runs aggressive polling (250ms dispatch, 5s reaper) during active traffic and goes completely silent when idle (letting serverless Postgres scale to zero and keeping Redis idle usage at 0).

---

## Core & Bonus Features

- **M1 Auth & RBAC:** JWT (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), Bean Validation, single error envelope `{ "error": { "code", "message", "details", "timestamp" } }`, Swagger UI at **`/docs`**.
- **M2 State Machine & Idempotency:** `PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED` + legal cancellations. Atomic `(user_id, Idempotency-Key)` with SHA-256 request hash check.
- **M3 Rider Locations:** Redis GEO + heartbeat ZSET + 60s TTL + atomic Lua eviction.
- **M4 Async Dispatch:** Outbox worker, radius expansion (`3/5/8 → 6 → 10 → 15 km`), 30s offer window, timeout cascade to next rider, capacity enforcement.
- **M5 Live Tracking & ETA:** SSE `GET /api/orders/:id/track` with `X-Accel-Buffering: no`, instant snapshot, 15s keep-alive, Redis Pub/Sub cross-instance fanout, Haversine × 1.3 road factor + EMA speed ETA.
- **M6 Signed Payment Webhook:** Raw-body `HMAC-SHA256`, `MessageDigest.isEqual`, ±300s replay window, `payment_events.event_id` PK deduplication, `409 PAYMENT_REQUIRED` gate before `ACCEPTED`.
- **M7 Grounded AI Support:** `POST /api/support/ask` via Gemini function calling with auth-scoped Java read tools, delay classifier (`GET /api/ops/delays`), status anti-hallucination guard, and deterministic grounded fallback on 429/quota exhaustion.
- **Bonus 1 — Route Batching:** Pairs 2 orders onto 1 rider (`capacity >= 2`) when pickup gap ≤ 1km, dropoff gap ≤ 2km, detour ≤ 1.5km, and ETA delta ≤ 5min.
- **Bonus 2 — Surge-Aware Assignment:** Live demand/supply ratio (`GET /api/ops/surge`) adjusts initial dispatch radius, candidate load penalty, and delivery fee multiplier.
- **Bonus 3 — Sliding-Window Rate Limiting:** Atomic Redis Lua script (`lua/rate_limit.lua`) keyed by `user_id`/`rider_id` (exempting `/api/eval/**`, `/api/payments/webhook`, `/health`, `/docs`, SSE).

---

## Key API Endpoints

| Method | Path | Description |
| :--- | :--- | :--- |
| `GET` | `/docs` | OpenAPI / Swagger UI |
| `GET` | `/health` / `/ready` | Liveness & DB/Redis readiness probes |
| `POST` | `/api/auth/register`, `/api/auth/login` | Account creation & JWT login |
| `POST` | `/api/eval/actors` | Eval hook (gated by `ENABLE_EVAL_HOOKS=true`) |
| `POST` | `/api/orders` | Create order (requires `Idempotency-Key` header) |
| `GET` | `/api/orders/:id` | Get order (`id`, `status`, `total`, `payment_status`, `eta_seconds`, `rider_location`) |
| `POST` | `/api/orders/:id/status` | State machine transition (`READY` enqueues async dispatch) |
| `POST` | `/api/payments/webhook` | Raw-body HMAC webhook (`X-Signature: t=...,v1=...`) |
| `POST` | `/api/riders/:id/location` | Rider GPS ping (every 5s) |
| `GET` | `/api/riders/:id/offers` | Active unexpired pending offers for rider |
| `POST` | `/api/riders/:id/offers/:offerId/accept` | Atomic accept within 30s window |
| `POST` | `/api/riders/:id/offers/:offerId/reject` | Reject & immediately re-dispatch |
| `GET` | `/api/orders/:id/track` | Real-time SSE tracking stream (`Bearer` header or `?token=`) |
| `POST` | `/api/support/ask` | Grounded AI order support & delay reason classification |
| `GET` | `/api/ops/surge`, `/api/ops/delays`, `/api/ops/metrics` | Live surge, delay triage, and concurrency invariants |

---

## Local Setup & Environment Variables

Copy `.env.example` to `.env` (never commit real secrets!), set your Postgres/Redis/Gemini variables, and run:

```bash
# Run unit tests
mvn test

# Build & run locally
mvn spring-boot:run

# Run G1 race tests + G2 simulator (200 orders, 100 moving riders)
python scripts/simulator.py --base-url http://localhost:8080 --mode all --orders 200 --riders 100
```

Required production environment variables on Render:
- `DATABASE_URL` (Neon pooled JDBC URL with `&prepareThreshold=0`)
- `REDIS_HOST`, `REDIS_PORT=6379`, `REDIS_PASSWORD`, `REDIS_SSL_ENABLED=true`
- `ENABLE_EVAL_HOOKS=true`
- `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test`
- `JWT_SECRET` (32+ random characters)
- `GEMINI_API_KEY` (Google AI Studio)

---

## Verification Results

*(Updated after running `scripts/simulator.py` against the live Render deployment.)*

- Unit tests (`mvn test`): pending live check
- G1 race suite (`--mode tests`): pending live check
- G2 load test (`--mode load --orders 300 --riders 100`): pending live check
