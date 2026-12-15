package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"path/filepath"
	"reflect"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type snapshotFixture struct {
	store     *Store
	dbPath    string
	provider  Provider
	now       time.Time
	offerByID map[string]CatalogOfferingRecord
}

func newSnapshotFixture(t *testing.T) *snapshotFixture {
	t.Helper()
	ctx := context.Background()
	dbPath := filepath.Join(t.TempDir(), "catalog.db")
	store, err := openSQLiteTestStore(dbPath, "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	if err := InstallRecommendationSnapshotSchema(ctx, store.db); err != nil {
		t.Fatal(err)
	}
	provider, err := store.EnsureProvider(ctx, Config{
		ProviderName: "snapshot-test", UpstreamBaseURL: "http://example.invalid",
		UpstreamUsername: "user", UpstreamPassword: "pass", UserAgent: "snapshot-test",
	})
	if err != nil {
		t.Fatal(err)
	}
	return &snapshotFixture{
		store: store, dbPath: dbPath, provider: provider,
		now:       time.Date(2026, 8, 13, 12, 0, 0, 0, time.UTC),
		offerByID: make(map[string]CatalogOfferingRecord),
	}
}

func (fixture *snapshotFixture) publishMedia(t *testing.T, media []Media) {
	t.Helper()
	fixture.provider = fixture.publishProviderMedia(t, fixture.provider, media)
}

