package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net/url"
	"os"
	"os/signal"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"gopkg.in/yaml.v3"

	"openiptv/server/iptv-catalog/internal/sqlitemigrate"
)

const defaultMigrationConfigPath = "/etc/iptv-catalog/migration.yaml"

type migrationConfig struct {
	SnapshotRoot string `yaml:"snapshot_root"`
	SQLite       struct {
		MainSource    string `yaml:"main_source"`
		ArchiveSource string `yaml:"archive_source"`
	} `yaml:"sqlite"`
	Postgres struct {
		Main    targetConfig `yaml:"main"`
		Archive targetConfig `yaml:"archive"`
	} `yaml:"postgres"`
}

type targetConfig struct {
	URL              string `yaml:"url"`
	ExpectedDatabase string `yaml:"expected_database"`
}

func main() {
	log.SetFlags(log.LstdFlags | log.Lmicroseconds | log.LUTC)
	var configPath string
	var mode string
	var snapshotDirectory string
	flag.StringVar(&configPath, "config", defaultMigrationConfigPath, "path to strict non-secret migration YAML")
	flag.StringVar(&mode, "mode", "run", "operation: snapshot, reconcile, or run")
	flag.StringVar(&snapshotDirectory, "snapshot-dir", "", "existing snapshot directory for reconcile mode")
	flag.Parse()

	config, err := loadMigrationConfig(configPath)
	if err != nil {
		log.Fatal(err)
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	var snapshots sqlitemigrate.SnapshotSet
	snapshotsValidated := false
	switch mode {
	case "snapshot", "run":
		snapshots, err = sqlitemigrate.CreateSnapshots(
			ctx, config.SQLite.MainSource, config.SQLite.ArchiveSource, config.SnapshotRoot,
		)
		if err != nil {
			log.Fatal(err)
		}
		log.Printf("SQLite snapshots complete directory=%q", snapshots.Directory)
		if err := writeJSONFile(filepath.Join(snapshots.Directory, "snapshot.json"), snapshots); err != nil {
			log.Fatal(err)
		}
		if mode == "snapshot" {
			return
		}
		snapshotsValidated = true
	case "reconcile":
		if !filepath.IsAbs(snapshotDirectory) {
			log.Fatal("-snapshot-dir must be absolute in reconcile mode")
		}
		snapshots = sqlitemigrate.SnapshotSet{
			Directory: snapshotDirectory,
			Main:      filepath.Join(snapshotDirectory, "catalog.db"),
			Archive:   filepath.Join(snapshotDirectory, "catalog.archive.db"),
		}
	default:
		log.Fatalf("unsupported -mode %q; use snapshot, reconcile, or run", mode)
	}

	report := sqlitemigrate.RunReport{StartedAt: time.Now().UTC(), SnapshotDir: snapshots.Directory}
	reportBase := "migration-report-" + report.StartedAt.Format("20060102T150405.000000000Z")
	partialReportPath := filepath.Join(snapshots.Directory, reportBase+".partial.json")
	finalReportPath := filepath.Join(snapshots.Directory, reportBase+".json")
	progress := func(message string) { log.Print(message) }
	mainSpec := sqlitemigrate.MainSpec(
		snapshots.Main, config.Postgres.Main.URL, config.Postgres.Main.ExpectedDatabase,
	)
	mainSpec.SnapshotValidated = snapshotsValidated
	report.Main, err = sqlitemigrate.Reconcile(ctx, mainSpec, progress)
	if err != nil {
		_ = writeJSONFile(partialReportPath, report)
		log.Fatal(err)
	}
	archiveSpec := sqlitemigrate.ArchiveSpec(
		snapshots.Archive, config.Postgres.Archive.URL, config.Postgres.Archive.ExpectedDatabase,
	)
	archiveSpec.SnapshotValidated = snapshotsValidated
	report.Archive, err = sqlitemigrate.Reconcile(ctx, archiveSpec, progress)
	if err != nil {
		_ = writeJSONFile(partialReportPath, report)
		log.Fatal(err)
	}
	report.CompletedAt = time.Now().UTC()
	if err := writeJSONFile(finalReportPath, report); err != nil {
		log.Fatal(err)
	}
	log.Printf("migration reconciliation and validation complete report=%q", finalReportPath)
}

func loadMigrationConfig(path string) (migrationConfig, error) {
	if !filepath.IsAbs(path) {
		return migrationConfig{}, errors.New("migration config path must be absolute")
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return migrationConfig{}, err
	}
	decoder := yaml.NewDecoder(bytes.NewReader(data))
	decoder.KnownFields(true)
	var config migrationConfig
	if err := decoder.Decode(&config); err != nil {
		return migrationConfig{}, fmt.Errorf("parse migration config: %w", err)
	}
	var trailing any
	if err := decoder.Decode(&trailing); err == nil {
		return migrationConfig{}, errors.New("migration config must contain exactly one YAML document")
	} else if !errors.Is(err, io.EOF) {
		return migrationConfig{}, fmt.Errorf("parse trailing migration config: %w", err)
	}
	for name, value := range map[string]string{
		"snapshot_root":                      config.SnapshotRoot,
		"sqlite.main_source":                 config.SQLite.MainSource,
		"sqlite.archive_source":              config.SQLite.ArchiveSource,
		"postgres.main.url":                  config.Postgres.Main.URL,
		"postgres.main.expected_database":    config.Postgres.Main.ExpectedDatabase,
		"postgres.archive.url":               config.Postgres.Archive.URL,
		"postgres.archive.expected_database": config.Postgres.Archive.ExpectedDatabase,
	} {
		if strings.TrimSpace(value) == "" {
			return migrationConfig{}, fmt.Errorf("%s is required", name)
		}
	}
	for name, path := range map[string]string{
		"snapshot_root":         config.SnapshotRoot,
		"sqlite.main_source":    config.SQLite.MainSource,
		"sqlite.archive_source": config.SQLite.ArchiveSource,
	} {
		if !filepath.IsAbs(path) {
			return migrationConfig{}, fmt.Errorf("%s must be absolute", name)
		}
	}
	if config.Postgres.Main.ExpectedDatabase == config.Postgres.Archive.ExpectedDatabase {
		return migrationConfig{}, errors.New("PostgreSQL main and archive expected_database values must differ")
	}
	if err := validateTargetConfig("postgres.main", config.Postgres.Main); err != nil {
		return migrationConfig{}, err
	}
	if err := validateTargetConfig("postgres.archive", config.Postgres.Archive); err != nil {
		return migrationConfig{}, err
	}
	return config, nil
}

func validateTargetConfig(name string, target targetConfig) error {
	parsed, err := url.Parse(strings.TrimSpace(target.URL))
	if err != nil || (parsed.Scheme != "postgres" && parsed.Scheme != "postgresql") {
		return fmt.Errorf("%s.url must be a postgres:// or postgresql:// URL", name)
	}
	if database := strings.Trim(parsed.Path, "/"); database != target.ExpectedDatabase {
		return fmt.Errorf("%s.url database %q must equal expected_database %q", name, database, target.ExpectedDatabase)
	}
	if parsed.User != nil {
		if _, hasPassword := parsed.User.Password(); hasPassword {
			return fmt.Errorf("%s.url must not contain a password", name)
		}
	}
	for key := range parsed.Query() {
		switch strings.ToLower(key) {
		case "password", "pass", "dbname", "database":
			return fmt.Errorf("%s.url contains forbidden query parameter %q", name, key)
		}
	}
	return nil
}

func writeJSONFile(path string, value any) error {
	data, err := json.MarshalIndent(value, "", "  ")
	if err != nil {
		return err
	}
	data = append(data, '\n')
	temporary := path + ".new"
	if err := os.WriteFile(temporary, data, 0o600); err != nil {
		return err
	}
	if err := os.Rename(temporary, path); err != nil {
		return err
	}
	return nil
}
