package main

import (
	"context"
	"hash/fnv"
	"math"
	"sort"
	"strconv"
	"strings"
	"time"
)

type RecommendationEventType string

const (
	RecommendationExposure RecommendationEventType = "recommendation_exposure"
	DetailsOpen            RecommendationEventType = "details_open"
	SearchSelection        RecommendationEventType = "search_selection"
	PlaybackStart          RecommendationEventType = "playback_start"
	QualifiedPlay          RecommendationEventType = "qualified_play"
	ProgressEvent          RecommendationEventType = "progress"
	CompletionEvent        RecommendationEventType = "completion"
	PlaybackFailure        RecommendationEventType = "playback_failure"
	FavoriteEvent          RecommendationEventType = "favorite"
	MoreLikeThisEvent      RecommendationEventType = "more_like_this"
	NotInterestedEvent     RecommendationEventType = "not_interested"
	UndoFeedbackEvent      RecommendationEventType = "undo_feedback"
	AlreadyWatchedEvent    RecommendationEventType = "already_watched"
	QuickExitEvent         RecommendationEventType = "quick_exit"
	LovedItEvent           RecommendationEventType = "loved_it"
	LikedItEvent           RecommendationEventType = "liked_it"
	NotMyThingEvent        RecommendationEventType = "not_my_thing"
	ClearRatingEvent       RecommendationEventType = "clear_rating"
)

type RecommendationReasonCode string

const (
	ReasonBecauseYouWatched RecommendationReasonCode = "BECAUSE_YOU_WATCHED"
	ReasonBecauseGenre      RecommendationReasonCode = "BECAUSE_GENRE"
	ReasonSharedCast        RecommendationReasonCode = "SHARED_CAST"
	ReasonTopInGenre        RecommendationReasonCode = "TOP_IN_GENRE"
	ReasonNewForYou         RecommendationReasonCode = "NEW_FOR_YOU"
	ReasonHiddenGem         RecommendationReasonCode = "HIDDEN_GEM"
	ReasonExplore           RecommendationReasonCode = "EXPLORE"
	ReasonDiversePopular    RecommendationReasonCode = "DIVERSE_POPULAR"
)

type RecommendationRowKind string

const (
	RowBecauseYouWatched RecommendationRowKind = "BECAUSE_YOU_WATCHED"
	RowYourGenres        RecommendationRowKind = "YOUR_GENRES"
	RowNewForYou         RecommendationRowKind = "NEW_FOR_YOU"
	RowHiddenGems        RecommendationRowKind = "HIDDEN_GEMS"
	RowExplore           RecommendationRowKind = "EXPLORE"
	RowDiversePopular    RecommendationRowKind = "DIVERSE_POPULAR"
)

// RecommendationWorkFeatures contains only canonical, non-secret features.
// Playable offers and stream credentials are deliberately resolved later.
type RecommendationWorkFeatures struct {
	WorkID       string
	Title        string
	MediaType    string
	Genres       []string
	Tags         []string
	Cast         []string
	Directors    []string
	Creators     []string
	Language     string
	Country      string
	Year         int
	RuntimeMS    int64
	Franchise    string
	Collection   string
	Rating       float64
	Popularity   float64
	AddedAt      time.Time
	Locked       bool
	Hidden       bool
	Active       bool
	Editorial    bool
	Attributions []string
	// TMDBID is the title's TMDB id when known. Provider copies of one title
	// are usually separate works; they share this id (see
	// finalizeEditionKeys).
	TMDBID string
}

type RecommendationBehavior struct {
	EventID        string
	WorkID         string
	EventType      RecommendationEventType
	OccurredAt     time.Time
	PositionMS     int64
	DurationMS     int64
	EngagedMS      *int64
	InstallationID string
	SessionID      string
	PlaybackTarget string
	PlaybackFailed bool
	RepeatWatch    bool
}

type RecommendationWeights struct {
	ShortHalfLife       time.Duration
	LongHalfLife        time.Duration
	ShortTermMix        float64
	LongTermMix         float64
	Genre               float64
	Tag                 float64
	Cast                float64
	Director            float64
	Creator             float64
	Language            float64
	Country             float64
	Era                 float64
	Franchise           float64
	Collection          float64
	Quality             float64
	Popularity          float64
	Newness             float64
	Novelty             float64
	Exploration         float64
	DiversityPenalty    float64
	MinimumWarmAffinity float64
}

func DefaultRecommendationWeights() RecommendationWeights {
	return RecommendationWeights{
		ShortHalfLife:       14 * 24 * time.Hour,
		LongHalfLife:        180 * 24 * time.Hour,
		ShortTermMix:        0.65,
		LongTermMix:         0.35,
		Genre:               3.0,
		Tag:                 1.2,
		Cast:                0.7,
		Director:            1.1,
		Creator:             1.1,
		Language:            0.5,
		Country:             0.35,
		Era:                 0.3,
		Franchise:           2.0,
		Collection:          2.0,
		Quality:             1.0,
		Popularity:          0.55,
		Newness:             0.65,
		Novelty:             0.45,
		Exploration:         0.18,
		DiversityPenalty:    1.15,
		MinimumWarmAffinity: 0.05,
	}
}

type TasteProfile struct {
	RecentRecommendations map[string]int
	ShortTerm             map[string]float64
	LongTerm              map[string]float64
	SeedWeights           map[string]float64
	SuppressedWorkID      map[string]struct{}
	WatchedWorkID         map[string]struct{}
	shortNormalizer       float64
	longNormalizer        float64
	// byType holds the same taste built only from the history of one media
	// type (episodes count for their series), keyed by upper-case media type.
	byType map[string]*mediaTypeTaste
}