func (fixture *snapshotFixture) publishProviderMedia(t *testing.T, provider Provider, media []Media) Provider {
	t.Helper()
	ctx := context.Background()
	generation, err := fixture.store.NextGeneration(ctx, provider.ID)
	if err != nil {
		t.Fatal(err)
	}
	categories := []Category{
		{ProviderID: provider.ID, RemoteID: "movies", Type: ContentMovie, Name: "Movies"},
		{ProviderID: provider.ID, RemoteID: "series", Type: ContentSeries, Name: "Series"},
	}
	_, err = fixture.store.ReplaceCatalog(ctx, provider, generation, categories, func(writer *CatalogTx) error {
		for _, item := range media {
			item.ProviderID = provider.ID
			if item.ID == "" {
				item.ID = stableMediaID(provider.ID, item.Type, item.RemoteID)
			}
			if item.CategoryRemoteID == "" {
				if item.Type == ContentSeries {
					item.CategoryRemoteID = "series"
				} else {
					item.CategoryRemoteID = "movies"
				}
			}
			if err := writer.UpsertMedia(ctx, item); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	provider.Generation = generation
	return provider
}

func (fixture *snapshotFixture) addProvider(t *testing.T, providerID int64, name string) Provider {
	t.Helper()
	createdAt := fixture.now.UnixMilli()
	_, err := fixture.store.db.ExecContext(context.Background(), `
		INSERT INTO providers(id, name, type, base_url, user_agent, generation, created_at, updated_at)
		VALUES(?, ?, 'XTREAM', 'http://example.invalid', 'snapshot-test', 0, ?, ?)
	`, providerID, name, createdAt, createdAt)
	if err != nil {
		t.Fatal(err)
	}
	return Provider{ID: providerID, Name: name, Type: "XTREAM", BaseURL: "http://example.invalid", CreatedAt: fixture.now, UpdatedAt: fixture.now}
}

func (fixture *snapshotFixture) index(t *testing.T, remoteID string, input CatalogOfferingIndexInput) CatalogOfferingRecord {
	t.Helper()
	input.ProviderID = fixture.provider.ID
	if input.MediaID == "" {
		mediaType := ContentMovie
		if strings.HasPrefix(remoteID, "series-") {
			mediaType = ContentSeries
		}
		input.MediaID = stableMediaID(fixture.provider.ID, mediaType, remoteID)
	}
	if input.ObservedAt.IsZero() {
		input.ObservedAt = fixture.now
	}
	offer, err := fixture.store.IndexCatalogOffering(context.Background(), input)
	if err != nil {
		t.Fatal(err)
	}
	markSnapshotTestOfferingIndexed(t, fixture.store, offer)
	fixture.offerByID[remoteID] = offer
	return offer
}

// Snapshot unit tests that bypass the durable pipeline explicitly establish
// the same accepted-index invariant that a successful pipeline page records.
func markSnapshotTestOfferingIndexed(t *testing.T, store *Store, offer CatalogOfferingRecord) {
	t.Helper()
	nowMS := time.Now().UTC().UnixMilli()
	result, err := store.db.ExecContext(t.Context(), `
		UPDATE recommendation_catalog_index_state
		SET state='INDEXED', indexed_source_hash=observed_source_hash,
			index_algorithm_version=?, canonical_match_algorithm_version=?,
			work_id=?, offer_id=?,
			indexed_generation=(SELECT generation FROM media WHERE id=?),
			review_reason='', indexed_at=?, updated_at=?
		WHERE provider_id=? AND media_id=?
	`, recommendationIndexAlgorithmVersion, offer.MatchAlgorithmVersion,
		offer.WorkID, offer.OfferID, offer.MediaID, nowMS, nowMS, offer.ProviderID, offer.MediaID)
	if err != nil {
		t.Fatal(err)
	}
	changed, err := result.RowsAffected()
	if err != nil || changed != 1 {
		t.Fatalf("mark snapshot test offering indexed changed=%d err=%v", changed, err)
	}
}

func snapshotMovie(remoteID, title, genre string, year int, rating float64, addedAt time.Time) Media {
	duration := int64(7_200_000)
	return Media{
		RemoteID: remoteID, Type: ContentMovie, Name: title, Genre: genre,
		Year: &year, Rating: &rating, DurationMS: &duration, AddedAt: &addedAt,
	}
}

func (fixture *snapshotFixture) build(t *testing.T, key string, rows ...RecommendationSnapshotRowSpec) MaterializedRecommendationSnapshot {
	t.Helper()
	snapshot, err := fixture.store.BuildRecommendationSnapshot(context.Background(), RecommendationSnapshotBuildRequest{
		ProfileID: defaultProfileID, ModelVersion: "content-v1", BuildKey: key,
		GeneratedAt: fixture.now, ExpiresAt: fixture.now.Add(6 * time.Hour), Rows: rows,
	})
	if err != nil {
		t.Fatal(err)
	}
	return snapshot
}

func TestCanonicalOfferingPersistenceIsConservativeAndProviderOwnedMediaIsUntouched(t *testing.T) {
	fixture := newSnapshotFixture(t)
	providerGenre := "Provider Science Fiction"
	fixture.publishMedia(t, []Media{
		snapshotMovie("original", "The Signal", providerGenre, 2024, 7.2, fixture.now.Add(-10*24*time.Hour)),
		snapshotMovie("duplicate", "The Signal!", providerGenre, 2024, 8.1, fixture.now.Add(-5*24*time.Hour)),
		snapshotMovie("remake", "The Signal", "Drama", 2007, 6.5, fixture.now.Add(-100*24*time.Hour)),
	})
	first := fixture.index(t, "original", CatalogOfferingIndexInput{
		Language: "en-US", Genres: []string{"Science Fiction"}, Tags: []string{"Space"},
		ExternalIDs: []ExternalIdentity{{Source: "tmdb", ID: "700"}}, Popularity: 0.72,
	})
	duplicate := fixture.index(t, "duplicate", CatalogOfferingIndexInput{
		Language: "en", Genres: []string{"Sci-Fi"}, ExternalIDs: []ExternalIdentity{{Source: "tmdb", ID: "700"}},
	})
	remake := fixture.index(t, "remake", CatalogOfferingIndexInput{Language: "en"})
	if first.WorkID != duplicate.WorkID {
		t.Fatalf("duplicate offers split works: first=%s duplicate=%s", first.WorkID, duplicate.WorkID)
	}
	if duplicate.MatchMethod != CanonicalMatchExternalID {
		t.Fatalf("duplicate match method = %q", duplicate.MatchMethod)
	}
	if remake.WorkID == first.WorkID {
		t.Fatalf("remake was silently merged into %s", first.WorkID)
	}
	var works, offers int
	if err := fixture.store.db.QueryRow(`SELECT COUNT(*) FROM content_works`).Scan(&works); err != nil {
		t.Fatal(err)
	}
	if err := fixture.store.db.QueryRow(`SELECT COUNT(*) FROM catalog_offerings`).Scan(&offers); err != nil {
		t.Fatal(err)
	}
	if works != 2 || offers != 3 {
		t.Fatalf("work/offer count = %d/%d, want 2/3", works, offers)
	}
	var persistedProviderGenre string
	if err := fixture.store.db.QueryRow(`SELECT genre FROM media WHERE id=?`, first.MediaID).Scan(&persistedProviderGenre); err != nil {
		t.Fatal(err)
	}
	if persistedProviderGenre != providerGenre {
		t.Fatalf("provider media genre overwritten = %q", persistedProviderGenre)
	}
	var featureJSON string
	if err := fixture.store.db.QueryRow(`SELECT genres_json FROM content_works WHERE work_id=?`, first.WorkID).Scan(&featureJSON); err != nil {
		t.Fatal(err)
	}
	for _, value := range []string{"provider science fiction", "science fiction", "sci-fi"} {
		if !strings.Contains(featureJSON, value) {
			t.Fatalf("merged feature JSON %s misses %q", featureJSON, value)
		}
	}
}

func TestCanonicalIdentityWithoutYearDoesNotAggressivelyMerge(t *testing.T) {
	fixture := newSnapshotFixture(t)
	zero := 0
	fixture.publishMedia(t, []Media{
		snapshotMovie("unknown-a", "Drift", "Drama", zero, 7, fixture.now),
		snapshotMovie("unknown-b", "Drift", "Drama", zero, 7, fixture.now),
	})
	left := fixture.index(t, "unknown-a", CatalogOfferingIndexInput{})
	right := fixture.index(t, "unknown-b", CatalogOfferingIndexInput{})
	if left.WorkID == right.WorkID {
		t.Fatalf("yearless titles were silently merged into %s", left.WorkID)
	}
}

func TestCanonicalIdentityNormalizesKnownExternalSourceAliasesAndNumericIDs(t *testing.T) {
	decision := MatchCanonicalWork(CanonicalIdentityInput{
		MediaType: ContentMovie, Title: "Normalized External ID", Year: 2024,
		ExternalIDs: []ExternalIdentity{{Source: "TheMovieDB", ID: "000123"}},
	}, []CanonicalWorkIdentity{{
		WorkID: "existing-work",
		CanonicalIdentityInput: CanonicalIdentityInput{
			MediaType: ContentMovie, Title: "Different Provider Title", Year: 2024,
			ExternalIDs: []ExternalIdentity{{Source: "tmdb", ID: "123"}},
		},
	}})
	if decision.WorkID != "existing-work" || decision.Method != CanonicalMatchExternalID {
		t.Fatalf("normalized external identity decision = %#v", decision)
	}
}

func TestDefaultRecommendationRowsOmitSingleItemShelves(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("singleton", "Singleton", "Drama", 2024, 8, fixture.now),
	})
	fixture.index(t, "singleton", CatalogOfferingIndexInput{Genres: []string{"Drama"}, Popularity: 0.8})
	snapshot := fixture.build(t, "default-singleton")
	if len(snapshot.Rows) != 0 {
		t.Fatalf("default snapshot exposed a one-item shelf: %#v", snapshot.Rows)
	}
}

func TestSnapshotCandidatesReserveSpaceForCatalogDiscoveredLocales(t *testing.T) {
	fixture := newSnapshotFixture(t)
	media := make([]Media, 0, 31)
	for index := range 25 {
		remoteID := fmt.Sprintf("global-%02d", index)
		media = append(media, snapshotMovie(
			remoteID, "Global "+remoteID, "Drama", 2010, 9,
			fixture.now.Add(-time.Duration(index)*time.Hour),
		))
	}
	for index := range 6 {
		remoteID := fmt.Sprintf("locale-%02d", index)
		media = append(media, snapshotMovie(
			remoteID, "Locale "+remoteID, "Drama", 2010, 6,
			fixture.now.Add(-time.Duration(100+index)*time.Hour),
		))
	}
	fixture.publishMedia(t, media)
	for index, item := range media {
		input := CatalogOfferingIndexInput{Genres: []string{"Drama"}, Popularity: 0.9}
		if strings.HasPrefix(item.RemoteID, "locale-") {
			input.Popularity = 0.05
			if index%2 == 0 {
				input.Country = "ZA"
			} else {
				input.Country = "CL"
			}
		}
		fixture.index(t, item.RemoteID, input)
	}

	works, _, err := fixture.store.loadSnapshotCandidates(t.Context(), RecommendationSnapshotBuildRequest{
		GeneratedAt: fixture.now, CandidateLimit: 20, ProviderIDs: []int64{fixture.provider.ID},
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	locales := map[string]int{}
	for _, work := range works {
		if work.Country != "" {
			locales[work.Country]++
		}
	}
	if locales["ZA"] == 0 || locales["CL"] == 0 {
		t.Fatalf("dynamic locale reserve = %#v; candidates=%d", locales, len(works))
	}
	if len(works) != 20 {
		t.Fatalf("candidate backfill returned %d works, want 20", len(works))
	}
}

func TestPersonalizedCoreIsStableWithinADayAndRefreshesNightly(t *testing.T) {
	item := func(workID string) plannedSnapshotItem {
		return plannedSnapshotItem{Ranked: RankedRecommendation{WorkID: workID}}
	}
	generatedAt := time.Date(2026, 8, 25, 4, 0, 0, 0, time.UTC)
	rows := []plannedSnapshotRow{
		{
			Spec:  RecommendationSnapshotRowSpec{Kind: RowBecauseYouWatched},
			Items: []plannedSnapshotItem{item("new"), item("old-b"), item("old-a"), item("tail")},
		},
		{
			Spec:  RecommendationSnapshotRowSpec{Kind: RowExplore},
			Items: []plannedSnapshotItem{item("explore-new"), item("explore-old")},
		},
	}
	previous := MaterializedRecommendationSnapshot{
		SnapshotID: "previous", GeneratedAt: generatedAt.Add(-time.Hour),
		Rows: []MaterializedRecommendationRow{{
			Kind: RowBecauseYouWatched,
			Items: []MaterializedRecommendationItem{
				{CanonicalWorkID: "old-a"},
				{CanonicalWorkID: "unavailable"},
				{CanonicalWorkID: "old-b"},
			},
		}},
	}
	stable := stabilizePersonalizedRecommendationRows(rows, previous, generatedAt, 2)
	got := make([]string, 0, len(stable[0].Items))
	for _, planned := range stable[0].Items {
		got = append(got, planned.Ranked.WorkID)
	}
	if !reflect.DeepEqual(got, []string{"old-a", "old-b", "new", "tail"}) {
		t.Fatalf("same-day core = %#v", got)
	}
	if !reflect.DeepEqual(stable[1], rows[1]) {
		t.Fatalf("exploration row was stabilized: got=%#v want=%#v", stable[1], rows[1])
	}
	refreshed := stabilizePersonalizedRecommendationRows(rows, previous, generatedAt.Add(24*time.Hour), 2)
	if !reflect.DeepEqual(refreshed, rows) {
		t.Fatalf("next-day rows remained sticky: got=%#v want=%#v", refreshed, rows)
	}
}

func TestSnapshotPlannerDeduplicatesProviderEditionsByTitleTypeAndYear(t *testing.T) {
	first := recommendationWork("wire-one", "Crime / Drama")
	first.Title = "SC - The Wire (2002) (US)"
	first.Year = 2002
	second := recommendationWork("wire-two", "Crime / Drama")
	second.Title = "EN - The Wire"
	second.Year = 2002
	remake := recommendationWork("wire-remake", "Drama")
	remake.Title = "The Wire"
	remake.Year = 2026
	workByID := map[string]RecommendationWorkFeatures{
		first.WorkID: first, second.WorkID: second, remake.WorkID: remake,
	}
	offers := map[string]snapshotOffer{
		first.WorkID:  {OfferID: "offer-one", WorkID: first.WorkID},
		second.WorkID: {OfferID: "offer-two", WorkID: second.WorkID},
		remake.WorkID: {OfferID: "offer-remake", WorkID: remake.WorkID},
	}
	rows, err := planRecommendationSnapshotRows(t.Context(), RecommendationSnapshotBuildRequest{
		GeneratedAt: recommendationTestNow(), Weights: DefaultRecommendationWeights(),
		Rows: []RecommendationSnapshotRowSpec{{Kind: RowDiversePopular, Title: "Picks", Limit: 3}},
	}, TasteProfile{}, []RecommendationWorkFeatures{first, second, remake}, workByID, offers)
	if err != nil {
		t.Fatal(err)
	}
	if len(rows) != 1 || len(rows[0].Items) != 2 {
		t.Fatalf("edition-deduplicated rows = %#v", rows)
	}
	seenYears := map[int]bool{}
	for _, planned := range rows[0].Items {
		seenYears[planned.Features.Year] = true
	}
	if !seenYears[2002] || !seenYears[2026] {
		t.Fatalf("edition years = %#v", seenYears)
	}
}

func TestCrossProviderOffersDeduplicateAndProviderFilterSelectsMatchingOffer(t *testing.T) {
	fixture := newSnapshotFixture(t)
	secondProvider := fixture.addProvider(t, 2, "second")
	firstMedia := snapshotMovie("shared-one", "Shared Work", "Drama", 2024, 8.5, fixture.now.Add(-time.Hour))
	secondMedia := snapshotMovie("shared-two", "Shared Work!", "Drama", 2024, 8.3, fixture.now.Add(-2*time.Hour))
	fixture.publishMedia(t, []Media{firstMedia})
	secondProvider = fixture.publishProviderMedia(t, secondProvider, []Media{secondMedia})
	first := fixture.index(t, "shared-one", CatalogOfferingIndexInput{
		Genres: []string{"Drama"}, Popularity: 0.9,
		ExternalIDs: []ExternalIdentity{{Source: "tmdb", ID: "shared-900"}},
	})
	second, err := fixture.store.IndexCatalogOffering(context.Background(), CatalogOfferingIndexInput{
		ProviderID: secondProvider.ID,
		MediaID:    stableMediaID(secondProvider.ID, ContentMovie, secondMedia.RemoteID),
		Genres:     []string{"Drama"}, Popularity: 0.9, ObservedAt: fixture.now,
		ExternalIDs: []ExternalIdentity{{Source: "tmdb", ID: "shared-900"}},
	})
	if err != nil {
		t.Fatal(err)
	}
	markSnapshotTestOfferingIndexed(t, fixture.store, second)
	if first.WorkID != second.WorkID || first.OfferID == second.OfferID {
		t.Fatalf("cross-provider identity = first %#v second %#v", first, second)
	}
	snapshot, err := fixture.store.BuildRecommendationSnapshot(context.Background(), RecommendationSnapshotBuildRequest{
		ProfileID: defaultProfileID, ModelVersion: "content-v1", BuildKey: "provider-two-only",
		GeneratedAt: fixture.now, ExpiresAt: fixture.now.Add(time.Hour),
		ProviderIDs: []int64{secondProvider.ID},
		Rows:        []RecommendationSnapshotRowSpec{{Kind: RowDiversePopular, Title: "Picks", Limit: 10}},
	})
	if err != nil {
		t.Fatal(err)
	}
	if len(snapshot.Rows) != 1 || len(snapshot.Rows[0].Items) != 1 {
		t.Fatalf("provider-filtered snapshot = %#v", snapshot)
	}
	item := snapshot.Rows[0].Items[0]
	if item.CanonicalWorkID != first.WorkID || item.OfferID != second.OfferID || item.ProviderID != secondProvider.ID {
		t.Fatalf("provider-filtered item = %#v", item)
	}
}

func TestRecommendationOfferPlaybackHealthIgnoresDelayedAndDuplicateOutcomes(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("health", "Health", "Drama", 2024, 8, fixture.now),
	})
	offer := fixture.index(t, "health", CatalogOfferingIndexInput{Genres: []string{"Drama"}})
	ctx := context.Background()

	firstFailure := fixture.now.Add(time.Minute)
	if err := fixture.store.RecordRecommendationOfferPlayback(ctx, offer.OfferID, false, firstFailure); err != nil {
		t.Fatal(err)
	}
	// Retrying the same failure must not inflate the consecutive count.
	if err := fixture.store.RecordRecommendationOfferPlayback(ctx, offer.OfferID, false, firstFailure); err != nil {
		t.Fatal(err)
	}
	success := fixture.now.Add(2 * time.Minute)
	if err := fixture.store.RecordRecommendationOfferPlayback(ctx, offer.OfferID, true, success); err != nil {
		t.Fatal(err)
	}
	// Offline delivery can place an older failure after a newer success. It must
	// not make the healthy offer look broken again.
	if err := fixture.store.RecordRecommendationOfferPlayback(ctx, offer.OfferID, false, firstFailure.Add(30*time.Second)); err != nil {
		t.Fatal(err)
	}

	var lastSuccess, lastFailure sql.NullInt64
	var consecutive int
	if err := fixture.store.db.QueryRowContext(ctx, `
		SELECT last_playback_success_at, last_playback_failure_at, consecutive_playback_failures
		FROM catalog_offerings WHERE offer_id=?
	`, offer.OfferID).Scan(&lastSuccess, &lastFailure, &consecutive); err != nil {
		t.Fatal(err)
	}
	if !lastSuccess.Valid || lastSuccess.Int64 != success.UnixMilli() {
		t.Fatalf("last success = %#v, want %d", lastSuccess, success.UnixMilli())
	}
	if !lastFailure.Valid || lastFailure.Int64 != firstFailure.UnixMilli() {
		t.Fatalf("last failure = %#v, want %d", lastFailure, firstFailure.UnixMilli())
	}
	if consecutive != 0 {
		t.Fatalf("consecutive failures = %d, want 0", consecutive)
	}
	if err := fixture.store.RecordRecommendationOfferPlayback(ctx, "missing-offer", true, fixture.now); !errors.Is(err, ErrCatalogOfferingNotFound) {
		t.Fatalf("missing offer error = %v", err)
	}
}

func TestColdSnapshotIsDeterministicDiverseAndDeduplicatesOffersAcrossRows(t *testing.T) {
	fixture := newSnapshotFixture(t)
	media := []Media{
		snapshotMovie("zeta", "Zeta", "Science Fiction", 2024, 8.6, fixture.now.Add(-2*24*time.Hour)),
		snapshotMovie("alpha", "Alpha", "Drama", 2023, 9.1, fixture.now.Add(-10*24*time.Hour)),
		snapshotMovie("bravo", "Bravo", "Comedy", 2022, 7.9, fixture.now.Add(-20*24*time.Hour)),
		snapshotMovie("charlie", "Charlie", "Documentary", 2021, 8.2, fixture.now.Add(-40*24*time.Hour)),
		snapshotMovie("zeta-copy", "Zeta", "Science Fiction", 2024, 8.4, fixture.now.Add(-3*24*time.Hour)),
	}
	fixture.publishMedia(t, media)
	for index, item := range media {
		input := CatalogOfferingIndexInput{
			Genres: []string{item.Genre}, Popularity: float64(8-index) / 10,
			ExternalIDs: []ExternalIdentity{{Source: "tmdb", ID: item.RemoteID}},
		}
		if item.RemoteID == "zeta-copy" {
			input.ExternalIDs = []ExternalIdentity{{Source: "tmdb", ID: "zeta"}}
		}
		fixture.index(t, item.RemoteID, input)
	}
	rowSpecs := []RecommendationSnapshotRowSpec{
		{Kind: RowDiversePopular, Title: "Diverse Popular Picks", Limit: 2},
		{Kind: RowExplore, Title: "Explore", Limit: 3},
	}
	first := fixture.build(t, "cold-build", rowSpecs...)
	second := fixture.build(t, "cold-build", rowSpecs...)
	if !reflect.DeepEqual(first, second) {
		t.Fatalf("idempotent build changed snapshot:\nfirst=%#v\nsecond=%#v", first, second)
	}
	if first.SnapshotID == "" || first.Revision != 1 || len(first.Rows) != 2 {
		t.Fatalf("cold snapshot = %#v", first)
	}
	seenWorks := make(map[string]struct{})
	seenItems := make(map[string]struct{})
	var deliveryID string
	var order []string
	for _, row := range first.Rows {
		for _, item := range row.Items {
			if _, duplicate := seenWorks[item.CanonicalWorkID]; duplicate {
				t.Fatalf("canonical work %s appears across rows", item.CanonicalWorkID)
			}
			seenWorks[item.CanonicalWorkID] = struct{}{}
			if _, duplicate := seenItems[item.ItemID]; duplicate {
				t.Fatalf("item ID %s is duplicated", item.ItemID)
			}
			seenItems[item.ItemID] = struct{}{}
			if deliveryID == "" {
				deliveryID = item.DeliveryID
			} else if item.DeliveryID != deliveryID {
				t.Fatalf("delivery IDs differ: %s != %s", item.DeliveryID, deliveryID)
			}
			if item.ReasonCode != ReasonDiversePopular && item.ReasonCode != ReasonExplore {
				t.Fatalf("cold reason = %q", item.ReasonCode)
			}
			wantActions := []string{"PLAY", "DETAILS", "MORE_LIKE_THIS", "NOT_INTERESTED", "ALREADY_WATCHED"}
			if !reflect.DeepEqual(item.AllowedActions, wantActions) {
				t.Fatalf("actions = %#v", item.AllowedActions)
			}
			order = append(order, item.MediaID)
		}
	}
	if len(seenWorks) != 4 {
		t.Fatalf("cold unique work count = %d, want 4", len(seenWorks))
	}
	if reflect.DeepEqual(order, sortStringsCopy(order)) {
		t.Fatalf("cold ordering looks alphabetical: %#v", order)
	}
	var zetaOffers int
	if err := fixture.store.db.QueryRow(`
		SELECT COUNT(*) FROM catalog_offerings WHERE work_id=?
	`, fixture.offerByID["zeta"].WorkID).Scan(&zetaOffers); err != nil {
		t.Fatal(err)
	}
	if zetaOffers != 2 {
		t.Fatalf("zeta provider offers = %d, want 2", zetaOffers)
	}
}

func TestSnapshotBuildPropagatesRankingDeadlineWithoutPublishing(t *testing.T) {
	fixture := newSnapshotFixture(t)
	media := make([]Media, 20)
	for index := range media {
		media[index] = snapshotMovie(
			fmt.Sprintf("deadline-%02d", index),
			fmt.Sprintf("Deadline Candidate %02d", index),
			fmt.Sprintf("Genre %02d", index%7),
			2020+index%5,
			6.5+float64(index%20)/10,
			fixture.now.Add(-time.Duration(index+1)*24*time.Hour),
		)
	}
	fixture.publishMedia(t, media)
	for index, item := range media {
		fixture.index(t, item.RemoteID, CatalogOfferingIndexInput{
			Genres: []string{item.Genre},
			Tags:   []string{fmt.Sprintf("tag-%02d", index%11)},
			ExternalIDs: []ExternalIdentity{{
				Source: "tmdb", ID: fmt.Sprintf("deadline-%02d", index),
			}},
			Popularity: float64(index%10) / 10,
		})
	}

	// Database work completes while Done remains open. The deterministic test
	// context reaches its deadline only after enough explicit CPU-loop checks
	// to put the build inside ranking/diversification.
	ctx := newCancelAfterChecksContext(20)
	_, err := fixture.store.BuildRecommendationSnapshot(ctx, RecommendationSnapshotBuildRequest{
		ProfileID: defaultProfileID, ModelVersion: "content-v1", BuildKey: "ranking-deadline",
		GeneratedAt: fixture.now, ExpiresAt: fixture.now.Add(time.Hour), CandidateLimit: len(media),
		Rows: []RecommendationSnapshotRowSpec{{Kind: RowDiversePopular, Title: "Picks", Limit: 15}},
	})
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("snapshot build deadline error = %v", err)
	}
	if checks := ctx.checks.Load(); checks < 20 {
		t.Fatalf("snapshot build stopped before exercising cooperative rank checks: %d", checks)
	}
	var snapshots int
	if err := fixture.store.db.QueryRowContext(context.Background(), `SELECT COUNT(*) FROM recommendation_snapshots`).Scan(&snapshots); err != nil {
		t.Fatal(err)
	}
	if snapshots != 0 {
		t.Fatalf("deadline published or persisted %d partial snapshots", snapshots)
	}
}

