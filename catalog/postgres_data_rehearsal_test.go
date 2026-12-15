package main

import (
	"database/sql"
	"encoding/json"
	"flag"
	"net/http"
	"net/http/httptest"
	"sort"
	"testing"
	"time"
)

var (
	postgresDataRehearsalMainURL = flag.String(
		"postgres-data-rehearsal-main-url", "", "explicit migrated-data PostgreSQL main rehearsal URL",
	)
	postgresDataRehearsalArchiveURL = flag.String(
		"postgres-data-rehearsal-archive-url", "", "explicit migrated-data PostgreSQL archive rehearsal URL",
	)
	postgresDataDarkMainURL = flag.String(
		"postgres-data-dark-main-url", "", "explicit read-only dark PostgreSQL main URL",
	)
	postgresDataDarkArchiveURL = flag.String(
		"postgres-data-dark-archive-url", "", "explicit read-only dark PostgreSQL archive URL",
	)
)

// This opt-in test exercises the real HTTP read paths against a migrated copy
// of production data. It deliberately performs no domain writes and never
// resets either database.
func TestPostgresMigratedDataReadAPI(t *testing.T) {
	if *postgresDataRehearsalMainURL == "" || *postgresDataRehearsalArchiveURL == "" {
		t.Skip("migrated-data PostgreSQL rehearsal URLs were not supplied")
	}
	store, err := OpenStore(*postgresDataRehearsalMainURL, *postgresDataRehearsalArchiveURL)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	assertDatabaseName(t, store.db, "iptv_catalog_rehearsal")
	assertDatabaseName(t, store.archive, "iptv_catalog_archive_rehearsal")
	assertPostgresMigratedDataReadAPI(t, store)
}

// This opt-in path deliberately bypasses Store.init so a dark target can be
// exercised without recovering leases, draining outboxes, cleaning stages, or
// applying schema. Only the read endpoints below are called.
func TestPostgresDarkDataReadAPI(t *testing.T) {
	if *postgresDataDarkMainURL == "" || *postgresDataDarkArchiveURL == "" {
		t.Skip("dark PostgreSQL URLs were not supplied")
	}
	registerPostgresDriver()
	mainDB, err := openPostgresDatabase(*postgresDataDarkMainURL, "openiptv-dark-read-check", 4, 1)
	if err != nil {
		t.Fatal(err)
	}
	archiveDB, err := openPostgresDatabase(*postgresDataDarkArchiveURL, "openiptv-dark-archive-read-check", 1, 1)
	if err != nil {
		_ = mainDB.Close()
		t.Fatal(err)
	}
	store := &Store{db: mainDB, archive: archiveDB}
	t.Cleanup(func() { _ = store.Close() })
	assertDatabaseName(t, store.db, "iptv_catalog")
	assertDatabaseName(t, store.archive, "iptv_catalog_archive")
	assertPostgresMigratedDataReadAPI(t, store)
}

func assertPostgresMigratedDataReadAPI(t *testing.T, store *Store) {
	t.Helper()
	service := NewService(Config{
		UpstreamBaseURL:             "https://provider.invalid",
		ReadToken:                   "rehearsal-read-token",
		AdminToken:                  "rehearsal-admin-token",
		SyncInterval:                365 * 24 * time.Hour,
		ValidateInterval:            365 * 24 * time.Hour,
		ValidateTimeout:             5 * time.Second,
		MinimumCatalogRetainedRatio: defaultMinimumCatalogRetainedRatio,
	}, store)
	t.Cleanup(service.Close)
	handler := service.Routes()

	unauthorized := httptest.NewRecorder()
	handler.ServeHTTP(unauthorized, httptest.NewRequest(http.MethodGet, "/v1/status", nil))
	if unauthorized.Code != http.StatusUnauthorized {
		t.Fatalf("unauthenticated status code = %d, want 401", unauthorized.Code)
	}

	readCases := []string{
		"/v1/status",
		"/v1/categories?type=LIVE&include_locked=false",
		"/v1/football/fixtures",
		"/v1/media?type=LIVE&sort=provider_order&limit=5&include_locked=false",
		"/v1/media?type=MOVIE&sort=rating&limit=5&include_locked=false",
		"/v1/media?type=SERIES&sort=newest&limit=5&include_locked=false",
		"/v1/media?type=MOVIE&q=matrix&limit=5&include_locked=false",
	}
	for _, path := range readCases {
		t.Run(path, func(t *testing.T) {
			response := authenticatedRehearsalRequest(handler, http.MethodGet, path, "rehearsal-read-token")
			if response.Code != http.StatusOK {
				t.Fatalf("%s code = %d, body=%s", path, response.Code, response.Body.String())
			}
			var payload any
			if err := json.Unmarshal(response.Body.Bytes(), &payload); err != nil {
				t.Fatalf("%s returned invalid JSON: %v", path, err)
			}
		})
	}

	admin := authenticatedRehearsalRequest(
		handler, http.MethodGet, "/admin/workflows?state=SUCCEEDED&limit=5", "rehearsal-admin-token",
	)
	if admin.Code != http.StatusOK {
		t.Fatalf("admin workflow code = %d, body=%s", admin.Code, admin.Body.String())
	}
	assertPostgresCategoryGroupFixtureReads(t, handler)
	logPostgresStatusComponentLatency(t, store)
	assertPostgresRehearsalReadLatency(t, handler)
}