type mediaTypeTaste struct {
	shortTerm       map[string]float64
	longTerm        map[string]float64
	shortNormalizer float64
	longNormalizer  float64
}

// typedTasteEvidenceMass is the decayed long-term signal at which a media
// type's own history and the whole history weigh equally, about two finished
// viewings. A type with less evidence leans on the whole history.
const typedTasteEvidenceMass = 6.0

func (p TasteProfile) Warm() bool {
	return p.shortNormalizer > 0 || p.longNormalizer > 0
}

// featureAffinity is the decayed, normalized taste for one feature as seen by
// a candidate of mediaType. Each type is judged mainly against its own
// history, so a series-heavy account keeps the taste of the movies it does
// watch instead of having it diluted by thousands of episodes. The blend leans
// on the whole history while a type has little evidence; a type with none, or
// an account that watches only one type, scores exactly as the whole history.
func (p TasteProfile) featureAffinity(key, mediaType string, weights RecommendationWeights) float64 {
	overall := normalizedProfileAffinity(p.ShortTerm[key], p.shortNormalizer)*weights.ShortTermMix +
		normalizedProfileAffinity(p.LongTerm[key], p.longNormalizer)*weights.LongTermMix
	typed := p.byType[strings.ToUpper(strings.TrimSpace(mediaType))]
	if typed == nil || typed.longNormalizer <= 0 || typed.longNormalizer >= p.longNormalizer {
		return overall
	}
	own := normalizedProfileAffinity(typed.shortTerm[key], typed.shortNormalizer)*weights.ShortTermMix +
		normalizedProfileAffinity(typed.longTerm[key], typed.longNormalizer)*weights.LongTermMix
	share := typed.longNormalizer / (typed.longNormalizer + typedTasteEvidenceMass)
	return share*own + (1-share)*overall
}

type ScoreContribution struct {
	Feature      string  `json:"feature"`
	Value        string  `json:"value,omitempty"`
	Affinity     float64 `json:"affinity"`
	Weight       float64 `json:"weight"`
	Contribution float64 `json:"contribution"`
}

type RankedRecommendation struct {
	WorkID        string
	Score         float64
	ReasonCode    RecommendationReasonCode
	ReasonParams  map[string]string
	Contributions []ScoreContribution
}

type RankRecommendationOptions struct {
	RowKind       RecommendationRowKind
	Limit         int
	IncludeLocked bool
	AlgorithmSalt string
}

type normalizedFeature struct {
	Kind  string
	Value string
	Key   string
}

type scoredRecommendation struct {
	RankedRecommendation
	work       RecommendationWorkFeatures
	signature  recommendationFeatureSignature
	affinity   float64
	topSeedID  string
	topSeedSim float64
}

// recommendationFeatureSignature is the normalized, reusable representation
// used by both affinity scoring and diversity similarity. Keeping the ordered
// feature slice preserves the ranker's existing floating-point accumulation
// order, while the weighted lookup avoids rebuilding a map for every pair.
type recommendationFeatureSignature struct {
	features          []normalizedFeature
	similarityWeights map[string]float64
	similarityTotal   float64
}

type recommendationFeatureCache struct {
	candidates map[string]recommendationFeatureSignature
	seeds      map[string]recommendationFeatureSignature
}

// recommendationRankDiagnostics is deliberately internal. It lets scale tests
// assert the algorithmic bound without relying on noisy wall-clock timings.
type recommendationRankDiagnostics struct {
	FeatureSignatureBuilds int
	SimilarityComparisons  int
	onSimilarityComparison func(int)
}

func newRecommendationFeatureCache() *recommendationFeatureCache {
	return &recommendationFeatureCache{
		candidates: make(map[string]recommendationFeatureSignature),
		seeds:      make(map[string]recommendationFeatureSignature),
	}
}

func (cache *recommendationFeatureCache) candidate(
	work RecommendationWorkFeatures,
	diagnostics *recommendationRankDiagnostics,
) recommendationFeatureSignature {
	if signature, found := cache.candidates[work.WorkID]; found {
		return signature
	}
	signature := buildRecommendationFeatureSignature(work, diagnostics)
	cache.candidates[work.WorkID] = signature
	return signature
}

func (cache *recommendationFeatureCache) seed(
	work RecommendationWorkFeatures,
	diagnostics *recommendationRankDiagnostics,
) recommendationFeatureSignature {
	if signature, found := cache.seeds[work.WorkID]; found {
		return signature
	}
	signature := buildRecommendationFeatureSignature(work, diagnostics)
	cache.seeds[work.WorkID] = signature
	return signature
}

func buildRecommendationFeatureSignature(
	work RecommendationWorkFeatures,
	diagnostics *recommendationRankDiagnostics,
) recommendationFeatureSignature {
	if diagnostics != nil {
		diagnostics.FeatureSignatureBuilds++
	}
	features := recommendationFeatures(work)
	signature := recommendationFeatureSignature{features: features}
	if len(features) == 0 {
		return signature
	}
	signature.similarityWeights = make(map[string]float64, len(features))
	for _, feature := range features {
		weight := recommendationSimilarityWeight(feature.Kind)
		signature.similarityWeights[feature.Key] = weight
		signature.similarityTotal += weight
	}
	return signature
}

