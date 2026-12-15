package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strings"
	"time"
)

type MetadataField string

const (
	MetadataTitle       MetadataField = "title"
	MetadataAliases     MetadataField = "aliases"
	MetadataGenres      MetadataField = "genres"
	MetadataTags        MetadataField = "tags"
	MetadataPlot        MetadataField = "plot"
	MetadataCast        MetadataField = "cast"
	MetadataDirector    MetadataField = "director"
	MetadataCreator     MetadataField = "creator"
	MetadataYear        MetadataField = "year"
	MetadataRuntimeMS   MetadataField = "runtime_ms"
	MetadataLanguage    MetadataField = "language"
	MetadataCountry     MetadataField = "country"
	MetadataFranchise   MetadataField = "franchise"
	MetadataCollection  MetadataField = "collection"
	MetadataRating      MetadataField = "rating"
	MetadataPopularity  MetadataField = "popularity"
	MetadataBackdropURL MetadataField = "backdrop_url"
)

type MetadataFact struct {
	WorkID         string
	Field          MetadataField
	ValueJSON      json.RawMessage
	Source         string
	SourceRecordID string
	SourceVersion  string
	Confidence     float64
	ObservedAt     time.Time
	ExpiresAt      *time.Time
	Attribution    string
}

type MetadataOverride struct {
	WorkID    string
	Field     MetadataField
	ValueJSON json.RawMessage
	UpdatedAt time.Time
	UpdatedBy string
}

type ResolvedMetadataValue struct {
	Field          MetadataField
	ValueJSON      json.RawMessage
	Source         string
	SourceRecordID string
	Confidence     float64
	ObservedAt     time.Time
	ExpiresAt      *time.Time
	Attribution    string
	Override       bool
}

type MetadataResolutionPolicy struct {
	SourcePriority map[string]int
}

type EnrichmentRequest struct {
	WorkID      string
	MediaType   string
	Title       string
	Year        int
	ExternalIDs []ExternalIdentity
	Fields      []MetadataField
}

type MetadataSourceDescriptor struct {
	Name               string
	Attribution        string
	AlgorithmVersion   string
	MaximumConcurrency int
	RequestsPerMinute  int
	DailyRequestBudget int
	// RequestCost is the maximum number of upstream HTTP calls one Enrich
	// invocation can make. Budget reservation uses this conservative cost.
	RequestCost int
	FactTTL     time.Duration
}

type MetadataSourceAdapter interface {
	Descriptor() MetadataSourceDescriptor
	Enrich(context.Context, []EnrichmentRequest) ([]MetadataFact, error)
}

type MetadataAdapterRegistry struct {
	adapters map[string]MetadataSourceAdapter
}

func NewMetadataAdapterRegistry(adapters ...MetadataSourceAdapter) (*MetadataAdapterRegistry, error) {
	registry := &MetadataAdapterRegistry{adapters: make(map[string]MetadataSourceAdapter, len(adapters))}
	for _, adapter := range adapters {
		if adapter == nil {
			return nil, errors.New("metadata adapter cannot be nil")
		}
		descriptor := adapter.Descriptor()
		name := strings.ToLower(strings.TrimSpace(descriptor.Name))
		if name == "" || strings.TrimSpace(descriptor.AlgorithmVersion) == "" {
			return nil, errors.New("metadata adapter name and algorithm version are required")
		}
		if descriptor.MaximumConcurrency < 1 || descriptor.RequestsPerMinute < 1 || descriptor.DailyRequestBudget < 1 {
			return nil, fmt.Errorf("metadata adapter %q must define positive concurrency and request budgets", name)
		}
		if descriptor.RequestCost < 0 || descriptor.RequestCost > descriptor.RequestsPerMinute ||
			descriptor.RequestCost > descriptor.DailyRequestBudget {
			return nil, fmt.Errorf("metadata adapter %q has an invalid request cost", name)
		}
		if _, duplicate := registry.adapters[name]; duplicate {
			return nil, fmt.Errorf("metadata adapter %q is registered more than once", name)
		}
		registry.adapters[name] = adapter
	}
	return registry, nil
}

func (r *MetadataAdapterRegistry) Adapter(name string) (MetadataSourceAdapter, bool) {
	if r == nil {
		return nil, false
	}
	adapter, found := r.adapters[strings.ToLower(strings.TrimSpace(name))]
	return adapter, found
}

