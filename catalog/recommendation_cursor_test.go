package main

import (
	"errors"
	"reflect"
	"strings"
	"testing"
	"time"
)

func TestRecommendationCursorPaginatesFrozenSnapshotAfterActiveRotation(t *testing.T) {
	fixture, snapshot := recommendationDiscoveryFixture(t)
	options := feedOptions{ProfileID: defaultProfileID, Limit: 2, ContentType: ContentMovie}
	first, err := fixture.store.Feed(t.Context(), options)
	if err != nil {
		t.Fatal(err)
	}
	firstSection := feedSectionByID(first.Sections, "diverse_popular")
	if firstSection == nil || len(firstSection.Items) != 2 || firstSection.NextCursor == "" {
		t.Fatalf("first recommendation page = %#v", firstSection)
	}
	cursor, err := parseRecommendationCursor(firstSection.NextCursor)
	if err != nil || cursor.SnapshotID != snapshot.SnapshotID || cursor.Offset < 1 {
		t.Fatalf("cursor=%#v err=%v", cursor, err)
	}

	// Publish a newer active snapshot. The cursor must continue the immutable old
	// snapshot rather than silently switching membership between rail pages.
	newGeneratedAt := fixture.now.Add(time.Minute)
	newSnapshot, err := fixture.store.BuildRecommendationSnapshot(t.Context(), RecommendationSnapshotBuildRequest{
		ProfileID: defaultProfileID, ModelVersion: "content-v2", BuildKey: "rotated-active",
		GeneratedAt: newGeneratedAt, ExpiresAt: newGeneratedAt.Add(6 * time.Hour),
		Rows: []RecommendationSnapshotRowSpec{{Kind: RowDiversePopular, Title: "Rotated", Limit: 100}},
	})
	if err != nil || newSnapshot.SnapshotID == snapshot.SnapshotID {
		t.Fatalf("new snapshot=%#v err=%v", newSnapshot, err)
	}

	seen := make(map[string]struct{})
	for _, item := range firstSection.Items {
		seen[item.CanonicalWorkID] = struct{}{}
	}
	next := firstSection.NextCursor
	for pages := 0; next != "" && pages < 10; pages++ {
		parsed, err := parseRecommendationCursor(next)
		if err != nil {
			t.Fatal(err)
		}
		options.RecommendationCursor = parsed
		page, err := fixture.store.Feed(t.Context(), options)
		if err != nil {
			t.Fatal(err)
		}
		if page.SnapshotID != snapshot.SnapshotID {
			t.Fatalf("cursor switched snapshots: got=%s want=%s", page.SnapshotID, snapshot.SnapshotID)
		}
		section := feedSectionByID(page.Sections, "diverse_popular")
		if section == nil {
			t.Fatalf("cursor page sections=%#v", page.Sections)
		}
		for _, item := range section.Items {
			if _, duplicate := seen[item.CanonicalWorkID]; duplicate {
				t.Fatalf("recommendation repeated across pages: %#v", item)
			}
			seen[item.CanonicalWorkID] = struct{}{}
		}
		next = section.NextCursor
	}
	if len(seen) != 6 {
		t.Fatalf("exhausted movie recommendations=%d want=6", len(seen))
	}

	options.ContentType = ContentSeries
	if _, err := fixture.store.Feed(t.Context(), options); err == nil {
		t.Fatal("cursor binding mismatch succeeded")
	} else {
		var stale *StaleRecommendationCursorError
		if !errors.As(err, &stale) {
			t.Fatalf("cursor binding error=%v", err)
		}
	}
}

