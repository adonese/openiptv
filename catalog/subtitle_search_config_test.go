package main

import (
	"bytes"
	"log"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestConfigValidateSubtitleSearch(t *testing.T) {
	base := Config{
		ListenAddr: ":8088", DatabaseURL: "postgres:///iptv?host=/var/run/postgresql",
		ArchiveDatabaseURL: "postgres:///iptv_archive?host=/var/run/postgresql",
		SubtitleSearch: SubtitleSearchConfig{
			Enabled: true, DailyLimit: 40, SearchCacheTTL: 6 * time.Hour,
			OpenSubtitles: OpenSubtitlesConfig{APIKey: "fixture-key"},
		},
	}
	if err := base.Validate(); err != nil {
		t.Fatalf("the API key alone was rejected: %v", err)
	}
	withLogin := base
	withLogin.SubtitleSearch.OpenSubtitles.Username, withLogin.SubtitleSearch.OpenSubtitles.Password = "viewer", "secret"
	if err := withLogin.Validate(); err != nil {
		t.Fatalf("a full login was rejected: %v", err)
	}
	disabled := Config{ListenAddr: base.ListenAddr, DatabaseURL: base.DatabaseURL, ArchiveDatabaseURL: base.ArchiveDatabaseURL,
		SubtitleSearch: SubtitleSearchConfig{OpenSubtitles: OpenSubtitlesConfig{Username: "half"}}}
	if err := disabled.Validate(); err != nil {
		t.Fatalf("a disabled block was validated: %v", err)
	}
	for name, tc := range map[string]struct {
		mutate func(*SubtitleSearchConfig)
		want   string
	}{
		"no key":        {func(c *SubtitleSearchConfig) { c.OpenSubtitles.APIKey = "" }, "subtitle_search.opensubtitles.api_key is required"},
		"spaced key":    {func(c *SubtitleSearchConfig) { c.OpenSubtitles.APIKey = "two words" }, "api_key is required"},
		"username only": {func(c *SubtitleSearchConfig) { c.OpenSubtitles.Username = "viewer" }, "username and password must be configured together"},
		"password only": {func(c *SubtitleSearchConfig) { c.OpenSubtitles.Password = "secret" }, "username and password must be configured together"},
		"no daily cap":  {func(c *SubtitleSearchConfig) { c.DailyLimit = 0 }, "daily_limit must be between 1 and 1000"},
		"huge cap":      {func(c *SubtitleSearchConfig) { c.DailyLimit = 1001 }, "daily_limit"},
		"short ttl":     {func(c *SubtitleSearchConfig) { c.SearchCacheTTL = 30 * time.Second }, "search_cache_ttl"},
		"long ttl":      {func(c *SubtitleSearchConfig) { c.SearchCacheTTL = 8 * 24 * time.Hour }, "search_cache_ttl"},
	} {
		cfg := base
		tc.mutate(&cfg.SubtitleSearch)
		if err := cfg.Validate(); err == nil || !strings.Contains(err.Error(), tc.want) {
			t.Errorf("%s: Validate error=%v, want containing %q", name, err, tc.want)
		}
	}
}

func writeSubtitleSearchConfig(t *testing.T, public, secrets string) string {
	t.Helper()
	path := writeConfig(t, "upstream:\n  base_url: http://example.invalid\n  username: user\n  password: pass\n"+public)
	plain := "upstream:\n  username: user\n  password: pass\n" + secrets
	if err := os.WriteFile(filepath.Join(filepath.Dir(path), "secrets.plain.yaml"), []byte(plain), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestLoadConfigMapsSubtitleSearchFromSecrets(t *testing.T) {
	path := writeSubtitleSearchConfig(t, "subtitle_search:\n  enabled: true\n",
		"subtitle_search:\n  opensubtitles:\n    api_key: \" fixture-os-key \"\n")
	cfg, err := loadConfig(t, path)
	if err != nil {
		t.Fatal(err)
	}
	if search := cfg.SubtitleSearch; !search.Enabled || search.DailyLimit != 40 || search.SearchCacheTTL != 6*time.Hour ||
		search.OpenSubtitles != (OpenSubtitlesConfig{APIKey: "fixture-os-key"}) {
		t.Fatalf("key-only subtitle search config=%+v", search)
	}

	path = writeSubtitleSearchConfig(t, "subtitle_search:\n  enabled: true\n  daily_limit: 25\n  search_cache_ttl: 2h\n",
		"subtitle_search:\n  opensubtitles:\n    api_key: k\n    username: \" viewer \"\n    password: \" pass word \"\n")
	cfg, err = loadConfig(t, path)
	if err != nil {
		t.Fatal(err)
	}
	if search := cfg.SubtitleSearch; search.DailyLimit != 25 || search.SearchCacheTTL != 2*time.Hour ||
		search.OpenSubtitles != (OpenSubtitlesConfig{APIKey: "k", Username: "viewer", Password: " pass word "}) {
		t.Fatalf("subtitle search config=%+v", search)
	}

	for name, tc := range map[string]struct{ public, secrets, want string }{
		"enabled without key": {"subtitle_search:\n  enabled: true\n", "", "subtitle_search.opensubtitles.api_key is required"},
		"half a login": {"subtitle_search:\n  enabled: true\n",
			"subtitle_search:\n  opensubtitles:\n    api_key: k\n    username: viewer\n", "username and password must be configured together"},
		"key in public config": {"subtitle_search:\n  enabled: true\n  opensubtitles:\n    api_key: k\n", "", "field opensubtitles not found"},
		"bad ttl":              {"subtitle_search:\n  search_cache_ttl: soon\n", "", "subtitle_search.search_cache_ttl"},
	} {
		if _, err := loadConfig(t, writeSubtitleSearchConfig(t, tc.public, tc.secrets)); err == nil || !strings.Contains(err.Error(), tc.want) {
			t.Errorf("%s: LoadConfig error=%v, want containing %q", name, err, tc.want)
		}
	}
}

func TestConfigPrintReportsSubtitleSearchWithoutSecrets(t *testing.T) {
	previousWriter, previousFlags := log.Writer(), log.Flags()
	t.Cleanup(func() {
		log.SetOutput(previousWriter)
		log.SetFlags(previousFlags)
	})
	var output bytes.Buffer
	log.SetOutput(&output)
	log.SetFlags(0)
	Config{SubtitleSearch: SubtitleSearchConfig{Enabled: true, DailyLimit: 40, SearchCacheTTL: 6 * time.Hour,
		OpenSubtitles: OpenSubtitlesConfig{APIKey: "never-log-os-key", Username: "never-log-user", Password: "never-log-pass"}}}.Print()
	if !strings.Contains(output.String(), "subtitle_search_enabled=true opensubtitles_key_set=true opensubtitles_login_set=true") {
		t.Fatalf("subtitle search state missing: %s", output.String())
	}
	for _, secret := range []string{"never-log-os-key", "never-log-user", "never-log-pass"} {
		if strings.Contains(output.String(), secret) {
			t.Fatalf("Print leaked %q", secret)
		}
	}
}
