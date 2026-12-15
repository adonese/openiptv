package main

import (
	"os"
	"strings"
	"testing"
	"time"
)

func TestSkipDBActualDumpWhenProvided(t *testing.T) {
	path := os.Getenv("OPENIPTV_SKIPDB_DUMP_TEST_PATH")
	if path == "" {
		t.Skip("OPENIPTV_SKIPDB_DUMP_TEST_PATH is not set")
	}
	file, err := os.Open(path)
	if err != nil {
		t.Fatal(err)
	}
	defer file.Close()
	store, err := openSQLiteTestStore(t.TempDir()+"/actual-skipdb.db", "")
	if err != nil {
		t.Fatal(err)
	}
	defer store.Close()
	result, err := store.ImportSkipDBDump(t.Context(), file, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	if result.Count == 0 || result.Approved == 0 || result.Approved+result.Pending != result.Count {
		t.Fatalf("actual SkipDB import result = %#v", result)
	}
}

func TestSkipDBDumpImportStoresWholeSnapshotAndMatchesApprovedRows(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	importedAt := time.Date(2026, 8, 21, 10, 30, 0, 0, time.UTC)
	result, err := store.ImportSkipDBDump(t.Context(), strings.NewReader(skipDBTestDump()), importedAt)
	if err != nil {
		t.Fatal(err)
	}
	if result.Count != 5 || result.Approved != 4 || result.Pending != 1 ||
		result.SourceSHA256 == "" || !result.ImportedAt.Equal(importedAt) {
		t.Fatalf("import result = %#v", result)
	}
	var rawCount int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM skipdb_segments`).Scan(&rawCount); err != nil || rawCount != 5 {
		t.Fatalf("raw snapshot count=%d err=%v", rawCount, err)
	}

	matched, err := store.MatchSkipDBEpisode(t.Context(), "tt0903747", 1, 2, 2_400_000, importedAt)
	if err != nil {
		t.Fatal(err)
	}
	if matched.SnapshotSHA256 != result.SourceSHA256 || !matched.CoveredTypes[MediaSegmentIntro] ||
		!matched.CoveredTypes[MediaSegmentRecap] || !matched.CoveredTypes[MediaSegmentOutro] ||
		matched.CoveredTypes[MediaSegmentPreview] {
		t.Fatalf("match coverage = %#v", matched)
	}
	if len(matched.Segments) != 2 {
		t.Fatalf("matched segments = %#v", matched.Segments)
	}
	intro, outro := matched.Segments[0], matched.Segments[1]
	if intro.Type != MediaSegmentIntro || intro.StartMS != 32_000 || intro.Match != "exact" ||
		intro.Source != MediaSegmentSourceSkipDB || intro.AlgorithmVersion != skipDBMatchAlgorithm {
		t.Fatalf("intro = %#v", intro)
	}
	if outro.Type != MediaSegmentOutro || outro.StartMS != 2_300_000 || outro.EndMS != 2_400_000 ||
		!outro.Adjusted || outro.OffsetMS != -10_000 || outro.Match != "shifted" {
		t.Fatalf("outro = %#v", outro)
	}
}

func TestSkipDBDumpImportFailurePreservesPreviousSnapshot(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	before, err := store.ImportSkipDBDump(t.Context(), strings.NewReader(skipDBTestDump()), time.Now())
	if err != nil {
		t.Fatal(err)
	}
	invalid := strings.Replace(skipDBTestDump(), `"count":5`, `"count":6`, 1)
	if _, err := store.ImportSkipDBDump(t.Context(), strings.NewReader(invalid), time.Now()); err == nil {
		t.Fatal("invalid replacement was accepted")
	}
	after, err := store.SkipDBSnapshot(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	if after == nil || after.SourceSHA256 != before.SourceSHA256 || after.Count != before.Count {
		t.Fatalf("snapshot changed after invalid import: before=%#v after=%#v", before, after)
	}
}

func TestSkipDBMatcherUsesAgnosticOnlyWhenNoDurationMatchExists(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	dump := strings.Replace(skipDBTestDump(), `"count":5`, `"count":6`, 1)
	dump = strings.Replace(dump, `]}`, `,{"id":6,"imdb_id":"tt0903747","media_type":"series","season":1,"episode":3,"segment_type":"intro","status":"approved","start_ms":10000,"end_ms":70000,"duration_ms":null,"votes_up":0,"votes_down":0,"score":0,"created_at":"2026-08-20T05:00:00Z","updated_at":"2026-08-20T05:00:00Z"}]}`, 1)
	if _, err := store.ImportSkipDBDump(t.Context(), strings.NewReader(dump), time.Now()); err != nil {
		t.Fatal(err)
	}
	matched, err := store.MatchSkipDBEpisode(t.Context(), "tt0903747", 1, 3, 0, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	if len(matched.Segments) != 1 || matched.Segments[0].Match != "agnostic" ||
		matched.Segments[0].SourceDurationMS != 0 {
		t.Fatalf("agnostic match = %#v", matched)
	}
}

func skipDBTestDump() string {
	return `{"count":5,"generated_at":"2026-08-20T05:49:23.566Z","license":"ODbL 1.0 + Service Provider Reciprocity","license_url":"https://skipdb.tv/license","note":"private test snapshot","segments":[
		{"id":1,"imdb_id":"tt0903747","media_type":"series","season":1,"episode":2,"segment_type":"intro","status":"approved","start_ms":32000,"end_ms":91000,"duration_ms":2400000,"votes_up":2,"votes_down":0,"score":2,"created_at":"2026-08-20T05:00:00Z","updated_at":"2026-08-20T05:00:00Z"},
		{"id":2,"imdb_id":"tt0903747","media_type":"series","season":1,"episode":2,"segment_type":"intro","status":"pending","start_ms":100000,"end_ms":200000,"duration_ms":2400000,"votes_up":99,"votes_down":0,"score":99,"created_at":"2026-08-20T05:00:00Z","updated_at":"2026-08-20T05:00:00Z"},
		{"id":3,"imdb_id":"tt0903747","media_type":"series","season":1,"episode":2,"segment_type":"recap","status":"approved","start_ms":0,"end_ms":0,"duration_ms":2400000,"votes_up":1,"votes_down":0,"score":1,"created_at":"2026-08-20T05:00:00Z","updated_at":"2026-08-20T05:00:00Z"},
		{"id":4,"imdb_id":"tt0903747","media_type":"series","season":1,"episode":2,"segment_type":"outro","status":"approved","start_ms":2310000,"end_ms":2410000,"duration_ms":2410000,"votes_up":1,"votes_down":0,"score":1,"created_at":"2026-08-20T05:00:00Z","updated_at":"2026-08-20T05:00:00Z"},
		{"id":5,"imdb_id":"tt0903747","media_type":"series","season":1,"episode":2,"segment_type":"preview","status":"approved","start_ms":2200000,"end_ms":2250000,"duration_ms":2300000,"votes_up":1,"votes_down":0,"score":1,"created_at":"2026-08-20T05:00:00Z","updated_at":"2026-08-20T05:00:00Z"}
	]}`
}