func BuildTasteProfile(
	behaviors []RecommendationBehavior,
	workByID map[string]RecommendationWorkFeatures,
	now time.Time,
	weights RecommendationWeights,
) TasteProfile {
	return buildTasteProfile(behaviors, func(workID string) (string, []normalizedFeature, bool) {
		work, found := workByID[workID]
		if !found || strings.TrimSpace(work.WorkID) == "" {
			return "", nil, false
		}
		return work.MediaType, recommendationFeatures(work), true
	}, now, weights)
}

// buildTasteProfile builds a profile from behaviors whose works are described
// by featuresOf: the work's media type and its recommendationFeatures, or
// false when the work is unknown.
func buildTasteProfile(
	behaviors []RecommendationBehavior,
	featuresOf func(workID string) (string, []normalizedFeature, bool),
	now time.Time,
	weights RecommendationWeights,
) TasteProfile {
	weights = normalizedRecommendationWeights(weights)
	profile := TasteProfile{
		ShortTerm:        make(map[string]float64),
		LongTerm:         make(map[string]float64),
		SeedWeights:      make(map[string]float64),
		SuppressedWorkID: make(map[string]struct{}),
		WatchedWorkID:    make(map[string]struct{}),
		byType:           make(map[string]*mediaTypeTaste),
	}
	ordered := append([]RecommendationBehavior(nil), behaviors...)
	sort.SliceStable(ordered, func(i, j int) bool {
		if !ordered[i].OccurredAt.Equal(ordered[j].OccurredAt) {
			return ordered[i].OccurredAt.Before(ordered[j].OccurredAt)
		}
		return ordered[i].EventID < ordered[j].EventID
	})
	disliked := dislikedRecommendationWorks(ordered)
	for _, behavior := range ordered {
		mediaType, features, found := featuresOf(behavior.WorkID)
		if !found {
			continue
		}
		switch behavior.EventType {
		case NotInterestedEvent:
			profile.SuppressedWorkID[behavior.WorkID] = struct{}{}
			continue
		case NotMyThingEvent:
			profile.SuppressedWorkID[behavior.WorkID] = struct{}{}
		case UndoFeedbackEvent:
			delete(profile.SuppressedWorkID, behavior.WorkID)
			continue
		case CompletionEvent, AlreadyWatchedEvent:
			profile.WatchedWorkID[behavior.WorkID] = struct{}{}
		}
		// The viewer's latest rating of a title is their verdict on it. Having
		// watched it, or watched it to the end, must not outweigh "Not my thing".
		if _, dislikedWork := disliked[behavior.WorkID]; dislikedWork && recommendationImplicitInterest(behavior.EventType) {
			continue
		}
		strength := recommendationBehaviorStrength(behavior)
		if strength == 0 {
			continue
		}
		age := now.Sub(behavior.OccurredAt)
		if age < 0 {
			age = 0
		}
		shortDecay := halfLifeDecay(age, weights.ShortHalfLife)
		longDecay := halfLifeDecay(age, weights.LongHalfLife)
		shortSignal := strength * shortDecay
		longSignal := strength * longDecay
		profile.shortNormalizer += math.Abs(shortSignal)
		profile.longNormalizer += math.Abs(longSignal)
		mediaType = strings.ToUpper(strings.TrimSpace(mediaType))
		typed := profile.byType[mediaType]
		if typed == nil {
			typed = &mediaTypeTaste{shortTerm: make(map[string]float64), longTerm: make(map[string]float64)}
			profile.byType[mediaType] = typed
		}
		typed.shortNormalizer += math.Abs(shortSignal)
		typed.longNormalizer += math.Abs(longSignal)
		byKind := make(map[string][]normalizedFeature)
		for _, feature := range features {
			byKind[feature.Kind] = append(byKind[feature.Kind], feature)
		}
		for _, sameKind := range byKind {
			share := 1 / math.Sqrt(float64(len(sameKind)))
			for _, feature := range sameKind {
				profile.ShortTerm[feature.Key] += shortSignal * share
				profile.LongTerm[feature.Key] += longSignal * share
				typed.shortTerm[feature.Key] += shortSignal * share
				typed.longTerm[feature.Key] += longSignal * share
			}
		}
		// A "Because You Watched" seed must represent meaningful viewing (or an
		// explicit strong affinity action), not a card exposure, playback start,
		// search selection, or Details peek. Those weaker events still shape the
		// aggregate feature profile without making the opened title disappear or
		// falsely claiming it was watched.
		if recommendationBehaviorCanSeed(behavior.EventType) {
			positiveSeedStrength := math.Max(0, strength) * longDecay
			if positiveSeedStrength > profile.SeedWeights[behavior.WorkID] {
				profile.SeedWeights[behavior.WorkID] = positiveSeedStrength
			}
		}
	}
	// A title the viewer turned down never explains a recommendation.
	for workID := range profile.SuppressedWorkID {
		delete(profile.SeedWeights, workID)
	}
	return profile
}

// dislikedRecommendationWorks returns the works whose latest rating is Not My
// Thing. Behaviors must be in time order.
func dislikedRecommendationWorks(ordered []RecommendationBehavior) map[string]struct{} {
	latest := make(map[string]RecommendationEventType)
	for _, behavior := range ordered {
		switch behavior.EventType {
		case LovedItEvent, LikedItEvent, NotMyThingEvent, ClearRatingEvent:
			latest[behavior.WorkID] = behavior.EventType
		}
	}
	disliked := make(map[string]struct{})
	for workID, eventType := range latest {
		if eventType == NotMyThingEvent {
			disliked[workID] = struct{}{}
		}
	}
	return disliked
}

