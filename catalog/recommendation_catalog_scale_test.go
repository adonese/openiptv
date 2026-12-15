package main

import (
	"context"
	"fmt"
	"math"
	"math/rand"
	"os"
	"runtime"
	"testing"
	"time"
)

// TestCatalogIndexScale measures the catalog index and a full warm profile
// build at production catalog size. It is slow, so it runs only when
// OPENIPTV_RECOMMENDATION_SCALE is set:
//
//	OPENIPTV_RECOMMENDATION_SCALE=1 go test -run TestCatalogIndexScale -v .
func TestCatalogIndexScale(t *testing.T) {
	if os.Getenv("OPENIPTV_RECOMMENDATION_SCALE") == "" {
		t.Skip("set OPENIPTV_RECOMMENDATION_SCALE=1 to measure a production-size catalog")
	}
	const movies, series = 170_000, 30_000
	now := recommendationTestNow()
	random := rand.New(rand.NewSource(7))
	zipf := func(n uint64) int { return int(rand.NewZipf(random, 1.15, 1, n-1).Uint64()) }
	genres := []string{"Drama", "Comedy", "Action", "Thriller", "Crime", "Romance", "Horror", "Documentary",
		"Family", "Animation", "Adventure", "Science Fiction", "Fantasy", "Mystery", "History", "War",
		"Music", "Western", "TV Movie"}
	providerTags := []string{"language:ar", "language:en", "language:tr", "quality:4k", "quality:hd", "subtitle:ar", "region:us"}
	makeWork := func(index int, mediaType string) RecommendationWorkFeatures {
		work := RecommendationWorkFeatures{
			WorkID: fmt.Sprintf("work-%06d", index), Title: fmt.Sprintf("Title %06d", index), MediaType: mediaType,
			Language: []string{"en", "ar", "tr", "hi", "ko", "es", "fr"}[zipf(7)],
			Country:  []string{"US", "EG", "TR", "IN", "KR", "ES", "FR", "GB"}[zipf(8)],
			Year:     2026 - zipf(70), Popularity: math.Pow(random.Float64(), 4),
			AddedAt: now.Add(-time.Duration(random.Intn(3*365*24)) * time.Hour), Active: true,
		}
		if random.Intn(10) < 7 {
			work.Rating = 4 + random.Float64()*5.5
		}
		for range 1 + random.Intn(3) {
			work.Genres = append(work.Genres, genres[zipf(uint64(len(genres)))])
		}
		if random.Intn(2) == 0 {
			for range random.Intn(15) {
				work.Cast = append(work.Cast, fmt.Sprintf("actor-%d", zipf(80_000)))
			}
			work.Directors = []string{fmt.Sprintf("director-%d", zipf(20_000))}
		}
		for range random.Intn(10) {
			work.Tags = append(work.Tags, fmt.Sprintf("keyword-%d", zipf(5_000)))
		}
		work.Tags = append(work.Tags, providerTags[random.Intn(len(providerTags))])
		if mediaType == ContentSeries && random.Intn(3) == 0 {
			work.Creators = []string{fmt.Sprintf("creator-%d", zipf(8_000))}
		}
		if random.Intn(40) == 0 {
			work.Franchise = fmt.Sprintf("franchise-%d", zipf(2_000))
		}
		return work
	}

	runtime.GC()
	var before runtime.MemStats
	runtime.ReadMemStats(&before)
	started := time.Now()
	catalog := newRecommendationCatalog(movies + series)
	visibility := []recommendationCatalogVisibility{{providerID: 1, unlocked: true}}
	for index := range movies + series {
		mediaType := ContentMovie
		if index >= movies {
			mediaType = ContentSeries
		}
		work := makeWork(index, mediaType)
		position := catalog.add(work, recommendationFeatures(work), visibility)
		catalog.works[position].kidsEligible = kidsRecommendationEligible(work)
	}
	indexed := time.Since(started)
	runtime.GC()
	var after runtime.MemStats
	runtime.ReadMemStats(&after)
	t.Logf("index: works=%d features=%d heap=%.1f MiB build(in-memory part)=%s",
		len(catalog.works), len(catalog.dictionary.features),
		float64(after.HeapAlloc-before.HeapAlloc)/(1<<20), indexed.Round(time.Millisecond))

	// A heavy viewer: 5,000 events over 600 titles, most of them series episodes.
	view := newRecommendationCatalogView(catalog)
	behaviors := make([]RecommendationBehavior, 0, 5000)
	for index := range 5000 {
		position := int32(random.Intn(len(catalog.works)))
		if index%3 != 0 {
			position = int32(movies + random.Intn(series))
		}
		if index >= 600 {
			position = int32(behaviors[random.Intn(600)].PositionMS)
		}
		engaged := int64(2_400_000)
		behaviors = append(behaviors, RecommendationBehavior{
			EventID: fmt.Sprintf("event-%05d", index), WorkID: catalog.works[position].workID,
			EventType: CompletionEvent, OccurredAt: now.Add(-time.Duration(random.Intn(300*24)) * time.Hour),
			PositionMS: int64(position), DurationMS: 2_700_000, EngagedMS: &engaged,
		})
	}
	lookup := snapshotWorkLookup{catalog: view, request: RecommendationSnapshotBuildRequest{ProviderIDs: []int64{1}}}
	started = time.Now()
	profile := buildTasteProfile(behaviors, lookup.featuresOf, now, DefaultRecommendationWeights())
	pool, err := lookup.pool(context.Background(), profile, false)
	if err != nil {
		t.Fatal(err)
	}
	session := newRecommendationRankSession(view, profile, now, DefaultRecommendationWeights(), &recommendationRankDiagnostics{})
	session.seedSource = lookup.seed
	session.seedSignature = func(work RecommendationWorkFeatures) recommendationFeatureSignature {
		return session.signature(catalog.byID[work.WorkID])
	}
	admitted := 0
	session.prepare = func(_ context.Context, indexes []int32) ([]bool, error) {
		admitted += len(indexes)
		result := make([]bool, len(indexes))
		for position := range result {
			result[position] = true
		}
		return result, nil
	}
	rows, err := planSnapshotRows(context.Background(), RecommendationSnapshotBuildRequest{AlgorithmSalt: "scale"}, profile,
		snapshotRowPlanner{session: session, pool: pool, offer: func(string) (snapshotOffer, bool) { return snapshotOffer{}, true }})
	if err != nil {
		t.Fatal(err)
	}
	elapsed := time.Since(started)
	items := 0
	for _, row := range rows {
		items += len(row.Items)
	}
	t.Logf("profile build: seeds=%d pool=%d rows=%d items=%d scored=%d similarity=%d elapsed=%s",
		len(profile.SeedWeights), len(pool), len(rows), items, admitted,
		session.diagnostics.SimilarityComparisons, elapsed.Round(time.Millisecond))
	if len(rows) < 4 || items < 300 {
		t.Fatalf("a production-size build planned %d rows with %d items", len(rows), items)
	}
}