func TestWarmSnapshotUsesHistoryAndRedactsLockedSeed(t *testing.T) {
	fixture := newSnapshotFixture(t)
	locked := snapshotMovie("locked-seed", "Secret Locked Title", "Science Fiction", 2020, 9, fixture.now.Add(-100*24*time.Hour))
	locked.Locked = true
	fixture.publishMedia(t, []Media{
		locked,
		snapshotMovie("scifi", "Orbit", "Science Fiction", 2024, 8.5, fixture.now.Add(-2*24*time.Hour)),
		snapshotMovie("drama", "Letters", "Drama", 2024, 9.4, fixture.now.Add(-2*24*time.Hour)),
	})
	seed := fixture.index(t, "locked-seed", CatalogOfferingIndexInput{Genres: []string{"Science Fiction"}, Popularity: 0.9})
	scifi := fixture.index(t, "scifi", CatalogOfferingIndexInput{Genres: []string{"Science Fiction"}, Popularity: 0.4})
	fixture.index(t, "drama", CatalogOfferingIndexInput{Genres: []string{"Drama"}, Popularity: 0.8})
	duration := int64(7_200_000)
	position := int64(6_000_000)
	event, err := normalizeInteraction(InteractionEvent{
		EventID: "seed-complete", InstallationID: "installation-1", SessionID: "session-1",
		CanonicalWorkID: seed.WorkID, OfferID: seed.OfferID, MediaID: seed.MediaID,
		EventType: InteractionCompletion, EventAt: fixture.now.Add(-24 * time.Hour),
		PositionMS: &position, DurationMS: &duration,
	}, defaultProfileID, fixture.now)
	if err != nil {
		t.Fatal(err)
	}
	if err := withSQLTransaction(context.Background(), fixture.store.db, func(tx *sql.Tx) error {
		_, err := insertInteraction(context.Background(), tx, event, fixture.now)
		return err
	}); err != nil {
		t.Fatal(err)
	}
	snapshot := fixture.build(t, "warm-build",
		RecommendationSnapshotRowSpec{Kind: RowBecauseYouWatched, Title: "Because You Watched", Limit: 10},
		RecommendationSnapshotRowSpec{Kind: RowYourGenres, Title: "Your Genres", Limit: 10},
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Popular", Limit: 10},
	)
	if len(snapshot.Rows) == 0 || len(snapshot.Rows[0].Items) == 0 {
		t.Fatalf("warm snapshot = %#v", snapshot)
	}
	for _, row := range snapshot.Rows {
		if row.Kind == RowBecauseYouWatched {
			t.Fatalf("locked seed produced a because-you-watched row: %#v", row)
		}
	}
	item := snapshot.Rows[0].Items[0]
	if item.CanonicalWorkID != scifi.WorkID || (item.ReasonCode != ReasonBecauseGenre && item.ReasonCode != ReasonTopInGenre) {
		t.Fatalf("warm first item = %#v, want history-influenced scifi", item)
	}
	if _, leaked := item.ReasonParams["seed_work_id"]; leaked {
		t.Fatalf("locked seed leaked in reason params: %#v", item.ReasonParams)
	}
	encoded := fmt.Sprintf("%#v", snapshot)
	if strings.Contains(encoded, locked.Name) || strings.Contains(encoded, seed.WorkID) {
		t.Fatalf("locked seed leaked in snapshot: %s", encoded)
	}
}