// recommendationImplicitInterest reports events that suggest interest only by
// what the viewer did with a title, as opposed to what they said about it.
func recommendationImplicitInterest(eventType RecommendationEventType) bool {
	switch eventType {
	case QualifiedPlay, ProgressEvent, CompletionEvent, AlreadyWatchedEvent, DetailsOpen, SearchSelection:
		return true
	default:
		return false
	}
}

func recommendationBehaviorCanSeed(eventType RecommendationEventType) bool {
	switch eventType {
	case QualifiedPlay, ProgressEvent, CompletionEvent, AlreadyWatchedEvent,
		FavoriteEvent, MoreLikeThisEvent, LovedItEvent, LikedItEvent:
		return true
	default:
		return false
	}
}

func RankRecommendationCandidates(
	profile TasteProfile,
	candidates []RecommendationWorkFeatures,
	workByID map[string]RecommendationWorkFeatures,
	now time.Time,
	weights RecommendationWeights,
	options RankRecommendationOptions,
) []RankedRecommendation {
	ranked, _ := RankRecommendationCandidatesContext(
		context.Background(), profile, candidates, workByID, now, weights, options,
	)
	return ranked
}

// RankRecommendationCandidatesContext ranks candidates with the same
// deterministic semantics as RankRecommendationCandidates while allowing a
// snapshot worker to abandon CPU-bound scoring promptly when its lease or
// request context expires.
func RankRecommendationCandidatesContext(
	ctx context.Context,
	profile TasteProfile,
	candidates []RecommendationWorkFeatures,
	workByID map[string]RecommendationWorkFeatures,
	now time.Time,
	weights RecommendationWeights,
	options RankRecommendationOptions,
) ([]RankedRecommendation, error) {
	return rankRecommendationCandidatesContext(
		ctx, profile, candidates, workByID, now, weights, options,
		newRecommendationFeatureCache(), nil,
	)
}

func rankRecommendationCandidatesContext(
	ctx context.Context,
	profile TasteProfile,
	candidates []RecommendationWorkFeatures,
	workByID map[string]RecommendationWorkFeatures,
	now time.Time,
	weights RecommendationWeights,
	options RankRecommendationOptions,
	featureCache *recommendationFeatureCache,
	diagnostics *recommendationRankDiagnostics,
) ([]RankedRecommendation, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	weights = normalizedRecommendationWeights(weights)
	if options.Limit <= 0 {
		return nil, nil
	}
	if featureCache == nil {
		featureCache = newRecommendationFeatureCache()
	}
	catalog, pool, err := compileRecommendationCandidates(
		ctx, profile, candidates, options.IncludeLocked, featureCache, diagnostics,
	)
	if err != nil {
		return nil, err
	}
	session := newRecommendationRankSession(newRecommendationCatalogView(catalog), profile, now, weights, diagnostics)
	session.seedSource = func(workID string) (RecommendationWorkFeatures, bool) {
		work, found := workByID[workID]
		return work, found
	}
	session.seedSignature = func(work RecommendationWorkFeatures) recommendationFeatureSignature {
		return featureCache.seed(work, diagnostics)
	}
	return session.rank(ctx, pool, options)
}

// In this catalog a positive popularity is evidence of TMDB enrichment. With
// only provider metadata, use midpoint novelty and retain a quarter of the
// rating's distance from 5/10. An unrated editorial pick has no quality signal.
func exploreQualityAndNovelty(rating, popularity float64) (float64, float64) {
	quality := clamp01(rating / 10)
	if popularity > 0 {
		return quality, 1 - clamp01(popularity)
	}
	if rating > 0 {
		quality = 0.5 + 0.25*(quality-0.5)
	}
	return quality, 0.5
}

