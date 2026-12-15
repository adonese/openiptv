package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestLoadMigrationConfigIsStrictAndBindsExpectedDatabase(t *testing.T) {
	valid := `
snapshot_root: /var/lib/iptv-catalog/migration
sqlite:
  main_source: /var/lib/iptv-catalog/catalog.db
  archive_source: /var/lib/iptv-catalog/catalog.archive.db
postgres:
  main:
    url: postgres:///iptv_catalog?host=/var/run/postgresql
    expected_database: iptv_catalog
  archive:
    url: postgres:///iptv_catalog_archive?host=/var/run/postgresql
    expected_database: iptv_catalog_archive
`
	path := writeMigrationConfig(t, valid)
	if _, err := loadMigrationConfig(path); err != nil {
		t.Fatal(err)
	}

	for name, mutation := range map[string]func(string) string{
		"unknown field": func(value string) string { return value + "unknown: true\n" },
		"URL name mismatch": func(value string) string {
			return strings.Replace(value, "postgres:///iptv_catalog?", "postgres:///wrong?", 1)
		},
		"same expected database": func(value string) string {
			return strings.Replace(value, "expected_database: iptv_catalog_archive", "expected_database: iptv_catalog", 1)
		},
		"password": func(value string) string {
			return strings.Replace(value, "postgres:///iptv_catalog?", "postgres://demo:synthetic@localhost/iptv_catalog?", 1)
		},
	} {
		t.Run(name, func(t *testing.T) {
			if _, err := loadMigrationConfig(writeMigrationConfig(t, mutation(valid))); err == nil {
				t.Fatal("invalid migration config was accepted")
			}
		})
	}
}

func writeMigrationConfig(t *testing.T, contents string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "migration.yaml")
	if err := os.WriteFile(path, []byte(contents), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}
