package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"maps"
	"math"
	"slices"
	"sort"
	"strings"
	"time"
)

const (
	maximumRecommendationEvaluationK         = 100
	maximumRecommendationEvaluationCases     = 2000
	maximumRecommendationEvaluationWorks     = 5000
	maximumRecommendationEvaluationBehaviors = 20000
)

var ErrInvalidRecommendationEvaluation = errors.New("invalid recommendation evaluation")

type RecommendationEvaluationModel string

const (
	EvaluationModelContent        RecommendationEvaluationModel = "CONTENT"
	EvaluationModelAlphabetical   RecommendationEvaluationModel = "ALPHABETICAL"
	EvaluationModelPopular        RecommendationEvaluationModel = "POPULAR"
	EvaluationModelRecentPopular  RecommendationEvaluationModel = "RECENT_POPULAR"
	EvaluationModelCategoryRating RecommendationEvaluationModel = "CATEGORY_RATING"
)

type RecommendationEvaluationSegment string

const (
	EvaluationSegmentAll        RecommendationEvaluationSegment = "ALL"
	EvaluationSegmentCold       RecommendationEvaluationSegment = "COLD"
	EvaluationSegmentWarm       RecommendationEvaluationSegment = "WARM"
	EvaluationSegmentMovie      RecommendationEvaluationSegment = "MOVIE"
	EvaluationSegmentSeries     RecommendationEvaluationSegment = "SERIES"
	EvaluationSegmentColdMovie  RecommendationEvaluationSegment = "COLD_MOVIE"
	EvaluationSegmentColdSeries RecommendationEvaluationSegment = "COLD_SERIES"
	EvaluationSegmentWarmMovie  RecommendationEvaluationSegment = "WARM_MOVIE"
	EvaluationSegmentWarmSeries RecommendationEvaluationSegment = "WARM_SERIES"
)

var recommendationEvaluationModels = []RecommendationEvaluationModel{
	EvaluationModelContent,
	EvaluationModelAlphabetical,
	EvaluationModelPopular,
	EvaluationModelRecentPopular,
	EvaluationModelCategoryRating,
}

var recommendationEvaluationSegments = []RecommendationEvaluationSegment{
	EvaluationSegmentAll,
	EvaluationSegmentCold,
	EvaluationSegmentWarm,
	EvaluationSegmentMovie,
	EvaluationSegmentSeries,
	EvaluationSegmentColdMovie,
	EvaluationSegmentColdSeries,
	EvaluationSegmentWarmMovie,
	EvaluationSegmentWarmSeries,
}

// RecommendationEvaluationWork is the immutable, as-of item snapshot used by
// offline evaluation. FeatureSnapshotAt on the request must be no later than
// the beginning of the holdout. That explicit contract prevents a caller from
// accidentally evaluating old interactions with future enrichment data.
type RecommendationEvaluationWork struct {
	Features        RecommendationWorkFeatures
	DisplayTitle    string
	MetadataMatched bool
}

// RecommendationEvaluationRequest evaluates first-time meaningful positives
// in [HoldoutStart, EvaluationEnd). All interactions at the target timestamp
// are withheld together; only strictly earlier interactions may shape a list.
// Inputs are rejected rather than silently truncated at the hard bounds.
type RecommendationEvaluationRequest struct {
	FeatureSnapshotAt time.Time
	HoldoutStart      time.Time
	EvaluationEnd     time.Time
	K                 int
	MaxCases          int
	MaxCandidates     int
	IncludeLocked     bool
	AlgorithmSalt     string
	Weights           RecommendationWeights
	Works             []RecommendationEvaluationWork
	Behaviors         []RecommendationBehavior
	// Events carries ledger context for replay. Behaviors is shorthand for events
	// available immediately at their occurrence time.
	Events []RecommendationEvaluationEvent
}

// RecommendationStoreEvaluationRequest bounds every database read. The
// adapter is deliberately read-only and has no API/CLI exposure, making it
// suitable for an operator-controlled production database copy. The catalog
// portion of that copy must have been captured at FeatureSnapshotAt; current
// content_works rows are intentionally not presented as historical versions.
type RecommendationStoreEvaluationRequest struct {
	ProfileID         string
	FeatureSnapshotAt time.Time
	HoldoutStart      time.Time
	EvaluationEnd     time.Time
	K                 int
	MaxCases          int
	MaxCandidates     int
	// MaxBehaviors bounds the pre-holdout lookback and the holdout arrival window separately.
	MaxBehaviors  int
	ProviderIDs   []int64
	IncludeLocked bool
	AlgorithmSalt string
	ModelVersion  string // Same-day row stabilization uses only a matching published model.
	Weights       RecommendationWeights
}

type RecommendationEvaluationReport struct {
	Protocol                  string                                `json:"protocol"`
	FeatureSnapshotAt         time.Time                             `json:"feature_snapshot_at"`
	HoldoutStart              time.Time                             `json:"holdout_start"`
	EvaluationEnd             time.Time                             `json:"evaluation_end"`
	K                         int                                   `json:"k"`
	CandidateWorks            int                                   `json:"candidate_works"`
	InputBehaviors            int                                   `json:"input_behaviors"`
	RelevantHoldoutEvents     int                                   `json:"relevant_holdout_events"`
	EvaluatedCases            int                                   `json:"evaluated_cases"`
	SkippedPreviouslyPositive int                                   `json:"skipped_previously_positive"`
	SkippedUnresolvedWork     int                                   `json:"skipped_unresolved_work"`
	SkippedUnavailableTarget  int                                   `json:"skipped_unavailable_target"`
	CasesDroppedByBound       int                                   `json:"cases_dropped_by_bound"`
	BehaviorHistoryTruncated  bool                                  `json:"behavior_history_truncated"`
	HistoryLimits             RecommendationEvaluationHistoryLimits `json:"history_limits"`
	RetrievalMisses           int                                   `json:"retrieval_misses"`
	SkippedExcludedTarget     int                                   `json:"skipped_excluded_target"`
	Models                    []RecommendationModelEvaluation       `json:"models"`
}

// These flags describe observable gaps. A frozen extract cannot prove that
// an already deleted ledger event ever existed.
type RecommendationEvaluationHistoryLimits struct {
	LookbackBound           bool `json:"lookback_bound"`
	HoldoutBound            bool `json:"holdout_bound"`
	SnapshotInteractions    bool `json:"snapshot_interactions"`
	RetiredWorks            bool `json:"retired_works"`
	SnapshotFeedback        bool `json:"snapshot_feedback"`
	MissingFeedbackSource   bool `json:"missing_feedback_source"`
	CheckpointWithoutLedger bool `json:"checkpoint_without_ledger"`
}

