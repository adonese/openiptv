package main

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
	"time"
)

func browseTestItem(workID, seed, originalLanguage string, rowIndex, rank int) FeedItem {
	params := map[string]string{}
	if seed != "" {
		params["seed_work_id"] = seed
	}
	return FeedItem{
		ID: "item-" + workID, MediaID: "media-" + workID, CanonicalWorkID: workID,
		Kind: ContentSeries, RowIndex: &rowIndex, Rank: &rank, ReasonParameters: params,
		Discovery: &RecommendationDiscoveryMetadata{
			MediaType: ContentSeries, OriginalLanguage: originalLanguage,
			Genres: []string{}, Attributions: []string{},
		},
	}
}

func browseTestSectionSummary(sections []FeedSection) (ids, titles []string, items map[string][]string) {
	items = make(map[string][]string, len(sections))
	for _, section := range sections {
		ids = append(ids, section.ID)
		titles = append(titles, section.Title)
		for _, item := range section.Items {
			items[section.ID] = append(items[section.ID], item.CanonicalWorkID)
		}
	}
	return ids, titles, items
}

func TestShapeBrowseSectionsNamesOneSeedAddsLanguageRowsAndNeverRepeatsAWork(t *testing.T) {
	byw := []FeedItem{
		browseTestItem("a1", "seed-a", "en", 0, 0), browseTestItem("a2", "seed-a", "en", 0, 1),
		browseTestItem("b1", "seed-b", "en", 0, 2), browseTestItem("a3", "seed-a", "en", 0, 3),
		browseTestItem("b2", "seed-b", "en", 0, 4), browseTestItem("a4", "seed-a", "en", 0, 5),
		browseTestItem("a5", "seed-a", "tr", 0, 6), browseTestItem("b3", "seed-b", "en", 0, 7),
		browseTestItem("b4", "seed-b", "en", 0, 8), browseTestItem("c1", "seed-c", "en", 0, 9),
		browseTestItem("c2", "seed-c", "en", 0, 10),
	}
	rows := []browseRankedRow{
		{kind: RowBecauseYouWatched, items: byw},
		{kind: RowYourGenres, items: []FeedItem{
			browseTestItem("y1", "", "en", 1, 0), browseTestItem("y2", "", "en", 1, 1),
			browseTestItem("y3", "", "tr", 1, 2),
		}},
		{kind: RowNewForYou, items: []FeedItem{
			browseTestItem("n1", "", "en", 2, 0), browseTestItem("n2", "", "en", 2, 1),
			browseTestItem("n3", "", "", 2, 2),
		}},
		{kind: RowExplore, items: []FeedItem{
			browseTestItem("e1", "", "tr", 3, 0), browseTestItem("e2", "", "TR", 3, 1),
			browseTestItem("e3", "", "tr-TR", 3, 2), browseTestItem("e4", "", "tur", 3, 3),
			browseTestItem("e5", "", "en", 3, 4), browseTestItem("e6", "", "en-US", 3, 5),
		}},
		{kind: RowDiversePopular, items: []FeedItem{
			browseTestItem("d1", "", "ko", 4, 0), browseTestItem("d2", "", "ko-KR", 4, 1),
			browseTestItem("d3", "", "ko", 4, 2), browseTestItem("d4", "", "ko", 4, 3),
			browseTestItem("d5", "", "en", 4, 4), browseTestItem("d6", "", "ar", 4, 5),
		}},
	}
	if got, want := browseSeedCandidates(rows), []string{"seed-a", "seed-b"}; !reflect.DeepEqual(got, want) {
		t.Fatalf("seed candidates = %v, want %v", got, want)
	}
	sections := shapeBrowseSections(rows, ContentSeries, 4, map[string]string{
		"seed-a": "Seed Alpha", "seed-b": "Seed Beta", "seed-c": "Seed C",
	})
	ids, titles, items := browseTestSectionSummary(sections)
	wantIDs := []string{
		"because_you_watched:seed-a", "your_genres", "explore", "new_for_you",
		"language:ko", "diverse_popular",
	}
	wantTitles := []string{
		"Because you watched Seed Alpha", "Top picks for you", "Explore something different",
		"New series for you", "Korean series", "Popular around the world",
	}
	if !reflect.DeepEqual(ids, wantIDs) || !reflect.DeepEqual(titles, wantTitles) {
		t.Fatalf("sections = %v %v", ids, titles)
	}
	wantItems := map[string][]string{
		"because_you_watched:seed-a": {"a1", "a2", "a3", "a4"},
		// Top picks leads with its own results; other seeds' items follow.
		"your_genres": {"y1", "y2", "y3", "b1"},
		// A warm profile sees discovery third.
		"explore":     {"e1", "e2", "e3", "e4"},
		"new_for_you": {"n1", "n2", "n3"},
		// Explore claimed the Turkish items, so only Korean has enough left.
		"language:ko":     {"d1", "d2", "d3", "d4"},
		"diverse_popular": {"d5", "d6"},
	}
	if !reflect.DeepEqual(items, wantItems) {
		t.Fatalf("items = %v", items)
	}
	seen := make(map[string]string)
	for _, section := range sections {
		if section.NextCursor != "" || section.Semantic != nil {
			t.Fatalf("browse section %s has a cursor or semantic descriptor", section.ID)
		}
		for _, item := range section.Items {
			if previous, duplicate := seen[item.CanonicalWorkID]; duplicate {
				t.Fatalf("work %s appears in %s and %s", item.CanonicalWorkID, previous, section.ID)
			}
			seen[item.CanonicalWorkID] = section.ID
		}
	}
	for _, item := range sections[0].Items {
		if item.ReasonParameters["seed_title"] != "Seed Alpha" || item.ReasonParameters["seed_work_id"] != "seed-a" {
			t.Fatalf("seed row reason parameters = %v", item.ReasonParameters)
		}
	}
	if _, leaked := byw[0].ReasonParameters["seed_title"]; leaked {
		t.Fatal("seed title mutated the shared reconciled item")
	}
	if _, found := sections[1].Items[3].ReasonParameters["seed_title"]; found {
		t.Fatal("a leftover Because You Watched item gained a seed title")
	}
}