func TestRecommendationDefaultFeedDoesNotExpandTaxonomy(t *testing.T) {
	for _, warm := range []bool{false, true} {
		t.Run(map[bool]string{false: "cold", true: "warm"}[warm], func(t *testing.T) {
			fixture, _ := recommendationDiscoveryFixture(t)
			if warm {
				seed := fixture.offerByID["movie-ir-1"]
				duration := int64(7_200_000)
				_, err := fixture.store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
					ProfileID: defaultProfileID,
					Events: []InteractionEvent{{
						EventID: "completed-seed", InstallationID: "test-installation", SessionID: "test-session",
						CanonicalWorkID: seed.WorkID, OfferID: seed.OfferID, MediaID: seed.MediaID,
						EventType: InteractionCompletion, EventAt: fixture.now.Add(-time.Hour),
						PositionMS: &duration, DurationMS: &duration,
					}},
				})
				if err != nil {
					t.Fatal(err)
				}
			}
			snapshot := fixture.build(t, "default-feed-taxonomy")
			personalRows := 0
			for _, row := range snapshot.Rows {
				if row.Kind == RowBecauseYouWatched || row.Kind == RowYourGenres {
					personalRows++
				}
			}
			if warm != (personalRows > 0) {
				t.Fatalf("fixture did not exercise requested warm=%v row policy: %#v", warm, snapshot.Rows)
			}
			for _, contentType := range []string{"", ContentMovie, ContentSeries} {
				dimensions := make(map[string]bool)
				for _, section := range materializedRecommendationFeedSections(snapshot, contentType) {
					if section.Semantic != nil {
						dimensions[section.Semantic.Dimension] = true
					}
				}
				if !dimensions[SemanticShelfGenre] || !dimensions[SemanticShelfOriginalLanguage] || !dimensions[SemanticShelfOriginCountry] {
					t.Fatalf("fixture lacks genre/language/country projections for %q: %v", contentType, dimensions)
				}
				feed, err := fixture.store.Feed(t.Context(), feedOptions{
					ProfileID: defaultProfileID, Limit: 20, ContentType: contentType,
				})
				if err != nil {
					t.Fatal(err)
				}
				var wantRows, gotRows, wantWorks, gotWorks []string
				for _, row := range snapshot.Rows {
					before := len(wantWorks)
					for _, item := range row.Items {
						if contentType == "" || item.Discovery.MediaType == contentType {
							wantWorks = append(wantWorks, item.CanonicalWorkID)
						}
					}
					if len(wantWorks) > before {
						wantRows = append(wantRows, strings.ToLower(string(row.Kind)))
					}
				}
				for _, section := range feed.Sections {
					if section.ID == FeedSectionContinuation {
						continue
					}
					if section.Semantic != nil {
						t.Fatalf("default feed expanded taxonomy: %#v", section)
					}
					gotRows = append(gotRows, section.ID)
					for _, item := range section.Items {
						if item.Discovery == nil || (contentType != "" && item.Discovery.MediaType != contentType) {
							t.Fatalf("discovery metadata lost or wrong content type: %#v", item)
						}
						gotWorks = append(gotWorks, item.CanonicalWorkID)
					}
				}
				if !reflect.DeepEqual(gotRows, wantRows) || !reflect.DeepEqual(gotWorks, wantWorks) {
					t.Fatalf("ranked rows/membership/order changed for %q: rows=%v want=%v works=%v want=%v", contentType, gotRows, wantRows, gotWorks, wantWorks)
				}
			}
		})
	}
}