func TestSnapshotBuildFailureRollsBackAndKeepsLastCompleteFallback(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("one", "One", "Drama", 2024, 8.5, fixture.now.Add(-time.Hour)),
		snapshotMovie("two", "Two", "Comedy", 2023, 8, fixture.now.Add(-2*time.Hour)),
	})
	fixture.index(t, "one", CatalogOfferingIndexInput{Genres: []string{"Drama"}, Popularity: 0.8})
	fixture.index(t, "two", CatalogOfferingIndexInput{Genres: []string{"Comedy"}, Popularity: 0.7})
	lastGood := fixture.build(t, "good",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: 10},
	)
	request := RecommendationSnapshotBuildRequest{
		ProfileID: defaultProfileID, ModelVersion: "content-v1", BuildKey: "failed",
		GeneratedAt: fixture.now.Add(time.Hour), ExpiresAt: fixture.now.Add(7 * time.Hour),
		Rows: []RecommendationSnapshotRowSpec{{Kind: RowDiversePopular, Title: "Picks", Limit: 10}},
	}
	_, err := fixture.store.buildRecommendationSnapshot(context.Background(), request, func(*sql.Tx) error {
		return errors.New("injected publication failure")
	})
	if err == nil || !strings.Contains(err.Error(), "injected publication failure") {
		t.Fatalf("failed build error = %v", err)
	}
	active, err := fixture.store.LoadActiveRecommendationSnapshot(context.Background(), defaultProfileID, fixture.now.Add(8*time.Hour))
	if err != nil {
		t.Fatal(err)
	}
	if active.SnapshotID != lastGood.SnapshotID || !active.Stale {
		t.Fatalf("fallback = %#v, want stale %s", active, lastGood.SnapshotID)
	}
	_, failedID, _, normalizeErr := normalizeSnapshotBuildRequest(request)
	if normalizeErr != nil {
		t.Fatal(normalizeErr)
	}
	var status string
	var rowCount int
	if err := fixture.store.db.QueryRow(`SELECT status FROM recommendation_snapshots WHERE snapshot_id=?`, failedID).Scan(&status); err != nil {
		t.Fatal(err)
	}
	if err := fixture.store.db.QueryRow(`SELECT COUNT(*) FROM recommendation_snapshot_rows WHERE snapshot_id=?`, failedID).Scan(&rowCount); err != nil {
		t.Fatal(err)
	}
	if status != "FAILED" || rowCount != 0 {
		t.Fatalf("failed snapshot state/rows = %q/%d", status, rowCount)
	}
}

