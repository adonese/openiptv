package temporalworker

import (
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"gopkg.in/yaml.v3"
)

func TestLoadConfigAcceptsFivePublicFixtureSources(t *testing.T) {
	path := filepath.Join(t.TempDir(), "worker.yaml")
	payload := []byte(`
database_url_file: /run/secrets/database-url
temporal:
  host_port: temporal.example:7233
  namespace: openiptv
  task_queue: openiptv-catalog
sources:
  - {name: bbc, broadcaster: BBC, url: "https://www.bbc.com/sport/football/scores-fixtures", date_path_days: 30}
  - {name: laliga-ea-sports, broadcaster: LALIGA, league: LALIGA EA SPORTS, url: "https://www.laliga.com/en-GB/laliga-easports/results"}
  - {name: laliga-hypermotion, broadcaster: LALIGA, league: LALIGA HYPERMOTION, url: "https://www.laliga.com/en-GB/laliga-hypermotion/results"}
  - {name: bundesliga, broadcaster: Bundesliga, league: Bundesliga, url: "https://www.bundesliga.com/en/bundesliga/matchday"}
  - {name: 2-bundesliga, broadcaster: Bundesliga, league: 2. Bundesliga, url: "https://www.bundesliga.com/en/2bundesliga/matchday"}
`)
	if err := os.WriteFile(path, payload, 0o600); err != nil {
		t.Fatal(err)
	}
	cfg, err := LoadConfig(path)
	if err != nil {
		t.Fatal(err)
	}
	if len(cfg.Sources) != 5 || cfg.Sources[0].DatePathDays != 30 ||
		cfg.Sources[4].League != "2. Bundesliga" {
		t.Fatalf("sources = %#v", cfg.Sources)
	}
}

// Public source mappings shared by the offline and opt-in live tests.
func fixtureWorkerConfig(t *testing.T) Config {
	t.Helper()
	file, err := os.Open("../../testdata/config/temporal-worker.yaml")
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	decoder := yaml.NewDecoder(file)
	for {
		var resource struct {
			Kind string            `yaml:"kind"`
			Data map[string]string `yaml:"data"`
		}
		if err := decoder.Decode(&resource); err != nil {
			if errors.Is(err, io.EOF) {
				t.Fatal("worker ConfigMap was not found")
			}
			t.Fatal(err)
		}
		if resource.Kind != "ConfigMap" || resource.Data["config.yaml"] == "" {
			continue
		}
		path := filepath.Join(t.TempDir(), "worker.yaml")
		if err := os.WriteFile(path, []byte(resource.Data["config.yaml"]), 0o600); err != nil {
			t.Fatal(err)
		}
		cfg, err := LoadConfig(path)
		if err != nil {
			t.Fatal(err)
		}
		return cfg
	}
}

func TestFixtureConfigIncludesDedicatedEuropeanCompetitions(t *testing.T) {
	cfg := fixtureWorkerConfig(t)
	if len(cfg.Sources) != 10 {
		t.Fatalf("source count = %d, want 10", len(cfg.Sources))
	}
	wanted := map[string]string{
		"bbc-serie-a":          "italian-serie-a",
		"bbc-bundesliga":       "german-bundesliga",
		"bbc-la-liga":          "spanish-la-liga",
		"bbc-champions-league": "champions-league",
	}
	for _, source := range cfg.Sources {
		path, ok := wanted[source.Name]
		if !ok {
			continue
		}
		if source.URL != "https://www.bbc.com/sport/football/"+path+"/scores-fixtures" ||
			source.MonthPathMonths != 1 || source.DatePathDays != 0 ||
			source.League == "" || source.Broadcaster != "BBC" || source.ChannelName != "" {
			t.Errorf("dedicated source = %#v", source)
		}
		delete(wanted, source.Name)
	}
	if len(wanted) != 0 {
		t.Fatalf("missing competition sources: %v", wanted)
	}
}

func TestConfigValidatesMonthlyPaths(t *testing.T) {
	cfg := fixtureWorkerConfig(t)
	for _, test := range []struct {
		name   string
		days   int
		months int
		want   string
	}{
		{"disabled", 0, 0, ""},
		{"next-month", 0, 1, ""},
		{"two-months", 0, 2, ""},
		{"negative", 0, -1, "month_path_months must be between 0 and 2"},
		{"too-many", 0, 3, "month_path_months must be between 0 and 2"},
		{"conflicting-paths", 30, 1, "cannot combine date_path_days and month_path_months"},
	} {
		t.Run(test.name, func(t *testing.T) {
			candidate := cfg
			candidate.Sources = []SourceConfig{cfg.Sources[1]}
			candidate.Sources[0].DatePathDays = test.days
			candidate.Sources[0].MonthPathMonths = test.months
			err := candidate.Validate()
			if test.want == "" {
				if err != nil {
					t.Fatal(err)
				}
			} else if err == nil || !strings.Contains(err.Error(), test.want) {
				t.Fatalf("Validate() = %v, want %q", err, test.want)
			}
		})
	}
}
