package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"
)

func TestSnapshotCandidatesOverlayResolvedMetadataWithoutMutatingProviderMedia(t *testing.T) {
	fixture := newSnapshotFixture(t)
	fixture.publishMedia(t, []Media{
		snapshotMovie("metadata", "Provider Title", "Provider Genre", 2020, 4.0, fixture.now.Add(-24*time.Hour)),
	})
	offer := fixture.index(t, "metadata", CatalogOfferingIndexInput{
		Language: "provider-language", Country: "provider-country",
		Genres: []string{"Provider Genre"}, Tags: []string{"Provider Tag"},
		Cast: []string{"Provider Actor"}, Creators: []string{"Provider Creator"},
		Franchise: "Provider Franchise", Collection: "Provider Collection", Popularity: 0.7,
	})
	activeExpiry := fixture.now.Add(24 * time.Hour)
	expiredAt := fixture.now.Add(-time.Minute)
	facts := []MetadataFact{
		recommendationMetadataTestFact(offer.WorkID, MetadataGenres, `["source genre"]`, "genres", 0.9, fixture.now.Add(-time.Hour), &activeExpiry),
		recommendationMetadataTestFact(offer.WorkID, MetadataTags, `"Space / Mystery; Space"`, "tags", 0.9, fixture.now.Add(-time.Hour), &activeExpiry),
		recommendationMetadataTestFact(offer.WorkID, MetadataCast, `["Actor B","Actor A"]`, "cast", 0.9, fixture.now.Add(-time.Hour), &activeExpiry),
		recommendationMetadataTestFact(offer.WorkID, MetadataDirector, `"Director A"`, "director", 0.9, fixture.now.Add(-time.Hour), &activeExpiry),
		recommendationMetadataTestFact(offer.WorkID, MetadataCreator, `["Creator A"]`, "creator", 0.9, fixture.now.Add(-time.Hour), &activeExpiry),
		recommendationMetadataTestFact(offer.WorkID, MetadataYear, `2024`, "year", 0.9, fixture.now.Add(-time.Hour), &activeExpiry),
		recommendationMetadataTestFact(offer.WorkID, MetadataRuntimeMS, `5400000`, "runtime", 0.9, fixture.now.Add(-time.Hour), &activeExpiry),
		recommendationMetadataTestFact(offer.WorkID, MetadataLanguage, `"EN-us"`, "language", 0.9, fixture.now.Add(-time.Hour), &activeExpiry),
		recommendationMetadataTestFact(offer.WorkID, MetadataCountry, `" United Arab Emirates "`, "country", 0.9, fixture.now.Add(-time.Hour), &activeExpiry),
		recommendationMetadataTestFact(offer.WorkID, MetadataFranchise, `" Enriched Franchise "`, "franchise", 0.9, fixture.now.Add(-time.Hour), &activeExpiry),
		recommendationMetadataTestFact(offer.WorkID, MetadataCollection, `" Enriched Collection "`, "collection", 0.9, fixture.now.Add(-time.Hour), &activeExpiry),
		recommendationMetadataTestFact(offer.WorkID, MetadataRating, `8.6`, "rating-active", 0.8, fixture.now.Add(-time.Hour), &activeExpiry),
		recommendationMetadataTestFact(offer.WorkID, MetadataPopularity, `0.83`, "popularity", 0.8, fixture.now.Add(-time.Hour), &activeExpiry),
		recommendationMetadataTestFact(offer.WorkID, MetadataRating, `9.9`, "rating-expired", 1, fixture.now.Add(-2*time.Hour), &expiredAt),
	}
	for index := range facts {
		facts[index].Attribution = tmdbMetadataAttribution
	}
	if changed, err := fixture.store.UpsertMetadataFacts(t.Context(), facts); err != nil || changed != int64(len(facts)) {
		t.Fatalf("metadata facts changed=%d err=%v", changed, err)
	}
	if applied, err := fixture.store.PutMetadataOverride(t.Context(), MetadataOverride{
		WorkID: offer.WorkID, Field: MetadataGenres,
		ValueJSON: json.RawMessage(`["Sci-Fi / Science Fiction"," Drama "]`),
		UpdatedAt: fixture.now.Add(-30 * time.Minute), UpdatedBy: "owner",
	}); err != nil || !applied {
		t.Fatalf("genre override applied=%t err=%v", applied, err)
	}

	works, _, err := fixture.store.loadSnapshotCandidates(t.Context(), RecommendationSnapshotBuildRequest{
		GeneratedAt: fixture.now, CandidateLimit: 10, ProviderIDs: []int64{fixture.provider.ID},
	}, nil)
	if err != nil {
		t.Fatal(err)
	}
	work, found := recommendationMetadataWorkByID(works, offer.WorkID)
	if !found {
		t.Fatalf("candidate %s was not loaded: %#v", offer.WorkID, works)
	}
	if work.Title != "Provider Title" {
		t.Fatalf("candidate title = %q, want Provider Title", work.Title)
	}
	want := RecommendationWorkFeatures{
		Genres: []string{"drama", "sci-fi", "science fiction"}, Tags: []string{"mystery", "space"},
		Cast: []string{"actor a", "actor b"}, Directors: []string{"director a"}, Creators: []string{"creator a"},
		Language: "en", Country: "united arab emirates", Year: 2024, RuntimeMS: 5_400_000,
		Franchise: "enriched franchise", Collection: "enriched collection", Rating: 8.6,
		Popularity: 0.83, Attributions: []string{tmdbMetadataAttribution},
	}
	if !reflect.DeepEqual(work.Genres, want.Genres) || !reflect.DeepEqual(work.Tags, want.Tags) ||
		!reflect.DeepEqual(work.Cast, want.Cast) || !reflect.DeepEqual(work.Directors, want.Directors) ||
		!reflect.DeepEqual(work.Creators, want.Creators) || work.Language != want.Language ||
		work.Country != want.Country || work.Year != want.Year || work.RuntimeMS != want.RuntimeMS ||
		work.Franchise != want.Franchise || work.Collection != want.Collection || work.Rating != want.Rating ||
		work.Popularity != want.Popularity || !reflect.DeepEqual(work.Attributions, want.Attributions) {
		t.Fatalf("resolved candidate features = %#v, want overlay %#v", work, want)
	}

	var providerGenre string
	var providerYear int
	var providerRating float64
	var providerRuntime int64
	if err := fixture.store.db.QueryRowContext(t.Context(), `
		SELECT genre, year, rating, duration_ms FROM media WHERE id=?
	`, offer.MediaID).Scan(&providerGenre, &providerYear, &providerRating, &providerRuntime); err != nil {
		t.Fatal(err)
	}
	if providerGenre != "Provider Genre" || providerYear != 2020 || providerRating != 4.0 || providerRuntime != 7_200_000 {
		t.Fatalf("provider media was mutated: genre=%q year=%d rating=%v runtime=%d",
			providerGenre, providerYear, providerRating, providerRuntime)
	}
}