func (h RecommendationEvaluationHistoryLimits) truncated() bool {
	return h != (RecommendationEvaluationHistoryLimits{})
}

type RecommendationEvaluationEvent struct {
	RecommendationBehavior
	ReceivedAt  time.Time
	SubjectType string
	SubjectID   string
	UndoEventID string
	checkpoint  *evaluationCheckpoint
}

type RecommendationModelEvaluation struct {
	Model    RecommendationEvaluationModel     `json:"model"`
	Segments []RecommendationSegmentEvaluation `json:"segments"`
}

type RecommendationSegmentEvaluation struct {
	Segment RecommendationEvaluationSegment `json:"segment"`
	Metrics RecommendationEvaluationMetrics `json:"metrics"`
}

type RecommendationEvaluationMetrics struct {
	Cases                 int     `json:"cases"`
	Recommendations       int     `json:"recommendations"`
	RetrievalMisses       int     `json:"retrieval_misses"`
	RankingMisses         int     `json:"ranking_misses"`
	Hits                  int     `json:"hits"`
	RecallAtK             float64 `json:"recall_at_k"`
	NDCGAtK               float64 `json:"ndcg_at_k"`
	Coverage              float64 `json:"coverage"`
	IntraListDiversity    float64 `json:"intra_list_diversity"`
	Novelty               float64 `json:"novelty"`
	UnmatchedMetadataRate float64 `json:"unmatched_metadata_rate"`
}

type recommendationEvaluationCase struct {
	previous         MaterializedRecommendationSnapshot
	lookup           snapshotWorkLookup
	pool             []int32
	servedExclusions map[string]struct{}
	retrieved        bool
	target           RecommendationEvaluationWork
	profile          TasteProfile
	candidates       []RecommendationEvaluationWork
	occurredAt       time.Time
}

type recommendationEvaluationAccumulator struct {
	cases             int
	recommendations   int
	retrievalMisses   int
	hits              int
	discountedGain    float64
	diversitySum      float64
	diversityPairs    int
	noveltySum        float64
	unmatchedMetadata int
	recommendedWorks  map[evaluationIdentity]struct{}
	eligibleWorks     map[evaluationIdentity]struct{}
}

// EvaluateRecommendationModels performs a deterministic chronological
// holdout. A held-out label is a first-time event strong enough to seed the
// production taste model. Exposures, opens, starts, and failures are never
// relevance labels, though eligible weak intent before a target may shape its
// training profile exactly as it does in production.
func EvaluateRecommendationModels(request RecommendationEvaluationRequest) (RecommendationEvaluationReport, error) {
	return evaluateRecommendationModels(context.Background(), request, nil)
}

// sampled is fixed before reading any targets. Extra store-loaded works may
// describe a label or a seed, but can never enter the retrieval pool.
type evaluationStoreReplay struct {
	store                   *Store
	profileID, modelVersion string
	sampled                 map[string]bool
	outsideKidsPolicy       map[string]bool
}

func evaluateRecommendationModels(ctx context.Context, request RecommendationEvaluationRequest, replay *evaluationStoreReplay) (RecommendationEvaluationReport, error) {
	request, err := normalizeRecommendationEvaluationRequest(request, replay != nil)
	if err != nil {
		return RecommendationEvaluationReport{}, err
	}
	works, workByID, err := normalizeRecommendationEvaluationWorks(request.Works)
	if err != nil {
		return RecommendationEvaluationReport{}, err
	}
	events, err := normalizeEvaluationEvents(request)
	if err != nil {
		return RecommendationEvaluationReport{}, err
	}

	report := RecommendationEvaluationReport{
		Protocol:          "PREQUENTIAL_CHRONOLOGICAL_HOLDOUT_V2",
		FeatureSnapshotAt: request.FeatureSnapshotAt,
		HoldoutStart:      request.HoldoutStart,
		EvaluationEnd:     request.EvaluationEnd,
		K:                 request.K,
		InputBehaviors:    len(events),
	}
	var sampled map[string]bool
	if replay != nil {
		sampled = replay.sampled
	}
	lookup := evaluationWorkLookup(request, works, workByID, sampled)
	if replay != nil {
		for id := range replay.outsideKidsPolicy {
			delete(lookup.history, id)
		}
	}
	report.CandidateWorks = len(lookup.catalog.works)
	targets, stats := recommendationEvaluationTargets(request, works, lookup, events)
	report.RelevantHoldoutEvents = stats.relevant
	report.SkippedPreviouslyPositive = stats.previouslyPositive
	report.SkippedUnresolvedWork = stats.unresolved
	report.SkippedUnavailableTarget = stats.unavailable
	report.CasesDroppedByBound = stats.dropped
	if err := evaluateRecommendationTargets(ctx, request, lookup, works, targets, events, replay, &report); err != nil {
		return RecommendationEvaluationReport{}, err
	}
	return report, nil
}