// scoreRecommendationCandidateContext scores one candidate for a row.
// findSeed returns the seed that best explains the candidate; only Because
// You Watched uses a seed, so no other row pays for the search.
func scoreRecommendationCandidateContext(
	ctx context.Context,
	profile TasteProfile,
	candidate RecommendationWorkFeatures,
	candidateSignature recommendationFeatureSignature,
	now time.Time,
	weights RecommendationWeights,
	options RankRecommendationOptions,
	findSeed func(context.Context, recommendationFeatureSignature) (string, float64, error),
) (scoredRecommendation, error) {
	contributions := make([]ScoreContribution, 0, 12)
	affinity := 0.0
	for _, feature := range candidateSignature.features {
		value := profile.featureAffinity(feature.Key, candidate.MediaType, weights)
		featureWeight := recommendationFeatureWeight(feature.Kind, weights)
		if options.RowKind == RowYourGenres && feature.Kind == "genre" {
			featureWeight *= 1.5
		}
		if options.RowKind == RowExplore {
			if feature.Kind != "genre" || value*featureWeight <= 0 {
				continue
			}
			// Each familiar genre moves the title toward Your Genres.
			featureWeight *= -0.5
		}
		contribution := value * featureWeight
		if contribution != 0 {
			contributions = append(contributions, ScoreContribution{
				Feature: feature.Kind, Value: feature.Value, Affinity: value,
				Weight: featureWeight, Contribution: contribution,
			})
			affinity += contribution
		}
	}
	quality := clamp01(candidate.Rating/10) * weights.Quality
	popularity := clamp01(candidate.Popularity) * weights.Popularity
	newness := recommendationNewness(candidate.AddedAt, now) * weights.Newness
	modernity := recommendationModernity(candidate, now) * weights.Newness
	novelty := (1 - clamp01(candidate.Popularity)) * weights.Novelty
	exploration := stableUnitFloat(options.AlgorithmSalt+"\x00"+candidate.WorkID) * weights.Exploration
	appendBase := func(feature string, value, weight, contribution float64) {
		if contribution != 0 {
			contributions = append(contributions, ScoreContribution{
				Feature: feature, Affinity: value, Weight: weight, Contribution: contribution,
			})
		}
	}

	score := affinity
	switch options.RowKind {
	case RowNewForYou:
		score += quality + modernity*1.75 + popularity*0.25 + exploration
		appendBase("quality", clamp01(candidate.Rating/10), weights.Quality, quality)
		appendBase("modernity", recommendationModernity(candidate, now), weights.Newness*1.75, modernity*1.75)
	case RowHiddenGems:
		score += quality*1.25 + novelty*1.4 + exploration
		appendBase("quality", clamp01(candidate.Rating/10), weights.Quality*1.25, quality*1.25)
		appendBase("novelty", 1-clamp01(candidate.Popularity), weights.Novelty*1.4, novelty*1.4)
	case RowExplore:
		qualitySignal, noveltySignal := exploreQualityAndNovelty(candidate.Rating, candidate.Popularity)
		// Round each contribution before summing so the score is reproducible.
		quality = float64(qualitySignal * weights.Quality)
		novelty = float64(noveltySignal * weights.Novelty)
		score += quality + novelty + float64(exploration)
		appendBase("quality", qualitySignal, weights.Quality, quality)
		appendBase("novelty", noveltySignal, weights.Novelty, novelty)
		appendBase("exploration", stableUnitFloat(options.AlgorithmSalt+"\x00"+candidate.WorkID), weights.Exploration, exploration)
	case RowDiversePopular:
		candidate.Country = normalizeDiscoveryOriginCountry(candidate.Country)
		score = quality + popularity + newness*0.35 + exploration
		appendBase("quality", clamp01(candidate.Rating/10), weights.Quality, quality)
		appendBase("popularity", clamp01(candidate.Popularity), weights.Popularity, popularity)
		appendBase("newness", recommendationNewness(candidate.AddedAt, now), weights.Newness*0.35, newness*0.35)
	default:
		score += quality + popularity*0.35 + newness*0.25 + exploration
		appendBase("quality", clamp01(candidate.Rating/10), weights.Quality, quality)
	}

	topSeedID, topSeedSimilarity := "", 0.0
	if options.RowKind == RowBecauseYouWatched && findSeed != nil {
		var err error
		topSeedID, topSeedSimilarity, err = findSeed(ctx, candidateSignature)
		if err != nil {
			return scoredRecommendation{}, err
		}
	}
	if repeats := profile.RecentRecommendations[candidate.WorkID]; repeats > 0 {
		// A previous suggestion is not a dislike. A bounded presentation penalty
		// lets similarly relevant alternatives surface without erasing taste.
		penalty := math.Min(0.9, float64(repeats)*0.18)
		score -= penalty
		appendBase("recent_recommendation", float64(repeats), -0.18, -penalty)
	}
	if options.RowKind == RowBecauseYouWatched && topSeedSimilarity > 0 {
		seedBonus := topSeedSimilarity * math.Min(profile.SeedWeights[topSeedID], 4)
		score += seedBonus
		appendBase("seed_similarity", topSeedSimilarity, math.Min(profile.SeedWeights[topSeedID], 4), seedBonus)
	}
	sort.Slice(contributions, func(i, j int) bool {
		left := math.Abs(contributions[i].Contribution)
		right := math.Abs(contributions[j].Contribution)
		if left != right {
			return left > right
		}
		if contributions[i].Feature != contributions[j].Feature {
			return contributions[i].Feature < contributions[j].Feature
		}
		return contributions[i].Value < contributions[j].Value
	})
	reason, params := recommendationReason(options.RowKind, profile.Warm(), candidate, contributions, topSeedID)
	return scoredRecommendation{
		RankedRecommendation: RankedRecommendation{
			WorkID: candidate.WorkID, Score: score, ReasonCode: reason,
			ReasonParams: params, Contributions: contributions,
		},
		work: candidate, signature: candidateSignature, affinity: affinity,
		topSeedID: topSeedID, topSeedSim: topSeedSimilarity,
	}, nil
}

// Use cumulative playing time when supplied. Older clients report position.
func recommendationEngagement(behavior RecommendationBehavior) float64 {
	if behavior.EngagedMS != nil {
		return normalizedEngagement(*behavior.EngagedMS, behavior.DurationMS)
	}
	return normalizedEngagement(behavior.PositionMS, behavior.DurationMS)
}