func TestRecommendationMetadataFeaturesRespectPolicyExpiryAndSnapshotClock(t *testing.T) {
	store := newMetadataPersistenceTestStore(t)
	cutoff := time.Now().UTC().Add(-2 * time.Minute).Truncate(time.Millisecond)
	expires := cutoff.Add(time.Hour)
	expired := cutoff
	facts := []MetadataFact{
		recommendationMetadataTestFact("work-1", MetadataCountry, `"lower priority"`, "other", 0.8, cutoff.Add(-time.Hour), &expires),
		recommendationMetadataTestFact("work-1", MetadataCountry, `"Preferred Country"`, "preferred", 0.8, cutoff.Add(-time.Hour), &expires),
		recommendationMetadataTestFact("work-1", MetadataYear, `1999`, "historical", 0.8, cutoff.Add(-time.Hour), &expires),
		recommendationMetadataTestFact("work-1", MetadataYear, `2037`, "future", 1, cutoff.Add(time.Minute), &expires),
		recommendationMetadataTestFact("work-1", MetadataRating, `7.4`, "active", 0.8, cutoff.Add(-time.Hour), &expires),
		recommendationMetadataTestFact("work-1", MetadataRating, `9.9`, "expired", 1, cutoff.Add(-time.Hour), &expired),
	}
	if changed, err := store.UpsertMetadataFacts(t.Context(), facts); err != nil || changed != int64(len(facts)) {
		t.Fatalf("metadata facts changed=%d err=%v", changed, err)
	}
	works := []RecommendationWorkFeatures{{WorkID: "work-1", Country: "provider", Year: 1980, Rating: 1}}
	if err := mergeRecommendationMetadataFeatures(t.Context(), store.db, works, cutoff, MetadataResolutionPolicy{
		SourcePriority: map[string]int{"preferred": 10, "other": 1},
	}); err != nil {
		t.Fatal(err)
	}
	if works[0].Country != "preferred country" || works[0].Year != 1999 || works[0].Rating != 7.4 {
		t.Fatalf("policy/expiry/clock overlay = %#v", works[0])
	}
}

