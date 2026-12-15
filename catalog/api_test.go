package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"gopkg.in/yaml.v3"
)

func TestReadAndAdminAuthorizationMatrix(t *testing.T) {
	service := &Service{cfg: Config{
		ReadUsername:  "reader",
		ReadPassword:  "read-secret",
		ReadToken:     "read-token",
		AdminUsername: "admin",
		AdminPassword: "admin-secret",
		AdminToken:    "admin-token",
	}}

	request := httptest.NewRequest(http.MethodGet, "/v1/status", nil)
	if service.authorizedRead(request) {
		t.Fatal("request without credentials was authorized")
	}
	request.SetBasicAuth("reader", "read-secret")
	if !service.authorizedRead(request) {
		t.Fatal("read Basic credentials were rejected")
	}
	if service.authorizedAdmin(request) {
		t.Fatal("read credentials were accepted while admin credentials are configured")
	}

	request = httptest.NewRequest(http.MethodGet, "/v1/status", nil)
	request.Header.Set("Authorization", "bEaReR read-token")
	if !service.authorizedRead(request) {
		t.Fatal("case-insensitive read Bearer credentials were rejected")
	}

	request = httptest.NewRequest(http.MethodPost, "/admin/sync", nil)
	request.SetBasicAuth("admin", "admin-secret")
	if !service.authorizedAdmin(request) {
		t.Fatal("admin Basic credentials were rejected")
	}
	if service.authorizedRead(request) {
		t.Fatal("admin credentials were accepted on a read route")
	}

	request = httptest.NewRequest(http.MethodGet, "/v1/status?token=read-token", nil)
	if service.authorizedRead(request) {
		t.Fatal("query-string token was accepted")
	}

	service.cfg.AdminUsername = ""
	service.cfg.AdminPassword = ""
	service.cfg.AdminToken = ""
	request = httptest.NewRequest(http.MethodPost, "/admin/sync", nil)
	request.Header.Set("Authorization", "Bearer read-token")
	if !service.authorizedAdmin(request) {
		t.Fatal("admin auth did not fall back to read auth")
	}
}

func TestReadAuthWritesReferenceUnauthorizedResponse(t *testing.T) {
	service := &Service{cfg: Config{ReadToken: "expected"}}
	recorder := httptest.NewRecorder()
	request := httptest.NewRequest(http.MethodGet, "/v1/status", nil)
	service.readAuth(func(http.ResponseWriter, *http.Request) {
		t.Fatal("protected handler ran")
	})(recorder, request)

	if recorder.Code != http.StatusUnauthorized {
		t.Fatalf("status = %d, want 401", recorder.Code)
	}
	if got := recorder.Header().Get("WWW-Authenticate"); got != `Basic realm="OpenIPTV"` {
		t.Fatalf("WWW-Authenticate = %q", got)
	}
	if got := recorder.Body.String(); got != "{\"error\":\"unauthorized\",\"code\":\"unauthorized\"}\n" {
		t.Fatalf("body = %q", got)
	}
}

func TestPublicRoutesExposeHealthAndExactEmbeddedOpenAPI(t *testing.T) {
	service := &Service{}
	handler := service.Routes()

	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, httptest.NewRequest(http.MethodGet, "/healthz", nil))
	if recorder.Code != http.StatusOK || recorder.Body.String() != "{\"status\":\"ok\"}\n" {
		t.Fatalf("health response = %d %q", recorder.Code, recorder.Body.String())
	}

	recorder = httptest.NewRecorder()
	handler.ServeHTTP(recorder, httptest.NewRequest(http.MethodGet, "/openapi.yaml", nil))
	if recorder.Code != http.StatusOK {
		t.Fatalf("OpenAPI status = %d", recorder.Code)
	}
	if got := recorder.Header().Get("Content-Type"); got != "application/yaml; charset=utf-8" {
		t.Fatalf("OpenAPI Content-Type = %q", got)
	}
	if recorder.Body.String() != string(openAPISpec) {
		t.Fatal("OpenAPI route did not return the embedded artifact")
	}
}

