package streamprobeworker

import (
	"os"
	"path/filepath"
	"testing"
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

func TestLoadConfigAcceptsPrivateCatalogAndAppliesDefaults(t *testing.T) {
	path := filepath.Join(t.TempDir(), "worker.yaml")
	if err := os.WriteFile(path, []byte(`
worker_id: probe-test
warm_movie_cache: true
window:
  timezone: Asia/Dubai
  start_hour: 0
  end_hour: 6
catalog:
  base_url: http://100.64.0.14:8088
  token_file: /run/secrets/probe-token
probe:
  ffprobe_path: /usr/bin/ffprobe
temporal:
  host_port: 127.0.0.1:7233
  namespace: default
  task_queue: openiptv-stream-probes
`), 0o600); err != nil {
		t.Fatal(err)
	}
	cfg, err := LoadConfig(path)
	if err != nil {
		t.Fatal(err)
	}
	if !cfg.WarmMovieCache || cfg.Window.Timezone != "Asia/Dubai" || cfg.Window.EndHour != 6 || cfg.Probe.Timeout != 45*time.Second ||
		cfg.Probe.LeaseDuration != 5*time.Minute || cfg.Probe.BatchSize != 1 || cfg.Probe.Concurrency != 1 {
		t.Fatalf("defaults=%#v", cfg)
	}
}

func TestConfigRejectsPlainHTTPOutsideTailnet(t *testing.T) {
	cfg := Config{
		Window:   probecontract.DailyWindow{Timezone: "Asia/Dubai", EndHour: 6},
		WorkerID: "probe", Catalog: CatalogConfig{BaseURL: "http://203.0.113.9:8088", TokenFile: "/token"},
		Probe:    ProbeConfig{FFprobePath: "/usr/bin/ffprobe", Timeout: 45 * time.Second, BatchSize: 1, Concurrency: 1, LeaseDuration: 5 * time.Minute},
		Temporal: TemporalConfig{HostPort: "127.0.0.1:7233", Namespace: "default", TaskQueue: "probe"},
	}
	if err := cfg.Validate(); err == nil {
		t.Fatal("public plain HTTP catalog URL was accepted")
	}
}

func TestConfigRejectsConcurrentNightlyProbes(t *testing.T) {
	cfg := Config{WorkerID: "probe", Window: probecontract.DailyWindow{Timezone: "Asia/Dubai", EndHour: 6},
		Catalog:  CatalogConfig{BaseURL: "http://127.0.0.1:18088", TokenFile: "/token"},
		Probe:    ProbeConfig{FFprobePath: "/usr/bin/ffprobe", Timeout: 45 * time.Second, BatchSize: 1, Concurrency: 1, LeaseDuration: 5 * time.Minute},
		Temporal: TemporalConfig{HostPort: "127.0.0.1:17233", Namespace: "default", TaskQueue: "probe"},
	}
	if err := cfg.Validate(); err != nil {
		t.Fatal(err)
	}
	cfg.Probe.Concurrency = 2
	if err := cfg.Validate(); err == nil {
		t.Fatal("parallel probes accepted")
	}
	cfg.Probe.Concurrency = 1
	cfg.Probe.BatchSize = 2
	if err := cfg.Validate(); err == nil {
		t.Fatal("multi-job batch accepted")
	}
}
