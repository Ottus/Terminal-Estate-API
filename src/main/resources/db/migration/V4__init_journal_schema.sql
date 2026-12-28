-- V4: Electronic journal hot/archive tables, expected terminal-day tracker, and append-only manifests

CREATE OR REPLACE FUNCTION journal.forbid_mutation()
    RETURNS TRIGGER AS
$$
BEGIN
    RAISE EXCEPTION 'Append-only table %.% does not allow %', TG_TABLE_SCHEMA, TG_TABLE_NAME, TG_OP
        USING ERRCODE = '42501';
END;
$$ LANGUAGE plpgsql;

CREATE TABLE journal.expected_terminal_days
(
    id                     UUID        PRIMARY KEY,
    terminal_assignment_id UUID        NOT NULL,
    journal_date           DATE        NOT NULL,
    ptsp_code              VARCHAR(32) NOT NULL,
    branch_code            VARCHAR(32) NOT NULL,
    region_code            VARCHAR(32) NOT NULL,
    status                 VARCHAR(30) NOT NULL,
    declared_count         INT,
    ingested_count         INT         NOT NULL DEFAULT 0,
    cutoff_at              TIMESTAMPTZ NOT NULL,
    updated_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_expected_day UNIQUE (terminal_assignment_id, journal_date),
    CONSTRAINT chk_expected_status CHECK (status IN (
        'PENDING', 'COMPLETE', 'PARTIAL', 'MISSING', 'NO_ACTIVITY_CONFIRMED', 'ARCHIVED'
    ))
);

CREATE INDEX idx_expected_days_branch_date ON journal.expected_terminal_days (branch_code, journal_date);
CREATE INDEX idx_expected_days_status_date ON journal.expected_terminal_days (status, journal_date);

CREATE TABLE journal.journals_hot
(
    id                     UUID           PRIMARY KEY,
    terminal_assignment_id UUID           NOT NULL,
    serial_number          VARCHAR(64)    NOT NULL,
    tid                    CHAR(8)        NOT NULL,
    branch_code            VARCHAR(32)    NOT NULL,
    region_code            VARCHAR(32)    NOT NULL,
    journal_date           DATE           NOT NULL,
    source_entry_id        VARCHAR(100)   NOT NULL,
    event_time             TIMESTAMPTZ    NOT NULL,
    received_at            TIMESTAMPTZ    NOT NULL DEFAULT now(),
    tx_type                VARCHAR(30)    NOT NULL,
    amount                 NUMERIC(19, 2) NOT NULL,
    currency               CHAR(3)        NOT NULL,
    status                 VARCHAR(30)    NOT NULL,
    rrn                    VARCHAR(40),
    tx_hmac_token          CHAR(64),
    masked_card            VARCHAR(24),
    redacted_summary       VARCHAR(500)   NOT NULL,
    late_arrival           BOOLEAN        NOT NULL DEFAULT FALSE,
    CONSTRAINT uq_journals_hot_dedup UNIQUE (terminal_assignment_id, journal_date, source_entry_id),
    CONSTRAINT chk_jhot_amount CHECK (amount >= 0.00),
    CONSTRAINT chk_jhot_currency CHECK (currency ~ '^[A-Z]{3}$'),
    CONSTRAINT chk_jhot_status CHECK (status IN ('APPROVED', 'DECLINED', 'TIMEOUT', 'REVERSED', 'NON_FINANCIAL'))
);

CREATE INDEX idx_jhot_assignment_date ON journal.journals_hot (terminal_assignment_id, journal_date, event_time);
CREATE INDEX idx_jhot_branch_date ON journal.journals_hot (branch_code, journal_date);

CREATE TABLE journal.archive_manifests
(
    id                     UUID           PRIMARY KEY,
    terminal_assignment_id UUID           NOT NULL,
    journal_date           DATE           NOT NULL,
    manifest_version       INT            NOT NULL,
    prev_digest            CHAR(64),
    entry_count            INT            NOT NULL,
    approved_total         NUMERIC(19, 2) NOT NULL,
    unsuccessful_total     NUMERIC(19, 2) NOT NULL,
    sha256_digest          CHAR(64)       NOT NULL,
    archived_by            VARCHAR(64)    NOT NULL,
    archived_at            TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT uq_manifest_version UNIQUE (terminal_assignment_id, journal_date, manifest_version),
    CONSTRAINT chk_manifest_ver_positive CHECK (manifest_version >= 1)
);

CREATE TABLE journal.journals_archive
(
    id                     UUID           PRIMARY KEY,
    manifest_id            UUID           NOT NULL REFERENCES journal.archive_manifests (id),
    terminal_assignment_id UUID           NOT NULL,
    serial_number          VARCHAR(64)    NOT NULL,
    tid                    CHAR(8)        NOT NULL,
    branch_code            VARCHAR(32)    NOT NULL,
    region_code            VARCHAR(32)    NOT NULL,
    journal_date           DATE           NOT NULL,
    source_entry_id        VARCHAR(100)   NOT NULL,
    event_time             TIMESTAMPTZ    NOT NULL,
    received_at            TIMESTAMPTZ    NOT NULL,
    tx_type                VARCHAR(30)    NOT NULL,
    amount                 NUMERIC(19, 2) NOT NULL,
    currency               CHAR(3)        NOT NULL,
    status                 VARCHAR(30)    NOT NULL,
    rrn                    VARCHAR(40),
    tx_hmac_token          CHAR(64),
    masked_card            VARCHAR(24),
    redacted_summary       VARCHAR(500)   NOT NULL,
    late_arrival           BOOLEAN        NOT NULL DEFAULT FALSE,
    archived_at            TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT uq_jarch_dedup UNIQUE (terminal_assignment_id, journal_date, source_entry_id)
);

CREATE INDEX idx_jarch_assignment_date ON journal.journals_archive (terminal_assignment_id, journal_date, event_time);
CREATE INDEX idx_jarch_manifest ON journal.journals_archive (manifest_id);

CREATE TRIGGER trg_journals_archive_immutable
    BEFORE UPDATE OR DELETE
    ON journal.journals_archive
    FOR EACH ROW
EXECUTE FUNCTION journal.forbid_mutation();

CREATE TRIGGER trg_archive_manifests_immutable
    BEFORE UPDATE OR DELETE
    ON journal.archive_manifests
    FOR EACH ROW
EXECUTE FUNCTION journal.forbid_mutation();

GRANT SELECT, INSERT, UPDATE ON journal.expected_terminal_days TO app_runtime_role;
GRANT SELECT, INSERT, DELETE ON journal.journals_hot TO app_runtime_role;
GRANT SELECT, INSERT ON journal.journals_archive, journal.archive_manifests TO app_runtime_role;
REVOKE UPDATE, DELETE, TRUNCATE ON journal.journals_archive, journal.archive_manifests FROM app_runtime_role, PUBLIC;