func recommendationBehaviorStrength(behavior RecommendationBehavior) float64 {
	ratio := recommendationEngagement(behavior)
	strength := 0.0
	switch behavior.EventType {
	case LovedItEvent:
		strength = 5.0
	case LikedItEvent:
		strength = 3.5
	case NotMyThingEvent:
		strength = -2.0
	case MoreLikeThisEvent:
		strength = 4.5
	case FavoriteEvent:
		strength = 4.0
	case CompletionEvent:
		strength = 3.0
		if behavior.EngagedMS != nil {
			strength = 0.75 + 2.25*ratio
		}
	case AlreadyWatchedEvent:
		strength = 2.25
	case QualifiedPlay:
		strength = 0.75 + 1.75*ratio
	case ProgressEvent:
		strength = 0.25 + 1.5*ratio
	case DetailsOpen:
		strength = 0.25
	case SearchSelection:
		strength = 0.4
	case QuickExitEvent:
		if !behavior.PlaybackFailed {
			strength = -0.2
		}
	case RecommendationExposure, PlaybackStart, PlaybackFailure:
		return 0
	}
	if behavior.RepeatWatch && strength > 0 {
		strength *= 1.25
	}
	return strength
}

func normalizedEngagement(positionMS, durationMS int64) float64 {
	if durationMS <= 0 || positionMS <= 0 {
		return 0
	}
	return clamp01(float64(positionMS) / float64(durationMS))
}

func recommendationFeatures(work RecommendationWorkFeatures) []normalizedFeature {
	features := make([]normalizedFeature, 0, 24)
	appendValues := func(kind string, values []string) {
		seen := make(map[string]struct{}, len(values))
		for _, raw := range values {
			value := normalizeRecommendationValue(raw)
			if value == "" {
				continue
			}
			key := kind + ":" + value
			if _, duplicate := seen[key]; duplicate {
				continue
			}
			seen[key] = struct{}{}
			features = append(features, normalizedFeature{Kind: kind, Value: value, Key: key})
		}
	}
	appendValues("genre", expandedRecommendationGenres(work.Genres))
	appendValues("tag", work.Tags)
	appendValues("cast", work.Cast)
	appendValues("director", work.Directors)
	appendValues("creator", work.Creators)
	language, country := inferredRecommendationLocales(work)
	appendValues("language", []string{language})
	appendValues("country", []string{country})
	appendValues("franchise", []string{work.Franchise})
	appendValues("collection", []string{work.Collection})
	if work.Year >= 1880 && work.Year <= 2200 {
		era := strconv.Itoa((work.Year / 10) * 10)
		features = append(features, normalizedFeature{Kind: "era", Value: era, Key: "era:" + era})
	}
	return features
}

// Provider genre labels are not consistently atomic. Treat slash-delimited
// labels such as "Crime / Drama" as both genres at ranking time so already
// indexed catalog rows benefit without a destructive reindex.
func expandedRecommendationGenres(values []string) []string {
	expanded := make([]string, 0, len(values))
	for _, raw := range values {
		parts := strings.FieldsFunc(raw, func(char rune) bool { return char == '/' })
		if len(parts) == 0 {
			parts = []string{raw}
		}
		expanded = append(expanded, parts...)
	}
	return expanded
}

// inferredRecommendationLocales recovers catalog locale hints when upstream
// providers encode them in a title prefix (for example ES, IR, MX, or
// AR-SUBS). These hints support ranking and candidate diversity; an inferred
// provider territory is not evidence of a work's production country.
func inferredRecommendationLocales(work RecommendationWorkFeatures) (string, string) {
	language := normalizeCanonicalLanguage(work.Language)
	country := normalizeDiscoveryOriginCountry(work.Country)
	setLanguage := func(raw string) {
		if language == "" {
			language = normalizeCanonicalLanguage(raw)
		}
	}
	setCountry := func(raw string) {
		if country == "" {
			country = normalizeDiscoveryOriginCountry(raw)
		}
	}
	for _, raw := range work.Tags {
		tag := strings.ToUpper(strings.TrimSpace(raw))
		if value, found := strings.CutPrefix(tag, "LANGUAGE:"); found {
			setLanguage(providerLanguageCodes[value])
		}
		if value, found := strings.CutPrefix(tag, "REGION:"); found {
			setCountry(value)
		}
	}
	if separatorAt, _ := providerTitleSeparator(work.Title); separatorAt > 0 {
		for _, part := range providerPrefixParts(work.Title[:separatorAt]) {
			token := normalizeProviderToken(part)
			languageCode, regionCode := providerPrefixLocale(token)
			setLanguage(languageCode)
			setCountry(regionCode)
		}
	}
	return language, country
}

func recommendationLocaleGroupKey(work RecommendationWorkFeatures) string {
	language, country := inferredRecommendationLocales(work)
	if country != "" {
		return "country:" + country
	}
	if language != "" {
		return "language:" + language
	}
	return ""
}

func normalizeRecommendationValue(value string) string {
	return strings.Join(strings.Fields(strings.ToLower(strings.TrimSpace(value))), " ")
}

func recommendationFeatureWeight(kind string, weights RecommendationWeights) float64 {
	switch kind {
	case "genre":
		return weights.Genre
	case "tag":
		return weights.Tag
	case "cast":
		return weights.Cast
	case "director":
		return weights.Director
	case "creator":
		return weights.Creator
	case "language":
		return weights.Language
	case "country":
		return weights.Country
	case "era":
		return weights.Era
	case "franchise":
		return weights.Franchise
	case "collection":
		return weights.Collection
	default:
		return 0
	}
}

// recommendationFeatureIsContent reports whether sharing this feature connects
// two titles' content: a genre, person, franchise, collection or keyword.
// Provider title parsing adds tags alongside genuine keywords; a common
// language, edition, service or format is not a story connection.
func recommendationFeatureIsContent(feature normalizedFeature) bool {
	switch feature.Kind {
	case "genre", "cast", "director", "creator", "franchise", "collection":
		return true
	case "tag":
		if prefix, _, namespaced := strings.Cut(feature.Value, ":"); namespaced {
			switch prefix {
			case "language", "region", "subtitle", "quality", "service", "source":
				return false
			}
		}
		return true
	default:
		return false
	}
}