func TestCompleteSnapshotSurvivesStoreRestart(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("restart", "Restart", "Drama", 2024, 8.4, fixture.now.Add(-time.Hour)),
	})
	fixture.index(t, "restart", CatalogOfferingIndexInput{Genres: []string{"Drama"}, Popularity: 0.7})
	want := fixture.build(t, "restart-build",
		RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: 10},
	)
	if err := fixture.store.Close(); err != nil {
		t.Fatal(err)
	}
	reopened, err := openSQLiteTestStore(fixture.dbPath, "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = reopened.Close() })
	if err := InstallRecommendationSnapshotSchema(context.Background(), reopened.db); err != nil {
		t.Fatal(err)
	}
	got, err := reopened.LoadActiveRecommendationSnapshot(context.Background(), defaultProfileID, fixture.now)
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("snapshot after restart changed:\nwant=%#v\ngot=%#v", want, got)
	}
}

func TestOfferHealthSelectionIsRecoverableAndProviderFilteringHappensBeforeRanking(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("healthy", "Healthy", "Drama", 2024, 9, fixture.now),
		snapshotMovie("failed", "Failed", "Comedy", 2024, 8, fixture.now),
	})
	healthy := fixture.index(t, "healthy", CatalogOfferingIndexInput{Genres: []string{"Drama"}, Popularity: 0.9})
	failed := fixture.index(t, "failed", CatalogOfferingIndexInput{Genres: []string{"Comedy"}, Popularity: 0.8})
	if err := fixture.store.RecordRecommendationOfferPlayback(context.Background(), failed.OfferID, false, fixture.now); err != nil {
		t.Fatal(err)
	}
	if err := fixture.store.RecordRecommendationOfferPlayback(context.Background(), failed.OfferID, false, fixture.now.Add(time.Second)); err != nil {
		t.Fatal(err)
	}
	request := RecommendationSnapshotBuildRequest{
		ProfileID: defaultProfileID, ModelVersion: "content-v1", BuildKey: "health-failed",
		GeneratedAt: fixture.now.Add(2 * time.Second), ExpiresAt: fixture.now.Add(time.Hour),
		Rows:        []RecommendationSnapshotRowSpec{{Kind: RowDiversePopular, Title: "Picks", Limit: 10}},
		ProviderIDs: []int64{fixture.provider.ID},
	}
	first, err := fixture.store.BuildRecommendationSnapshot(context.Background(), request)
	if err != nil {
		t.Fatal(err)
	}
	if snapshotContainsOffer(first, failed.OfferID) || !snapshotContainsOffer(first, healthy.OfferID) {
		t.Fatalf("health-gated snapshot = %#v", first)
	}
	if err := fixture.store.RecordRecommendationOfferPlayback(context.Background(), failed.OfferID, true, fixture.now.Add(3*time.Second)); err != nil {
		t.Fatal(err)
	}
	request.BuildKey = "health-recovered"
	request.GeneratedAt = fixture.now.Add(4 * time.Second)
	request.ExpiresAt = fixture.now.Add(time.Hour)
	recovered, err := fixture.store.BuildRecommendationSnapshot(context.Background(), request)
	if err != nil {
		t.Fatal(err)
	}
	if !snapshotContainsOffer(recovered, failed.OfferID) {
		t.Fatalf("successful playback did not recover offer: %#v", recovered)
	}
}