func TestOpenAPIAccountPersonalizationContractParsesAndOmitsProfileID(t *testing.T) {
	var document struct {
		Paths      map[string]any `yaml:"paths"`
		Components struct {
			Schemas map[string]struct {
				Properties map[string]any `yaml:"properties"`
			} `yaml:"schemas"`
		} `yaml:"components"`
	}
	if err := yaml.Unmarshal(openAPISpec, &document); err != nil {
		t.Fatalf("OpenAPI YAML is invalid: %v", err)
	}
	for _, path := range []string{
		"/v1/me/progress", "/v1/me/progress/{media_id}", "/v1/me/interactions",
		"/v1/me/sync", "/v1/me/home", "/v1/me/continue-watching",
		"/v1/me/recommendations", "/v1/me/favorites",
		"/v1/me/favorites/{media_id}", "/v1/me/subtitle-preferences",
		"/v1/me/vod-preferences/{media_id}", "/v1/me/vod-preferences/{media_id}/audio",
		"/v1/me/subtitle-preferences/{media_id}", "/v1/me/hidden-channels",
		"/v1/me/hidden-channels/{media_id}", "/v1/me/video-observations/{media_id}",
		"/v1/video-observations/{media_id}",
	} {
		if _, ok := document.Paths[path]; !ok {
			t.Errorf("OpenAPI is missing %s", path)
		}
	}
	for _, schema := range []string{
		"AccountInteractionBatchRequest", "AccountInteractionEvent", "AccountInteractionBatchResponse",
		"AccountSyncBatchRequest", "AccountSyncBatchResponse", "AccountSyncMutationResult",
		"AccountFeedResponse", "AccountHomeResponse", "SubtitlePreferencePutRequest", "SubtitlePreferenceDeleteRequest",
		"AccountSubtitlePreference", "SubtitlePreferenceMutationResponse",
		"AccountHiddenChannelSyncMutation", "HiddenChannelMutationRequest",
		"AccountHiddenChannelListResponse", "AccountHiddenChannel", "HiddenChannelMutationResponse",
		"VideoMetadata", "VideoTrackObservationRequest", "VideoTrackObservationResponse",
	} {
		definition, ok := document.Components.Schemas[schema]
		if !ok {
			t.Errorf("OpenAPI is missing schema %s", schema)
			continue
		}
		if _, leaked := definition.Properties["profile_id"]; leaked {
			t.Errorf("OpenAPI schema %s exposes profile_id", schema)
		}
	}
}

func TestOpenAPIMediaDeclaresCatalogGeneration(t *testing.T) {
	type property struct {
		Type    string `yaml:"type"`
		Format  string `yaml:"format"`
		Minimum *int64 `yaml:"minimum"`
	}
	var document struct {
		Components struct {
			Schemas map[string]struct {
				Required   []string            `yaml:"required"`
				Properties map[string]property `yaml:"properties"`
			} `yaml:"schemas"`
		} `yaml:"components"`
	}
	if err := yaml.Unmarshal(openAPISpec, &document); err != nil {
		t.Fatalf("OpenAPI YAML is invalid: %v", err)
	}
	media := document.Components.Schemas["Media"]
	generation, ok := media.Properties["generation"]
	if !ok || generation.Type != "integer" || generation.Format != "int64" || generation.Minimum == nil || *generation.Minimum != 0 {
		t.Fatalf("Media generation schema = %+v, present=%t", generation, ok)
	}
	if !slices.Contains(media.Required, "generation") {
		t.Fatalf("Media.required omits generation: %v", media.Required)
	}
}

func TestOpenAPILegacyPersonalizationIsExplicitlyBasicOnly(t *testing.T) {
	type operation struct {
		Security []map[string][]string `yaml:"security"`
	}
	var document struct {
		Paths map[string]struct {
			Get    *operation `yaml:"get"`
			Post   *operation `yaml:"post"`
			Put    *operation `yaml:"put"`
			Delete *operation `yaml:"delete"`
		} `yaml:"paths"`
	}
	if err := yaml.Unmarshal(openAPISpec, &document); err != nil {
		t.Fatalf("OpenAPI YAML is invalid: %v", err)
	}
	operations := map[string]*operation{
		"GET /v1/feed":                   document.Paths["/v1/feed"].Get,
		"POST /v1/interactions":          document.Paths["/v1/interactions"].Post,
		"PUT /v1/progress/{media_id}":    document.Paths["/v1/progress/{media_id}"].Put,
		"DELETE /v1/progress/{media_id}": document.Paths["/v1/progress/{media_id}"].Delete,
	}
	for name, candidate := range operations {
		if candidate == nil || len(candidate.Security) != 1 || len(candidate.Security[0]) != 1 {
			t.Errorf("%s security=%v, want one explicit scheme", name, candidate)
			continue
		}
		if _, ok := candidate.Security[0]["readBasicAuth"]; !ok {
			t.Errorf("%s security=%v, want readBasicAuth only", name, candidate.Security)
		}
	}
}