func TestExistingSemanticRecommendationCursorContinuesFrozenSnapshot(t *testing.T) {
	fixture, snapshot := recommendationDiscoveryFixture(t)
	var legacy materializedFeedSection
	for _, section := range materializedRecommendationFeedSections(snapshot, ContentMovie) {
		if section.Semantic != nil && section.Semantic.Dimension == SemanticShelfOriginalLanguage && section.Semantic.Value == "es" {
			legacy = section
		}
	}
	if len(legacy.Items) < 3 {
		t.Fatal("fixture requires a paginated legacy semantic shelf")
	}
	options := feedOptions{ProfileID: defaultProfileID, Limit: 1, ContentType: ContentMovie}
	next := encodeRecommendationCursor(snapshot.SnapshotID, legacy.ID, 1, options)
	newGeneratedAt := fixture.now.Add(time.Minute)
	rotated, err := fixture.store.BuildRecommendationSnapshot(t.Context(), RecommendationSnapshotBuildRequest{
		ProfileID: defaultProfileID, ModelVersion: recommendationPipelineModelVersion, BuildKey: "semantic-cursor-rotation",
		GeneratedAt: newGeneratedAt, ExpiresAt: newGeneratedAt.Add(6 * time.Hour),
		Rows: []RecommendationSnapshotRowSpec{{Kind: RowDiversePopular, Title: "Rotated", Limit: 100}},
	})
	if err != nil || rotated.SnapshotID == snapshot.SnapshotID {
		t.Fatalf("snapshot rotation failed: snapshot=%s err=%v", rotated.SnapshotID, err)
	}
	var got, want []string
	for _, item := range legacy.Items[1:] {
		want = append(want, item.CanonicalWorkID)
	}
	for pages := 0; next != "" && pages < len(legacy.Items); pages++ {
		options.RecommendationCursor, err = parseRecommendationCursor(next)
		if err != nil {
			t.Fatal(err)
		}
		feed, err := fixture.store.Feed(t.Context(), options)
		if err != nil {
			t.Fatal(err)
		}
		section := feedSectionByID(feed.Sections, legacy.ID)
		if feed.SnapshotID != snapshot.SnapshotID || section == nil || section.Semantic == nil {
			t.Fatalf("legacy semantic cursor changed scope: %#v", feed)
		}
		for _, other := range feed.Sections {
			if other.ID != FeedSectionContinuation && other.ID != legacy.ID {
				t.Fatalf("legacy cursor appended unrelated row: %#v", other)
			}
		}
		for _, item := range section.Items {
			if item.SourceSectionID != "diverse_popular" {
				t.Fatalf("legacy cursor lost ranked source: %#v", item)
			}
			got = append(got, item.CanonicalWorkID)
		}
		next = section.NextCursor
	}
	if next != "" || !reflect.DeepEqual(got, want) {
		t.Fatalf("legacy pagination changed membership/order: got=%v want=%v cursor=%q", got, want, next)
	}
}

func TestRecommendationSnapshotRetainsPreciseSemanticProjectionsForExistingCursors(t *testing.T) {
	_, snapshot := recommendationDiscoveryFixture(t)
	for _, contentType := range []string{ContentMovie, ContentSeries} {
		sections := materializedRecommendationFeedSections(snapshot, contentType)
		wanted := map[string]bool{
			SemanticShelfGenre + "\x00drama":         false,
			SemanticShelfOriginalLanguage + "\x00es": false,
			SemanticShelfOriginCountry + "\x00IR":    false,
			SemanticShelfOriginCountry + "\x00MX":    false,
		}
		if contentType == ContentSeries {
			wanted[SemanticShelfOriginalLanguage+"\x00fa"] = false
		}
		for _, section := range sections {
			if section.Semantic == nil {
				continue
			}
			if section.Semantic.ContentType != contentType || len(section.Items) < minimumSemanticShelfItems {
				t.Fatalf("invalid semantic shelf = %#v", section)
			}
			for _, item := range section.Items {
				if item.Discovery == nil || (item.Discovery.OriginCountry != "" &&
					item.Discovery.OriginCountry != strings.ToUpper(item.Discovery.OriginCountry)) {
					t.Fatalf("semantic discovery country is not normalized: %#v", item.Discovery)
				}
			}
			key := section.Semantic.Dimension + "\x00" + section.Semantic.Value
			if _, tracked := wanted[key]; tracked {
				wanted[key] = true
			}
			switch key {
			case SemanticShelfOriginCountry + "\x00IR":
				if section.Title != "From Iran" {
					t.Fatalf("Iran shelf title=%q", section.Title)
				}
			case SemanticShelfOriginCountry + "\x00MX":
				if section.Title != "From Mexico" {
					t.Fatalf("Mexico shelf title=%q", section.Title)
				}
			case SemanticShelfOriginalLanguage + "\x00es":
				if section.Title != "Spanish Picks" {
					t.Fatalf("Spanish shelf title=%q", section.Title)
				}
			}
		}
		for key, found := range wanted {
			if !found {
				t.Errorf("content_type=%s missing semantic shelf %q in %#v", contentType, key, sections)
			}
		}
	}
}

