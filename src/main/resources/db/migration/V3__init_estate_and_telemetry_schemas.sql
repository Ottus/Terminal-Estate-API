-- V3: Estate master, time-bounded TID assignments (GiST exclusion), live terminal state, and partitioned telemetry

CREATE EXTENSION IF NOT EXISTS btree_gist;

CREATE TABLE estate.merchants
(
    id             UUID          PRIMARY KEY,
    merchant_code  VARCHAR(40)   NOT NULL UNIQUE,
    merchant_name  VARCHAR(120)  NOT NULL,
    branch_code    VARCHAR(32)   NOT NULL,
    region_code    VARCHAR(32)   NOT NULL,
    registered_lat NUMERIC(9, 6) NOT NULL,
    registered_lon NUMERIC(9, 6) NOT NULL,
    address_line   VARCHAR(255)  NOT NULL,
    created_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT chk_merchants_lat CHECK (registered_lat >= -90 AND registered_lat <= 90),
    CONSTRAINT chk_merchants_lon CHECK (registered_lon >= -180 AND registered_lon <= 180)
);

CREATE TABLE estate.terminals
(
    id            UUID        PRIMARY KEY,
    serial_number VARCHAR(64) NOT NULL UNIQUE,
    oem           VARCHAR(40) NOT NULL,
    model         VARCHAR(60) NOT NULL,
    ptsp_code     VARCHAR(32) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Separates physical hardware (terminal_id / serial_number) from logical TID over time
-- so hardware swaps never merge two merchants' historical journals.
CREATE TABLE estate.terminal_assignments
(
    id              UUID        PRIMARY KEY,
    terminal_id     UUID        NOT NULL REFERENCES estate.terminals (id),
    tid             CHAR(8)     NOT NULL,
    merchant_id     UUID        NOT NULL REFERENCES estate.merchants (id),
    valid_from      TIMESTAMPTZ NOT NULL,
    valid_to        TIMESTAMPTZ,
    device_key_hash CHAR(64),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT chk_assignment_window CHECK (valid_to IS NULL OR valid_to > valid_from),
    CONSTRAINT excl_assignment_terminal_window
        EXCLUDE USING gist (terminal_id WITH =, tstzrange(valid_from, COALESCE(valid_to, 'infinity'::timestamptz), '[)') WITH &&),
    CONSTRAINT excl_assignment_tid_window
        EXCLUDE USING gist (tid WITH =, tstzrange(valid_from, COALESCE(valid_to, 'infinity'::timestamptz), '[)') WITH &&)
);

CREATE INDEX idx_assignments_merchant ON estate.terminal_assignments (merchant_id);
CREATE INDEX idx_assignments_tid ON estate.terminal_assignments (tid);

CREATE TABLE estate.terminal_state
(
    terminal_assignment_id    UUID           PRIMARY KEY REFERENCES estate.terminal_assignments (id),
    connectivity_state        VARCHAR(20)    NOT NULL,
    geo_compliance_state      VARCHAR(20)    NOT NULL,
    ptsa_health               VARCHAR(20)    NOT NULL,
    nibss_up                  BOOLEAN        NOT NULL DEFAULT TRUE,
    upsl_up                   BOOLEAN        NOT NULL DEFAULT TRUE,
    last_event_time           TIMESTAMPTZ,
    last_lat                  NUMERIC(9, 6),
    last_lon                  NUMERIC(9, 6),
    last_distance_m           NUMERIC(10, 2),
    last_gps_accuracy_m       NUMERIC(10, 2),
    consecutive_outside_count INT            NOT NULL DEFAULT 0,
    consecutive_inside_count  INT            NOT NULL DEFAULT 0,
    updated_at                TIMESTAMPTZ    NOT NULL DEFAULT now(),
    version                   BIGINT         NOT NULL DEFAULT 0,
    CONSTRAINT chk_conn_state CHECK (connectivity_state IN ('PROVISIONED', 'ACTIVE', 'OFFLINE', 'DORMANT', 'GHOST', 'DECOMMISSIONED')),
    CONSTRAINT chk_geo_state CHECK (geo_compliance_state IN ('COMPLIANT', 'LOW_ACCURACY', 'PENDING_BREACH', 'GEO_BREACH')),
    CONSTRAINT chk_ptsa_health CHECK (ptsa_health IN ('DUAL_UP', 'NIBSS_DEGRADED', 'UPSL_DEGRADED', 'BOTH_DOWN'))
);

-- Monthly range-partitioned live telemetry log (event_time MUST be included in PK/UNIQUE).
CREATE TABLE telemetry.telemetry_events
(
    id             UUID           NOT NULL,
    event_id       VARCHAR(100)   NOT NULL,
    serial_number  VARCHAR(64)    NOT NULL,
    tid            CHAR(8)        NOT NULL,
    event_time     TIMESTAMPTZ    NOT NULL,
    received_at    TIMESTAMPTZ    NOT NULL DEFAULT now(),
    lat            NUMERIC(9, 6)  NOT NULL,
    lon            NUMERIC(9, 6)  NOT NULL,
    gps_accuracy_m NUMERIC(10, 2),
    distance_m     NUMERIC(10, 2),
    nibss_up       BOOLEAN        NOT NULL,
    upsl_up        BOOLEAN        NOT NULL,
    battery_pct    INT,
    clock_skew_flg BOOLEAN        NOT NULL DEFAULT FALSE,
    PRIMARY KEY (id, event_time),
    CONSTRAINT uq_telemetry_dedup UNIQUE (serial_number, event_id, event_time),
    CONSTRAINT chk_tel_battery CHECK (battery_pct IS NULL OR (battery_pct >= 0 AND battery_pct <= 100))
) PARTITION BY RANGE (event_time);

CREATE TABLE telemetry.telemetry_events_2026_12 PARTITION OF telemetry.telemetry_events
    FOR VALUES FROM ('2026-12-01 00:00:00+00') TO ('2027-01-01 00:00:00+00');
CREATE TABLE telemetry.telemetry_events_2027_01 PARTITION OF telemetry.telemetry_events
    FOR VALUES FROM ('2027-01-01 00:00:00+00') TO ('2027-02-01 00:00:00+00');
CREATE TABLE telemetry.telemetry_events_2027_02 PARTITION OF telemetry.telemetry_events
    FOR VALUES FROM ('2027-02-01 00:00:00+00') TO ('2027-03-01 00:00:00+00');
CREATE TABLE telemetry.telemetry_events_default PARTITION OF telemetry.telemetry_events DEFAULT;

CREATE INDEX idx_telemetry_serial_time ON telemetry.telemetry_events (serial_number, event_time DESC);

GRANT SELECT, INSERT, UPDATE
    ON estate.merchants, estate.terminals, estate.terminal_assignments, estate.terminal_state
    TO app_runtime_role;
GRANT SELECT, INSERT ON telemetry.telemetry_events TO app_runtime_role;
REVOKE UPDATE, DELETE, TRUNCATE ON telemetry.telemetry_events FROM app_runtime_role, PUBLIC;
