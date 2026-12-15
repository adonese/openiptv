package configloader

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestLoadMapsStrictSettingsAndEncryptedSecrets(t *testing.T) {
	paths := writePair(t, `
listen_addr: " 127.0.0.1:9090 "
database_url: "postgres:///iptv_catalog?host=/var/run/postgresql"
archive_database_url: "postgres:///iptv_catalog_archive?host=/var/run/postgresql"
app_release_directory: " /var/lib/iptv-catalog/releases "
upstream:
  base_url: " https://provider.example/player_api.php "
  provider_name: " Test "
  user_agent: " Agent "
  proxy_url: " socks5://127.0.0.1:1080 "
alerts:
  telegram:
    enabled: true
    dedupe_window: 30m
    minimum_interval: 2m
    request_timeout: 8s
media_segments:
  private_use_only: true
  skipdb:
    enabled: true
  analyzer:
    enabled: true
    base_url: http://100.64.0.11:8091
    request_timeout: 45m
    algorithm_version: intro-skipper-test-v2
metadata_enrichment:
  tmdb:
    enabled: true
    discovery: true
    episodes: true
    request_timeout: 7s
    maximum_concurrency: 3
    requests_per_minute: 40
    daily_request_budget: 900
    fact_ttl: 720h
recommendations:
  ai_reranker:
    enabled: true
    model: gpt-5.6-luna
    reasoning_effort: low
    request_timeout: 35s
    candidate_limit: 240
    temporal:
      host_port: 100.64.0.15:7233
      namespace: recommendations
      task_queue: test-recommendations
sync_interval: 2h
validate_interval: 3h
validate_timeout: 8s
validate_concurrency: 9
validate_batch_size: 77
minimum_catalog_retained_ratio: 0.72
sync_on_start: false
check_on_start: false
scheduled_stream_checks: false
`, `
upstream:
  username: " upstream-user "
  password: " upstream-password "
auth:
  read:
    username: " reader "
    password: read-secret
    token: " read-token "
  admin:
    username: " admin "
    password: admin-secret
    token: " admin-token "
alerts:
  telegram:
    bot_token: "123456:test-token"
    chat_id: " -100123456 "
media_segments:
  skipdb:
    tmdb_read_token: " tmdb-read-token "
    tmdb_api_key: " tmdb-api-key "
  analyzer:
    token: " private-worker-token "
metadata_enrichment:
  tmdb:
    read_token: " fixture-metadata-token "
recommendations:
  ai_reranker:
    api_key: " fixture-openai-key "
`)

	values, err := Load(paths)
	if err != nil {
		t.Fatal(err)
	}
	ai := values.Recommendations.AIReranker
	if ai.ReasoningEffort != "low" || ai.Temporal.HostPort != "100.64.0.15:7233" ||
		ai.Temporal.Namespace != "recommendations" || ai.Temporal.TaskQueue != "test-recommendations" {
		t.Fatal("recommendation worker settings were not mapped")
	}
	if values.ListenAddr != "127.0.0.1:9090" || values.ProviderName != "Test" || values.UserAgent != "Agent" {
		t.Fatalf("public strings were not mapped: %#v", values)
	}
	if values.AppReleaseDirectory != "/var/lib/iptv-catalog/releases" {
		t.Fatalf("app release directory = %q", values.AppReleaseDirectory)
	}
	if values.UpstreamProxyURL != "socks5://127.0.0.1:1080" {
		t.Fatal("provider relay setting was not mapped")
	}
	if values.UpstreamUsername != "upstream-user" || values.UpstreamPassword != " upstream-password " {
		t.Fatalf("upstream secrets were not mapped: %#v", values)
	}
	if values.ReadUsername != "reader" || values.ReadPassword != "read-secret" || values.ReadToken != "read-token" {
		t.Fatalf("read secrets were not mapped: %#v", values)
	}
	if values.AdminUsername != "admin" || values.AdminPassword != "admin-secret" || values.AdminToken != "admin-token" {
		t.Fatalf("admin secrets were not mapped: %#v", values)
	}
	if values.SyncInterval != 2*time.Hour || values.ValidateInterval != 3*time.Hour || values.ValidateTimeout != 8*time.Second {
		t.Fatalf("durations were not mapped: %#v", values)
	}
	alerts := values.TelegramAlerts
	if !alerts.Enabled || alerts.BotToken != "123456:test-token" || alerts.ChatID != "-100123456" ||
		alerts.DedupeWindow != 30*time.Minute || alerts.MinimumInterval != 2*time.Minute || alerts.RequestTimeout != 8*time.Second {
		t.Fatalf("Telegram settings and secrets were not merged: %#v", alerts)
	}
	if values.SyncOnStart || values.CheckOnStart || values.ScheduledStreamChecks {
		t.Fatalf("explicit false startup values were lost: %t/%t/%t",
			values.SyncOnStart, values.CheckOnStart, values.ScheduledStreamChecks)
	}
	segments := values.MediaSegments
	if !segments.PrivateUseOnly || !segments.SkipDB.Enabled || segments.SkipDB.TMDBReadToken != "tmdb-read-token" ||
		segments.SkipDB.TMDBAPIKey != "tmdb-api-key" || !segments.Analyzer.Enabled ||
		segments.Analyzer.BaseURL != "http://100.64.0.11:8091" || segments.Analyzer.Token != "private-worker-token" ||
		segments.Analyzer.RequestTimeout != 45*time.Minute || segments.Analyzer.AlgorithmVersion != "intro-skipper-test-v2" {
		t.Fatalf("media segment settings and secrets were not merged: %#v", segments)
	}
	tmdb := values.MetadataEnrichment.TMDB
	if !tmdb.Enabled || !tmdb.Discovery || !tmdb.Episodes || tmdb.ReadToken != "fixture-metadata-token" || tmdb.RequestTimeout != 7*time.Second ||
		tmdb.MaximumConcurrency != 3 || tmdb.RequestsPerMinute != 40 || tmdb.DailyRequestBudget != 900 ||
		tmdb.FactTTL != 720*time.Hour {
		t.Fatalf("TMDB metadata settings and secret were not merged")
	}
	if !ai.Enabled || ai.APIKey != "fixture-openai-key" || ai.Model != "gpt-5.6-luna" ||
		ai.RequestTimeout != 35*time.Second || ai.CandidateLimit != 240 {
		t.Fatalf("AI recommendation settings and secret were not merged: %#v", ai)
	}
}