// EvaluateRecommendationModels reads a bounded set of interaction labels and
// candidate features, then delegates to the pure evaluator. It does not
// materialize snapshots, enqueue work, or mutate recommendation state.
func (s *Store) EvaluateRecommendationModels(
	ctx context.Context,
	request RecommendationStoreEvaluationRequest,
) (RecommendationEvaluationReport, error) {
	if s == nil || s.db == nil {
		return RecommendationEvaluationReport{}, invalidRecommendationEvaluationf("store is unavailable")
	}
	request.ProfileID = strings.TrimSpace(request.ProfileID)
	if request.ProfileID == "" {
		request.ProfileID = defaultProfileID
	}
	if request.MaxBehaviors <= 0 {
		request.MaxBehaviors = 5000
	}
	if request.MaxBehaviors > maximumRecommendationEvaluationBehaviors {
		return RecommendationEvaluationReport{}, invalidRecommendationEvaluationf(
			"max_behaviors cannot exceed %d", maximumRecommendationEvaluationBehaviors,
		)
	}
	if request.K <= 0 || request.K > maximumRecommendationEvaluationK {
		return RecommendationEvaluationReport{}, invalidRecommendationEvaluationf(
			"k must be between 1 and %d", maximumRecommendationEvaluationK,
		)
	}
	if request.MaxCases <= 0 {
		request.MaxCases = 500
	}
	if request.MaxCases > maximumRecommendationEvaluationCases {
		return RecommendationEvaluationReport{}, invalidRecommendationEvaluationf(
			"max_cases cannot exceed %d", maximumRecommendationEvaluationCases,
		)
	}
	if request.MaxCandidates <= 0 {
		request.MaxCandidates = min(2000, maximumRecommendationEvaluationWorks)
	}
	if request.MaxCandidates > maximumRecommendationEvaluationWorks {
		return RecommendationEvaluationReport{}, invalidRecommendationEvaluationf(
			"max_candidates cannot exceed %d", maximumRecommendationEvaluationWorks,
		)
	}
	request.ProviderIDs = normalizedProviderIDs(request.ProviderIDs)
	if len(request.ProviderIDs) > 64 {
		return RecommendationEvaluationReport{}, invalidRecommendationEvaluationf("too many provider filters")
	}
	request.FeatureSnapshotAt = request.FeatureSnapshotAt.UTC().Truncate(time.Millisecond)
	request.HoldoutStart = request.HoldoutStart.UTC().Truncate(time.Millisecond)
	request.EvaluationEnd = request.EvaluationEnd.UTC().Truncate(time.Millisecond)
	if request.FeatureSnapshotAt.IsZero() || request.HoldoutStart.IsZero() || request.EvaluationEnd.IsZero() {
		return RecommendationEvaluationReport{}, invalidRecommendationEvaluationf(
			"feature_snapshot_at, holdout_start, and evaluation_end are required",
		)
	}
	if request.FeatureSnapshotAt.After(request.HoldoutStart) ||
		!request.EvaluationEnd.After(request.HoldoutStart) {
		return RecommendationEvaluationReport{}, invalidRecommendationEvaluationf("invalid chronological evaluation window")
	}
	if _, err := profileByID(ctx, s.db, request.ProfileID); err != nil {
		return RecommendationEvaluationReport{}, err
	}

	kids, err := viewerProfileIsKids(ctx, s.db, request.ProfileID)
	if err != nil {
		return RecommendationEvaluationReport{}, err
	}
	if kids {
		request.IncludeLocked = false
	}
	events, limits, err := s.loadEvaluationEvents(ctx, request)
	if err != nil {
		return RecommendationEvaluationReport{}, fmt.Errorf("load evaluation history: %w", err)
	}
	features, _, err := s.loadSnapshotCandidates(ctx, RecommendationSnapshotBuildRequest{
		ProfileID: request.ProfileID, GeneratedAt: request.FeatureSnapshotAt,
		ProviderIDs: request.ProviderIDs, IncludeLocked: request.IncludeLocked, CandidateLimit: request.MaxCandidates,
	}, nil)
	if err != nil {
		return RecommendationEvaluationReport{}, fmt.Errorf("load recommendation evaluation candidates: %w", err)
	}
	sampled := make(map[string]bool, len(features))
	for _, work := range features {
		sampled[work.WorkID] = true
	}
	missing := make(map[string]bool)
	for _, event := range events {
		if event.WorkID != "" && !sampled[event.WorkID] {
			missing[event.WorkID] = true
		}
	}
	ids := slices.Sorted(maps.Keys(missing))
	history, err := s.loadRecommendationWorkFeatures(ctx, s.db, ids, request.FeatureSnapshotAt)
	if err != nil {
		return RecommendationEvaluationReport{}, err
	}
	offers, err := s.loadBestSnapshotOffers(ctx, request.ProfileID, ids, request.ProviderIDs, request.IncludeLocked, request.FeatureSnapshotAt)
	if err != nil {
		return RecommendationEvaluationReport{}, err
	}
	outsideKidsPolicy := make(map[string]bool)
	for _, work := range history {
		offer, playable := offers[work.WorkID]
		work.Active, work.Hidden, work.Locked = playable, !playable, !playable || offer.Health.Locked
		if kids && (!playable || !kidsRecommendationEligible(work)) {
			work.Hidden = true
			outsideKidsPolicy[work.WorkID] = true
		}
		features = append(features, work)
	}
	works, err := s.loadRecommendationEvaluationWorkLabels(ctx, features, request.FeatureSnapshotAt)
	if err != nil {
		return RecommendationEvaluationReport{}, fmt.Errorf("load recommendation evaluation labels: %w", err)
	}
	report, err := evaluateRecommendationModels(ctx, RecommendationEvaluationRequest{
		FeatureSnapshotAt: request.FeatureSnapshotAt,
		HoldoutStart:      request.HoldoutStart,
		EvaluationEnd:     request.EvaluationEnd,
		K:                 request.K,
		MaxCases:          request.MaxCases,
		MaxCandidates:     request.MaxCandidates,
		IncludeLocked:     request.IncludeLocked,
		AlgorithmSalt:     request.AlgorithmSalt,
		Weights:           request.Weights,
		Works:             works,
		Events:            events,
	}, &evaluationStoreReplay{
		store: s, profileID: request.ProfileID, modelVersion: request.ModelVersion,
		sampled: sampled, outsideKidsPolicy: outsideKidsPolicy,
	})
	if err != nil {
		return RecommendationEvaluationReport{}, err
	}
	report.HistoryLimits.LookbackBound = limits.LookbackBound
	report.HistoryLimits.HoldoutBound = limits.HoldoutBound
	report.HistoryLimits.CheckpointWithoutLedger = limits.CheckpointWithoutLedger
	report.BehaviorHistoryTruncated = report.HistoryLimits.truncated()
	return report, nil
}