func TestShapeBrowseSectionsWithoutSeedTitleOrYourGenres(t *testing.T) {
	rows := []browseRankedRow{
		{kind: RowBecauseYouWatched, items: []FeedItem{
			browseTestItem("a1", "seed-a", "", 0, 0), browseTestItem("a2", "seed-a", "", 0, 1),
			browseTestItem("a3", "seed-a", "", 0, 2), browseTestItem("a4", "seed-a", "", 0, 3),
		}},
		{kind: RowNewForYou, items: []FeedItem{browseTestItem("n1", "", "", 1, 0)}},
	}
	// No title resolved (for example a locked seed): no seed row.
	ids, titles, items := browseTestSectionSummary(shapeBrowseSections(rows, ContentMovie, 20, nil))
	if !reflect.DeepEqual(ids, []string{"because_you_watched", "new_for_you"}) ||
		!reflect.DeepEqual(titles, []string{"Picked for you", "New movies for you"}) ||
		len(items["because_you_watched"]) != 4 {
		t.Fatalf("sections = %v %v %v", ids, titles, items)
	}
}

func TestShapeBrowseSectionsColdProfileOrder(t *testing.T) {
	rows := []browseRankedRow{
		{kind: RowDiversePopular, items: []FeedItem{
			browseTestItem("d1", "", "ar", 0, 0), browseTestItem("d2", "", "ar", 0, 1),
			browseTestItem("d3", "", "en", 0, 2),
		}},
		{kind: RowNewForYou, items: []FeedItem{browseTestItem("n1", "", "en", 1, 0)}},
		{kind: RowExplore, items: []FeedItem{
			browseTestItem("e1", "", "ar", 2, 0), browseTestItem("e2", "", "ar", 2, 1),
			browseTestItem("e3", "", "en", 2, 2),
		}},
	}
	ids, titles, items := browseTestSectionSummary(shapeBrowseSections(rows, "", 20, nil))
	if !reflect.DeepEqual(ids, []string{"new_for_you", "language:ar", "explore", "diverse_popular"}) ||
		!reflect.DeepEqual(titles, []string{"New for you", "Arabic picks", "Explore something different", "Popular around the world"}) ||
		!reflect.DeepEqual(items["language:ar"], []string{"d1", "e1", "d2", "e2"}) {
		t.Fatalf("cold sections = %v %v %v", ids, titles, items)
	}
}