func TestRecommendationBehaviorsUseMeaningfulLegacyProgressWithoutDoubleCounting(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("legacy-history", "Legacy History", "Drama", 2020, 8.0, fixture.now),
	})
	offer := fixture.index(t, "legacy-history", CatalogOfferingIndexInput{})
	playedAt := fixture.now.Add(-time.Hour).UnixMilli()
	if _, err := fixture.store.db.ExecContext(t.Context(), `
		INSERT INTO playback_progress(
			media_id, media_type, parent_series_id, position_ms, duration_ms,
			completed, removed, played_at, event_id, updated_at, revision
		) VALUES(?, 'MOVIE', '', 60000, 120000, 0, 0, ?, 'legacy-event', ?, 1)
	`, offer.MediaID, playedAt, playedAt); err != nil {
		t.Fatal(err)
	}
	behaviors, err := fixture.store.loadRecommendationBehaviors(t.Context(), defaultProfileID)
	if err != nil {
		t.Fatal(err)
	}
	if len(behaviors) != 1 || behaviors[0].WorkID != offer.WorkID ||
		behaviors[0].EventType != ProgressEvent || behaviors[0].PositionMS != 60000 {
		t.Fatalf("legacy behaviors = %#v", behaviors)
	}

	engagedMS := int64(30000)
	if _, err := fixture.store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID,
		Events: []InteractionEvent{{
			EventID: "qualified-current", InstallationID: "installation", SessionID: "session",
			CanonicalWorkID: offer.WorkID, MediaID: offer.MediaID,
			EventType: InteractionQualifiedPlay, EventAt: fixture.now,
			EngagedMS: &engagedMS,
		}},
	}); err != nil {
		t.Fatal(err)
	}
	behaviors, err = fixture.store.loadRecommendationBehaviors(t.Context(), defaultProfileID)
	if err != nil {
		t.Fatal(err)
	}
	if len(behaviors) != 1 || behaviors[0].EventID != "qualified-current" ||
		behaviors[0].EventType != QualifiedPlay {
		t.Fatalf("deduplicated behaviors = %#v", behaviors)
	}
}