func recommendationSimilarity(left, right RecommendationWorkFeatures) float64 {
	leftSignature := buildRecommendationFeatureSignature(left, nil)
	rightSignature := buildRecommendationFeatureSignature(right, nil)
	return recommendationSignatureSimilarity(leftSignature, rightSignature)
}

func recommendationSignatureSimilarity(left, right recommendationFeatureSignature) float64 {
	if len(left.features) == 0 || len(right.features) == 0 {
		return 0
	}
	union := left.similarityTotal
	intersection := 0.0
	for _, feature := range right.features {
		weight := recommendationSimilarityWeight(feature.Kind)
		if leftWeight, found := left.similarityWeights[feature.Key]; found {
			intersection += math.Min(leftWeight, weight)
		} else {
			union += weight
		}
	}
	if union <= 0 {
		return 0
	}
	return clamp01(intersection / union)
}

// recommendationSignatureContentSimilarity is recommendationSignatureSimilarity
// over content features only (recommendationFeatureIsContent). It measures how
// closely a candidate follows from a Because You Watched seed.
func recommendationSignatureContentSimilarity(left, right recommendationFeatureSignature) float64 {
	union := recommendationSignatureContentTotal(left)
	if union <= 0 {
		return 0
	}
	intersection := 0.0
	for _, feature := range right.features {
		if !recommendationFeatureIsContent(feature) {
			continue
		}
		weight := recommendationSimilarityWeight(feature.Kind)
		if leftWeight, found := left.similarityWeights[feature.Key]; found {
			intersection += math.Min(leftWeight, weight)
		} else {
			union += weight
		}
	}
	return clamp01(intersection / union)
}

func recommendationSignatureContentTotal(signature recommendationFeatureSignature) float64 {
	total := 0.0
	for _, feature := range signature.features {
		if recommendationFeatureIsContent(feature) {
			total += recommendationSimilarityWeight(feature.Kind)
		}
	}
	return total
}

func recommendationSimilarityWeight(kind string) float64 {
	switch kind {
	case "franchise", "collection":
		return 2
	case "genre", "director", "creator":
		return 1.25
	default:
		return 1
	}
}

func recommendationEligibleForRow(
	score scoredRecommendation,
	warm bool,
	now time.Time,
	weights RecommendationWeights,
	row RecommendationRowKind,
) bool {
	switch row {
	case RowBecauseYouWatched:
		return warm && score.topSeedID != "" && score.topSeedSim > 0 && score.affinity >= weights.MinimumWarmAffinity
	case RowYourGenres:
		return warm && score.affinity >= weights.MinimumWarmAffinity && hasPositiveContribution(score.Contributions, "genre")
	case RowNewForYou:
		return recommendationModernity(score.work, now) >= 0.30
	case RowHiddenGems:
		return warm && score.affinity >= weights.MinimumWarmAffinity && score.work.Rating >= 7 && score.work.Popularity <= 0.65
	case RowExplore:
		// The credibility gate uses the original rating, before shrinkage.
		return score.work.Rating >= 5 || score.work.Editorial
	case RowDiversePopular:
		return score.work.Rating >= 5 || score.work.Popularity >= 0.4 || score.work.Editorial
	default:
		return false
	}
}

func hasPositiveContribution(contributions []ScoreContribution, feature string) bool {
	for _, contribution := range contributions {
		if contribution.Feature == feature && contribution.Contribution > 0 {
			return true
		}
	}
	return false
}

const recommendationFirstScreen = 12

// A first-screen slot in Your Genres goes to the least represented of the
// four strongest available positive genres. Around the World gives each
// known origin one turn. The row's score breaks ties within each group.
type recommendationPick struct {
	group    string
	priority int
	strength float64
	score    float64
	workID   string
}

func recommendationDiversityPick(row RecommendationRowKind, candidate *scoredRecommendation, counts map[string]int, adjusted float64) recommendationPick {
	pick := recommendationPick{score: adjusted, workID: candidate.WorkID}
	switch row {
	case RowYourGenres:
		positiveGenres := 0.0
		for _, signal := range candidate.Contributions {
			if signal.Feature != "genre" || signal.Contribution <= 0 {
				continue
			}
			positiveGenres += signal.Contribution
			count, seen := counts[signal.Value]
			if !seen && len(counts) >= 4 {
				continue
			}
			priority := recommendationFirstScreen - count
			if priority > pick.priority || (priority == pick.priority && signal.Contribution > pick.strength) {
				pick.group, pick.priority, pick.strength = signal.Value, priority, signal.Contribution
			}
		}
		if pick.group != "" {
			// Compare titles for this genre without rewarding the same title
			// for all the other genres it could represent.
			pick.score -= positiveGenres - pick.strength
		}
	case RowDiversePopular:
		pick.score = candidate.Score
		pick.group = candidate.work.Country
		if pick.group != "" && counts[pick.group] == 0 {
			pick.priority = 1
		}
	}
	return pick
}

func (p recommendationPick) before(other recommendationPick) bool {
	if p.priority != other.priority {
		return p.priority > other.priority
	}
	if p.strength != other.strength {
		return p.strength > other.strength
	}
	if p.score != other.score {
		return p.score > other.score
	}
	return p.workID < other.workID
}