type browseFeedFixture struct {
	*snapshotFixture
	offers map[string]CatalogOfferingRecord
}

func newBrowseFeedFixture(t *testing.T) *browseFeedFixture {
	fixture := newSnapshotFixture(t)
	fixture.now = time.Now().UTC().Truncate(time.Millisecond)
	series := func(remoteID, title string, locked bool) Media {
		media := snapshotMovie(remoteID, title, "Δράμα / Αστυνομική", 2024, 8, fixture.now)
		media.Type, media.DurationMS, media.Locked = ContentSeries, nil, locked
		media.Plot = "Ένας ντετέκτιβ επιστρέφει."
		return media
	}
	media := []Media{
		series("series-seed-alpha", "EN - Seed Alpha", false),
		series("series-seed-locked", "Seed Locked", true),
		snapshotMovie("movie-byw", "Byw Movie", "Drama", 2024, 8, fixture.now),
	}
	for index := range 4 {
		media = append(media, series(fmt.Sprintf("series-alpha-%d", index), fmt.Sprintf("Alpha Pick %d", index), false))
		media = append(media, series(fmt.Sprintf("series-locked-%d", index), fmt.Sprintf("Locked Pick %d", index), false))
	}
	fixture.publishMedia(t, media)
	browse := &browseFeedFixture{snapshotFixture: fixture, offers: make(map[string]CatalogOfferingRecord)}
	for _, item := range media {
		browse.offers[item.RemoteID] = fixture.index(t, item.RemoteID, CatalogOfferingIndexInput{})
	}
	return browse
}

func (fixture *browseFeedFixture) snapshot() MaterializedRecommendationSnapshot {
	item := func(remoteID, seedRemoteID string, rank int) MaterializedRecommendationItem {
		offer := fixture.offers[remoteID]
		params := map[string]string{}
		if seedRemoteID != "" {
			params["seed_work_id"] = fixture.offers[seedRemoteID].WorkID
		}
		return MaterializedRecommendationItem{
			Rank: rank, ItemID: "item-" + remoteID, DeliveryID: "delivery", CanonicalWorkID: offer.WorkID,
			OfferID: offer.OfferID, MediaID: offer.MediaID, ProviderID: offer.ProviderID,
			ReasonCode: ReasonBecauseYouWatched, ReasonParams: params,
			Discovery: &RecommendationDiscoveryMetadata{MediaType: ContentSeries, Genres: []string{}, Attributions: []string{}},
		}
	}
	items := []MaterializedRecommendationItem{item("movie-byw", "series-seed-alpha", 0)}
	for index := range 4 {
		items = append(items,
			item(fmt.Sprintf("series-alpha-%d", index), "series-seed-alpha", 1+2*index),
			item(fmt.Sprintf("series-locked-%d", index), "series-seed-locked", 2+2*index))
	}
	return MaterializedRecommendationSnapshot{
		SnapshotID: "snapshot-browse", ProfileID: defaultProfileID, Revision: 1, ModelVersion: "browse-test",
		GeneratedAt: fixture.now, ExpiresAt: fixture.now.Add(time.Hour),
		Rows: []MaterializedRecommendationRow{{RowIndex: 0, RowID: "row-byw", Kind: RowBecauseYouWatched, Title: "Because You Watched", Items: items}},
	}
}

