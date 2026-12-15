package main

import (
	"net/url"
	"strings"
	"testing"
)

func TestTenantNamespaceBindsAccountAndProvider(t *testing.T) {
	seen := map[string]bool{}
	for _, identity := range [][2]string{{"alice", "provider1"}, {"bob", "provider1"}, {"alice", "provider2"}, {"ab", "c"}, {"a", "bc"}} {
		schema, err := tenantSchemaName(identity[0], identity[1])
		if err != nil || !tenantSchemaPattern.MatchString(schema) || len(schema+"_archive") > 63 {
			t.Fatalf("namespace=%q err=%v", schema, err)
		}
		if seen[schema] || strings.Contains(schema, "alice") || strings.Contains(schema, "bob") || strings.Contains(schema, "provider") {
			t.Fatalf("namespace leaks or aliases identity: %q", schema)
		}
		seen[schema] = true
		repeated, err := tenantSchemaName(identity[0], identity[1])
		if err != nil || repeated != schema {
			t.Fatalf("namespace unstable: %q %q %v", schema, repeated, err)
		}
	}
	for _, identity := range [][2]string{{"", "p"}, {"alice", ""}, {"alice", " x"}, {"alice", "a\x00b"}} {
		if schema, err := tenantSchemaName(identity[0], identity[1]); err == nil {
			t.Fatalf("invalid identity accepted with schema %q", schema)
		}
	}
}

func TestTenantDatabaseURLNeverFallsBackToSharedSchema(t *testing.T) {
	schema, err := tenantSchemaName("alice", "provider1")
	if err != nil {
		t.Fatal(err)
	}
	raw, err := tenantDatabaseURL("postgres://catalog:password@localhost/catalog?search_path=public&sslmode=disable", schema)
	if err != nil {
		t.Fatal(err)
	}
	parsed, err := url.Parse(raw)
	if err != nil || parsed.Query().Get("search_path") != schema || parsed.Query().Get("sslmode") != "disable" {
		t.Fatalf("tenant URL parameters=%v err=%v", parsed.Query(), err)
	}
	for _, invalid := range []string{"public", schema + ",public", schema + `";DROP SCHEMA public;--`, "tenant_short"} {
		if _, err := tenantDatabaseURL("postgres://localhost/catalog", invalid); err == nil {
			t.Fatalf("invalid schema %q accepted", invalid)
		}
	}
	if raw, err := tenantDatabaseURL("postgres:///catalog?host=/var/run/postgresql", schema); err != nil || !strings.Contains(raw, "search_path=") {
		t.Fatalf("Unix-socket PostgreSQL namespace URL rejected: %v", err)
	}
}