func TestRecommendationCountryShelvesRequireExplicitOriginMetadata(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.now = time.Now().UTC().Truncate(time.Millisecond)
	items := []struct {
		remoteID string
		title    string
		country  string
		tags     []string
	}{
		{"tag-gr-one", "Localized Comedy", "", []string{"REGION:GR"}},
		{"tag-gr-two", "Localized Adventure", "", []string{"REGION:GR"}},
		{"prefix-al-one", "AL - Foreign Drama", "", nil},
		{"prefix-al-two", "AL - Foreign Thriller", "", nil},
		{"origin-gr-one", "Greek Original", "gr", nil},
		{"origin-gr-two", "AL - Greek Export", "GR", []string{"REGION:AL"}},
	}
	media := make([]Media, 0, len(items))
	for _, item := range items {
		media = append(media, snapshotMovie(item.remoteID, item.title, "Drama", 2024, 8, fixture.now))
	}
	fixture.publishMedia(t, media)
	wantCountry := make(map[string]string)
	for _, item := range items {
		offer := fixture.index(t, item.remoteID, CatalogOfferingIndexInput{
			Country: item.country, Tags: item.tags, Genres: []string{"Drama"}, Popularity: 0.9,
		})
		wantCountry[offer.WorkID] = normalizeDiscoveryOriginCountry(item.country)
	}
	snapshot := fixture.build(t, "explicit-origin-country",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: 100},
	)
	seen := make(map[string]bool)
	for _, row := range snapshot.Rows {
		for _, item := range row.Items {
			want, exists := wantCountry[item.CanonicalWorkID]
			if !exists || item.Discovery == nil || item.Discovery.OriginCountry != want {
				t.Fatalf("unexpected country claim for %s: discovery=%#v want=%q", item.CanonicalWorkID, item.Discovery, want)
			}
			seen[item.CanonicalWorkID] = true
		}
	}
	if len(seen) != len(items) {
		t.Fatalf("snapshot retained %d works, want %d", len(seen), len(items))
	}
	sections := materializedRecommendationFeedSections(snapshot, ContentMovie)
	foundOrigin := false
	for _, section := range sections {
		if section.Semantic == nil || section.Semantic.Dimension != SemanticShelfOriginCountry {
			continue
		}
		if section.Semantic.Value != "GR" || section.Title != "From Greece" || len(section.Items) != 2 {
			t.Fatalf("country shelf includes provider territories: %#v", section)
		}
		for _, item := range section.Items {
			if wantCountry[item.CanonicalWorkID] != "GR" {
				t.Fatalf("provider territory promoted to Greek origin: %#v", item)
			}
		}
		foundOrigin = true
	}
	if !foundOrigin {
		t.Fatal("explicit production-country metadata did not produce its shelf")
	}
}

func TestSemanticShelfQuotasCannotStarveSeriesBehindMovieGenres(t *testing.T) {
	movieGenres := []string{
		"action", "adventure", "animation", "comedy", "crime", "documentary",
		"drama", "family", "fantasy", "history", "horror", "mystery",
	}
	discovery := func(mediaType string, genres []string) *RecommendationDiscoveryMetadata {
		return &RecommendationDiscoveryMetadata{MediaType: mediaType, Genres: genres, Attributions: []string{}}
	}
	snapshot := MaterializedRecommendationSnapshot{Rows: []MaterializedRecommendationRow{{
		RowIndex: 0, Kind: RowDiversePopular, Title: "Picks",
		Items: []MaterializedRecommendationItem{
			{ItemID: "movie-1", Discovery: discovery(ContentMovie, movieGenres)},
			{ItemID: "movie-2", Discovery: discovery(ContentMovie, movieGenres)},
			{ItemID: "series-1", Discovery: discovery(ContentSeries, []string{"series-only"})},
			{ItemID: "series-2", Discovery: discovery(ContentSeries, []string{"series-only"})},
		},
	}}}
	foundSeriesGenre := false
	for _, section := range materializedRecommendationFeedSections(snapshot, "") {
		if section.Semantic != nil && section.Semantic.Dimension == SemanticShelfGenre &&
			section.Semantic.ContentType == ContentSeries && section.Semantic.Value == "series-only" {
			foundSeriesGenre = true
		}
	}
	if !foundSeriesGenre {
		t.Fatal("movie genre shelves starved the eligible series genre shelf")
	}
}

