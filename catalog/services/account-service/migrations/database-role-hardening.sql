\set ON_ERROR_STOP on

BEGIN;

-- Run this file as the PostgreSQL administrative role against exactly the
-- openiptv_account database. It contains no credentials. The application role
-- remains LOGIN-capable but cannot own or create schema objects; migrations run
-- through SET ROLE to the separate NOLOGIN owner.
DO $openiptv_roles$
BEGIN
    IF current_database() <> 'openiptv_account' THEN
        RAISE EXCEPTION 'database-role-hardening.sql must run against openiptv_account';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'openiptv_account') THEN
        RAISE EXCEPTION 'required application role openiptv_account does not exist';
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'openiptv_account_migrator') THEN
        CREATE ROLE openiptv_account_migrator NOLOGIN;
    END IF;
END
$openiptv_roles$;

ALTER ROLE openiptv_account
    LOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
ALTER ROLE openiptv_account_migrator
    NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;

DO $openiptv_membership$
BEGIN
    IF pg_has_role('openiptv_account', 'openiptv_account_migrator', 'MEMBER') THEN
        REVOKE openiptv_account_migrator FROM openiptv_account;
    END IF;
    IF pg_has_role('openiptv_account', 'openiptv_account_migrator', 'MEMBER') THEN
        RAISE EXCEPTION 'application role must not be a member of the migrator role';
    END IF;
    IF EXISTS (
        SELECT 1
        FROM pg_auth_members
        WHERE member = 'openiptv_account'::regrole
    ) THEN
        RAISE EXCEPTION 'application role must not have any role membership';
    END IF;
END
$openiptv_membership$;

COMMIT;

-- PostgreSQL forbids changing a database owner inside a transaction block.
-- Keep this one statement between the two idempotent transactional phases.
ALTER DATABASE openiptv_account OWNER TO openiptv_account_migrator;

BEGIN;

REVOKE ALL PRIVILEGES ON DATABASE openiptv_account FROM PUBLIC;
REVOKE ALL PRIVILEGES ON DATABASE openiptv_account FROM openiptv_account;
GRANT CONNECT ON DATABASE openiptv_account TO openiptv_account;

ALTER SCHEMA public OWNER TO openiptv_account_migrator;
REVOKE ALL PRIVILEGES ON SCHEMA public FROM PUBLIC;
REVOKE ALL PRIVILEGES ON SCHEMA public FROM openiptv_account;
GRANT USAGE ON SCHEMA public TO openiptv_account;

-- These statements cover both a database with only 000001 applied and one on
-- which 000002 was already applied. Indexes and constraints follow their table.
ALTER TABLE IF EXISTS public.account_user OWNER TO openiptv_account_migrator;
ALTER TABLE IF EXISTS public.iptv_provider_profile OWNER TO openiptv_account_migrator;
ALTER TABLE IF EXISTS public.provider_create_idempotency OWNER TO openiptv_account_migrator;

DO $openiptv_ownership$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM pg_class AS relation
        JOIN pg_namespace AS namespace ON namespace.oid = relation.relnamespace
        JOIN pg_roles AS owner_role ON owner_role.oid = relation.relowner
        WHERE namespace.nspname = 'public'
          AND owner_role.rolname = 'openiptv_account'
          AND relation.relkind IN ('r', 'p', 'S', 'v', 'm', 'f')
    ) THEN
        RAISE EXCEPTION 'application role still owns a relation in schema public';
    END IF;
    IF EXISTS (
        SELECT 1
        FROM pg_proc AS routine
        JOIN pg_namespace AS namespace ON namespace.oid = routine.pronamespace
        JOIN pg_roles AS owner_role ON owner_role.oid = routine.proowner
        WHERE namespace.nspname = 'public'
          AND owner_role.rolname = 'openiptv_account'
    ) THEN
        RAISE EXCEPTION 'application role still owns a routine in schema public';
    END IF;
END
$openiptv_ownership$;

REVOKE ALL PRIVILEGES ON ALL TABLES IN SCHEMA public FROM PUBLIC;
REVOKE ALL PRIVILEGES ON ALL TABLES IN SCHEMA public FROM openiptv_account;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO openiptv_account;

REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA public FROM PUBLIC;
REVOKE ALL PRIVILEGES ON ALL SEQUENCES IN SCHEMA public FROM openiptv_account;
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO openiptv_account;

REVOKE ALL PRIVILEGES ON ALL FUNCTIONS IN SCHEMA public FROM PUBLIC;
REVOKE ALL PRIVILEGES ON ALL FUNCTIONS IN SCHEMA public FROM openiptv_account;

ALTER DEFAULT PRIVILEGES FOR ROLE openiptv_account_migrator IN SCHEMA public
    REVOKE ALL PRIVILEGES ON TABLES FROM PUBLIC;
ALTER DEFAULT PRIVILEGES FOR ROLE openiptv_account_migrator IN SCHEMA public
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO openiptv_account;
ALTER DEFAULT PRIVILEGES FOR ROLE openiptv_account_migrator IN SCHEMA public
    REVOKE ALL PRIVILEGES ON SEQUENCES FROM PUBLIC;
ALTER DEFAULT PRIVILEGES FOR ROLE openiptv_account_migrator IN SCHEMA public
    GRANT USAGE, SELECT ON SEQUENCES TO openiptv_account;
ALTER DEFAULT PRIVILEGES FOR ROLE openiptv_account_migrator IN SCHEMA public
    REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;

COMMIT;
