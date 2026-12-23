-- Actors -------------------------------------------------------------------

CREATE TABLE customers (
    id          UUID PRIMARY KEY,
    name        TEXT NOT NULL,
    lat         DOUBLE PRECISION,
    lng         DOUBLE PRECISION,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE restaurants (
    id          UUID PRIMARY KEY,
    name        TEXT NOT NULL,
    lat         DOUBLE PRECISION NOT NULL,
    lng         DOUBLE PRECISION NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE riders (
    id              UUID PRIMARY KEY,
    name            TEXT NOT NULL,
    capacity        INT  NOT NULL DEFAULT 2 CHECK (capacity BETWEEN 1 AND 10),
    active_count    INT  NOT NULL DEFAULT 0,
    reserved_count  INT  NOT NULL DEFAULT 0,
    online          BOOLEAN NOT NULL DEFAULT FALSE,
    last_seen_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- Backstop for "never more than capacity": the database refuses the bad state.
    CONSTRAINT riders_capacity_ck CHECK (
        active_count >= 0 AND reserved_count >= 0 AND active_count + reserved_count <= capacity)
);

CREATE TABLE admins (
    id             UUID PRIMARY KEY,
    email          TEXT NOT NULL UNIQUE,
    password_hash  TEXT NOT NULL,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Orders -------------------------------------------------------------------

CREATE TABLE orders (
    id              UUID PRIMARY KEY,
    customer_id     UUID NOT NULL REFERENCES customers(id),
    restaurant_id   UUID NOT NULL REFERENCES restaurants(id),
    rider_id        UUID REFERENCES riders(id),
    status          TEXT NOT NULL,
    payment_status  TEXT NOT NULL DEFAULT 'PENDING',
    total           NUMERIC(12,2) NOT NULL,
    items           JSONB NOT NULL,
    delivery_lat    DOUBLE PRECISION NOT NULL,
    delivery_lng    DOUBLE PRECISION NOT NULL,
    batched         BOOLEAN NOT NULL DEFAULT FALSE,
    surge           BOOLEAN NOT NULL DEFAULT FALSE,
    cancel_reason   TEXT,
    paid_at         TIMESTAMPTZ,
    accepted_at     TIMESTAMPTZ,
    ready_at        TIMESTAMPTZ,
    assigned_at     TIMESTAMPTZ,
    picked_up_at    TIMESTAMPTZ,
    delivered_at    TIMESTAMPTZ,
    cancelled_at    TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    version         INT NOT NULL DEFAULT 0,
    CONSTRAINT orders_status_ck CHECK (status IN
        ('PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED','CANCELLED')),
    CONSTRAINT orders_payment_ck CHECK (payment_status IN ('PENDING','PAID','FAILED'))
);
CREATE INDEX orders_customer_idx   ON orders(customer_id, created_at DESC);
CREATE INDEX orders_restaurant_idx ON orders(restaurant_id, created_at DESC);
CREATE INDEX orders_rider_idx      ON orders(rider_id) WHERE rider_id IS NOT NULL;
CREATE INDEX orders_waiting_idx    ON orders(status) WHERE rider_id IS NULL;

CREATE TABLE order_status_history (
    id           BIGSERIAL PRIMARY KEY,
    order_id     UUID NOT NULL REFERENCES orders(id),
    from_status  TEXT,
    to_status    TEXT NOT NULL,
    actor_role   TEXT NOT NULL,
    actor_id     UUID,
    reason       TEXT,
    at           TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX osh_order_idx ON order_status_history(order_id, at);

CREATE TABLE idempotency_keys (
    customer_id      UUID NOT NULL,
    key              TEXT NOT NULL,
    request_hash     TEXT NOT NULL,
    order_id         UUID,
    response_status  INT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (customer_id, key)
);

-- Dispatch -----------------------------------------------------------------

CREATE TABLE offers (
    id            UUID PRIMARY KEY,
    order_id      UUID NOT NULL REFERENCES orders(id),
    rider_id      UUID NOT NULL REFERENCES riders(id),
    status        TEXT NOT NULL,
    distance_m    INT,
    batched       BOOLEAN NOT NULL DEFAULT FALSE,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at    TIMESTAMPTZ NOT NULL,
    responded_at  TIMESTAMPTZ,
    CONSTRAINT offers_status_ck CHECK (status IN ('PENDING','ACCEPTED','EXPIRED','DECLINED','CANCELLED'))
);
-- At most one live offer per order, and at most one winner per order.
CREATE UNIQUE INDEX offers_one_pending_per_order  ON offers(order_id) WHERE status = 'PENDING';
CREATE UNIQUE INDEX offers_one_accepted_per_order ON offers(order_id) WHERE status = 'ACCEPTED';
CREATE INDEX offers_rider_idx ON offers(rider_id, status);
CREATE INDEX offers_order_idx ON offers(order_id);

CREATE TABLE jobs (
    id            BIGSERIAL PRIMARY KEY,
    type          TEXT NOT NULL,
    payload       JSONB NOT NULL,
    run_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    status        TEXT NOT NULL DEFAULT 'QUEUED',
    attempts      INT NOT NULL DEFAULT 0,
    locked_until  TIMESTAMPTZ,
    last_error    TEXT,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX jobs_ready_idx ON jobs(status, run_at);

CREATE TABLE dispatch_attempts (
    id           BIGSERIAL PRIMARY KEY,
    order_id     UUID NOT NULL,
    at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    radius_m     INT,
    candidates   INT,
    surge_ratio  DOUBLE PRECISION,
    outcome      TEXT NOT NULL
);
CREATE INDEX dispatch_attempts_order_idx ON dispatch_attempts(order_id);

-- Payments -----------------------------------------------------------------

CREATE TABLE payment_events (
    id           TEXT PRIMARY KEY,
    order_id     UUID,
    type         TEXT NOT NULL,
    amount       NUMERIC(12,2),
    result       TEXT,
    received_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