func TestLoadDefaultsAndClampsMappedValues(t *testing.T) {
	paths := writePair(t, `
upstream:
  base_url: https://provider.example
validate_concurrency: 999
validate_batch_size: -1
sync_interval: 1s
validate_interval: 1s
validate_timeout: 1ms
`, `
upstream:
  username: user
  password: pass
`)
	values, err := Load(paths)
	if err != nil {
		t.Fatal(err)
	}
	if values.ListenAddr != ":8088" || values.ProviderName != "default" {
		t.Fatalf("defaults were not mapped: %#v", values)
	}
	if values.ValidateConcurrency != 128 || values.ValidateBatchSize != 1 {
		t.Fatalf("bounds were not applied: %#v", values)
	}
	if values.SyncInterval != time.Minute || values.ValidateInterval != time.Minute || values.ValidateTimeout != time.Second {
		t.Fatalf("minimum durations were not applied: %#v", values)
	}
	if !values.SyncOnStart || values.CheckOnStart || values.ScheduledStreamChecks || values.MinimumCatalogRetainedRatio != 0.50 {
		t.Fatalf("startup/ratio defaults were not applied: %#v", values)
	}
	if tmdb := values.MetadataEnrichment.TMDB; tmdb.Enabled || tmdb.Discovery || tmdb.Episodes || tmdb.ReadToken != "" ||
		tmdb.RequestTimeout != 10*time.Second || tmdb.MaximumConcurrency != 2 ||
		tmdb.RequestsPerMinute != 30 || tmdb.DailyRequestBudget != 1000 ||
		tmdb.FactTTL != 180*24*time.Hour {
		t.Fatalf("TMDB metadata defaults were not mapped")
	}
	if ai := values.Recommendations.AIReranker; ai.Enabled || ai.APIKey != "" ||
		ai.Model != "gpt-5.6-luna" || ai.RequestTimeout != 45*time.Second || ai.CandidateLimit != 300 {
		t.Fatalf("AI recommendation defaults were not mapped: %#v", ai)
	}
	if genres := values.GenreClassification; genres.Enabled || genres.Model != "gpt-5.6-luna" || genres.ReasoningEffort != "low" ||
		genres.BatchSize != 80 || genres.BatchTimeout != 90*time.Second || genres.DailyBatchLimit != 300 {
		t.Fatalf("genre classification defaults were not mapped: %#v", genres)
	}
	if anime := values.AnimeFiller; anime.Enabled || anime.MyAnimeListSource != "auto" || !anime.AniSkip ||
		anime.Temporal.HostPort != "127.0.0.1:7233" || anime.Temporal.Namespace != "default" || anime.Temporal.TaskQueue != "openiptv-catalog" ||
		anime.RefreshInterval != 7*24*time.Hour || anime.RequestTimeout != 30*time.Second {
		t.Fatalf("anime filler defaults were not mapped: %#v", anime)
	}
}