func (s *Store) loadRecommendationEvaluationWorkLabels(
	ctx context.Context,
	features []RecommendationWorkFeatures,
	asOf time.Time,
) ([]RecommendationEvaluationWork, error) {
	works := make([]RecommendationEvaluationWork, len(features))
	indexByID := make(map[string]int, len(features))
	for index, feature := range features {
		works[index].Features = feature
		indexByID[feature.WorkID] = index
	}
	const batchSize = 300
	workIDs := make([]string, 0, len(indexByID))
	for workID := range indexByID {
		workIDs = append(workIDs, workID)
	}
	sort.Strings(workIDs)
	for start := 0; start < len(workIDs); start += batchSize {
		end := min(start+batchSize, len(workIDs))
		batch := workIDs[start:end]
		arguments := make([]any, 0, len(batch)+4)
		arguments = append(arguments, asOf.UnixMilli(), asOf.UnixMilli(), asOf.UnixMilli())
		for _, workID := range batch {
			arguments = append(arguments, workID)
		}
		arguments = append(arguments, asOf.UnixMilli())
		rows, err := s.db.QueryContext(ctx, `
			SELECT w.work_id, w.display_title,
				EXISTS(
					SELECT 1 FROM metadata_facts mf
					WHERE mf.work_id=w.work_id
						AND mf.observed_at<=?
						AND (mf.expires_at IS NULL OR mf.expires_at>?)
				) OR EXISTS(
					SELECT 1 FROM metadata_overrides mo
					WHERE mo.work_id=w.work_id AND mo.updated_at<=?
				)
			FROM content_works w
			WHERE w.work_id IN (`+placeholders(len(batch))+`)
				AND w.created_at<=?
			ORDER BY w.work_id
		`, arguments...)
		if err != nil {
			return nil, err
		}
		for rows.Next() {
			var workID, title string
			var matched bool
			if err := rows.Scan(&workID, &title, &matched); err != nil {
				rows.Close()
				return nil, err
			}
			index, found := indexByID[workID]
			if !found {
				continue
			}
			works[index].DisplayTitle = title
			works[index].MetadataMatched = matched
		}
		if err := rows.Close(); err != nil {
			return nil, err
		}
	}
	filtered := works[:0]
	for _, work := range works {
		if work.DisplayTitle != "" {
			filtered = append(filtered, work)
		}
	}
	return filtered, nil
}

func normalizeRecommendationEvaluationRequest(request RecommendationEvaluationRequest, storeSample bool) (RecommendationEvaluationRequest, error) {
	request.FeatureSnapshotAt = request.FeatureSnapshotAt.UTC().Truncate(time.Millisecond)
	request.HoldoutStart = request.HoldoutStart.UTC().Truncate(time.Millisecond)
	request.EvaluationEnd = request.EvaluationEnd.UTC().Truncate(time.Millisecond)
	if request.FeatureSnapshotAt.IsZero() || request.HoldoutStart.IsZero() || request.EvaluationEnd.IsZero() {
		return request, invalidRecommendationEvaluationf(
			"feature_snapshot_at, holdout_start, and evaluation_end are required",
		)
	}
	if request.FeatureSnapshotAt.After(request.HoldoutStart) {
		return request, invalidRecommendationEvaluationf("feature_snapshot_at must not be after holdout_start")
	}
	if !request.EvaluationEnd.After(request.HoldoutStart) {
		return request, invalidRecommendationEvaluationf("evaluation_end must be after holdout_start")
	}
	if request.K <= 0 || request.K > maximumRecommendationEvaluationK {
		return request, invalidRecommendationEvaluationf(
			"k must be between 1 and %d", maximumRecommendationEvaluationK,
		)
	}
	if request.MaxCases <= 0 {
		request.MaxCases = 500
	}
	if request.MaxCases > maximumRecommendationEvaluationCases {
		return request, invalidRecommendationEvaluationf(
			"max_cases cannot exceed %d", maximumRecommendationEvaluationCases,
		)
	}
	if request.MaxCandidates <= 0 {
		request.MaxCandidates = min(2000, maximumRecommendationEvaluationWorks)
	}
	if request.MaxCandidates > maximumRecommendationEvaluationWorks {
		return request, invalidRecommendationEvaluationf(
			"max_candidates cannot exceed %d", maximumRecommendationEvaluationWorks,
		)
	}
	if !storeSample && (len(request.Works) == 0 || len(request.Works) > maximumRecommendationEvaluationWorks) {
		return request, invalidRecommendationEvaluationf(
			"works must contain between 1 and %d items", maximumRecommendationEvaluationWorks,
		)
	}
	if !storeSample && len(request.Behaviors)+len(request.Events) > maximumRecommendationEvaluationBehaviors {
		return request, invalidRecommendationEvaluationf(
			"behaviors cannot exceed %d items", maximumRecommendationEvaluationBehaviors,
		)
	}
	request.AlgorithmSalt = strings.TrimSpace(request.AlgorithmSalt)
	if request.AlgorithmSalt == "" {
		request.AlgorithmSalt = "offline-evaluation-v1"
	}
	if len(request.AlgorithmSalt) > 256 {
		return request, invalidRecommendationEvaluationf("algorithm_salt is too long")
	}
	return request, nil
}

func normalizeRecommendationEvaluationWorks(
	input []RecommendationEvaluationWork,
) ([]RecommendationEvaluationWork, map[string]RecommendationWorkFeatures, error) {
	works := append([]RecommendationEvaluationWork(nil), input...)
	sort.Slice(works, func(i, j int) bool {
		return strings.TrimSpace(works[i].Features.WorkID) < strings.TrimSpace(works[j].Features.WorkID)
	})
	byID := make(map[string]RecommendationWorkFeatures, len(works))
	for index := range works {
		workID := strings.TrimSpace(works[index].Features.WorkID)
		if workID == "" || len(workID) > 128 {
			return nil, nil, invalidRecommendationEvaluationf("works[%d] has an invalid work_id", index)
		}
		if _, duplicate := byID[workID]; duplicate {
			return nil, nil, invalidRecommendationEvaluationf("work_id %q is duplicated", workID)
		}
		mediaType := strings.ToUpper(strings.TrimSpace(works[index].Features.MediaType))
		if mediaType != ContentMovie && mediaType != ContentSeries {
			return nil, nil, invalidRecommendationEvaluationf("work_id %q has unsupported media_type", workID)
		}
		works[index].Features.WorkID = workID
		works[index].Features.MediaType = mediaType
		works[index].DisplayTitle = strings.Join(strings.Fields(strings.TrimSpace(works[index].DisplayTitle)), " ")
		if works[index].DisplayTitle == "" {
			works[index].DisplayTitle = workID
		}
		if works[index].Features.Title == "" {
			works[index].Features.Title = works[index].DisplayTitle
		}
		byID[workID] = works[index].Features
	}
	return works, byID, nil
}