func TestBrowseLayoutResolvesSeedTitlesScopesContentAndNormalizesCards(t *testing.T) {
	fixture := newBrowseFeedFixture(t)
	alphaWork := fixture.offers["series-alpha-0"].WorkID
	if _, err := fixture.store.UpsertMetadataFacts(t.Context(), []MetadataFact{
		{
			WorkID: alphaWork, Field: MetadataPlot, ValueJSON: json.RawMessage(`"A detective returns home."`),
			Source: tmdbMetadataSourceName, SourceRecordID: "77", SourceVersion: tmdbMetadataAlgorithmVersion,
			Confidence: 0.95, ObservedAt: fixture.now.Add(-time.Hour),
		},
		{
			WorkID: alphaWork, Field: MetadataGenres, ValueJSON: json.RawMessage(`["sci-fi & fantasy","Drama","Crime","Mystery"]`),
			Source: tmdbMetadataSourceName, SourceRecordID: "77", SourceVersion: tmdbMetadataAlgorithmVersion,
			Confidence: 0.95, ObservedAt: fixture.now.Add(-time.Hour),
		},
	}); err != nil {
		t.Fatal(err)
	}
	sections, err := buildMaterializedRecommendationFeed(t.Context(), fixture.store.db, feedOptions{
		ProfileID: defaultProfileID, Limit: 20, ContentType: ContentSeries, Layout: feedLayoutBrowse,
	}, nil, fixture.snapshot())
	if err != nil {
		t.Fatal(err)
	}
	ids, titles, items := browseTestSectionSummary(sections)
	alphaSection := "because_you_watched:" + fixture.offers["series-seed-alpha"].WorkID
	// The locked seed has no title without include_locked, so its items lead
	// the "Picked for you" row instead of naming it.
	if !reflect.DeepEqual(ids, []string{alphaSection, "because_you_watched"}) ||
		!reflect.DeepEqual(titles, []string{"Because you watched Seed Alpha", "Picked for you"}) ||
		len(items[alphaSection]) != 4 || len(items["because_you_watched"]) != 4 {
		t.Fatalf("browse sections = %v %v %v", ids, titles, items)
	}
	for _, section := range sections {
		if section.NextCursor != "" {
			t.Fatalf("browse section %s pages", section.ID)
		}
		for _, item := range section.Items {
			if item.Media == nil || item.Media.Type != ContentSeries {
				t.Fatalf("browse SERIES section %s contains %#v", section.ID, item.Media)
			}
			if item.CanonicalWorkID == alphaWork {
				if item.Media.Plot != "A detective returns home." || item.Media.Genre != "Sci-Fi & Fantasy / Drama / Crime" {
					t.Fatalf("TMDB card metadata = plot %q genre %q", item.Media.Plot, item.Media.Genre)
				}
			} else if item.Media.Plot != "" || item.Media.Genre != "" {
				t.Fatalf("Latin title kept Greek card metadata: plot %q genre %q", item.Media.Plot, item.Media.Genre)
			}
		}
	}

	locked, err := buildMaterializedRecommendationFeed(t.Context(), fixture.store.db, feedOptions{
		ProfileID: defaultProfileID, Limit: 20, ContentType: ContentSeries, Layout: feedLayoutBrowse, IncludeLocked: true,
	}, nil, fixture.snapshot())
	if err != nil {
		t.Fatal(err)
	}
	if ids, titles, _ := browseTestSectionSummary(locked); len(ids) != 2 ||
		!reflect.DeepEqual(titles, []string{"Because you watched Seed Alpha", "Picked for you"}) {
		t.Fatalf("include_locked browse sections = %v %v", ids, titles)
	}
}

