package main

import (
	"context"
	"encoding/json"
	"reflect"
	"testing"
	"time"
)

func TestMetadataResolutionUsesOverrideThenConfidencePriorityAndFreshness(t *testing.T) {
	now := recommendationTestNow()
	old := now.Add(-24 * time.Hour)
	facts := []MetadataFact{
		metadataTestFact("work", MetadataGenres, `["drama"]`, "provider", 0.6, now),
		metadataTestFact("work", MetadataGenres, `["thriller"]`, "tmdb", 0.9, old),
		metadataTestFact("work", MetadataPlot, `"older high-confidence plot"`, "wikidata", 0.8, old),
		metadataTestFact("work", MetadataPlot, `"newer preferred-source plot"`, "tmdb", 0.8, now),
	}
	resolved, err := ResolveMetadataFacts("work", facts, []MetadataOverride{{
		WorkID: "work", Field: MetadataGenres, ValueJSON: json.RawMessage(`["science fiction"]`),
		UpdatedAt: now.Add(time.Minute), UpdatedBy: "owner",
	}}, now, MetadataResolutionPolicy{SourcePriority: map[string]int{"tmdb": 20, "wikidata": 10, "provider": 1}})
	if err != nil {
		t.Fatal(err)
	}
	if string(resolved[MetadataGenres].ValueJSON) != `["science fiction"]` || !resolved[MetadataGenres].Override ||
		resolved[MetadataGenres].Source != "manual_override" {
		t.Fatalf("override resolution = %#v", resolved[MetadataGenres])
	}
	if string(resolved[MetadataPlot].ValueJSON) != `"newer preferred-source plot"` || resolved[MetadataPlot].Source != "tmdb" {
		t.Fatalf("fact resolution = %#v", resolved[MetadataPlot])
	}
}

func TestMetadataResolutionIgnoresExpiredFactsAndKeepsProvenance(t *testing.T) {
	now := recommendationTestNow()
	expiredAt := now
	freshExpires := now.Add(24 * time.Hour)
	expired := metadataTestFact("work", MetadataRating, `9.9`, "tmdb", 1, now.Add(-time.Hour))
	expired.ExpiresAt = &expiredAt
	fresh := metadataTestFact("work", MetadataRating, `8.1`, "wikidata", 0.8, now)
	fresh.ExpiresAt = &freshExpires
	fresh.SourceRecordID = "Q123"
	fresh.Attribution = "Wikidata"
	resolved, err := ResolveMetadataFacts("work", []MetadataFact{expired, fresh}, nil, now, MetadataResolutionPolicy{})
	if err != nil {
		t.Fatal(err)
	}
	value := resolved[MetadataRating]
	if string(value.ValueJSON) != `8.1` || value.Source != "wikidata" || value.SourceRecordID != "Q123" ||
		value.Attribution != "Wikidata" || value.ExpiresAt == nil || !value.ExpiresAt.Equal(freshExpires) {
		t.Fatalf("fresh provenance = %#v", value)
	}
}

func TestMetadataResolutionIsDeterministicOnEqualFacts(t *testing.T) {
	now := recommendationTestNow()
	left := metadataTestFact("work", MetadataCountry, `"sudan"`, "z-source", 0.8, now)
	left.SourceRecordID = "2"
	right := metadataTestFact("work", MetadataCountry, `"uae"`, "a-source", 0.8, now)
	right.SourceRecordID = "1"
	first, err := ResolveMetadataFacts("work", []MetadataFact{left, right}, nil, now, MetadataResolutionPolicy{})
	if err != nil {
		t.Fatal(err)
	}
	second, err := ResolveMetadataFacts("work", []MetadataFact{right, left}, nil, now, MetadataResolutionPolicy{})
	if err != nil {
		t.Fatal(err)
	}
	if !reflect.DeepEqual(first, second) || first[MetadataCountry].Source != "a-source" {
		t.Fatalf("resolution depends on input order: first=%#v second=%#v", first, second)
	}
}

func TestMetadataResolutionRejectsMalformedFactsWithoutOverwritingProviderData(t *testing.T) {
	now := recommendationTestNow()
	_, err := ResolveMetadataFacts("work", []MetadataFact{{
		WorkID: "work", Field: MetadataPlot, ValueJSON: json.RawMessage(`not-json`),
		Source: "tmdb", Confidence: 0.9, ObservedAt: now,
	}}, nil, now, MetadataResolutionPolicy{})
	if err == nil {
		t.Fatal("invalid source fact was accepted")
	}
	otherWork, err := ResolveMetadataFacts("work", []MetadataFact{
		metadataTestFact("other-work", MetadataPlot, `"unrelated"`, "tmdb", 1, now),
	}, nil, now, MetadataResolutionPolicy{})
	if err != nil || len(otherWork) != 0 {
		t.Fatalf("other-work fact leaked across boundary: %#v err=%v", otherWork, err)
	}
}

func TestMetadataAdapterRegistryIsReplaceableBudgetedAndDeterministic(t *testing.T) {
	tmdb := metadataTestAdapter{descriptor: MetadataSourceDescriptor{
		Name: "TMDB", AlgorithmVersion: "tmdb-v1", MaximumConcurrency: 2,
		RequestsPerMinute: 30, DailyRequestBudget: 500, FactTTL: 30 * 24 * time.Hour,
	}}
	wikidata := metadataTestAdapter{descriptor: MetadataSourceDescriptor{
		Name: "wikidata", AlgorithmVersion: "wikidata-v1", MaximumConcurrency: 1,
		RequestsPerMinute: 10, DailyRequestBudget: 100,
	}}
	registry, err := NewMetadataAdapterRegistry(tmdb, wikidata)
	if err != nil {
		t.Fatal(err)
	}
	if adapter, found := registry.Adapter(" tmdb "); !found || adapter.Descriptor().AlgorithmVersion != "tmdb-v1" {
		t.Fatalf("adapter lookup = %#v found=%t", adapter, found)
	}
	sources := registry.Sources()
	if len(sources) != 2 || sources[0].Name != "TMDB" || sources[1].Name != "wikidata" {
		t.Fatalf("source order = %#v", sources)
	}
	if _, err := NewMetadataAdapterRegistry(tmdb, tmdb); err == nil {
		t.Fatal("duplicate source registration succeeded")
	}
	invalid := metadataTestAdapter{descriptor: MetadataSourceDescriptor{Name: "bad", AlgorithmVersion: "v1"}}
	if _, err := NewMetadataAdapterRegistry(invalid); err == nil {
		t.Fatal("unbudgeted adapter registration succeeded")
	}
}

func TestTaxonomyNormalizationSplitsDeduplicatesAndSorts(t *testing.T) {
	got := NormalizeTaxonomyValues("Sci-Fi, Drama", "drama | Science Fiction", " sci-fi ")
	want := []string{"drama", "sci-fi", "science fiction"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("taxonomy = %#v want %#v", got, want)
	}
}

type metadataTestAdapter struct {
	descriptor MetadataSourceDescriptor
}

func (a metadataTestAdapter) Descriptor() MetadataSourceDescriptor { return a.descriptor }

func (a metadataTestAdapter) Enrich(context.Context, []EnrichmentRequest) ([]MetadataFact, error) {
	return nil, nil
}

func metadataTestFact(
	workID string,
	field MetadataField,
	value string,
	source string,
	confidence float64,
	observedAt time.Time,
) MetadataFact {
	return MetadataFact{
		WorkID: workID, Field: field, ValueJSON: json.RawMessage(value), Source: source,
		Confidence: confidence, ObservedAt: observedAt,
	}
}
