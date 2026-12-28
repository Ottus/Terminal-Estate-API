-- V2: Auth schema (RBAC + branch/region scope + refresh-token family rotation)

CREATE TABLE auth.app_users
(
    id                 UUID         PRIMARY KEY,
    email              VARCHAR(255) NOT NULL UNIQUE,
    password_hash      VARCHAR(100) NOT NULL,
    role               VARCHAR(30)  NOT NULL,
    branch_code        VARCHAR(32),
    region_code        VARCHAR(32),
    token_version      BIGINT       NOT NULL DEFAULT 0,
    tokens_valid_after TIMESTAMPTZ,
    created_at         TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT chk_app_users_role CHECK (role IN ('BRANCH_OPS', 'REGIONAL_OPS', 'COMPLIANCE_AUDITOR', 'ADMIN')),
    CONSTRAINT chk_app_users_scope CHECK (
        (role = 'BRANCH_OPS' AND branch_code IS NOT NULL)
        OR (role = 'REGIONAL_OPS' AND region_code IS NOT NULL)
        OR role IN ('COMPLIANCE_AUDITOR', 'ADMIN')
    )
);

CREATE TABLE auth.refresh_tokens
(
    id          UUID        PRIMARY KEY,
    user_id     UUID        NOT NULL REFERENCES auth.app_users (id),
    family_id   UUID        NOT NULL,
    token_hash  CHAR(64)    NOT NULL UNIQUE,
    parent_id   UUID,
    expires_at  TIMESTAMPTZ NOT NULL,
    revoked_at  TIMESTAMPTZ,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_refresh_tokens_user_family ON auth.refresh_tokens (user_id, family_id);

GRANT SELECT, INSERT, UPDATE
    ON auth.app_users, auth.refresh_tokens
    TO app_runtime_role;