func normalizeEvaluationEvents(request RecommendationEvaluationRequest) ([]RecommendationEvaluationEvent, error) {
	behaviors := slices.Clone(request.Events)
	for _, b := range request.Behaviors {
		behaviors = append(behaviors, RecommendationEvaluationEvent{RecommendationBehavior: b})
	}
	type sourceID struct {
		checkpoint bool
		id         string
	}
	seen := make(map[sourceID]struct{}, len(behaviors))
	for index := range behaviors {
		behaviors[index].EventID = strings.TrimSpace(behaviors[index].EventID)
		behaviors[index].WorkID = strings.TrimSpace(behaviors[index].WorkID)
		behaviors[index].ReceivedAt = behaviors[index].ReceivedAt.UTC().Truncate(time.Millisecond)
		behaviors[index].OccurredAt = behaviors[index].OccurredAt.UTC().Truncate(time.Millisecond)
		if behaviors[index].EventID == "" || behaviors[index].OccurredAt.IsZero() {
			return nil, invalidRecommendationEvaluationf("behaviors[%d] requires event_id and occurred_at", index)
		}
		key := sourceID{behaviors[index].checkpoint != nil, behaviors[index].EventID}
		if _, duplicate := seen[key]; duplicate {
			return nil, invalidRecommendationEvaluationf("event_id %q is duplicated", behaviors[index].EventID)
		}
		seen[key] = struct{}{}
	}
	sort.Slice(behaviors, func(i, j int) bool { return evaluationEventBefore(behaviors[i], behaviors[j]) })
	behaviors = slices.DeleteFunc(behaviors, func(e RecommendationEvaluationEvent) bool {
		return !e.ReceivedAt.IsZero() && !e.ReceivedAt.Before(request.EvaluationEnd)
	})
	return behaviors, nil
}

type recommendationEvaluationCaseStats struct {
	relevant           int
	previouslyPositive int
	unresolved         int
	unavailable        int
	dropped            int
}

type recommendationEvaluationTarget struct {
	work       RecommendationEvaluationWork
	occurredAt time.Time
}

func recommendationEvaluationTargets(
	request RecommendationEvaluationRequest,
	works []RecommendationEvaluationWork,
	lookup snapshotWorkLookup,
	behaviors []RecommendationEvaluationEvent,
) ([]recommendationEvaluationTarget, recommendationEvaluationCaseStats) {
	targets := make([]recommendationEvaluationTarget, 0, min(request.MaxCases, len(behaviors)))
	priorPositiveWorks := make(map[evaluationIdentity]time.Time)
	labeled := make(map[evaluationIdentity]bool)
	// A position-only checkpoint is a fallback label. Once rich evidence for
	// that playable exists, seeking ahead cannot manufacture a positive.
	richWorks, richMedia := make(map[string]time.Time), make(map[string]time.Time)
	remember := func(seen map[string]time.Time, id string, at time.Time) {
		if old := seen[id]; id != "" && (old.IsZero() || at.Before(old)) {
			seen[id] = at
		}
	}
	relevant := func(e RecommendationEvaluationEvent) bool {
		if !evaluationEventRelevant(e) {
			return false
		}
		if e.checkpoint == nil {
			return true
		}
		covered := func(at time.Time) bool { return !at.IsZero() && !at.After(e.availableAt()) }
		if !e.checkpoint.episode && covered(richWorks[e.WorkID]) {
			return false
		}
		for _, id := range e.checkpoint.aliases {
			if covered(richMedia[id]) {
				return false
			}
		}
		return true
	}
	stats := recommendationEvaluationCaseStats{}
	for start := 0; start < len(behaviors); {
		end := start + 1
		for end < len(behaviors) && behaviors[end].OccurredAt.Equal(behaviors[start].OccurredAt) {
			end++
		}
		occurredAt := behaviors[start].OccurredAt
		if !occurredAt.Before(request.EvaluationEnd) {
			break
		}
		for _, e := range behaviors[start:end] {
			if e.checkpoint == nil && !e.PlaybackFailed {
				switch e.EventType {
				case ProgressEvent, QualifiedPlay, CompletionEvent:
					remember(richWorks, e.WorkID, e.availableAt())
					remember(richMedia, e.PlaybackTarget, e.availableAt())
				}
			}
		}
		if !occurredAt.Before(request.HoldoutStart) {
			for _, target := range behaviors[start:end] {
				if !relevant(target) {
					continue
				}
				stats.relevant++
				if target.WorkID == "" {
					stats.unresolved++
					continue
				}
				identity := evaluationTitle(lookup, target.WorkID)
				targetWork, found := evaluationWorkByID(works, target.WorkID)
				if !found {
					stats.unresolved++
					continue
				}
				if !recommendationEvaluationWorkAvailable(
					targetWork.Features, request.FeatureSnapshotAt, request.IncludeLocked,
				) {
					stats.unavailable++
					continue
				}
				// A pre-holdout play uploaded at or after this cutoff could not
				// have made the title known at prediction time. Score at most one
				// holdout discovery per title, including simultaneous copies.
				if prior, ok := priorPositiveWorks[identity]; labeled[identity] || (ok && prior.Before(occurredAt)) {
					stats.previouslyPositive++
					continue
				}
				labeled[identity] = true
				targets = append(targets, recommendationEvaluationTarget{
					work: targetWork, occurredAt: occurredAt,
				})
			}
		}
		for _, behavior := range behaviors[start:end] {
			if relevant(behavior) && behavior.WorkID != "" {
				identity := evaluationTitle(lookup, behavior.WorkID)
				available := behavior.availableAt()
				if prior, ok := priorPositiveWorks[identity]; !ok || available.Before(prior) {
					priorPositiveWorks[identity] = available
				}
			}
		}
		start = end
	}
	if len(targets) > request.MaxCases {
		stats.dropped = len(targets) - request.MaxCases
		targets = targets[len(targets)-request.MaxCases:]
	}
	return targets, stats
}

func evaluationEventRelevant(event RecommendationEvaluationEvent) bool {
	behavior := event.RecommendationBehavior
	if event.checkpoint != nil && !checkpointEligible(event) {
		return false
	}
	if behavior.PlaybackFailed {
		return false
	}
	if behavior.EventType == ProgressEvent {
		// A raw progress write is not automatically an engagement label. The
		// bounded client milestones start at meaningful playback depth.
		return recommendationEngagement(behavior) >= .2
	}
	return recommendationBehaviorCanSeed(behavior.EventType) && recommendationBehaviorStrength(behavior) > 0
}

func evaluationWorkByID(works []RecommendationEvaluationWork, workID string) (RecommendationEvaluationWork, bool) {
	index := sort.Search(len(works), func(index int) bool {
		return works[index].Features.WorkID >= workID
	})
	if index >= len(works) || works[index].Features.WorkID != workID {
		return RecommendationEvaluationWork{}, false
	}
	return works[index], true
}