func assertPostgresCategoryGroupFixtureReads(t *testing.T, handler http.Handler) {
	t.Helper()
	categoriesResponse := authenticatedRehearsalRequest(
		handler, http.MethodGet, "/v1/categories?type=LIVE&include_locked=false", "rehearsal-read-token",
	)
	if categoriesResponse.Code != http.StatusOK {
		t.Fatalf("grouped category read code=%d body=%s", categoriesResponse.Code, categoriesResponse.Body.String())
	}
	var categories ListResponse[Category]
	if err := json.Unmarshal(categoriesResponse.Body.Bytes(), &categories); err != nil {
		t.Fatalf("decode grouped categories: %v", err)
	}
	for _, category := range categories.Items {
		ungrouped := category.GroupID == "" && category.GroupName == "" && category.GroupSortOrder == nil
		grouped := category.GroupID != "" && category.GroupName != "" && category.GroupSortOrder != nil
		if !ungrouped && !grouped {
			t.Fatalf("category has a partial group projection: %#v", category)
		}
	}

	fixturesResponse := authenticatedRehearsalRequest(
		handler, http.MethodGet, "/v1/football/fixtures", "rehearsal-read-token",
	)
	if fixturesResponse.Code != http.StatusOK {
		t.Fatalf("football fixture read code=%d body=%s", fixturesResponse.Code, fixturesResponse.Body.String())
	}
	var fixtures FootballFixturesResponse
	if err := json.Unmarshal(fixturesResponse.Body.Bytes(), &fixtures); err != nil {
		t.Fatalf("decode football fixtures: %v", err)
	}
	if fixtures.GeneratedAt.IsZero() {
		t.Fatal("football fixture response has no generated_at")
	}
	for index := 1; index < len(fixtures.Items); index++ {
		previous, current := fixtures.Items[index-1], fixtures.Items[index]
		if previous.KickoffAt.After(current.KickoffAt) ||
			(previous.KickoffAt.Equal(current.KickoffAt) && previous.ID > current.ID) {
			t.Fatal("football fixtures are not ordered by kickoff_at and id")
		}
	}
}

func logPostgresStatusComponentLatency(t *testing.T, store *Store) {
	t.Helper()
	now := time.Now().UTC()
	components := []struct {
		name string
		run  func() error
	}{
		{"provider", func() error { _, err := store.Provider(t.Context()); return err }},
		{"catalog_counts", func() error { _, _, err := store.Counts(t.Context()); return err }},
		{"workflow_counts", func() error { _, err := store.WorkflowCounts(t.Context()); return err }},
		{"interaction_counts", func() error { _, err := store.InteractionCounts(t.Context()); return err }},
		{"engagement", func() error { _, err := store.RecommendationEngagementStatus(t.Context()); return err }},
		{"metadata_counts", func() error { _, err := store.MetadataPersistenceCounts(t.Context(), now); return err }},
		{"metadata_sources", func() error { _, err := store.MetadataSourceStatuses(t.Context(), now); return err }},
		{"snapshot", func() error {
			_, err := store.RecommendationSnapshotStatus(t.Context(), defaultProfileID, now)
			return err
		}},
		{"pipeline", func() error {
			_, err := store.RecommendationPipelineStatusForProfile(t.Context(), defaultProfileID, defaultProviderID)
			return err
		}},
		{"last_sync", func() error { _, err := store.LastSyncRun(t.Context()); return err }},
	}
	for _, component := range components {
		started := time.Now()
		if err := component.run(); err != nil {
			t.Fatalf("status component %s: %v", component.name, err)
		}
		t.Logf("status component %s=%s", component.name, time.Since(started))
	}
}

func assertPostgresRehearsalReadLatency(t *testing.T, handler http.Handler) {
	t.Helper()
	cases := []struct {
		name       string
		path       string
		maximumP95 time.Duration
	}{
		{"status", "/v1/status", time.Second},
		{"rating", "/v1/media?type=MOVIE&sort=rating&limit=10&include_locked=false", 250 * time.Millisecond},
		{"search", "/v1/media?type=MOVIE&q=matrix&limit=10&include_locked=false", 500 * time.Millisecond},
	}
	for _, test := range cases {
		t.Run("latency/"+test.name, func(t *testing.T) {
			// One untimed request removes connection establishment and plan-cache
			// warmup from the steady-state client budget.
			if response := authenticatedRehearsalRequest(
				handler, http.MethodGet, test.path, "rehearsal-read-token",
			); response.Code != http.StatusOK {
				t.Fatalf("warmup code = %d body=%s", response.Code, response.Body.String())
			}
			latencies := make([]time.Duration, 30)
			for index := range latencies {
				started := time.Now()
				response := authenticatedRehearsalRequest(
					handler, http.MethodGet, test.path, "rehearsal-read-token",
				)
				latencies[index] = time.Since(started)
				if response.Code != http.StatusOK {
					t.Fatalf("request %d code = %d body=%s", index, response.Code, response.Body.String())
				}
			}
			sort.Slice(latencies, func(left, right int) bool { return latencies[left] < latencies[right] })
			p95 := latencies[(len(latencies)*95+99)/100-1]
			t.Logf("%s p50=%s p95=%s max=%s", test.name, latencies[len(latencies)/2], p95, latencies[len(latencies)-1])
			if p95 > test.maximumP95 {
				t.Fatalf("%s p95 %s exceeds %s", test.name, p95, test.maximumP95)
			}
		})
	}
}

func assertDatabaseName(t *testing.T, db *sql.DB, want string) {
	t.Helper()
	var got string
	if err := db.QueryRowContext(t.Context(), `SELECT current_database()`).Scan(&got); err != nil {
		t.Fatal(err)
	}
	if got != want {
		t.Fatalf("database name = %q, want %q", got, want)
	}
}

func authenticatedRehearsalRequest(handler http.Handler, method, path, token string) *httptest.ResponseRecorder {
	request := httptest.NewRequest(method, path, nil)
	request.Header.Set("Authorization", "Bearer "+token)
	response := httptest.NewRecorder()
	handler.ServeHTTP(response, request)
	return response
}
