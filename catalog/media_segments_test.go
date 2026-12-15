package main

import (
	"reflect"
	"testing"
	"time"
)

func TestMediaSegmentsNormalizePersistAndSelectSourcePriority(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	now := time.Date(2026, 8, 21, 8, 0, 0, 123_000_000, time.UTC)
	identity := mediaSegmentIdentity{
		MediaID: episodes[0].ID, MediaType: MediaTypeEpisode,
		ParentSeriesID: series.ID, SeriesTitle: series.Name, IMDbID: "tt0903747",
		SeasonNumber: 1, EpisodeNumber: 1,
	}
	localConfidence := 0.81
	if err := store.ReplaceMediaSegments(t.Context(), identity, MediaSegmentSourceIntroSkipper, []MediaSegment{
		{Type: MediaSegmentIntro, StartMS: 30_000, EndMS: 90_000, SourceDurationMS: 2_400_000, Match: "local", Confidence: &localConfidence, AlgorithmVersion: "intro-skipper-1"},
		{Type: MediaSegmentOutro, StartMS: 2_300_000, EndMS: 2_400_000, SourceDurationMS: 2_400_000, Match: "local", AlgorithmVersion: "intro-skipper-1"},
	}, now); err != nil {
		t.Fatal(err)
	}
	skipConfidence := 0.96
	if err := store.ReplaceMediaSegments(t.Context(), identity, MediaSegmentSourceSkipDB, []MediaSegment{
		{Type: "intro", StartMS: 32_000, EndMS: 91_000, SourceDurationMS: 2_400_000, Match: "exact", Confidence: &skipConfidence, AlgorithmVersion: "skipdb-v1"},
	}, now.Add(time.Minute)); err != nil {
		t.Fatal(err)
	}

	segments, err := store.MediaSegments(t.Context(), episodes[0].ID)
	if err != nil {
		t.Fatal(err)
	}
	if len(segments) != 2 || segments[0].Type != MediaSegmentIntro || segments[0].Source != MediaSegmentSourceSkipDB ||
		segments[0].StartMS != 32_000 || segments[1].Type != MediaSegmentOutro ||
		segments[1].Source != MediaSegmentSourceIntroSkipper {
		t.Fatalf("effective segments = %#v", segments)
	}
	if segments[0].Attribution != "SkipDB" || segments[0].License != SkipDBDataLicense ||
		segments[1].Attribution == "" {
		t.Fatalf("segment provenance = %#v", segments)
	}

	if err := store.AttachMediaSegments(t.Context(), episodes); err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(episodes[0].Segments, segments) || len(episodes[1].Segments) != 0 {
		t.Fatalf("attached episodes = %#v", episodes)
	}
}

func TestMediaSegmentSuccessfulEmptyReplacementRemovesOnlyThatSource(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	identity := mediaSegmentIdentity{
		MediaID: episodes[0].ID, MediaType: MediaTypeEpisode,
		ParentSeriesID: series.ID, SeasonNumber: 1, EpisodeNumber: 1,
	}
	segment := MediaSegment{Type: MediaSegmentIntro, StartMS: 10_000, EndMS: 70_000}
	for _, source := range []string{MediaSegmentSourceIntroSkipper, MediaSegmentSourceSkipDB} {
		if err := store.ReplaceMediaSegments(t.Context(), identity, source, []MediaSegment{segment}, time.Now()); err != nil {
			t.Fatal(err)
		}
	}
	if err := store.ReplaceMediaSegments(t.Context(), identity, MediaSegmentSourceSkipDB, nil, time.Now()); err != nil {
		t.Fatal(err)
	}
	segments, err := store.MediaSegments(t.Context(), episodes[0].ID)
	if err != nil {
		t.Fatal(err)
	}
	if len(segments) != 1 || segments[0].Source != MediaSegmentSourceIntroSkipper {
		t.Fatalf("segments after empty replacement = %#v", segments)
	}
}

func TestMediaSegmentValidationRejectsUnsafeBoundsWithoutReplacingExisting(t *testing.T) {
	store, _, series, episodes := newFeedFixture(t)
	identity := mediaSegmentIdentity{MediaID: episodes[0].ID, MediaType: MediaTypeEpisode, ParentSeriesID: series.ID}
	valid := MediaSegment{Type: MediaSegmentIntro, StartMS: 10_000, EndMS: 70_000}
	if err := store.ReplaceMediaSegments(t.Context(), identity, MediaSegmentSourceSkipDB, []MediaSegment{valid}, time.Now()); err != nil {
		t.Fatal(err)
	}
	invalid := valid
	invalid.EndMS = invalid.StartMS
	if err := store.ReplaceMediaSegments(t.Context(), identity, MediaSegmentSourceSkipDB, []MediaSegment{invalid}, time.Now()); err == nil {
		t.Fatal("invalid replacement was accepted")
	}
	segments, err := store.MediaSegments(t.Context(), episodes[0].ID)
	if err != nil || len(segments) != 1 || segments[0].EndMS != valid.EndMS {
		t.Fatalf("existing segment changed after invalid replacement: %#v err=%v", segments, err)
	}
}
