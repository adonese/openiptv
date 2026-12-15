package migrations_test

import (
	"os"
	"strings"
	"testing"
)

func TestProviderIdempotencyUpgradeAndGuardedDowngrade(t *testing.T) {
	up, err := os.ReadFile("000002_provider_create_idempotency.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := os.ReadFile("000002_provider_create_idempotency.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{
		"provider_create_idempotency",
		"PRIMARY KEY (subject, idempotency_key)",
		"request_mac_version smallint",
		"request_mac_key_id varchar(64)",
		"request_mac char(64)",
		"response_display_name text NOT NULL",
		"response_provider_kind text NOT NULL",
		"response_revision bigint NOT NULL",
		"response_created_at timestamptz NOT NULL",
		"response_updated_at timestamptz NOT NULL",
		"'catalog_server'",
		"VALIDATE CONSTRAINT iptv_provider_profile_provider_kind_check",
	} {
		if !strings.Contains(string(up), required) {
			t.Errorf("upgrade is missing %q", required)
		}
	}
	if strings.Contains(string(up), "request_hash") || strings.Contains(string(up), "response_secret_envelope") {
		t.Fatal("upgrade must not store an unkeyed secret fingerprint or a duplicate credential envelope")
	}
	for _, required := range []string{
		"WHERE provider_kind = 'catalog_server'",
		"cannot remove catalog_server provider kind while rows still use it",
		"DROP TABLE IF EXISTS provider_create_idempotency",
	} {
		if !strings.Contains(string(down), required) {
			t.Errorf("downgrade guard is missing %q", required)
		}
	}
}

func TestDatabaseRoleHardeningSeparatesDDLFromApplication(t *testing.T) {
	roles, err := os.ReadFile("database-role-hardening.sql")
	if err != nil {
		t.Fatal(err)
	}
	sql := string(roles)
	for _, required := range []string{
		"BEGIN;",
		"COMMIT;",
		"current_database() <> 'openiptv_account'",
		"CREATE ROLE openiptv_account_migrator NOLOGIN",
		"ALTER ROLE openiptv_account_migrator",
		"NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS",
		"application role must not have any role membership",
		"ALTER DATABASE openiptv_account OWNER TO openiptv_account_migrator",
		"REVOKE ALL PRIVILEGES ON DATABASE openiptv_account FROM openiptv_account",
		"GRANT CONNECT ON DATABASE openiptv_account TO openiptv_account",
		"ALTER SCHEMA public OWNER TO openiptv_account_migrator",
		"REVOKE ALL PRIVILEGES ON SCHEMA public FROM openiptv_account",
		"GRANT USAGE ON SCHEMA public TO openiptv_account",
		"ALTER TABLE IF EXISTS public.account_user OWNER TO openiptv_account_migrator",
		"ALTER TABLE IF EXISTS public.iptv_provider_profile OWNER TO openiptv_account_migrator",
		"ALTER TABLE IF EXISTS public.provider_create_idempotency OWNER TO openiptv_account_migrator",
		"GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO openiptv_account",
		"REVOKE ALL PRIVILEGES ON ALL FUNCTIONS IN SCHEMA public FROM openiptv_account",
		"ALTER DEFAULT PRIVILEGES FOR ROLE openiptv_account_migrator IN SCHEMA public",
	} {
		if !strings.Contains(sql, required) {
			t.Errorf("database role hardening is missing %q", required)
		}
	}
	if strings.Contains(strings.ToUpper(sql), "PASSWORD") {
		t.Fatal("database role hardening must not contain or set a password")
	}
	if strings.Contains(strings.ToUpper(sql), "GRANT CREATE") {
		t.Fatal("database role hardening must not grant schema creation to the application role")
	}
	alterDatabase := strings.Index(sql, "ALTER DATABASE openiptv_account OWNER TO openiptv_account_migrator")
	firstCommit := strings.Index(sql, "COMMIT;")
	if firstCommit < 0 {
		t.Fatal("database role hardening is missing the first COMMIT")
	}
	secondBeginRelative := strings.Index(sql[firstCommit+len("COMMIT;"):], "BEGIN;")
	secondBegin := firstCommit + len("COMMIT;") + secondBeginRelative
	if alterDatabase < firstCommit || secondBeginRelative < 0 || alterDatabase > secondBegin {
		t.Fatal("ALTER DATABASE OWNER must run outside the two transaction blocks")
	}
	if strings.Count(sql, "BEGIN;") != 2 || strings.Count(sql, "COMMIT;") != 2 {
		t.Fatal("database role hardening must use two explicit transaction phases around ALTER DATABASE OWNER")
	}
}