func TestRecommendationMetadataFeaturesSurviveRestart(t *testing.T) {
	path := filepath.Join(t.TempDir(), "catalog.db")
	store, err := openSQLiteTestStore(path, "")
	if err != nil {
		t.Fatal(err)
	}
	insertMetadataPersistenceTestWork(t, store, "restart-work")
	cutoff := time.Now().UTC().Truncate(time.Millisecond)
	expires := cutoff.Add(time.Hour)
	if _, err := store.UpsertMetadataFacts(t.Context(), []MetadataFact{
		recommendationMetadataTestFact("restart-work", MetadataTags, `["Durable Tag"]`, "fixture", 1, cutoff.Add(-time.Minute), &expires),
	}); err != nil {
		t.Fatal(err)
	}
	if applied, err := store.PutMetadataOverride(t.Context(), MetadataOverride{
		WorkID: "restart-work", Field: MetadataRating, ValueJSON: json.RawMessage(`8.25`),
		UpdatedAt: cutoff.Add(-time.Minute), UpdatedBy: "owner",
	}); err != nil || !applied {
		t.Fatalf("override applied=%t err=%v", applied, err)
	}
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}

	reopened, err := openSQLiteTestStore(path, "")
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
	works := []RecommendationWorkFeatures{{WorkID: "restart-work", Tags: []string{"provider"}, Rating: 1}}
	if err := mergeRecommendationMetadataFeatures(t.Context(), reopened.db, works, cutoff, MetadataResolutionPolicy{}); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(works[0].Tags, []string{"durable tag"}) || works[0].Rating != 8.25 {
		t.Fatalf("restart overlay = %#v", works[0])
	}
}

func TestRecommendationMetadataFeaturesUseBoundedIndexedQueries(t *testing.T) {
	store := newMetadataPersistenceTestStore(t)
	works := make([]RecommendationWorkFeatures, 601)
	for index := range works {
		works[index].WorkID = fmt.Sprintf("bounded-work-%03d", index)
	}
	queryer := &countingRecommendationMetadataQueryer{db: store.db}
	if err := mergeRecommendationMetadataFeatures(
		t.Context(), queryer, works, time.Now().UTC(), MetadataResolutionPolicy{},
	); err != nil {
		t.Fatal(err)
	}
	if queryer.queries != 12 {
		t.Fatalf("query count = %d, want 12 for three bounded batches with snapshot fallback", queryer.queries)
	}

	cutoff := time.Now().UTC().UnixMilli()
	factsPlan := workflowQueryPlan(t, store, recommendationMetadataFactsQuery(2),
		"work-1", "work-2", cutoff, cutoff)
	if !strings.Contains(factsPlan, "metadata_facts_work_resolution") ||
		strings.Contains(factsPlan, "USE TEMP B-TREE") || strings.Contains(factsPlan, "SCAN metadata_facts") {
		t.Fatalf("facts query missed bounded resolution index:\n%s", factsPlan)
	}
	overridesPlan := workflowQueryPlan(t, store, recommendationMetadataOverridesQuery(2),
		"work-1", "work-2", cutoff)
	if !strings.Contains(overridesPlan, "sqlite_autoindex_metadata_overrides_1") ||
		strings.Contains(overridesPlan, "USE TEMP B-TREE") || strings.Contains(overridesPlan, "SCAN metadata_overrides") {
		t.Fatalf("overrides query missed primary-key index:\n%s", overridesPlan)
	}
	tmdbPlan := workflowQueryPlan(t, store, recommendationTMDBIDsQuery(2), "work-1", "work-2")
	if !strings.Contains(tmdbPlan, "sqlite_autoindex_content_work_external_identities_1") ||
		strings.Contains(tmdbPlan, "SCAN content_work_external_identities") {
		t.Fatalf("tmdb id query missed primary-key index:\n%s", tmdbPlan)
	}
}

func TestRecommendationMetadataFeaturesRejectInvalidResolvedShape(t *testing.T) {
	work := RecommendationWorkFeatures{WorkID: "work", Year: 2020}
	err := applyResolvedRecommendationMetadata(&work, map[MetadataField]ResolvedMetadataValue{
		MetadataYear: {Field: MetadataYear, ValueJSON: json.RawMessage(`"2024"`)},
	})
	if !errors.Is(err, ErrInvalidMetadataPersistence) || work.Year != 2020 {
		t.Fatalf("invalid shape err=%v work=%#v", err, work)
	}
}

func recommendationMetadataTestFact(
	workID string,
	field MetadataField,
	value string,
	source string,
	confidence float64,
	observedAt time.Time,
	expiresAt *time.Time,
) MetadataFact {
	return MetadataFact{
		WorkID: workID, Field: field, ValueJSON: json.RawMessage(value), Source: source,
		SourceRecordID: source + "-record", SourceVersion: "v1", Confidence: confidence,
		ObservedAt: observedAt, ExpiresAt: expiresAt, Attribution: "Fixture",
	}
}

func recommendationMetadataWorkByID(
	works []RecommendationWorkFeatures,
	workID string,
) (RecommendationWorkFeatures, bool) {
	for _, work := range works {
		if work.WorkID == workID {
			return work, true
		}
	}
	return RecommendationWorkFeatures{}, false
}

type countingRecommendationMetadataQueryer struct {
	db      *sql.DB
	queries int
}

func (q *countingRecommendationMetadataQueryer) QueryContext(
	ctx context.Context,
	query string,
	args ...any,
) (*sql.Rows, error) {
	q.queries++
	return q.db.QueryContext(ctx, query, args...)
}