func TestRecommendationEngagementStatusIsAggregateAndNormalized(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("engagement", "Engagement", "Drama", 2020, 8.0, fixture.now),
	})
	offer := fixture.index(t, "engagement", CatalogOfferingIndexInput{})
	engagedMS := int64(30000)
	positionMS := int64(50)
	durationMS := int64(100)
	events := []InteractionEvent{
		{EventID: "funnel-exposure", ItemID: "item", DeliveryID: "delivery", EventType: InteractionRecommendationExposure},
		{EventID: "funnel-details", EventType: InteractionDetailsOpen},
		{EventID: "funnel-search", EventType: InteractionSearchSelection},
		{EventID: "funnel-start", ItemID: "item", DeliveryID: "delivery", EventType: InteractionPlaybackStart},
		{EventID: "funnel-qualified", ItemID: "item", DeliveryID: "delivery", EventType: InteractionQualifiedPlay, EngagedMS: &engagedMS},
		{EventID: "funnel-progress", ItemID: "item", DeliveryID: "delivery", EventType: InteractionProgress, PositionMS: &positionMS, DurationMS: &durationMS},
		{EventID: "funnel-failure", ItemID: "item", DeliveryID: "delivery", EventType: InteractionPlaybackFailure, FailureCategory: "network"},
		{EventID: "funnel-hide", EventType: InteractionNotInterested},
		{EventID: "funnel-undo", EventType: InteractionUndoFeedback, UndoEventID: "funnel-hide"},
	}
	for index := range events {
		events[index].InstallationID = "installation"
		events[index].SessionID = "session"
		events[index].CanonicalWorkID = offer.WorkID
		events[index].OfferID = offer.OfferID
		events[index].MediaID = offer.MediaID
		events[index].EventAt = fixture.now.Add(time.Duration(index) * time.Millisecond)
	}
	if _, err := fixture.store.RecordInteractionBatch(t.Context(), InteractionBatchRequest{
		ProfileID: defaultProfileID, Events: events,
	}); err != nil {
		t.Fatal(err)
	}
	status, err := fixture.store.RecommendationEngagementStatus(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if status.Exposures != 1 || status.DetailsOpens != 1 || status.SearchSelections != 1 ||
		status.PlaybackStarts != 1 || status.QualifiedPlays != 1 || status.PlaybackFailures != 1 ||
		status.NotInterested != 1 || status.Undos != 1 ||
		status.ExposureToQualifiedPlayRate != 1 || status.MeanNormalizedProgress != 0.5 ||
		status.HideRate != 1 || status.PlaybackFailureRate != 1 {
		t.Fatalf("recommendation engagement status = %#v", status)
	}
}

func TestSnapshotServingPlansUseIndexesWithoutTemporarySorts(t *testing.T) {
	fixture := newSnapshotFixture(t)
	queries := []struct {
		name  string
		query string
		args  []any
		index string
	}{
		{name: "active pointer", query: activeRecommendationSnapshotSQL, args: []any{defaultProfileID}, index: "sqlite_autoindex_recommendation_active_snapshots_1"},
		{name: "rows", query: recommendationSnapshotRowsSQL, args: []any{"snapshot_test"}, index: "sqlite_autoindex_recommendation_snapshot_rows_1"},
		{name: "items", query: recommendationSnapshotItemsSQL, args: []any{"snapshot_test"}, index: "recommendation_snapshot_items_serving"},
	}
	for _, test := range queries {
		t.Run(test.name, func(t *testing.T) {
			plan := snapshotQueryPlan(t, fixture.store.db, test.query, test.args...)
			if strings.Contains(plan, "USE TEMP B-TREE") {
				t.Fatalf("serving query uses a temporary sort:\n%s", plan)
			}
			if test.index != "" && !strings.Contains(plan, test.index) {
				t.Fatalf("serving query missed expected index %q:\n%s", test.index, plan)
			}
		})
	}
}

func TestSnapshotBoundariesAndProfileIsolation(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{snapshotMovie("one", "One", "Drama", 2024, 8, fixture.now)})
	fixture.index(t, "one", CatalogOfferingIndexInput{Popularity: 0.9})
	rows := make([]RecommendationSnapshotRowSpec, maximumSnapshotRows+1)
	for index := range rows {
		rows[index] = RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Title: "Picks", Limit: maximumSnapshotItemsPerRow}
	}
	_, err := fixture.store.BuildRecommendationSnapshot(context.Background(), RecommendationSnapshotBuildRequest{
		ProfileID: defaultProfileID, ModelVersion: "content-v1", BuildKey: "too-many",
		GeneratedAt: fixture.now, ExpiresAt: fixture.now.Add(time.Hour), Rows: rows,
	})
	if !errors.Is(err, ErrInvalidRecommendationSnapshot) {
		t.Fatalf("too many rows error = %v", err)
	}
	if _, err := fixture.store.LoadActiveRecommendationSnapshot(context.Background(), "different-profile", fixture.now); !errors.Is(err, ErrRecommendationSnapshotNotFound) {
		t.Fatalf("cross-profile load error = %v", err)
	}
}

func snapshotContainsOffer(snapshot MaterializedRecommendationSnapshot, offerID string) bool {
	for _, row := range snapshot.Rows {
		for _, item := range row.Items {
			if item.OfferID == offerID {
				return true
			}
		}
	}
	return false
}

func snapshotQueryPlan(t *testing.T, db *sql.DB, query string, args ...any) string {
	t.Helper()
	rows, err := db.Query("EXPLAIN QUERY PLAN "+query, args...)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var result strings.Builder
	for rows.Next() {
		var id, parent, notUsed int
		var detail string
		if err := rows.Scan(&id, &parent, &notUsed, &detail); err != nil {
			t.Fatal(err)
		}
		result.WriteString(detail)
		result.WriteByte('\n')
	}
	if err := rows.Err(); err != nil {
		t.Fatal(err)
	}
	return result.String()
}

func sortStringsCopy(values []string) []string {
	result := append([]string(nil), values...)
	for left := 0; left < len(result); left++ {
		for right := left + 1; right < len(result); right++ {
			if result[right] < result[left] {
				result[left], result[right] = result[right], result[left]
			}
		}
	}
	return result
}

