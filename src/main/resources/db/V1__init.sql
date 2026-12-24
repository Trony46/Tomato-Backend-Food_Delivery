-- Tomato Live PostgreSQL Schema (Idempotent)
-- Designed so illegal states (double assignment, over-capacity, duplicate webhooks)
-- are IMPOSSIBLE at the database level even if application code has a bug.

CREATE TABLE IF NOT EXISTS users (
    id            UUID PRIMARY KEY,
    email         TEXT UNIQUE NOT NULL,
    password_hash TEXT NOT NULL,
    name          TEXT NOT NULL,
    role          TEXT NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS restaurants (
    id         UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    name       TEXT NOT NULL,
    lat        DOUBLE PRECISION NOT NULL,
    lng        DOUBLE PRECISION NOT NULL,
    is_open    BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS riders (
    id               UUID PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
    name             TEXT NOT NULL,
    capacity         INT NOT NULL DEFAULT 2 CHECK (capacity >= 1 AND capacity <= 5),
    active_load      INT NOT NULL DEFAULT 0,
    reserved_load    INT NOT NULL DEFAULT 0,
    is_online        BOOLEAN NOT NULL DEFAULT FALSE,
    last_lat         DOUBLE PRECISION,
    last_lng         DOUBLE PRECISION,
    last_seen_at     TIMESTAMPTZ,
    avg_speed_mps    DOUBLE PRECISION NOT NULL DEFAULT 6.94, -- ~25 km/h fallback
    recent_rejects   INT NOT NULL DEFAULT 0,
    last_assigned_at TIMESTAMPTZ,
    version          INT NOT NULL DEFAULT 1,
    CONSTRAINT chk_rider_capacity
        CHECK (active_load >= 0 AND reserved_load >= 0 AND active_load + reserved_load <= capacity)
);

CREATE TABLE IF NOT EXISTS orders (
    id                UUID PRIMARY KEY,
    customer_id       UUID NOT NULL REFERENCES users(id),
    restaurant_id     UUID NOT NULL REFERENCES restaurants(id),
    rider_id          UUID REFERENCES riders(id),
    status            TEXT NOT NULL CHECK (status IN ('PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED','CANCELLED')),
    payment_status    TEXT NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN ('PENDING','PAID','FAILED','REFUNDED')),
    items_json        JSONB NOT NULL DEFAULT '[]'::jsonb,
    subtotal          NUMERIC(12,2) NOT NULL CHECK (subtotal >= 0),
    delivery_fee      NUMERIC(12,2) NOT NULL DEFAULT 0 CHECK (delivery_fee >= 0),
    surge_multiplier  NUMERIC(4,2) NOT NULL DEFAULT 1.00,
    total             NUMERIC(12,2) NOT NULL CHECK (total >= 0),
    pickup_lat        DOUBLE PRECISION NOT NULL,
    pickup_lng        DOUBLE PRECISION NOT NULL,
    dropoff_lat       DOUBLE PRECISION NOT NULL,
    dropoff_lng       DOUBLE PRECISION NOT NULL,
    batch_id          UUID,
    route_sequence    INT,
    dispatch_attempts INT NOT NULL DEFAULT 0,
    cancel_reason     TEXT,
    eta_seconds       INT,
    distance_m        INT,
    paid_at           TIMESTAMPTZ,
    accepted_at       TIMESTAMPTZ,
    ready_at          TIMESTAMPTZ,
    assigned_at       TIMESTAMPTZ,
    picked_up_at      TIMESTAMPTZ,
    delivered_at      TIMESTAMPTZ,
    cancelled_at      TIMESTAMPTZ,
    version           INT NOT NULL DEFAULT 1,
    created_at        TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_orders_customer ON orders(customer_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_orders_restaurant ON orders(restaurant_id, status);
CREATE INDEX IF NOT EXISTS idx_orders_rider_active ON orders(rider_id, status) WHERE status IN ('READY','PICKED_UP');
CREATE INDEX IF NOT EXISTS idx_orders_status ON orders(status, created_at DESC);

-- Idempotent POST /api/orders (scoped per user)
CREATE TABLE IF NOT EXISTS idempotency_keys (
    user_id       UUID NOT NULL,
    idem_key      TEXT NOT NULL,
    request_hash  TEXT NOT NULL,
    status_code   INT NOT NULL,
    response_body JSONB NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (user_id, idem_key)
);

-- Idempotent Payment Webhooks
CREATE TABLE IF NOT EXISTS payment_events (
    event_id     TEXT PRIMARY KEY,
    order_id     UUID NOT NULL REFERENCES orders(id),
    event_type   TEXT NOT NULL,
    amount       NUMERIC(12,2),
    raw_payload  JSONB NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Dispatch Offers (Core concurrency table)
CREATE TABLE IF NOT EXISTS dispatch_offers (
    id            UUID PRIMARY KEY,
    order_id      UUID NOT NULL REFERENCES orders(id),
    rider_id      UUID NOT NULL REFERENCES riders(id),
    status        TEXT NOT NULL CHECK (status IN ('PENDING','ACCEPTED','REJECTED','EXPIRED','SUPERSEDED')),
    distance_m    INT NOT NULL,
    score         DOUBLE PRECISION NOT NULL DEFAULT 0,
    attempt_no    INT NOT NULL DEFAULT 1,
    radius_m      INT NOT NULL,
    batch_with    UUID REFERENCES orders(id),
    expires_at    TIMESTAMPTZ NOT NULL, -- Always set via Postgres NOW() + interval
    responded_at  TIMESTAMPTZ,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- HARD INVARIANT 1: At most ONE pending offer per order at any moment
CREATE UNIQUE INDEX IF NOT EXISTS uq_one_pending_offer_per_order
    ON dispatch_offers(order_id) WHERE status = 'PENDING';

-- HARD INVARIANT 2: At most ONE accepted offer per order EVER (zero double assignment!)
CREATE UNIQUE INDEX IF NOT EXISTS uq_one_accepted_offer_per_order
    ON dispatch_offers(order_id) WHERE status = 'ACCEPTED';

CREATE INDEX IF NOT EXISTS idx_offers_rider_pending
    ON dispatch_offers(rider_id, expires_at) WHERE status = 'PENDING';
CREATE INDEX IF NOT EXISTS idx_offers_order_history
    ON dispatch_offers(order_id, created_at DESC);

-- Transactional Outbox / Async Dispatch Queue (never dispatch inside HTTP request!)
CREATE TABLE IF NOT EXISTS dispatch_jobs (
    id           BIGSERIAL PRIMARY KEY,
    order_id     UUID NOT NULL REFERENCES orders(id),
    job_type     TEXT NOT NULL CHECK (job_type IN ('DISPATCH_ORDER','CHECK_OFFER_TIMEOUT')),
    offer_id     UUID,
    status       TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','PROCESSING','DONE','FAILED')),
    run_after    TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    locked_until TIMESTAMPTZ,
    attempts     INT NOT NULL DEFAULT 0,
    worker_id    TEXT,
    last_error   TEXT,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_dispatch_jobs_due
    ON dispatch_jobs(run_after) WHERE status = 'PENDING';
CREATE INDEX IF NOT EXISTS idx_dispatch_jobs_order
    ON dispatch_jobs(order_id, status);

-- Optional Audit Log of Status Transitions (helps AI Support explain delays accurately)
CREATE TABLE IF NOT EXISTS order_events (
    id         BIGSERIAL PRIMARY KEY,
    order_id   UUID NOT NULL REFERENCES orders(id),
    event_type TEXT NOT NULL,
    actor_id   UUID,
    actor_role TEXT,
    detail     JSONB NOT NULL DEFAULT '{}'::jsonb,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_order_events_order ON order_events(order_id, created_at DESC);
