-- V5: Tamper-evident sharded audit hash chain and mocked remote OEM command audit table

CREATE OR REPLACE FUNCTION audit.forbid_mutation()
    RETURNS TRIGGER AS
$$
BEGIN
    RAISE EXCEPTION 'Append-only table %.% does not allow %', TG_TABLE_SCHEMA, TG_TABLE_NAME, TG_OP
        USING ERRCODE = '42501';
END;
$$ LANGUAGE plpgsql;

CREATE TABLE audit.audit_chain_heads
(
    shard_key      VARCHAR(32) PRIMARY KEY,
    last_shard_seq BIGINT      NOT NULL DEFAULT 0,
    last_hash      CHAR(64)    NOT NULL
);

CREATE TABLE audit.audit_logs
(
    id           UUID        PRIMARY KEY,
    shard_key    VARCHAR(32) NOT NULL,
    shard_seq    BIGINT      NOT NULL,
    prev_hash    CHAR(64)    NOT NULL,
    entry_hash   CHAR(64)    NOT NULL,
    actor_id     VARCHAR(64) NOT NULL,
    action       VARCHAR(80) NOT NULL,
    payload_hash CHAR(64)    NOT NULL,
    occurred_at  TIMESTAMPTZ NOT NULL,
    CONSTRAINT uq_audit_shard_seq UNIQUE (shard_key, shard_seq)
);

CREATE INDEX idx_audit_logs_shard_seq ON audit.audit_logs (shard_key, shard_seq);

CREATE TRIGGER trg_audit_logs_immutable
    BEFORE UPDATE OR DELETE
    ON audit.audit_logs
    FOR EACH ROW
EXECUTE FUNCTION audit.forbid_mutation();

CREATE TABLE remote.remote_command_audit
(
    id                     UUID         PRIMARY KEY,
    terminal_assignment_id UUID         NOT NULL,
    actor_id               UUID         NOT NULL,
    requested_action       VARCHAR(40)  NOT NULL,
    outcome                VARCHAR(40)  NOT NULL,
    reason                 VARCHAR(255) NOT NULL,
    created_at             TIMESTAMPTZ  NOT NULL DEFAULT now()
);

GRANT SELECT, INSERT, UPDATE ON audit.audit_chain_heads TO app_runtime_role;
GRANT SELECT, INSERT ON audit.audit_logs, remote.remote_command_audit TO app_runtime_role;
REVOKE UPDATE, DELETE, TRUNCATE ON audit.audit_logs, remote.remote_command_audit FROM app_runtime_role, PUBLIC;