type cancelAfterChecksContext struct {
	context.Context
	remaining atomic.Int64
	checks    atomic.Int64
	done      chan struct{}
	once      sync.Once
}

func newCancelAfterChecksContext(checks int64) *cancelAfterChecksContext {
	ctx := &cancelAfterChecksContext{Context: context.Background(), done: make(chan struct{})}
	ctx.remaining.Store(checks)
	return ctx
}

func (ctx *cancelAfterChecksContext) Done() <-chan struct{} {
	return ctx.done
}

func (ctx *cancelAfterChecksContext) Err() error {
	ctx.checks.Add(1)
	if ctx.remaining.Add(-1) <= 0 {
		ctx.once.Do(func() { close(ctx.done) })
		return context.DeadlineExceeded
	}
	select {
	case <-ctx.done:
		return context.DeadlineExceeded
	default:
		return nil
	}
}

func TestWorkRatingIsTheMedianOfItsProviderCopies(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("median-low", "Median Work", "Drama", 2024, 6, fixture.now),
		snapshotMovie("median-mid", "Median Work", "Drama", 2024, 7, fixture.now),
		snapshotMovie("median-inflated", "Median Work", "Drama", 2024, 10, fixture.now),
	})
	external := []ExternalIdentity{{Source: "tmdb", ID: "4242"}}
	rating := func(workID string) float64 {
		t.Helper()
		var value float64
		if err := fixture.store.db.QueryRow(`SELECT rating FROM content_works WHERE work_id=?`, workID).Scan(&value); err != nil {
			t.Fatal(err)
		}
		return value
	}
	low := fixture.index(t, "median-low", CatalogOfferingIndexInput{ExternalIDs: external})
	inflated := fixture.index(t, "median-inflated", CatalogOfferingIndexInput{ExternalIDs: external})
	if inflated.WorkID != low.WorkID {
		t.Fatalf("copies split works: %s %s", low.WorkID, inflated.WorkID)
	}
	if got := rating(low.WorkID); got != 8 {
		t.Fatalf("two-copy rating = %v, want the median 8", got)
	}
	fixture.index(t, "median-mid", CatalogOfferingIndexInput{ExternalIDs: external})
	if got := rating(low.WorkID); got != 7 {
		t.Fatalf("three-copy rating = %v, want the median 7 rather than the maximum", got)
	}
	// Re-indexing an existing copy recomputes the median without counting it twice.
	fixture.index(t, "median-inflated", CatalogOfferingIndexInput{ExternalIDs: external})
	if got := rating(low.WorkID); got != 7 {
		t.Fatalf("re-indexed rating = %v, want 7", got)
	}
}

func TestBecauseYouWatchedSpreadsSeedsWithinEachMediaType(t *testing.T) {
	item := func(workID, mediaType, seed string) plannedSnapshotItem {
		return plannedSnapshotItem{
			Ranked:   RankedRecommendation{WorkID: workID, ReasonParams: map[string]string{"seed_work_id": seed}},
			Features: RecommendationWorkFeatures{WorkID: workID, MediaType: mediaType},
		}
	}
	rows := []plannedSnapshotRow{
		{Spec: RecommendationSnapshotRowSpec{Kind: RowBecauseYouWatched}, Items: []plannedSnapshotItem{
			item("s-a1", ContentSeries, "a"), item("m-c1", ContentMovie, "c"),
			item("s-a2", ContentSeries, "a"), item("m-c2", ContentMovie, "c"),
			item("s-a3", ContentSeries, "a"), item("m-d1", ContentMovie, "d"),
			item("s-b1", ContentSeries, "b"), item("m-c3", ContentMovie, "c"),
			item("s-a4", ContentSeries, "a"), item("s-b2", ContentSeries, "b"),
		}},
		{Spec: RecommendationSnapshotRowSpec{Kind: RowYourGenres}, Items: []plannedSnapshotItem{
			item("y1", ContentSeries, ""), item("y2", ContentSeries, ""),
		}},
	}
	spreadBecauseYouWatchedSeeds(rows, 3)
	got := make([]string, 0, len(rows[0].Items))
	for _, item := range rows[0].Items {
		got = append(got, item.Ranked.WorkID)
	}
	// Series slots (0,2,4,6,8,9): a1 and b1 lead, then the rest in rank order.
	// Movie slots (1,3,5,7): c1 and d1 lead.
	want := []string{"s-a1", "m-c1", "s-b1", "m-d1", "s-a2", "m-c2", "s-a3", "m-c3", "s-a4", "s-b2"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("spread row = %v, want %v", got, want)
	}
	if rows[1].Items[0].Ranked.WorkID != "y1" || rows[1].Items[1].Ranked.WorkID != "y2" {
		t.Fatalf("another row was reordered: %#v", rows[1].Items)
	}
}

func TestSameDayRebuildSpreadsNewSeedBeforeSecondMatch(t *testing.T) {
	f := newSnapshotFixture(t)
	f.now = time.Now().UTC().Truncate(time.Millisecond)
	genres := map[string]string{"seed-a": "Crime", "seed-b": "Comedy", "match-a1": "Crime", "match-a2": "Crime", "match-b": "Comedy"}
	var media []Media
	for title, genre := range genres {
		media = append(media, snapshotMovie(title, title, genre, 2024, 8, f.now))
	}
	f.publishMedia(t, media)
	for title, genre := range genres {
		f.index(t, title, CatalogOfferingIndexInput{Genres: []string{genre}})
	}
	like := func(title string) {
		event := interactionEvent("like-"+title, InteractionLovedIt, f.offerByID[title].MediaID, f.now.Add(-time.Minute))
		recordInteraction(t, f.store, event)
	}
	row := RecommendationSnapshotRowSpec{Kind: RowBecauseYouWatched, Limit: 10}
	like("seed-a")
	first := f.build(t, "one-seed", row)
	if len(first.Rows) != 1 || len(first.Rows[0].Items) != 2 {
		t.Fatalf("first row = %+v", first.Rows)
	}
	like("seed-b")
	next := f.build(t, "two-seeds", row)
	if len(next.Rows) != 1 || len(next.Rows[0].Items) != 3 {
		t.Fatalf("rebuilt row = %+v", next.Rows)
	}
	items := next.Rows[0].Items
	if items[0].CanonicalWorkID != first.Rows[0].Items[0].CanonicalWorkID || items[1].CanonicalWorkID != f.offerByID["match-b"].WorkID ||
		items[2].CanonicalWorkID != first.Rows[0].Items[1].CanonicalWorkID {
		t.Fatalf("same-day order = %s, %s, %s", items[0].MediaID, items[1].MediaID, items[2].MediaID)
	}
}
