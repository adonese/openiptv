package configloader

import (
	"strings"
	"testing"
	"time"
)

func TestLoadMapsSubtitleSearchSettingsAndSecrets(t *testing.T) {
	values, err := Load(writePair(t, `
subtitle_search:
  enabled: true
  daily_limit: 12
  search_cache_ttl: 90m
`, `
subtitle_search:
  opensubtitles:
    api_key: " fixture-opensubtitles-key "
    username: " viewer "
    password: " pass word "
`))
	if err != nil {
		t.Fatal(err)
	}
	want := SubtitleSearchValues{Enabled: true, DailyLimit: 12, SearchCacheTTL: 90 * time.Minute,
		OpenSubtitles: OpenSubtitlesValues{APIKey: "fixture-opensubtitles-key", Username: "viewer", Password: " pass word "}}
	if values.SubtitleSearch != want {
		t.Fatalf("subtitle search=%#v", values.SubtitleSearch)
	}

	values, err = Load(writePair(t, "{}", "subtitle_search:\n  opensubtitles:\n    api_key: key-only\n"))
	if err != nil {
		t.Fatal(err)
	}
	if search := values.SubtitleSearch; search.Enabled || search.DailyLimit != 40 || search.SearchCacheTTL != 6*time.Hour ||
		search.OpenSubtitles != (OpenSubtitlesValues{APIKey: "key-only"}) {
		t.Fatalf("subtitle search defaults=%#v", search)
	}
}

func TestLoadKeepsOpenSubtitlesCredentialsOutOfPublicConfig(t *testing.T) {
	for _, public := range []string{
		"subtitle_search:\n  api_key: plaintext-mistake\n",
		"subtitle_search:\n  opensubtitles:\n    api_key: plaintext-mistake\n",
	} {
		if _, err := Load(writePair(t, public, "{}")); err == nil || !strings.Contains(err.Error(), "not found") {
			t.Fatalf("public %q accepted: %v", public, err)
		}
	}
	if _, err := Load(writePair(t, "{}", "subtitle_search:\n  enabled: true\n")); err == nil || !strings.Contains(err.Error(), "field enabled not found") {
		t.Fatalf("a public setting was accepted from secrets: %v", err)
	}
}