func TestOpenAPISubtitlePreferencesAreAccountBearerOnly(t *testing.T) {
	type operation struct {
		Security []map[string][]string `yaml:"security"`
	}
	var document struct {
		Paths map[string]struct {
			Get    *operation `yaml:"get"`
			Put    *operation `yaml:"put"`
			Delete *operation `yaml:"delete"`
		} `yaml:"paths"`
	}
	if err := yaml.Unmarshal(openAPISpec, &document); err != nil {
		t.Fatalf("OpenAPI YAML is invalid: %v", err)
	}
	operations := map[string]*operation{
		"GET list":              document.Paths["/v1/me/subtitle-preferences"].Get,
		"GET one":               document.Paths["/v1/me/subtitle-preferences/{media_id}"].Get,
		"PUT":                   document.Paths["/v1/me/subtitle-preferences/{media_id}"].Put,
		"DELETE":                document.Paths["/v1/me/subtitle-preferences/{media_id}"].Delete,
		"PUT video observation": document.Paths["/v1/me/video-observations/{media_id}"].Put,
	}
	for name, candidate := range operations {
		if candidate == nil || len(candidate.Security) != 1 || len(candidate.Security[0]) != 1 {
			t.Errorf("%s security=%v, want one explicit scheme", name, candidate)
			continue
		}
		if _, ok := candidate.Security[0]["accountBearerAuth"]; !ok {
			t.Errorf("%s security=%v, want accountBearerAuth only", name, candidate.Security)
		}
	}
}

