package main

import (
	"strings"
	"testing"

	dbmigrations "openiptv/server/iptv-catalog/migrations"
)

func TestPostgresLiveVIPCategoryLookupMigrationMatchesQuery(t *testing.T) {
	up, err := dbmigrations.Files.ReadFile("postgres/main/000015_live_vip_category_lookup.up.sql")
	if err != nil {
		t.Fatal(err)
	}
	down, err := dbmigrations.Files.ReadFile("postgres/main/000015_live_vip_category_lookup.down.sql")
	if err != nil {
		t.Fatal(err)
	}
	for _, required := range []string{
		"CREATE INDEX CONCURRENTLY media_live_vip_generation_updated",
		"ON media(provider_id, generation, updated_at DESC, locked)",
		"WHERE type='LIVE'",
		"lower(ltrim(name)) LIKE 'vip:%'",
		"length(trim(substr(ltrim(name), 5))) > 0",
	} {
		if !strings.Contains(string(up), required) {
			t.Errorf("PostgreSQL VIP lookup migration is missing %q", required)
		}
	}
	if strings.Contains(string(up), "IF NOT EXISTS") {
		t.Fatal("concurrent index migration must not silently accept a same-named invalid index")
	}
	if !strings.Contains(string(down), "DROP INDEX CONCURRENTLY IF EXISTS media_live_vip_generation_updated") {
		t.Fatal("PostgreSQL VIP lookup rollback does not remove its index")
	}
}