func recommendationEvaluationWorkAvailable(
	work RecommendationWorkFeatures,
	featureSnapshotAt time.Time,
	includeLocked bool,
) bool {
	return work.Active && !work.Hidden && (includeLocked || !work.Locked) &&
		(work.AddedAt.IsZero() || !work.AddedAt.After(featureSnapshotAt))
}

// Keep retrieval independent of every held-out label, including labels at
// the same cutoff. The store supplies its bounded catalog sample explicitly.
func evaluationWorkLookup(request RecommendationEvaluationRequest, works []RecommendationEvaluationWork, features map[string]RecommendationWorkFeatures, sampled map[string]bool) snapshotWorkLookup {
	candidates := make([]RecommendationWorkFeatures, 0, len(works))
	for _, work := range works {
		if (sampled == nil || sampled[work.Features.WorkID]) && recommendationEvaluationWorkAvailable(work.Features, request.FeatureSnapshotAt, request.IncludeLocked) {
			candidates = append(candidates, work.Features)
		}
	}
	sort.SliceStable(candidates, func(i, j int) bool {
		left, right := candidates[i], candidates[j]
		if left.Popularity != right.Popularity {
			return left.Popularity > right.Popularity
		}
		if left.Rating != right.Rating {
			return left.Rating > right.Rating
		}
		if !left.AddedAt.Equal(right.AddedAt) {
			return left.AddedAt.After(right.AddedAt)
		}
		return left.WorkID < right.WorkID
	})
	candidates = candidates[:min(len(candidates), request.MaxCandidates)]
	catalog := newRecommendationCatalog(len(candidates))
	catalog.full = candidates
	for _, work := range candidates {
		catalog.add(work, recommendationFeatures(work), []recommendationCatalogVisibility{{unlocked: !work.Locked, locked: work.Locked}})
	}
	catalog.finalizeEditionKeys()
	history := make(map[string]RecommendationWorkFeatures)
	for id, work := range features {
		if _, found := catalog.byID[id]; !found && !work.AddedAt.After(request.FeatureSnapshotAt) {
			if !work.Active {
				work.Hidden = true
			}
			history[id] = work
		}
	}
	return snapshotWorkLookup{catalog: newRecommendationCatalogView(catalog), history: history, request: RecommendationSnapshotBuildRequest{IncludeLocked: request.IncludeLocked}}
}

type evaluationIdentity struct {
	workID  string
	edition uint64
}

func (c recommendationEvaluationCase) excludedAtServe(work RecommendationWorkFeatures) bool {
	if len(c.servedExclusions) == 0 {
		return false
	}
	_, excluded := c.servedExclusions[work.WorkID]
	return excluded || excludedRecommendationEdition(c.servedExclusions, work)
}

func evaluationTitle(lookup snapshotWorkLookup, id string) evaluationIdentity {
	if key := lookup.editionKey(id); key != 0 {
		return evaluationIdentity{edition: key}
	}
	return evaluationIdentity{workID: id}
}

func recommendationEvaluationCaseSegments(
	warm bool,
	mediaType string,
) []RecommendationEvaluationSegment {
	segments := []RecommendationEvaluationSegment{EvaluationSegmentAll}
	if warm {
		segments = append(segments, EvaluationSegmentWarm)
	} else {
		segments = append(segments, EvaluationSegmentCold)
	}
	if mediaType == ContentSeries {
		segments = append(segments, EvaluationSegmentSeries)
		if warm {
			segments = append(segments, EvaluationSegmentWarmSeries)
		} else {
			segments = append(segments, EvaluationSegmentColdSeries)
		}
	} else {
		segments = append(segments, EvaluationSegmentMovie)
		if warm {
			segments = append(segments, EvaluationSegmentWarmMovie)
		} else {
			segments = append(segments, EvaluationSegmentColdMovie)
		}
	}
	return segments
}

func evaluateRecommendationTargets(ctx context.Context, request RecommendationEvaluationRequest, lookup snapshotWorkLookup,
	works []RecommendationEvaluationWork, targets []recommendationEvaluationTarget, events []RecommendationEvaluationEvent,
	replay *evaluationStoreReplay, report *RecommendationEvaluationReport) error {
	accumulators := make(map[RecommendationEvaluationModel]map[RecommendationEvaluationSegment]*recommendationEvaluationAccumulator)
	for _, model := range recommendationEvaluationModels {
		accumulators[model] = make(map[RecommendationEvaluationSegment]*recommendationEvaluationAccumulator)
		for _, segment := range recommendationEvaluationSegments {
			accumulators[model][segment] = &recommendationEvaluationAccumulator{
				recommendedWorks: make(map[evaluationIdentity]struct{}),
				eligibleWorks:    make(map[evaluationIdentity]struct{}),
			}
		}
	}
	for start := 0; start < len(targets); {
		if err := ctx.Err(); err != nil {
			return err
		}
		at := targets[start].occurredAt
		end := start + 1
		for end < len(targets) && targets[end].occurredAt.Equal(at) {
			end++
		}
		history := evaluationHistory(events, at, &report.HistoryLimits)
		profile := buildTasteProfile(history.tasteBehaviors(lookup, &report.HistoryLimits), lookup.featuresOf, at, request.Weights)
		lookup.collapseSeedEditions(profile)
		pool, err := lookup.pool(ctx, profile, false)
		if err != nil {
			return err
		}
		c := recommendationEvaluationCase{profile: profile, pool: pool, lookup: lookup, occurredAt: at, servedExclusions: history.servedExclusions(lookup)}
		if replay != nil {
			c.profile.RecentRecommendations, c.previous, err = replay.snapshotContext(ctx, lookup.catalog, pool, at)
			if err != nil {
				return err
			}
		}
		retrieved := make(map[evaluationIdentity]bool, len(pool))
		for _, index := range pool {
			work, _ := evaluationWorkByID(works, lookup.catalog.entry(index).workID)
			if c.excludedAtServe(work.Features) {
				continue
			}
			c.candidates = append(c.candidates, work)
			retrieved[evaluationTitle(lookup, work.Features.WorkID)] = true
		}
		excluded := make(map[evaluationIdentity]bool)
		for id := range profile.SuppressedWorkID {
			excluded[evaluationTitle(lookup, id)] = true
		}
		for id := range profile.WatchedWorkID {
			excluded[evaluationTitle(lookup, id)] = true
		}
		for id := range profile.SeedWeights {
			excluded[evaluationTitle(lookup, id)] = true
		}
		rankings := make(map[RecommendationEvaluationModel][]RecommendationEvaluationWork)
		for _, model := range recommendationEvaluationModels {
			if model == EvaluationModelContent {
				rankings[model], err = rankRecommendationEvaluationContent(ctx, c, works, request)
				if err != nil {
					return err
				}
			} else {
				rankings[model] = rankRecommendationEvaluationModel(model, c, at, request.K)
			}
		}
		for _, target := range targets[start:end] {
			id := evaluationTitle(lookup, target.work.Features.WorkID)
			if excluded[id] || c.excludedAtServe(target.work.Features) {
				report.SkippedExcludedTarget++
				continue
			}
			c.target, c.retrieved = target.work, retrieved[id]
			if !c.retrieved {
				report.RetrievalMisses++
			}
			report.EvaluatedCases++
			for _, segment := range recommendationEvaluationCaseSegments(profile.Warm(), target.work.Features.MediaType) {
				for _, model := range recommendationEvaluationModels {
					accumulators[model][segment].add(c, rankings[model], request.K)
				}
			}
		}
		start = end
	}
	models := make([]RecommendationModelEvaluation, 0, len(recommendationEvaluationModels))
	for _, model := range recommendationEvaluationModels {
		result := RecommendationModelEvaluation{Model: model}
		for _, segment := range recommendationEvaluationSegments {
			result.Segments = append(result.Segments, RecommendationSegmentEvaluation{
				Segment: segment,
				Metrics: accumulators[model][segment].metrics(),
			})
		}
		models = append(models, result)
	}
	report.Models = models
	report.BehaviorHistoryTruncated = report.HistoryLimits.truncated()
	return nil
}