func TestOpenAPIHiddenChannelContract(t *testing.T) {
	type parameter struct {
		Name   string `yaml:"name"`
		In     string `yaml:"in"`
		Schema struct {
			Type      string `yaml:"type"`
			MaxLength int    `yaml:"maxLength"`
		} `yaml:"schema"`
	}
	type operation struct {
		Security   []map[string][]string `yaml:"security"`
		Parameters []parameter           `yaml:"parameters"`
	}
	type property struct {
		Ref       string   `yaml:"$ref"`
		Enum      []string `yaml:"enum"`
		Type      string   `yaml:"type"`
		MaxLength int      `yaml:"maxLength"`
		Items     *struct {
			Ref string `yaml:"$ref"`
		} `yaml:"items"`
	}
	var document struct {
		Paths map[string]struct {
			Get    *operation `yaml:"get"`
			Put    *operation `yaml:"put"`
			Delete *operation `yaml:"delete"`
		} `yaml:"paths"`
		Components struct {
			Schemas map[string]struct {
				Required   []string            `yaml:"required"`
				Properties map[string]property `yaml:"properties"`
			} `yaml:"schemas"`
		} `yaml:"components"`
	}
	if err := yaml.Unmarshal(openAPISpec, &document); err != nil {
		t.Fatalf("OpenAPI YAML is invalid: %v", err)
	}
	operations := map[string]*operation{
		"GET list": document.Paths["/v1/me/hidden-channels"].Get,
		"GET one":  document.Paths["/v1/me/hidden-channels/{media_id}"].Get,
		"PUT":      document.Paths["/v1/me/hidden-channels/{media_id}"].Put,
		"DELETE":   document.Paths["/v1/me/hidden-channels/{media_id}"].Delete,
	}
	for name, candidate := range operations {
		if candidate == nil || len(candidate.Security) != 1 || len(candidate.Security[0]) != 1 {
			t.Errorf("%s security=%v, want one explicit scheme", name, candidate)
			continue
		}
		if _, ok := candidate.Security[0]["accountBearerAuth"]; !ok {
			t.Errorf("%s security=%v, want accountBearerAuth only", name, candidate.Security)
		}
	}
	listOperation := document.Paths["/v1/me/hidden-channels"].Get
	var cursorParameter *parameter
	for i := range listOperation.Parameters {
		if listOperation.Parameters[i].Name == "cursor" {
			cursorParameter = &listOperation.Parameters[i]
			break
		}
	}
	if cursorParameter == nil || cursorParameter.In != "query" ||
		cursorParameter.Schema.Type != "string" || cursorParameter.Schema.MaxLength != 2048 {
		t.Fatalf("hidden-channel cursor parameter=%+v", cursorParameter)
	}
	listResponse := document.Components.Schemas["AccountHiddenChannelListResponse"]
	items := listResponse.Properties["items"]
	nextCursor := listResponse.Properties["next_cursor"]
	if !slices.Contains(listResponse.Required, "items") ||
		slices.Contains(listResponse.Required, "next_cursor") ||
		items.Items == nil || items.Items.Ref != "#/components/schemas/AccountHiddenChannel" ||
		nextCursor.Type != "string" || nextCursor.MaxLength != 2048 {
		t.Fatalf("hidden-channel list response=%+v", listResponse)
	}
	syncRequest := document.Components.Schemas["AccountSyncBatchRequest"]
	hiddenCollection := syncRequest.Properties["hidden_channels"]
	if hiddenCollection.Items == nil ||
		hiddenCollection.Items.Ref != "#/components/schemas/AccountHiddenChannelSyncMutation" {
		t.Fatalf("hidden_channels sync property=%+v", hiddenCollection)
	}
	resultKind := document.Components.Schemas["AccountSyncMutationResult"].Properties["kind"]
	if !slices.Contains(resultKind.Enum, "hidden_channel") {
		t.Fatalf("sync result kinds=%v", resultKind.Enum)
	}
	state := document.Components.Schemas["AccountHiddenChannel"]
	for _, required := range []string{"media_id", "hidden", "changed_at", "event_id", "updated_at", "revision"} {
		if !slices.Contains(state.Required, required) {
			t.Errorf("AccountHiddenChannel required=%v, missing %s", state.Required, required)
		}
	}
	for _, forbidden := range []string{"profile_id", "subject_id", "provider_id", "remote_id"} {
		if _, leaked := state.Properties[forbidden]; leaked {
			t.Errorf("AccountHiddenChannel exposes %s", forbidden)
		}
	}
}

func TestCatalogClientProgramRequestContract(t *testing.T) {
	// The fixture airs now so the response also exercises now_playing.
	programStart := time.Now().UTC().Truncate(time.Hour)
	programEnd := programStart.Add(2 * time.Hour)
	var upstreamQuery url.Values
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		upstreamQuery = r.URL.Query()
		writeJSON(w, http.StatusOK, map[string]any{
			"epg_listings": []map[string]any{{
				"id":              "program-1",
				"channel_id":      "news",
				"title":           base64.StdEncoding.EncodeToString([]byte("Morning News")),
				"description":     base64.StdEncoding.EncodeToString([]byte("Top stories")),
				"start":           programStart.Format(time.DateTime),
				"end":             programEnd.Format(time.DateTime),
				"start_timestamp": strconv.FormatInt(programStart.Unix(), 10),
				"end_timestamp":   strconv.FormatInt(programEnd.Unix(), 10),
				"lang":            "en",
			}},
		})
	}))
	defer upstream.Close()

	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	ctx := context.Background()
	provider, err := store.EnsureProvider(ctx, Config{
		ProviderName:     "test",
		UpstreamBaseURL:  upstream.URL,
		UpstreamUsername: "upstream-user",
		UpstreamPassword: "upstream-secret",
		UserAgent:        "CatalogContractTest",
	})
	if err != nil {
		t.Fatal(err)
	}
	_, err = store.ReplaceCatalog(ctx, provider, 1, nil, func(writer *CatalogTx) error {
		return writer.UpsertMedia(ctx, Media{
			ID:           "1:live:100",
			ProviderID:   1,
			RemoteID:     "100",
			Type:         ContentLive,
			Name:         "News",
			StreamURL:    "http://media.invalid/live/100.ts",
			EPGChannelID: "news",
		})
	})
	if err != nil {
		t.Fatal(err)
	}

	service := NewService(Config{
		UpstreamBaseURL:  upstream.URL,
		UpstreamUsername: "upstream-user",
		UpstreamPassword: "upstream-secret",
		UserAgent:        "CatalogContractTest",
		ReadUsername:     "client",
		ReadPassword:     "secret",
	}, store)
	recorder := httptest.NewRecorder()
	request := httptest.NewRequest(
		http.MethodGet,
		"/v1/media/1:live:100/programs?limit=500&source=simple",
		nil,
	)
	request.SetBasicAuth("client", "secret")
	service.Routes().ServeHTTP(recorder, request)
	if recorder.Code != http.StatusOK {
		t.Fatalf("program response = %d %s", recorder.Code, recorder.Body.String())
	}
	if upstreamQuery.Get("action") != "get_simple_data_table" ||
		upstreamQuery.Get("stream_id") != "100" ||
		upstreamQuery.Has("limit") {
		t.Fatalf("upstream query = %v", upstreamQuery)
	}
	var response ListResponse[Program]
	if err := json.NewDecoder(recorder.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if len(response.Items) != 1 {
		t.Fatalf("program count = %d", len(response.Items))
	}
	program := response.Items[0]
	if program.ID != "program-1" || program.MediaID != "1:live:100" ||
		program.StreamRemoteID != "100" || program.EPGChannelID != "news" ||
		program.Title != "Morning News" || program.Description != "Top stories" ||
		program.StartAt == nil || program.EndAt == nil {
		t.Fatalf("mapped program = %#v", program)
	}
}