func TestAccountBrowseLayoutContract(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	scope, err := store.EnsureAccountScope(t.Context(), "account-browse")
	if err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().Truncate(time.Millisecond)
	recommendedID := stableMediaID(defaultProviderID, ContentMovie, "movie-2")
	if _, err := store.db.ExecContext(t.Context(), `UPDATE media SET added_at=? WHERE id=?`, now.UnixMilli(), recommendedID); err != nil {
		t.Fatal(err)
	}
	offer, err := store.IndexCatalogOffering(t.Context(), CatalogOfferingIndexInput{
		ProviderID: defaultProviderID, MediaID: recommendedID, Popularity: 1, ObservedAt: now,
	})
	if err != nil {
		t.Fatal(err)
	}
	markSnapshotTestOfferingIndexed(t, store, offer)
	if _, err := store.BuildRecommendationSnapshot(t.Context(), RecommendationSnapshotBuildRequest{
		ProfileID: scope.StorageProfileID, ModelVersion: "browse-test-v1", BuildKey: "browse-test",
		GeneratedAt: now, ExpiresAt: now.Add(time.Hour),
		Rows:        []RecommendationSnapshotRowSpec{{Kind: RowDiversePopular, Title: "Around the World", Limit: 10}},
		ProviderIDs: []int64{defaultProviderID},
	}); err != nil {
		t.Fatal(err)
	}
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"viewer": {Subject: "account-browse"}})
	handler := service.Routes()

	for _, target := range []string{
		"/v1/me/home?layout=grid", "/v1/me/home?layout=browse&layout=browse", "/v1/me/home?layout=",
		"/v1/me/recommendations?layout=rows", "/v1/me/recommendations?layout=browse&cursor=abc",
	} {
		if response := performAccountRequest(handler, http.MethodGet, target, "", "viewer"); response.Code != http.StatusBadRequest {
			t.Fatalf("%s status=%d body=%s", target, response.Code, response.Body.String())
		}
	}

	defaultHome := performAccountRequest(handler, http.MethodGet, "/v1/me/home?content_type=MOVIE", "", "viewer")
	browse := performAccountRequest(handler, http.MethodGet, "/v1/me/home?content_type=MOVIE&layout=browse", "", "viewer")
	if defaultHome.Code != http.StatusOK || browse.Code != http.StatusOK {
		t.Fatalf("home status=%d browse status=%d body=%s", defaultHome.Code, browse.Code, browse.Body.String())
	}
	if strings.Contains(defaultHome.Body.String(), `"layout"`) {
		t.Fatalf("default home gained a layout field: %s", defaultHome.Body.String())
	}
	var home AccountHomeResponse
	if err := json.Unmarshal(browse.Body.Bytes(), &home); err != nil {
		t.Fatal(err)
	}
	if home.Layout != feedLayoutBrowse || home.SnapshotID == "" || len(home.Sections) != 1 ||
		home.Sections[0].ID != "diverse_popular" || home.Sections[0].Title != "Popular around the world" ||
		home.Sections[0].NextCursor != "" {
		t.Fatalf("browse home = %+v", home)
	}
	etag := browse.Header().Get("ETag")
	if etag == "" || etag == defaultHome.Header().Get("ETag") {
		t.Fatalf("browse ETag %q must differ from the default %q", etag, defaultHome.Header().Get("ETag"))
	}
	series := performAccountRequest(handler, http.MethodGet, "/v1/me/home?content_type=SERIES&layout=browse", "", "viewer")
	if series.Code != http.StatusOK || series.Header().Get("ETag") == etag {
		t.Fatalf("SERIES browse status=%d ETag=%q", series.Code, series.Header().Get("ETag"))
	}
	request := httptest.NewRequest(http.MethodGet, "/v1/me/home?content_type=MOVIE&layout=browse", nil)
	request.Header.Set("Authorization", "Bearer viewer")
	request.Header.Set("If-None-Match", etag)
	conditional := httptest.NewRecorder()
	handler.ServeHTTP(conditional, request)
	if conditional.Code != http.StatusNotModified || conditional.Header().Get("ETag") != etag {
		t.Fatalf("browse conditional status=%d headers=%v", conditional.Code, conditional.Header())
	}

	recommendations := performAccountRequest(handler, http.MethodGet, "/v1/me/recommendations?layout=browse", "", "viewer")
	var feed AccountFeedResponse
	if recommendations.Code != http.StatusOK || json.Unmarshal(recommendations.Body.Bytes(), &feed) != nil ||
		feed.Layout != feedLayoutBrowse || len(feed.Sections) != 1 || feed.Sections[0].ID != "diverse_popular" {
		t.Fatalf("browse recommendations status=%d body=%s", recommendations.Code, recommendations.Body.String())
	}
}