func rankRecommendationEvaluationModel(
	model RecommendationEvaluationModel,
	evaluationCase recommendationEvaluationCase,
	now time.Time,
	limit int,
) []RecommendationEvaluationWork {
	switch model {
	case EvaluationModelAlphabetical:
		return rankRecommendationEvaluationSorted(evaluationCase, limit, func(left, right RecommendationEvaluationWork) bool {
			leftTitle := normalizeRecommendationValue(left.DisplayTitle)
			rightTitle := normalizeRecommendationValue(right.DisplayTitle)
			if leftTitle != rightTitle {
				return leftTitle < rightTitle
			}
			return left.Features.WorkID < right.Features.WorkID
		})
	case EvaluationModelPopular:
		return rankRecommendationEvaluationSorted(evaluationCase, limit, func(left, right RecommendationEvaluationWork) bool {
			if left.Features.Popularity != right.Features.Popularity {
				return left.Features.Popularity > right.Features.Popularity
			}
			if left.Features.Rating != right.Features.Rating {
				return left.Features.Rating > right.Features.Rating
			}
			return left.Features.WorkID < right.Features.WorkID
		})
	case EvaluationModelRecentPopular:
		return rankRecommendationEvaluationSorted(evaluationCase, limit, func(left, right RecommendationEvaluationWork) bool {
			leftScore := .65*clamp01(left.Features.Popularity) + .35*recommendationNewness(left.Features.AddedAt, now)
			rightScore := .65*clamp01(right.Features.Popularity) + .35*recommendationNewness(right.Features.AddedAt, now)
			if leftScore != rightScore {
				return leftScore > rightScore
			}
			if left.Features.Rating != right.Features.Rating {
				return left.Features.Rating > right.Features.Rating
			}
			return left.Features.WorkID < right.Features.WorkID
		})
	case EvaluationModelCategoryRating:
		return rankRecommendationEvaluationSorted(evaluationCase, limit, func(left, right RecommendationEvaluationWork) bool {
			leftScore := recommendationEvaluationCategoryRatingScore(evaluationCase.profile, left.Features)
			rightScore := recommendationEvaluationCategoryRatingScore(evaluationCase.profile, right.Features)
			if leftScore != rightScore {
				return leftScore > rightScore
			}
			if left.Features.Popularity != right.Features.Popularity {
				return left.Features.Popularity > right.Features.Popularity
			}
			return left.Features.WorkID < right.Features.WorkID
		})
	default:
		return nil
	}
}

func rankRecommendationEvaluationContent(ctx context.Context, c recommendationEvaluationCase, works []RecommendationEvaluationWork, request RecommendationEvaluationRequest) ([]RecommendationEvaluationWork, error) {
	build := c.lookup.request
	build.GeneratedAt, build.Weights, build.AlgorithmSalt = c.occurredAt, request.Weights, request.AlgorithmSalt
	session := newRecommendationRankSession(c.lookup.catalog, c.profile, build.GeneratedAt, build.Weights, nil)
	session.seedSource = c.lookup.seed
	session.seedSignature = func(work RecommendationWorkFeatures) recommendationFeatureSignature {
		return buildRecommendationFeatureSignature(work, nil)
	}
	rows, err := planSnapshotRows(ctx, build, c.profile, snapshotRowPlanner{
		pool: c.pool, session: session,
		// Admission to the frozen pool already requires a playable offer.
		offer: func(string) (snapshotOffer, bool) { return snapshotOffer{}, true },
	})
	if err != nil {
		return nil, err
	}
	rows = stabilizePersonalizedRecommendationRows(rows, c.previous, build.GeneratedAt, stablePersonalizedItemsPerRow)
	spreadBecauseYouWatchedSeeds(rows, becauseYouWatchedSeedSpread)
	var selected []RecommendationEvaluationWork
	for _, row := range rows {
		for _, item := range row.Items {
			work, _ := evaluationWorkByID(works, item.Ranked.WorkID)
			if c.excludedAtServe(work.Features) {
				continue
			}
			selected = append(selected, work)
			if len(selected) == request.K {
				return selected, nil
			}
		}
	}
	return selected, nil
}

