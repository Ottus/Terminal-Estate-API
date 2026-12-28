-- V1: Create isolated module schemas, least-privilege app_runtime_role, and Spring Modulith 2.1.3 v2 event tables

CREATE SCHEMA IF NOT EXISTS auth;
CREATE SCHEMA IF NOT EXISTS estate;
CREATE SCHEMA IF NOT EXISTS telemetry;
CREATE SCHEMA IF NOT EXISTS journal;
CREATE SCHEMA IF NOT EXISTS remote;
CREATE SCHEMA IF NOT EXISTS audit;

REVOKE ALL ON SCHEMA public FROM PUBLIC;
REVOKE ALL ON SCHEMA auth FROM PUBLIC;
REVOKE ALL ON SCHEMA estate FROM PUBLIC;
REVOKE ALL ON SCHEMA telemetry FROM PUBLIC;
REVOKE ALL ON SCHEMA journal FROM PUBLIC;
REVOKE ALL ON SCHEMA remote FROM PUBLIC;
REVOKE ALL ON SCHEMA audit FROM PUBLIC;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'app_runtime_role') THEN
        EXECUTE format(
            'CREATE ROLE app_runtime_role LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD %L',
            '${app_runtime_password}'
        );
    END IF;
END $$;

GRANT USAGE ON SCHEMA public TO app_runtime_role;
GRANT USAGE ON SCHEMA auth, estate, telemetry, journal, remote, audit TO app_runtime_role;

-- Spring Modulith 2.1.3 v2 JDBC event publication tables
CREATE TABLE IF NOT EXISTS public.event_publication
(
    id                     UUID        NOT NULL,
    listener_id            TEXT        NOT NULL,
    event_type             TEXT        NOT NULL,
    serialized_event       TEXT        NOT NULL,
    publication_date       TIMESTAMPTZ NOT NULL,
    completion_date        TIMESTAMPTZ,
    status                 TEXT,
    completion_attempts    INT,
    last_resubmission_date TIMESTAMPTZ,
    PRIMARY KEY (id)
);

CREATE INDEX IF NOT EXISTS event_publication_serialized_event_hash_idx
    ON public.event_publication USING hash (serialized_event);
CREATE INDEX IF NOT EXISTS event_publication_by_completion_date_idx
    ON public.event_publication (completion_date);

CREATE TABLE IF NOT EXISTS public.event_publication_archive
(
    id                     UUID        NOT NULL,
    listener_id            TEXT        NOT NULL,
    event_type             TEXT        NOT NULL,
    serialized_event       TEXT        NOT NULL,
    publication_date       TIMESTAMPTZ NOT NULL,
    completion_date        TIMESTAMPTZ,
    status                 TEXT,
    completion_attempts    INT,
    last_resubmission_date TIMESTAMPTZ,
    PRIMARY KEY (id)
);

CREATE INDEX IF NOT EXISTS event_publication_archive_serialized_event_hash_idx
    ON public.event_publication_archive USING hash (serialized_event);
CREATE INDEX IF NOT EXISTS event_publication_archive_by_completion_date_idx
    ON public.event_publication_archive (completion_date);

GRANT SELECT, INSERT, UPDATE, DELETE
    ON public.event_publication, public.event_publication_archive
    TO app_runtime_role;