func TestAnimeFillerSettingsMap(t *testing.T) {
	disabled := false
	values, err := mapFiles(settingsFile{AnimeFiller: animeFillerPublic{
		Enabled: true, MyAnimeListSource: " myanimelist_html ", AniSkip: &disabled,
		RefreshInterval: "72h", RequestTimeout: "20s",
		Temporal: RecommendationTemporalValues{HostPort: "100.64.0.19:7233", Namespace: "external", TaskQueue: "sites"},
	}}, secretsFile{})
	if err != nil {
		t.Fatal(err)
	}
	if anime := values.AnimeFiller; !anime.Enabled || anime.MyAnimeListSource != "myanimelist_html" || anime.AniSkip ||
		anime.RefreshInterval != 72*time.Hour || anime.RequestTimeout != 20*time.Second ||
		anime.Temporal != (RecommendationTemporalValues{HostPort: "100.64.0.19:7233", Namespace: "external", TaskQueue: "sites"}) {
		t.Fatalf("anime filler settings = %#v", anime)
	}
	if _, err := mapFiles(settingsFile{AnimeFiller: animeFillerPublic{RefreshInterval: "weekly"}}, secretsFile{}); err == nil {
		t.Fatal("an invalid refresh interval was accepted")
	}
}

func TestStreamCheckSwitchesAllowExplicitOptIn(t *testing.T) {
	for _, enabled := range []bool{false, true} {
		values, err := mapFiles(settingsFile{CheckOnStart: &enabled, ScheduledStreamChecks: &enabled}, secretsFile{})
		if err != nil {
			t.Fatal(err)
		}
		if values.CheckOnStart != enabled || values.ScheduledStreamChecks != enabled {
			t.Fatalf("explicit %t lost", enabled)
		}
	}
}

func TestLoadRejectsSecretFieldsInPublicConfig(t *testing.T) {
	paths := writePair(t, `
upstream:
  base_url: https://provider.example
  username: plaintext-mistake
`, `
upstream:
  username: user
  password: pass
`)
	_, err := Load(paths)
	if err == nil || !strings.Contains(err.Error(), `field username not found`) {
		t.Fatalf("Load error = %v", err)
	}
}

func TestLoadRejectsRecommendationAPIKeyInPublicConfig(t *testing.T) {
	paths := writePair(t, `
upstream:
  base_url: https://provider.example
recommendations:
  ai_reranker:
    api_key: plaintext-mistake
`, `
upstream:
  username: user
  password: pass
`)
	_, err := Load(paths)
	if err == nil || !strings.Contains(err.Error(), `field api_key not found`) {
		t.Fatalf("Load error = %v", err)
	}
}