// Load only publications that had completed before the prediction. The
// current active pointer may already name a later snapshot on the extract.
func (r evaluationStoreReplay) snapshotContext(ctx context.Context, catalog *recommendationCatalogView, pool []int32, at time.Time) (map[string]int, MaterializedRecommendationSnapshot, error) {
	var previous MaterializedRecommendationSnapshot
	day := at.UTC().Truncate(24 * time.Hour)
	recent := make(map[string]int)
	ids := slices.Sorted(maps.Keys(catalog.byID))
	const batchSize = 300
	for start := 0; start < len(ids); start += batchSize {
		batch := ids[start:min(start+batchSize, len(ids))]
		args := []any{r.profileID, day.Add(-7 * 24 * time.Hour).UnixMilli(), day.UnixMilli(), at.UnixMilli()}
		args = append(args, stringArguments(batch)...)
		rows, err := r.store.db.QueryContext(ctx, `
			SELECT i.work_id, COUNT(DISTINCT s.generated_at / 86400000)
			FROM recommendation_snapshots s JOIN recommendation_snapshot_items i ON i.snapshot_id=s.snapshot_id
			WHERE s.profile_id=? AND s.status='COMPLETE' AND s.generated_at>=? AND s.generated_at<?
				AND s.completed_at<? AND i.rank<12 AND i.work_id IN (`+placeholders(len(batch))+`)
			GROUP BY i.work_id`, args...)
		if err != nil {
			return nil, previous, err
		}
		for rows.Next() {
			var id string
			var count int
			if err := rows.Scan(&id, &count); err != nil {
				rows.Close()
				return nil, previous, err
			}
			recent[id] = count
		}
		if err := rows.Close(); err != nil {
			return nil, previous, err
		}
		if err := rows.Err(); err != nil {
			return nil, previous, err
		}
	}
	copies := newRecommendationTitleCopies(catalog, pool, recent, nil)
	copies.spreadRecentCounts(catalog, recent)
	var previousID, version string
	var generatedAt int64
	err := r.store.db.QueryRowContext(ctx, `
		SELECT snapshot_id,model_version,generated_at FROM recommendation_snapshots
		WHERE profile_id=? AND status='COMPLETE' AND generated_at<? AND completed_at<?
		ORDER BY completed_at DESC,snapshot_id DESC LIMIT 1
	`, r.profileID, at.UnixMilli(), at.UnixMilli()).Scan(&previousID, &version, &generatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return recent, previous, nil
	}
	if err != nil {
		return nil, previous, err
	}
	modelVersion := r.modelVersion
	if modelVersion == "" {
		modelVersion = recommendationPipelineModelVersion
	}
	if version == modelVersion && generatedAt >= day.UnixMilli() {
		previous, err = r.store.loadRecommendationSnapshotByID(ctx, previousID, at)
	}
	return recent, previous, err
}

func rankRecommendationEvaluationSorted(
	c recommendationEvaluationCase,
	limit int,
	less func(RecommendationEvaluationWork, RecommendationEvaluationWork) bool,
) []RecommendationEvaluationWork {
	ranked := slices.Clone(c.candidates)
	sort.SliceStable(ranked, func(i, j int) bool { return less(ranked[i], ranked[j]) })
	seen := make(map[evaluationIdentity]bool)
	selected := ranked[:0]
	for _, work := range ranked {
		id := evaluationTitle(c.lookup, work.Features.WorkID)
		if seen[id] {
			continue
		}
		seen[id] = true
		selected = append(selected, work)
		if len(selected) == limit {
			break
		}
	}
	return selected
}

func recommendationEvaluationCategoryRatingScore(profile TasteProfile, work RecommendationWorkFeatures) float64 {
	categoryAffinity := 0.0
	for _, genre := range work.Genres {
		key := "genre:" + normalizeRecommendationValue(genre)
		short := normalizedProfileAffinity(profile.ShortTerm[key], profile.shortNormalizer)
		long := normalizedProfileAffinity(profile.LongTerm[key], profile.longNormalizer)
		categoryAffinity = math.Max(categoryAffinity, short*.65+long*.35)
	}
	return categoryAffinity*2 + clamp01(work.Rating/10)
}

func (accumulator *recommendationEvaluationAccumulator) add(
	evaluationCase recommendationEvaluationCase,
	ranked []RecommendationEvaluationWork,
	limit int,
) {
	accumulator.cases++
	if !evaluationCase.retrieved {
		accumulator.retrievalMisses++
	}
	hit := false
	for _, candidate := range evaluationCase.candidates {
		accumulator.eligibleWorks[evaluationTitle(evaluationCase.lookup, candidate.Features.WorkID)] = struct{}{}
	}
	ranked = ranked[:min(limit, len(ranked))]
	for index, work := range ranked {
		accumulator.recommendations++
		accumulator.recommendedWorks[evaluationTitle(evaluationCase.lookup, work.Features.WorkID)] = struct{}{}
		accumulator.noveltySum += 1 - clamp01(work.Features.Popularity)
		if !work.MetadataMatched {
			accumulator.unmatchedMetadata++
		}
		if !hit && evaluationTitle(evaluationCase.lookup, work.Features.WorkID) == evaluationTitle(evaluationCase.lookup, evaluationCase.target.Features.WorkID) {
			hit = true
			accumulator.hits++
			accumulator.discountedGain += 1 / math.Log2(float64(index)+2)
		}
	}
	for left := 0; left < len(ranked); left++ {
		for right := left + 1; right < len(ranked); right++ {
			accumulator.diversitySum += 1 - recommendationSimilarity(ranked[left].Features, ranked[right].Features)
			accumulator.diversityPairs++
		}
	}
}

func (accumulator *recommendationEvaluationAccumulator) metrics() RecommendationEvaluationMetrics {
	result := RecommendationEvaluationMetrics{
		Cases:           accumulator.cases,
		RetrievalMisses: accumulator.retrievalMisses,
		RankingMisses:   accumulator.cases - accumulator.hits - accumulator.retrievalMisses,
		Recommendations: accumulator.recommendations,
		Hits:            accumulator.hits,
	}
	if accumulator.cases > 0 {
		result.RecallAtK = float64(accumulator.hits) / float64(accumulator.cases)
		result.NDCGAtK = accumulator.discountedGain / float64(accumulator.cases)
	}
	if len(accumulator.eligibleWorks) > 0 {
		result.Coverage = float64(len(accumulator.recommendedWorks)) / float64(len(accumulator.eligibleWorks))
	}
	if accumulator.diversityPairs > 0 {
		result.IntraListDiversity = accumulator.diversitySum / float64(accumulator.diversityPairs)
	}
	if accumulator.recommendations > 0 {
		result.Novelty = accumulator.noveltySum / float64(accumulator.recommendations)
		result.UnmatchedMetadataRate = float64(accumulator.unmatchedMetadata) / float64(accumulator.recommendations)
	}
	return result
}

func invalidRecommendationEvaluationf(format string, values ...any) error {
	return fmt.Errorf("%w: %s", ErrInvalidRecommendationEvaluation, fmt.Sprintf(format, values...))
}