func TestSecureEqual(t *testing.T) {
	if !secureEqual("same", "same") || secureEqual("left", "right") {
		t.Fatal("secureEqual returned an invalid result")
	}
}

func TestDestructiveShrinkOverrideQueryIsExplicitAndOneShot(t *testing.T) {
	tests := []struct {
		name    string
		target  string
		want    bool
		wantErr bool
	}{
		{name: "absent", target: "/admin/sync"},
		{name: "true", target: "/admin/sync?allow_destructive_shrink=true", want: true},
		{name: "false", target: "/admin/sync?allow_destructive_shrink=false"},
		{name: "invalid", target: "/admin/sync?allow_destructive_shrink=1", wantErr: true},
		{name: "repeated", target: "/admin/sync?allow_destructive_shrink=true&allow_destructive_shrink=true", wantErr: true},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			request := httptest.NewRequest(http.MethodPost, test.target, nil)
			got, err := strictOptionalQueryBool(request, "allow_destructive_shrink")
			if (err != nil) != test.wantErr || got != test.want {
				t.Fatalf("strictOptionalQueryBool = %t/%v, want %t/error=%t", got, err, test.want, test.wantErr)
			}
		})
	}
}

func TestStatusExposesConfigAndWorkflowCounts(t *testing.T) {
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	service := NewService(Config{
		ReadToken:                   "read-token",
		MinimumCatalogRetainedRatio: 0.725,
	}, store)
	if _, _, err := store.EnqueueWorkflowJob(t.Context(), EnqueueWorkflowJob{
		JobType: "status_test", DedupKey: "status-test", Input: map[string]string{"work_id": "42"},
		AlgorithmVersion: "v1",
	}); err != nil {
		t.Fatal(err)
	}
	recorder := httptest.NewRecorder()
	request := httptest.NewRequest(http.MethodGet, "/v1/status", nil)
	request.Header.Set("Authorization", "Bearer read-token")
	service.Routes().ServeHTTP(recorder, request)
	if recorder.Code != http.StatusOK {
		t.Fatalf("status response = %d %s", recorder.Code, recorder.Body.String())
	}
	var response StatusResponse
	if err := json.NewDecoder(recorder.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if response.Config["minimum_catalog_retained_ratio"] != "0.725" {
		t.Fatalf("visible status config = %#v", response.Config)
	}
	if response.Config["recommendation_refresh_interval"] != "24h0m0s" ||
		response.Config["recommendation_snapshot_lifetime"] != "48h0m0s" ||
		response.Config["recommendation_ai_enabled"] != "false" {
		t.Fatalf("visible recommendation config = %#v", response.Config)
	}
	if response.WorkflowCounts[string(WorkflowJobPending)] != 1 ||
		response.WorkflowCounts[string(WorkflowJobLeased)] != 0 ||
		response.WorkflowCounts[string(WorkflowJobRetryWait)] != 0 ||
		response.WorkflowCounts[string(WorkflowJobSucceeded)] != 0 ||
		response.WorkflowCounts[string(WorkflowJobDead)] != 0 {
		t.Fatalf("visible workflow counts = %#v", response.WorkflowCounts)
	}
	if response.MetadataCounts["facts"] != 0 || response.MetadataCounts["active_facts"] != 0 {
		t.Fatalf("visible metadata counts = %#v", response.MetadataCounts)
	}
	if response.MetadataSources == nil {
		t.Fatal("metadata_sources encoded as null")
	}
}

func TestStatusNeverSerializesPersistedProviderCredentials(t *testing.T) {
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	if _, err := store.EnsureProvider(t.Context(), Config{
		ProviderName:    "legacy-sensitive",
		UpstreamBaseURL: "https://alice:secret@example.invalid/panel?username=alice&password=secret",
	}); err != nil {
		t.Fatal(err)
	}
	service := NewService(Config{ReadToken: "read-token"}, store)
	recorder := httptest.NewRecorder()
	request := httptest.NewRequest(http.MethodGet, "/v1/status", nil)
	request.Header.Set("Authorization", "Bearer read-token")
	service.Routes().ServeHTTP(recorder, request)
	if recorder.Code != http.StatusOK {
		t.Fatalf("status response = %d %s", recorder.Code, recorder.Body.String())
	}
	for _, secret := range []string{"alice", "secret", "username", "password", "/panel"} {
		if strings.Contains(recorder.Body.String(), secret) {
			t.Fatalf("status response leaked provider URL component %q", secret)
		}
	}
	var response StatusResponse
	if err := json.NewDecoder(recorder.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if response.Provider == nil || response.Provider.BaseURL != "https://example.invalid" {
		t.Fatalf("sanitized provider = %#v", response.Provider)
	}
}

func TestStatusExposesBoundedSnapshotFreshnessAndMetadataAggregates(t *testing.T) {
	fixture := newSnapshotFixture(t)
	// Status freshness is evaluated against the serving clock. Keep this HTTP
	// fixture current instead of coupling it to the fixed ranking-test epoch.
	fixture.now = time.Now().UTC().Truncate(time.Millisecond)
	fixture.publishMedia(t, []Media{
		snapshotMovie("status-visible", "Status Visible", "Drama", 2024, 8.2, fixture.now),
	})
	offer := fixture.index(t, "status-visible", CatalogOfferingIndexInput{Popularity: 0.8})
	snapshot := fixture.build(t, "status-observability",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: 10},
	)
	if _, err := fixture.store.UpsertMetadataFacts(t.Context(), []MetadataFact{{
		WorkID: offer.WorkID, Field: MetadataGenres, ValueJSON: json.RawMessage(`["Drama"]`),
		Source: "fixture", SourceRecordID: "status-visible", Confidence: 0.9,
		ObservedAt: fixture.now,
	}}); err != nil {
		t.Fatal(err)
	}
	// Enrichment facts wait for the next daily build; an operator's override
	// marks the profile for a prompt refresh.
	if applied, err := fixture.store.PutMetadataOverride(t.Context(), MetadataOverride{
		WorkID: offer.WorkID, Field: MetadataTitle, ValueJSON: json.RawMessage(`"Status Visible"`),
		UpdatedAt: fixture.now, UpdatedBy: "operator",
	}); err != nil || !applied {
		t.Fatalf("override applied=%t err=%v", applied, err)
	}

	handler := NewService(Config{ReadToken: "read-token"}, fixture.store).Routes()
	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/status", ""))
	if recorder.Code != http.StatusOK {
		t.Fatalf("status response = %d %s", recorder.Code, recorder.Body.String())
	}
	var response StatusResponse
	if err := json.NewDecoder(recorder.Body).Decode(&response); err != nil {
		t.Fatal(err)
	}
	if response.Recommendation == nil || response.Recommendation.SnapshotID != snapshot.SnapshotID ||
		response.Recommendation.FeedRevision != snapshot.Revision || response.Recommendation.Stale ||
		response.Recommendation.RowCount != 1 || response.Recommendation.ItemCount != 1 {
		t.Fatalf("recommendation status = %#v, snapshot = %#v", response.Recommendation, snapshot)
	}
	if response.RecommendationPipeline == nil ||
		response.RecommendationPipeline.ProviderID != fixture.provider.ID ||
		response.RecommendationPipeline.Generation != fixture.provider.Generation ||
		response.RecommendationPipeline.ProfileDirtyRevision != 1 ||
		response.RecommendationPipeline.PublishedDirtyRevision != 0 {
		t.Fatalf("recommendation pipeline status = %#v", response.RecommendationPipeline)
	}
	if response.MetadataCounts["facts"] != 1 || response.MetadataCounts["active_facts"] != 1 ||
		response.MetadataCounts["fact_works"] != 1 {
		t.Fatalf("metadata counts = %#v", response.MetadataCounts)
	}
	plan := snapshotQueryPlan(t, fixture.store.db, recommendationSnapshotStatusSQL, defaultProfileID)
	if strings.Contains(plan, "USE TEMP B-TREE") {
		t.Fatalf("snapshot status plan uses a temporary sort:\n%s", plan)
	}
}

func TestAdminWorkflowInspectionIsPayloadFreeAndRequeueIsExplicit(t *testing.T) {
	dir := t.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "catalog.archive.db"))
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	job, _, err := store.EnqueueWorkflowJob(t.Context(), EnqueueWorkflowJob{
		JobType: "admin_test", Source: "fixture", DedupKey: "safe-dedup",
		Input: map[string]string{"work_id": "private-work"}, AlgorithmVersion: "v1", MaxAttempts: 1,
	})
	if err != nil {
		t.Fatal(err)
	}
	claimed, err := store.ClaimWorkflowJob(t.Context(), "fixture-worker", nil, time.Minute, time.Now().UTC())
	if err != nil || claimed == nil {
		t.Fatalf("claimed job = %#v err=%v", claimed, err)
	}
	if _, err := store.FailWorkflowJob(t.Context(), job.ID, "fixture-worker", claimed.LeaseToken,
		WorkflowFailure{Category: "PERMANENT", Message: "bounded failure", Permanent: true}, time.Now().UTC()); err != nil {
		t.Fatal(err)
	}

	handler := NewService(Config{AdminToken: "admin-token"}, store).Routes()
	request := httptest.NewRequest(http.MethodGet, "/admin/workflows?state=DEAD&limit=10", nil)
	request.Header.Set("Authorization", "Bearer admin-token")
	recorder := httptest.NewRecorder()
	handler.ServeHTTP(recorder, request)
	if recorder.Code != http.StatusOK || !strings.Contains(recorder.Body.String(), `"state":"DEAD"`) ||
		strings.Contains(recorder.Body.String(), "private-work") || strings.Contains(recorder.Body.String(), "lease_token") {
		t.Fatalf("workflow inspection = %d %s", recorder.Code, recorder.Body.String())
	}

	request = httptest.NewRequest(http.MethodPost, fmt.Sprintf("/admin/workflows/%d/requeue", job.ID), nil)
	request.Header.Set("Authorization", "Bearer admin-token")
	recorder = httptest.NewRecorder()
	handler.ServeHTTP(recorder, request)
	if recorder.Code != http.StatusOK || !strings.Contains(recorder.Body.String(), `"requeued":true`) {
		t.Fatalf("workflow requeue = %d %s", recorder.Code, recorder.Body.String())
	}
	request = httptest.NewRequest(http.MethodPost, fmt.Sprintf("/admin/workflows/%d/requeue", job.ID), nil)
	request.Header.Set("Authorization", "Bearer admin-token")
	recorder = httptest.NewRecorder()
	handler.ServeHTTP(recorder, request)
	if recorder.Code != http.StatusConflict {
		t.Fatalf("second workflow requeue = %d %s", recorder.Code, recorder.Body.String())
	}
}