func TestLoadRejectsPublicFieldsInSecrets(t *testing.T) {
	paths := writePair(t, `
upstream:
  base_url: https://provider.example
`, `
listen_addr: ":9090"
upstream:
  username: user
  password: pass
`)
	_, err := Load(paths)
	if err == nil || !strings.Contains(err.Error(), `field listen_addr not found`) {
		t.Fatalf("Load error = %v", err)
	}
}

func TestLoadRequiresSOPSMetadata(t *testing.T) {
	paths := writePair(t, "{}", "upstream: {}")
	if err := os.WriteFile(paths.Secrets, []byte("upstream: {}\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	_, err := Load(paths)
	if err == nil || !strings.Contains(err.Error(), "encrypted secrets lack SOPS metadata") {
		t.Fatalf("Load error = %v", err)
	}
}

func TestLoadRejectsLooseAgeIdentityPermissions(t *testing.T) {
	paths := writePair(t, "{}", "upstream: {}")
	if err := os.Chmod(paths.AgeIdentity, 0o644); err != nil {
		t.Fatal(err)
	}
	_, err := Load(paths)
	if err == nil || !strings.Contains(err.Error(), "permissions must not grant group or other access") {
		t.Fatalf("Load error = %v", err)
	}
}

func TestLoadDoesNotUseAmbientAgeSecrets(t *testing.T) {
	t.Setenv("SOPS_AGE_KEY", "must-not-reach-child")
	t.Setenv("SOPS_AGE_KEY_FILE", "/ambient/path/must-not-win")
	paths := writePair(t, "{}", "upstream: {}")
	if _, err := Load(paths); err != nil {
		t.Fatal(err)
	}
}

func writePair(t *testing.T, settings, secrets string) Paths {
	t.Helper()
	dir := t.TempDir()
	settingsPath := filepath.Join(dir, "config.yaml")
	secretsPath := filepath.Join(dir, "secrets.enc.yaml")
	plainSecretsPath := filepath.Join(dir, "secrets.plain.yaml")
	ageIdentityPath := filepath.Join(dir, "age-identity.txt")
	if err := os.WriteFile(settingsPath, []byte(strings.TrimSpace(settings)+"\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(secretsPath, []byte("placeholder: ENC[AES256_GCM,data:test]\nsops:\n  mac: ENC[AES256_GCM,data:test]\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(plainSecretsPath, []byte(strings.TrimSpace(secrets)+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(ageIdentityPath, []byte("test identity; fake sops never reads this\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	installFakeSOPS(t, plainSecretsPath, ageIdentityPath)
	return Paths{Config: settingsPath, Secrets: secretsPath, AgeIdentity: ageIdentityPath}
}

func installFakeSOPS(t *testing.T, plaintextPath, expectedAgeIdentityPath string) {
	t.Helper()
	dir := t.TempDir()
	path := filepath.Join(dir, "sops")
	script := `#!/bin/sh
set -eu
test -z "${SOPS_AGE_KEY:-}"
action="$1"
/bin/cat >/dev/null
case "$action" in
  encrypt)
    printf '%s\n' \
      'upstream:' \
      '  username: ENC[AES256_GCM,data:test]' \
      '  password: ENC[AES256_GCM,data:test]' \
      'sops:' \
      '  mac: ENC[AES256_GCM,data:test]'
    ;;
  decrypt)
    test "${SOPS_AGE_KEY_FILE:-}" = "${FAKE_EXPECTED_AGE_KEY_FILE:-}"
    /bin/cat "$FAKE_SOPS_PLAINTEXT"
    ;;
  *)
    exit 64
    ;;
esac
`
	if err := os.WriteFile(path, []byte(script), 0o700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir)
	t.Setenv("FAKE_SOPS_PLAINTEXT", plaintextPath)
	t.Setenv("FAKE_EXPECTED_AGE_KEY_FILE", expectedAgeIdentityPath)
}