func (r *MetadataAdapterRegistry) Sources() []MetadataSourceDescriptor {
	if r == nil {
		return nil
	}
	result := make([]MetadataSourceDescriptor, 0, len(r.adapters))
	for _, adapter := range r.adapters {
		result = append(result, adapter.Descriptor())
	}
	sort.Slice(result, func(i, j int) bool {
		return strings.ToLower(result[i].Name) < strings.ToLower(result[j].Name)
	})
	return result
}

func ResolveMetadataFacts(
	workID string,
	facts []MetadataFact,
	overrides []MetadataOverride,
	now time.Time,
	policy MetadataResolutionPolicy,
) (map[MetadataField]ResolvedMetadataValue, error) {
	workID = strings.TrimSpace(workID)
	if workID == "" {
		return nil, errors.New("work_id is required")
	}
	resolved := make(map[MetadataField]ResolvedMetadataValue)
	for _, fact := range facts {
		if fact.WorkID != workID {
			continue
		}
		if err := validateMetadataFact(fact); err != nil {
			return nil, err
		}
		if fact.ExpiresAt != nil && !now.Before(*fact.ExpiresAt) {
			continue
		}
		candidate := ResolvedMetadataValue{
			Field: fact.Field, ValueJSON: append(json.RawMessage(nil), fact.ValueJSON...),
			Source: strings.ToLower(strings.TrimSpace(fact.Source)), SourceRecordID: fact.SourceRecordID,
			Confidence: fact.Confidence, ObservedAt: fact.ObservedAt, ExpiresAt: fact.ExpiresAt,
			Attribution: fact.Attribution,
		}
		current, found := resolved[fact.Field]
		if !found || metadataFactWins(candidate, current, policy) {
			resolved[fact.Field] = candidate
		}
	}

	for _, override := range overrides {
		if override.WorkID != workID {
			continue
		}
		if override.Field == "" || len(override.ValueJSON) == 0 || !json.Valid(override.ValueJSON) {
			return nil, fmt.Errorf("invalid metadata override for %s", override.Field)
		}
		current, found := resolved[override.Field]
		if found && current.Override && !override.UpdatedAt.After(current.ObservedAt) {
			continue
		}
		resolved[override.Field] = ResolvedMetadataValue{
			Field: override.Field, ValueJSON: append(json.RawMessage(nil), override.ValueJSON...),
			Source: "manual_override", Confidence: 1, ObservedAt: override.UpdatedAt, Override: true,
		}
	}
	return resolved, nil
}

func validateMetadataFact(fact MetadataFact) error {
	if strings.TrimSpace(fact.WorkID) == "" || fact.Field == "" || strings.TrimSpace(fact.Source) == "" {
		return errors.New("metadata fact work_id, field, and source are required")
	}
	if len(fact.ValueJSON) == 0 || !json.Valid(fact.ValueJSON) {
		return fmt.Errorf("metadata fact %s from %s contains invalid JSON", fact.Field, fact.Source)
	}
	if fact.Confidence < 0 || fact.Confidence > 1 {
		return fmt.Errorf("metadata fact %s confidence must be between 0 and 1", fact.Field)
	}
	if fact.ObservedAt.IsZero() {
		return fmt.Errorf("metadata fact %s observed_at is required", fact.Field)
	}
	return nil
}

func metadataFactWins(candidate, current ResolvedMetadataValue, policy MetadataResolutionPolicy) bool {
	if current.Override {
		return false
	}
	if candidate.Confidence != current.Confidence {
		return candidate.Confidence > current.Confidence
	}
	candidatePriority := policy.SourcePriority[strings.ToLower(candidate.Source)]
	currentPriority := policy.SourcePriority[strings.ToLower(current.Source)]
	if candidatePriority != currentPriority {
		return candidatePriority > currentPriority
	}
	if !candidate.ObservedAt.Equal(current.ObservedAt) {
		return candidate.ObservedAt.After(current.ObservedAt)
	}
	if candidate.Source != current.Source {
		return candidate.Source < current.Source
	}
	return candidate.SourceRecordID < current.SourceRecordID
}

func NormalizeTaxonomyValues(values ...string) []string {
	seen := make(map[string]struct{})
	for _, value := range values {
		for _, part := range strings.FieldsFunc(value, func(r rune) bool {
			return r == ',' || r == ';' || r == '|' || r == '/'
		}) {
			normalized := normalizeRecommendationValue(part)
			if normalized != "" {
				seen[normalized] = struct{}{}
			}
		}
	}
	result := make([]string, 0, len(seen))
	for value := range seen {
		result = append(result, value)
	}
	sort.Strings(result)
	return result
}