func (p recommendationPick) record(row RecommendationRowKind, chosen *scoredRecommendation, counts map[string]int) {
	if p.group == "" {
		return
	}
	counts[p.group]++
	if row == RowYourGenres {
		chosen.ReasonCode = recommendationGenreReason(chosen.work.Rating)
		chosen.ReasonParams = map[string]string{"genre": p.group}
	}
}

func recommendationGenreReason(rating float64) RecommendationReasonCode {
	if rating >= 7.5 {
		return ReasonTopInGenre
	}
	return ReasonBecauseGenre
}

func recommendationReason(
	row RecommendationRowKind,
	warm bool,
	work RecommendationWorkFeatures,
	contributions []ScoreContribution,
	seedWorkID string,
) (RecommendationReasonCode, map[string]string) {
	params := make(map[string]string)
	switch row {
	case RowBecauseYouWatched:
		if seedWorkID != "" {
			params["seed_work_id"] = seedWorkID
			return ReasonBecauseYouWatched, params
		}
	case RowNewForYou:
		return ReasonNewForYou, params
	case RowHiddenGems:
		return ReasonHiddenGem, params
	case RowExplore:
		return ReasonExplore, params
	case RowDiversePopular:
		return ReasonDiversePopular, params
	}
	for _, contribution := range contributions {
		if contribution.Contribution <= 0 {
			continue
		}
		switch contribution.Feature {
		case "genre":
			params["genre"] = contribution.Value
			return recommendationGenreReason(work.Rating), params
		case "cast":
			params["person"] = contribution.Value
			return ReasonSharedCast, params
		}
	}
	if warm {
		return ReasonExplore, params
	}
	return ReasonDiversePopular, params
}

func normalizedProfileAffinity(value, normalizer float64) float64 {
	if normalizer <= 0 {
		return 0
	}
	return math.Max(-1, math.Min(1, value/normalizer))
}

func halfLifeDecay(age, halfLife time.Duration) float64 {
	if halfLife <= 0 {
		return 0
	}
	return math.Exp(-math.Ln2 * float64(age) / float64(halfLife))
}

func recommendationNewness(addedAt, now time.Time) float64 {
	if addedAt.IsZero() {
		return 0
	}
	age := now.Sub(addedAt)
	if age < 0 {
		age = 0
	}
	return halfLifeDecay(age, 120*24*time.Hour)
}

func recommendationModernity(work RecommendationWorkFeatures, now time.Time) float64 {
	if work.Year >= 1880 && work.Year <= now.Year()+2 {
		age := now.Year() - work.Year
		switch {
		case age <= 1:
			return 1
		case age <= 3:
			return 0.8
		case age <= 5:
			return 0.55
		case age <= 8:
			return 0.25
		default:
			return 0
		}
	}
	// A missing release year is common in provider catalogs. Recently added
	// content remains eligible, but at deliberately lower confidence so an old
	// catalog import cannot dominate Modern Picks.
	return recommendationNewness(work.AddedAt, now) * 0.35
}

func stableUnitFloat(value string) float64 {
	hash := fnv.New64a()
	_, _ = hash.Write([]byte(value))
	return float64(hash.Sum64()>>11) / float64(uint64(1)<<53)
}

func clamp01(value float64) float64 {
	return math.Max(0, math.Min(1, value))
}

func normalizedRecommendationWeights(weights RecommendationWeights) RecommendationWeights {
	defaults := DefaultRecommendationWeights()
	if weights == (RecommendationWeights{}) {
		return defaults
	}
	if weights.ShortHalfLife <= 0 {
		weights.ShortHalfLife = defaults.ShortHalfLife
	}
	if weights.LongHalfLife <= 0 {
		weights.LongHalfLife = defaults.LongHalfLife
	}
	if weights.ShortTermMix == 0 && weights.LongTermMix == 0 {
		weights.ShortTermMix = defaults.ShortTermMix
		weights.LongTermMix = defaults.LongTermMix
	}
	return weights
}

type RecommendationOfferHealth struct {
	Active                      bool
	Hidden                      bool
	Locked                      bool
	ProbeStatus                 string
	ProbeCheckedAt              time.Time
	ConsecutiveProbeFailures    int
	LastPlaybackSuccessAt       time.Time
	LastPlaybackFailureAt       time.Time
	ConsecutivePlaybackFailures int
}

// RecommendationOfferEligible treats health as a recent, recoverable signal.
// A single probe or playback failure is never a permanent exclusion.
func RecommendationOfferEligible(health RecommendationOfferHealth, includeLocked bool, now time.Time) bool {
	if !health.Active || health.Hidden || (!includeLocked && health.Locked) {
		return false
	}
	latestSuccess := health.LastPlaybackSuccessAt
	if health.ConsecutivePlaybackFailures >= 2 &&
		!health.LastPlaybackFailureAt.IsZero() &&
		now.Sub(health.LastPlaybackFailureAt) <= 2*time.Hour &&
		(latestSuccess.IsZero() || !latestSuccess.After(health.LastPlaybackFailureAt)) {
		return false
	}
	if strings.EqualFold(health.ProbeStatus, "error") &&
		health.ConsecutiveProbeFailures >= 3 &&
		!health.ProbeCheckedAt.IsZero() &&
		now.Sub(health.ProbeCheckedAt) <= 6*time.Hour &&
		(latestSuccess.IsZero() || latestSuccess.Before(health.ProbeCheckedAt)) {
		return false
	}
	return true
}