func TestSemanticShelvesDiscoverArbitraryCatalogLocalesBeforeGenres(t *testing.T) {
	discovery := &RecommendationDiscoveryMetadata{
		MediaType: ContentMovie, Genres: []string{"drama"},
		OriginalLanguage: "zu", OriginCountry: "ZA", Attributions: []string{},
	}
	snapshot := MaterializedRecommendationSnapshot{Rows: []MaterializedRecommendationRow{{
		Kind: RowDiversePopular, Title: "Around the World",
		Items: []MaterializedRecommendationItem{
			{ItemID: "za-1", Discovery: discovery},
			{ItemID: "za-2", Discovery: discovery},
		},
	}}}
	var dimensions []string
	for _, section := range materializedRecommendationFeedSections(snapshot, ContentMovie) {
		if section.Semantic != nil {
			dimensions = append(dimensions, section.Semantic.Dimension+":"+section.Semantic.Value)
		}
	}
	want := []string{
		SemanticShelfOriginalLanguage + ":zu",
		SemanticShelfOriginCountry + ":ZA",
		SemanticShelfGenre + ":drama",
	}
	if !reflect.DeepEqual(dimensions, want) {
		t.Fatalf("dynamic semantic shelves = %#v, want %#v", dimensions, want)
	}
}

func TestRecommendationCursorParserIsStrict(t *testing.T) {
	options := feedOptions{ContentType: ContentMovie, IncludeLocked: false}
	encoded := encodeRecommendationCursor("snapshot_test", "semantic_test", 12, options)
	parsed, err := parseRecommendationCursor(encoded)
	if err != nil || parsed.Offset != 12 || parsed.Binding != recommendationCursorBinding(options) {
		t.Fatalf("parsed cursor=%#v err=%v", parsed, err)
	}
	for _, value := range []string{"rc1.", "rc2.invalid", encoded + "junk", "rc1.e30"} {
		if _, err := parseRecommendationCursor(value); err == nil {
			t.Fatalf("parseRecommendationCursor(%q) succeeded", value)
		}
	}
}

func recommendationDiscoveryFixture(t *testing.T) (*snapshotFixture, MaterializedRecommendationSnapshot) {
	t.Helper()
	fixture := newSnapshotFixture(t)
	fixture.now = time.Now().UTC().Truncate(time.Millisecond)
	type item struct {
		remoteID  string
		title     string
		mediaType string
		genre     string
		language  string
		country   string
	}
	items := []item{
		{"movie-ir-1", "Iran Drama One", ContentMovie, "Drama", "es", "IR"},
		{"movie-ir-2", "Iran Drama Two", ContentMovie, "Drama", "es", "IR"},
		{"movie-mx-1", "Mexico Comedy One", ContentMovie, "Comedy", "es", "MX"},
		{"movie-mx-2", "Mexico Comedy Two", ContentMovie, "Comedy", "es", "MX"},
		{"movie-us-1", "Action One", ContentMovie, "Action", "en", "US"},
		{"movie-us-2", "Action Two", ContentMovie, "Action", "en", "US"},
		{"series-ir-1", "Iran Series One", ContentSeries, "Drama", "fa", "IR"},
		{"series-ir-2", "Iran Series Two", ContentSeries, "Drama", "fa", "IR"},
		{"series-mx-1", "Mexico Series One", ContentSeries, "Drama", "es", "MX"},
		{"series-mx-2", "Mexico Series Two", ContentSeries, "Drama", "es", "MX"},
	}
	media := make([]Media, 0, len(items))
	for index, value := range items {
		addedAt := fixture.now.Add(-time.Duration(index+1) * 24 * time.Hour)
		entry := snapshotMovie(value.remoteID, value.title, value.genre, 2020+index%5, 7.5+float64(index%3)/10, addedAt)
		entry.Type = value.mediaType
		if value.mediaType == ContentSeries {
			entry.DurationMS = nil
		}
		media = append(media, entry)
	}
	fixture.publishMedia(t, media)
	for index, value := range items {
		fixture.index(t, value.remoteID, CatalogOfferingIndexInput{
			Genres: []string{value.genre}, Language: value.language, Country: value.country,
			Popularity: 0.9 - float64(index)/100,
		})
	}
	snapshot := fixture.build(t, "semantic-discovery",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: 100},
	)
	return fixture, snapshot
}

func feedSectionByID(sections []FeedSection, id string) *FeedSection {
	for index := range sections {
		if sections[index].ID == id {
			return &sections[index]
		}
	}
	return nil
}
