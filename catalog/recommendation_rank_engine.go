package main

import (
	"container/heap"
	"context"
	"hash/fnv"
	"math"
	"sort"
	"strings"
	"time"
)

// The ranking engine ranks every eligible work in a catalog without scoring
// every work in full. Each candidate gets a cheap upper bound on its final
// score; candidates are scored in full in bound order, and diversity selection
// stops pulling more only once no unscored candidate could still be chosen.
// The result is exactly what scoring and diversifying the whole catalog would
// produce, at a cost that grows with how deep the selection reaches rather
// than with the size of the catalog.

const (
	recommendationKindGenre uint8 = iota
	recommendationKindTag
	recommendationKindCast
	recommendationKindDirector
	recommendationKindCreator
	recommendationKindLanguage
	recommendationKindCountry
	recommendationKindFranchise
	recommendationKindCollection
	recommendationKindEra
	recommendationKindOther
	recommendationKindCount
)

var recommendationKindNames = [recommendationKindCount]string{
	"genre", "tag", "cast", "director", "creator", "language", "country",
	"franchise", "collection", "era", "",
}

func recommendationFeatureKindCode(kind string) uint8 {
	for code, name := range recommendationKindNames[:recommendationKindOther] {
		if name == kind {
			return uint8(code)
		}
	}
	return recommendationKindOther
}

// A bound must never fall below the score it bounds. Scores are short sums of
// values in a small range, so float rounding stays far below this margin.
const recommendationBoundMargin = 1e-9

// recommendationRankBatch is how many candidates are scored between checks of
// the scan's stopping condition.
const recommendationRankBatch = 128

// recommendationRankShortlist is how many of a row's best-scoring candidates
// diversity chooses among. The shortlist itself is exact over the whole
// catalog; a smaller candidate set is diversified in full.
var recommendationRankShortlist = 1000

// recommendationFeatureDictionary interns normalized features so a catalog
// stores each work's features as small integer ids.
type recommendationFeatureDictionary struct {
	ids               map[string]uint32
	features          []normalizedFeature
	kinds             []uint8
	similarityWeights []float64
	// content marks features that connect two titles' stories
	// (recommendationFeatureIsContent).
	content []bool
}

func newRecommendationFeatureDictionary(capacity int) *recommendationFeatureDictionary {
	return &recommendationFeatureDictionary{
		ids:               make(map[string]uint32, capacity),
		features:          make([]normalizedFeature, 0, capacity),
		kinds:             make([]uint8, 0, capacity),
		similarityWeights: make([]float64, 0, capacity),
		content:           make([]bool, 0, capacity),
	}
}

func (d *recommendationFeatureDictionary) intern(feature normalizedFeature) uint32 {
	if id, found := d.ids[feature.Key]; found {
		return id
	}
	id := uint32(len(d.features))
	code := recommendationFeatureKindCode(feature.Kind)
	stored := feature
	if code != recommendationKindOther {
		stored.Kind = recommendationKindNames[code]
	}
	// A key is kind + ":" + value. Slicing the value out of the key keeps one
	// copy of the text for both.
	if prefix := stored.Kind + ":"; strings.HasPrefix(stored.Key, prefix) && stored.Key[len(prefix):] == stored.Value {
		stored.Value = stored.Key[len(prefix):]
	}
	d.ids[stored.Key] = id
	d.features = append(d.features, stored)
	d.kinds = append(d.kinds, code)
	d.similarityWeights = append(d.similarityWeights, recommendationSimilarityWeight(stored.Kind))
	d.content = append(d.content, recommendationFeatureIsContent(stored))
	return id
}

// recommendationCatalog is the candidate set the engine ranks. The shared
// catalog index holds every movie and series in the catalog; a catalog compiled
// from an in-memory candidate list serves callers that already hold features.
type recommendationCatalog struct {
	dictionary *recommendationFeatureDictionary
	works      []recommendationCatalogWork
	byID       map[string]int32
	mediaTypes []string
	typeCodes  map[string]uint8
	titleTMDB  map[uint64]uint64 // title/year to unique TMDB key, or zero when ambiguous
	// full and signatures are set only for a catalog compiled from in-memory
	// candidates: the caller's own features and their signatures.
	full       []RecommendationWorkFeatures
	signatures []recommendationFeatureSignature
	key        string
	revision   uint64
	builtAt    time.Time
	// changeSequence is the change log position this catalog includes.
	changeSequence uint64
}

type recommendationCatalogWork struct {
	workID          string
	features        []uint32
	visibility      []recommendationCatalogVisibility
	similarityTotal float64
	// contentTotal is similarityTotal over content features only, the
	// measure Because You Watched compares seeds by.
	contentTotal float64
	country      string // Stored country only. Provider region hints are separate features.
	rating       float64
	popularity   float64
	addedAtMS    int64
	editionKey   uint64
	year         int32
	mediaType    uint8
	hasAddedAt   bool
	editorial    bool
	kidsEligible bool
}

// recommendationCatalogVisibility records, per provider, whether the work has
// a visible offer that is unlocked and one that is locked. Health is not kept
// here: it changes by the minute and is checked when a work is ranked.
type recommendationCatalogVisibility struct {
	providerID int64
	unlocked   bool
	locked     bool
}

func newRecommendationCatalog(capacity int) *recommendationCatalog {
	return &recommendationCatalog{
		dictionary: newRecommendationFeatureDictionary(min(capacity, 1<<16)),
		works:      make([]recommendationCatalogWork, 0, capacity),
		byID:       make(map[string]int32, capacity),
		typeCodes:  make(map[string]uint8),
		titleTMDB:  make(map[uint64]uint64),
	}
}

func (c *recommendationCatalog) mediaTypeCode(mediaType string) uint8 {
	if code, found := c.typeCodes[mediaType]; found {
		return code
	}
	code := uint8(len(c.mediaTypes))
	c.mediaTypes = append(c.mediaTypes, mediaType)
	c.typeCodes[mediaType] = code
	return code
}

// add appends a work with its features in recommendationFeatures order. The
// order matters: affinity is accumulated in it.
func (c *recommendationCatalog) add(
	work RecommendationWorkFeatures,
	features []normalizedFeature,
	visibility []recommendationCatalogVisibility,
) int32 {
	index := int32(len(c.works))
	title := recommendationEditionHash(recommendationEditionSignature(work))
	key := recommendationEditionHash(recommendationExternalEditionSignature(work))
	if key == 0 {
		key = title
	} else if title != 0 {
		if prior, found := c.titleTMDB[title]; found && prior != key {
			c.titleTMDB[title] = 0
		} else {
			c.titleTMDB[title] = key
		}
	}
	entry := recommendationCatalogWork{
		workID:     strings.Clone(work.WorkID),
		features:   make([]uint32, len(features)),
		visibility: visibility,
		country:    work.Country,
		rating:     work.Rating,
		popularity: work.Popularity,
		editionKey: key,
		year:       int32(work.Year),
		mediaType:  c.mediaTypeCode(work.MediaType),
		editorial:  work.Editorial,
	}
	if !work.AddedAt.IsZero() {
		entry.hasAddedAt, entry.addedAtMS = true, work.AddedAt.UnixMilli()
	}
	for position, feature := range features {
		id := c.dictionary.intern(feature)
		entry.features[position] = id
		entry.similarityTotal += c.dictionary.similarityWeights[id]
		if c.dictionary.content[id] {
			entry.contentTotal += c.dictionary.similarityWeights[id]
		}
	}
	c.works = append(c.works, entry)
	c.byID[entry.workID] = index
	return index
}

// recommendationCatalogView is how one build sees a catalog: the shared,
// immutable catalog plus fresh replacements for works whose features changed
// after it was built. Replacement features the catalog has never seen get ids
// past its dictionary, local to the view.
type recommendationCatalogView struct {
	*recommendationCatalog
	overlay       map[int32]*recommendationCatalogWork
	baseFeatures  int
	localIDs      map[string]uint32
	localFeatures []normalizedFeature
	localKinds    []uint8
	localWeights  []float64
	localContent  []bool
}

func newRecommendationCatalogView(catalog *recommendationCatalog) *recommendationCatalogView {
	return &recommendationCatalogView{recommendationCatalog: catalog, baseFeatures: len(catalog.dictionary.features)}
}

func (v *recommendationCatalogView) entry(index int32) *recommendationCatalogWork {
	if len(v.overlay) > 0 {
		if replacement, found := v.overlay[index]; found {
			return replacement
		}
	}
	return &v.works[index]
}

func (v *recommendationCatalogView) featureCount() int {
	return v.baseFeatures + len(v.localFeatures)
}

func (v *recommendationCatalogView) featureID(key string) (uint32, bool) {
	if id, found := v.dictionary.ids[key]; found && int(id) < v.baseFeatures {
		return id, true
	}
	id, found := v.localIDs[key]
	return id, found
}

func (v *recommendationCatalogView) feature(id uint32) normalizedFeature {
	if int(id) < v.baseFeatures {
		return v.dictionary.features[id]
	}
	return v.localFeatures[int(id)-v.baseFeatures]
}

func (v *recommendationCatalogView) kind(id uint32) uint8 {
	if int(id) < v.baseFeatures {
		return v.dictionary.kinds[id]
	}
	return v.localKinds[int(id)-v.baseFeatures]
}

func (v *recommendationCatalogView) isContent(id uint32) bool {
	if int(id) < v.baseFeatures {
		return v.dictionary.content[id]
	}
	return v.localContent[int(id)-v.baseFeatures]
}

func (v *recommendationCatalogView) similarityWeight(id uint32) float64 {
	if int(id) < v.baseFeatures {
		return v.dictionary.similarityWeights[id]
	}
	return v.localWeights[int(id)-v.baseFeatures]
}

// replace gives the work at index fresh features for this view only.
func (v *recommendationCatalogView) replace(index int32, work RecommendationWorkFeatures) {
	base := &v.works[index]
	features := recommendationFeatures(work)
	entry := &recommendationCatalogWork{
		workID: base.workID, visibility: base.visibility, mediaType: base.mediaType,
		features: make([]uint32, len(features)), rating: work.Rating, popularity: work.Popularity,
		editionKey: v.resolvedEditionKey(work), year: int32(work.Year), editorial: work.Editorial,
		kidsEligible: kidsRecommendationEligible(work), country: work.Country,
	}
	if !work.AddedAt.IsZero() {
		entry.hasAddedAt, entry.addedAtMS = true, work.AddedAt.UnixMilli()
	}
	for position, feature := range features {
		id, found := v.featureID(feature.Key)
		if !found {
			if v.localIDs == nil {
				v.localIDs = make(map[string]uint32)
			}
			id = uint32(v.featureCount())
			v.localIDs[feature.Key] = id
			v.localFeatures = append(v.localFeatures, feature)
			v.localKinds = append(v.localKinds, recommendationFeatureKindCode(feature.Kind))
			v.localWeights = append(v.localWeights, recommendationSimilarityWeight(feature.Kind))
			v.localContent = append(v.localContent, recommendationFeatureIsContent(feature))
		}
		entry.features[position] = id
		entry.similarityTotal += v.similarityWeight(id)
		if v.isContent(id) {
			entry.contentTotal += v.similarityWeight(id)
		}
	}
	if v.overlay == nil {
		v.overlay = make(map[int32]*recommendationCatalogWork)
	}
	v.overlay[index] = entry
}

func (v *recommendationCatalogView) mediaType(index int32) string {
	return v.mediaTypes[v.works[index].mediaType]
}

// work returns the fields the ranker reads. A compiled catalog returns the
// caller's own features; the shared index rebuilds the scalar fields.
func (v *recommendationCatalogView) work(index int32) RecommendationWorkFeatures {
	if v.full != nil {
		return v.full[index]
	}
	entry := v.entry(index)
	work := RecommendationWorkFeatures{
		WorkID: entry.workID, MediaType: v.mediaTypes[entry.mediaType], Year: int(entry.year), Country: entry.country,
		Rating: entry.rating, Popularity: entry.popularity, Editorial: entry.editorial, Active: true,
	}
	if entry.hasAddedAt {
		work.AddedAt = time.UnixMilli(entry.addedAtMS).UTC()
	}
	return work
}

func (v *recommendationCatalogView) features(index int32) []normalizedFeature {
	entry := v.entry(index)
	features := make([]normalizedFeature, len(entry.features))
	for position, id := range entry.features {
		features[position] = v.feature(id)
	}
	return features
}

// visible reports whether the work has a visible offer from a provider in
// scope (any provider when providerIDs is empty), and whether every such offer
// is locked.
func (v *recommendationCatalogView) visible(index int32, providerIDs []int64, includeLocked bool) (visible, locked bool) {
	unlocked, lockedOnly := false, false
	for _, entry := range v.works[index].visibility {
		if len(providerIDs) > 0 && !containsInt64(providerIDs, entry.providerID) {
			continue
		}
		unlocked = unlocked || entry.unlocked
		lockedOnly = lockedOnly || entry.locked
	}
	if unlocked {
		return true, false
	}
	if lockedOnly && includeLocked {
		return true, true
	}
	return false, lockedOnly
}

func containsInt64(values []int64, target int64) bool {
	for _, value := range values {
		if value == target {
			return true
		}
	}
	return false
}

// Resolve aliases after all catalog works have contributed their TMDB ids.
func (c *recommendationCatalog) finalizeEditionKeys() {
	for i := range c.works {
		if tmdb := c.titleTMDB[c.works[i].editionKey]; tmdb != 0 {
			c.works[i].editionKey = tmdb
		}
	}
}

// Overlays and retired history use the same catalog-wide title/year aliases.
func (c *recommendationCatalog) resolvedEditionKey(work RecommendationWorkFeatures) uint64 {
	if signature := recommendationExternalEditionSignature(work); signature != "" {
		return recommendationEditionHash(signature)
	}
	title := recommendationEditionHash(recommendationEditionSignature(work))
	if tmdb := c.titleTMDB[title]; tmdb != 0 {
		return tmdb
	}
	return title
}

func recommendationEditionHash(signature string) uint64 {
	if signature == "" {
		return 0
	}
	hash := fnv.New64a()
	_, _ = hash.Write([]byte(signature))
	if key := hash.Sum64(); key != 0 {
		return key
	}
	return 1
}

// compileRecommendationCandidates turns an in-memory candidate list into a
// catalog, applying the ranker's candidate filters in the ranker's order.
func compileRecommendationCandidates(
	ctx context.Context,
	profile TasteProfile,
	candidates []RecommendationWorkFeatures,
	includeLocked bool,
	featureCache *recommendationFeatureCache,
	diagnostics *recommendationRankDiagnostics,
) (*recommendationCatalog, []int32, error) {
	catalog := newRecommendationCatalog(len(candidates))
	catalog.full = make([]RecommendationWorkFeatures, 0, len(candidates))
	catalog.signatures = make([]recommendationFeatureSignature, 0, len(candidates))
	pool := make([]int32, 0, len(candidates))
	seen := make(map[string]struct{}, len(candidates))
	for index, candidate := range candidates {
		if index&63 == 0 {
			if err := ctx.Err(); err != nil {
				return nil, nil, err
			}
		}
		candidate.WorkID = strings.TrimSpace(candidate.WorkID)
		if candidate.WorkID == "" || candidate.Hidden || !candidate.Active || (!includeLocked && candidate.Locked) {
			continue
		}
		if _, duplicate := seen[candidate.WorkID]; duplicate {
			continue
		}
		seen[candidate.WorkID] = struct{}{}
		if _, suppressed := profile.SuppressedWorkID[candidate.WorkID]; suppressed {
			continue
		}
		if _, watched := profile.WatchedWorkID[candidate.WorkID]; watched {
			continue
		}
		signature := featureCache.candidate(candidate, diagnostics)
		pool = append(pool, catalog.add(candidate, signature.features, nil))
		catalog.full = append(catalog.full, candidate)
		catalog.signatures = append(catalog.signatures, signature)
	}
	catalog.finalizeEditionKeys()
	return catalog, pool, nil
}

// recommendationRankSession holds everything one profile build reuses across
// rows: the profile's affinity for every catalog feature, each candidate's
// affinity, decoded features, prepared seeds and admission results.
type recommendationRankSession struct {
	catalog     *recommendationCatalogView
	profile     TasteProfile
	weights     RecommendationWeights
	now         time.Time
	warm        bool
	diagnostics *recommendationRankDiagnostics

	// seedSource finds a seed's work (with Hidden/Locked for naming it);
	// seedSignature returns its features.
	seedSource    func(workID string) (RecommendationWorkFeatures, bool)
	seedSignature func(RecommendationWorkFeatures) recommendationFeatureSignature
	// prepare, when set, reports for each index whether the work may be
	// ranked at all, for example whether it has a currently playable offer.
	prepare func(context.Context, []int32) ([]bool, error)

	kindWeights   [recommendationKindCount]float64
	typeAffinity  [][]float64
	affinityReady []bool
	baseAffinity  []float64
	genreAffinity []float64
	familiarity   []float64
	signatures    map[int32]recommendationFeatureSignature
	admitted      map[int32]bool
	seeds         [2]*preparedRecommendationSeeds
	marks         []uint32
	markEpoch     uint32
}

func newRecommendationRankSession(
	catalog *recommendationCatalogView,
	profile TasteProfile,
	now time.Time,
	weights RecommendationWeights,
	diagnostics *recommendationRankDiagnostics,
) *recommendationRankSession {
	weights = normalizedRecommendationWeights(weights)
	session := &recommendationRankSession{
		catalog: catalog, profile: profile, weights: weights, now: now, warm: profile.Warm(),
		diagnostics:   diagnostics,
		typeAffinity:  make([][]float64, len(catalog.mediaTypes)),
		affinityReady: make([]bool, len(catalog.works)),
		baseAffinity:  make([]float64, len(catalog.works)),
		genreAffinity: make([]float64, len(catalog.works)),
		familiarity:   make([]float64, len(catalog.works)),
		signatures:    make(map[int32]recommendationFeatureSignature),
		admitted:      make(map[int32]bool),
		marks:         make([]uint32, catalog.featureCount()),
	}
	for code, name := range recommendationKindNames {
		session.kindWeights[code] = recommendationFeatureWeight(name, weights)
	}
	return session
}

// affinityTable holds the profile's affinity for every catalog feature as seen
// by one media type. Features the profile has never seen stay zero.
func (s *recommendationRankSession) affinityTable(code uint8) []float64 {
	if table := s.typeAffinity[code]; table != nil {
		return table
	}
	table := make([]float64, s.catalog.featureCount())
	mediaType := s.catalog.mediaTypes[code]
	for _, values := range []map[string]float64{s.profile.ShortTerm, s.profile.LongTerm} {
		for key := range values {
			if id, found := s.catalog.featureID(key); found {
				table[id] = s.profile.featureAffinity(key, mediaType, s.weights)
			}
		}
	}
	s.typeAffinity[code] = table
	return table
}

// affinity accumulates exactly as scoreRecommendationCandidateContext does:
// the same values, weights and order. base uses the ordinary weights; genre
// uses the Your Genres genre boost; familiarity sums the ordinary positive genre
// contributions used to measure familiarity in Explore.
func (s *recommendationRankSession) affinity(index int32) (base, genre, familiarity float64) {
	if s.affinityReady[index] {
		return s.baseAffinity[index], s.genreAffinity[index], s.familiarity[index]
	}
	entry := s.catalog.entry(index)
	table := s.affinityTable(entry.mediaType)
	for _, id := range entry.features {
		value := table[id]
		kind := s.catalog.kind(id)
		weight := s.kindWeights[kind]
		contribution := value * weight
		if contribution != 0 {
			base += contribution
		}
		if kind == recommendationKindGenre {
			boosted := weight
			boosted *= 1.5
			boostedContribution := value * boosted
			if boostedContribution != 0 {
				genre += boostedContribution
			}
			if contribution > 0 {
				familiarity += contribution
			}
		} else if contribution != 0 {
			genre += contribution
		}
	}
	s.affinityReady[index] = true
	s.baseAffinity[index], s.genreAffinity[index], s.familiarity[index] = base, genre, familiarity
	return base, genre, familiarity
}

// signature returns a candidate's features for scoring. Similarity uses the
// interned ids instead, so the per-key weight map is left empty.
func (s *recommendationRankSession) signature(index int32) recommendationFeatureSignature {
	if signature, found := s.signatures[index]; found {
		return signature
	}
	var signature recommendationFeatureSignature
	if s.catalog.signatures != nil {
		signature = s.catalog.signatures[index]
	} else {
		entry := s.catalog.entry(index)
		signature = recommendationFeatureSignature{features: s.catalog.features(index), similarityTotal: entry.similarityTotal}
	}
	s.signatures[index] = signature
	return signature
}

// similarity is recommendationSignatureSimilarity over interned ids: left's
// total plus the weight of right's features left lacks is the union, and the
// shared weight is the intersection. The weights are multiples of a quarter,
// so the sums are exact in any order.
func (s *recommendationRankSession) similarity(
	ctx context.Context,
	left []uint32,
	leftTotal float64,
	right *recommendationCatalogWork,
) (float64, error) {
	if err := ctx.Err(); err != nil {
		return 0, err
	}
	if diagnostics := s.diagnostics; diagnostics != nil {
		diagnostics.SimilarityComparisons++
		if diagnostics.onSimilarityComparison != nil {
			diagnostics.onSimilarityComparison(diagnostics.SimilarityComparisons)
		}
		if err := ctx.Err(); err != nil {
			return 0, err
		}
	}
	// A side without features is similar to nothing.
	if leftTotal <= 0 || len(right.features) == 0 {
		return 0, nil
	}
	s.markEpoch++
	if s.markEpoch == 0 {
		clear(s.marks)
		s.markEpoch = 1
	}
	for _, id := range left {
		s.marks[id] = s.markEpoch
	}
	union := leftTotal
	intersection := 0.0
	for _, id := range right.features {
		weight := s.catalog.similarityWeight(id)
		if s.marks[id] == s.markEpoch {
			intersection += weight
		} else {
			union += weight
		}
	}
	if union <= 0 {
		return 0, nil
	}
	return clamp01(intersection / union), nil
}

// bound returns an upper bound on the candidate's final score for the row and
// whether the candidate can be eligible for it at all. It mirrors
// scoreRecommendationCandidateContext and recommendationEligibleForRow; where
// the exact value needs seed comparisons it uses a bound instead.
func (s *recommendationRankSession) bound(
	index int32,
	options RankRecommendationOptions,
	seeds *preparedRecommendationSeeds,
) (float64, bool) {
	entry := s.catalog.entry(index)
	weights := s.weights
	base, genreAffinity, familiarity := s.affinity(index)
	affinity := base
	if options.RowKind == RowYourGenres {
		affinity = genreAffinity
	}
	minimum := weights.MinimumWarmAffinity - recommendationBoundMargin
	work := RecommendationWorkFeatures{Year: int(entry.year)}
	if entry.hasAddedAt {
		work.AddedAt = time.UnixMilli(entry.addedAtMS).UTC()
	}
	quality := clamp01(entry.rating/10) * weights.Quality
	popularity := clamp01(entry.popularity) * weights.Popularity
	novelty := (1 - clamp01(entry.popularity)) * weights.Novelty
	exploration := stableUnitFloat(options.AlgorithmSalt+"\x00"+entry.workID) * weights.Exploration

	var score float64
	switch options.RowKind {
	case RowBecauseYouWatched:
		if !s.warm || seeds == nil || affinity < minimum {
			return 0, false
		}
		bonus, connected := seeds.bonusBound(entry, s.catalog)
		if !connected {
			return 0, false
		}
		newness := recommendationNewness(work.AddedAt, s.now) * weights.Newness
		score = affinity + quality + popularity*0.35 + newness*0.25 + exploration + bonus
	case RowYourGenres:
		if !s.warm || familiarity <= 0 || affinity < minimum {
			return 0, false
		}
		newness := recommendationNewness(work.AddedAt, s.now) * weights.Newness
		score = affinity + quality + popularity*0.35 + newness*0.25 + exploration
	case RowNewForYou:
		modernity := recommendationModernity(work, s.now)
		if modernity < 0.30 {
			return 0, false
		}
		score = affinity + quality + modernity*weights.Newness*1.75 + popularity*0.25 + exploration
	case RowHiddenGems:
		if !s.warm || affinity < minimum || entry.rating < 7 || entry.popularity > 0.65 {
			return 0, false
		}
		score = affinity + quality*1.25 + novelty*1.4 + exploration
	case RowExplore:
		if entry.rating < 5 && !entry.editorial {
			return 0, false
		}
		qualitySignal, noveltySignal := exploreQualityAndNovelty(entry.rating, entry.popularity)
		quality = float64(qualitySignal * weights.Quality)
		novelty = float64(noveltySignal * weights.Novelty)
		score = -0.5*familiarity + (quality + novelty + float64(exploration))
	case RowDiversePopular:
		if entry.rating < 5 && entry.popularity < 0.4 && !entry.editorial {
			return 0, false
		}
		newness := recommendationNewness(work.AddedAt, s.now) * weights.Newness
		score = quality + popularity + newness*0.35 + exploration
	default:
		return 0, false
	}
	if repeats := s.profile.RecentRecommendations[entry.workID]; repeats > 0 {
		score -= math.Min(0.9, float64(repeats)*0.18)
	}
	return score + recommendationBoundMargin*(1+math.Abs(score)), true
}

// admit runs the caller's admission check for indexes not yet checked in this
// session and caches the result in s.admitted.
func (s *recommendationRankSession) admit(ctx context.Context, indexes []int32) ([]bool, error) {
	unknown := make([]int32, 0, len(indexes))
	for _, index := range indexes {
		if _, found := s.admitted[index]; !found {
			unknown = append(unknown, index)
		}
	}
	if len(unknown) > 0 {
		admitted, err := s.prepare(ctx, unknown)
		if err != nil {
			return nil, err
		}
		for position, index := range unknown {
			s.admitted[index] = admitted[position]
		}
	}
	result := make([]bool, len(indexes))
	for position, index := range indexes {
		result[position] = s.admitted[index]
	}
	return result, nil
}

func (s *recommendationRankSession) score(
	ctx context.Context,
	index int32,
	options RankRecommendationOptions,
	seeds *preparedRecommendationSeeds,
) (scoredRecommendation, error) {
	var findSeed func(context.Context, recommendationFeatureSignature) (string, float64, error)
	if seeds != nil {
		findSeed = func(ctx context.Context, _ recommendationFeatureSignature) (string, float64, error) {
			return seeds.best(ctx, s, s.catalog.entry(index))
		}
	}
	return scoreRecommendationCandidateContext(
		ctx, s.profile, s.catalog.work(index), s.signature(index), s.now, s.weights, options, findSeed,
	)
}

type rankedCandidate struct {
	scored scoredRecommendation
	index  int32
}

// rankedCandidateHeap keeps the shortlist: its top is the weakest candidate,
// by score and then by work id, the order the full ranking sorts in.
type rankedCandidateHeap []rankedCandidate

func (h rankedCandidateHeap) Len() int { return len(h) }
func (h rankedCandidateHeap) Less(i, j int) bool {
	return rankedCandidateBefore(h[j], h[i])
}
func (h rankedCandidateHeap) Swap(i, j int)   { h[i], h[j] = h[j], h[i] }
func (h *rankedCandidateHeap) Push(value any) { *h = append(*h, value.(rankedCandidate)) }
func (h *rankedCandidateHeap) Pop() any {
	old := *h
	last := old[len(old)-1]
	*h = old[:len(old)-1]
	return last
}

// rankedCandidateReserve pops the best candidate first.
type rankedCandidateReserve []rankedCandidate

func (h rankedCandidateReserve) Len() int { return len(h) }
func (h rankedCandidateReserve) Less(i, j int) bool {
	return rankedCandidateBefore(h[i], h[j])
}
func (h rankedCandidateReserve) Swap(i, j int)   { h[i], h[j] = h[j], h[i] }
func (h *rankedCandidateReserve) Push(value any) { *h = append(*h, value.(rankedCandidate)) }
func (h *rankedCandidateReserve) Pop() any {
	old := *h
	last := old[len(old)-1]
	*h = old[:len(old)-1]
	return last
}

func rankedCandidateBefore(left, right rankedCandidate) bool {
	if left.scored.Score != right.scored.Score {
		return left.scored.Score > right.scored.Score
	}
	return left.scored.WorkID < right.scored.WorkID
}

// rank returns the row's top options.Limit candidates from pool, diversified.
// It scores candidates in order of their bound until no unscored candidate
// can reach the shortlist, so the shortlist is exactly the best-scoring
// eligible candidates in the whole pool, then diversifies within it.
func (s *recommendationRankSession) rank(
	ctx context.Context,
	pool []int32,
	options RankRecommendationOptions,
) ([]RankedRecommendation, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	if options.Limit <= 0 {
		return nil, nil
	}
	if options.Limit > 100 {
		options.Limit = 100
	}
	if options.RowKind == "" {
		options.RowKind = RowBecauseYouWatched
	}
	var seeds *preparedRecommendationSeeds
	if options.RowKind == RowBecauseYouWatched && s.warm {
		seeds = s.seedsFor(options.IncludeLocked)
	}
	pending := make(recommendationBoundHeap, 0, len(pool))
	for position, index := range pool {
		if position&255 == 0 {
			if err := ctx.Err(); err != nil {
				return nil, err
			}
		}
		if bound, eligible := s.bound(index, options, seeds); eligible {
			pending = append(pending, recommendationBoundEntry{index: index, bound: bound})
		}
	}
	heap.Init(&pending)

	// The shortlist holds the best candidates not known to be unplayable;
	// reserve holds those it displaced, in case a better one turns out to be.
	// Playability is checked only for shortlist members, a batch at a time.
	shortlist := make(rankedCandidateHeap, 0, min(len(pending), recommendationRankShortlist))
	// The reserve is only read when a shortlist member proves unplayable, so
	// it is kept unordered and ordered only then.
	var reserve rankedCandidateReserve
	offer := func(candidate rankedCandidate) {
		switch {
		case len(shortlist) < recommendationRankShortlist:
			heap.Push(&shortlist, candidate)
		case rankedCandidateBefore(candidate, shortlist[0]):
			reserve = append(reserve, shortlist[0])
			shortlist[0] = candidate
			heap.Fix(&shortlist, 0)
		default:
			reserve = append(reserve, candidate)
		}
	}
	for {
		for pending.Len() > 0 {
			// A full shortlist ends the scan once no remaining bound reaches
			// its weakest score: nothing unscored could displace it.
			if len(shortlist) == recommendationRankShortlist && pending[0].bound < shortlist[0].scored.Score {
				break
			}
			for count := 0; pending.Len() > 0 && count < recommendationRankBatch; count++ {
				index := heap.Pop(&pending).(recommendationBoundEntry).index
				if admitted, known := s.admitted[index]; known && !admitted {
					continue
				}
				scored, err := s.score(ctx, index, options, seeds)
				if err != nil {
					return nil, err
				}
				if recommendationEligibleForRow(scored, s.warm, s.now, s.weights, options.RowKind) {
					offer(rankedCandidate{scored: scored, index: index})
				}
			}
		}
		unchecked := make([]int32, 0)
		for _, candidate := range shortlist {
			if _, known := s.admitted[candidate.index]; !known {
				unchecked = append(unchecked, candidate.index)
			}
		}
		if len(unchecked) == 0 || s.prepare == nil {
			break
		}
		if _, err := s.admit(ctx, unchecked); err != nil {
			return nil, err
		}
		kept := shortlist[:0]
		for _, candidate := range shortlist {
			if s.admitted[candidate.index] {
				kept = append(kept, candidate)
			}
		}
		if len(kept) == len(shortlist) {
			break
		}
		shortlist = kept
		heap.Init(&shortlist)
		heap.Init(&reserve)
		for len(shortlist) < recommendationRankShortlist && reserve.Len() > 0 {
			candidate := heap.Pop(&reserve).(rankedCandidate)
			if admitted, known := s.admitted[candidate.index]; known && !admitted {
				continue
			}
			heap.Push(&shortlist, candidate)
		}
	}
	candidates := []rankedCandidate(shortlist)
	sort.Slice(candidates, func(i, j int) bool { return rankedCandidateBefore(candidates[i], candidates[j]) })
	return s.diversify(ctx, candidates, options)
}

// diversify is diversifyRecommendationsContext over interned features.
func (s *recommendationRankSession) diversify(
	ctx context.Context,
	candidates []rankedCandidate,
	options RankRecommendationOptions,
) ([]RankedRecommendation, error) {
	limit := options.Limit
	row := options.RowKind
	counts := make(map[string]int)
	penalty := s.weights.DiversityPenalty
	remaining := candidates
	maxSimilarities := make([]float64, len(remaining))
	selected := make([]RankedRecommendation, 0, min(limit, len(remaining)))
	var latest *recommendationCatalogWork
	for len(remaining) > 0 && len(selected) < limit {
		if latest != nil {
			for position := range remaining {
				entry := s.catalog.entry(remaining[position].index)
				similarity, err := s.similarity(ctx, entry.features, entry.similarityTotal, latest)
				if err != nil {
					return nil, err
				}
				maxSimilarities[position] = math.Max(maxSimilarities[position], similarity)
			}
		}
		if len(selected) == recommendationFirstScreen {
			row = "" // Subsequent slots use the ordinary diversity-adjusted score.
		}
		bestIndex := 0
		var best recommendationPick
		for position := range remaining {
			candidate := &remaining[position].scored
			adjusted := candidate.Score - penalty*maxSimilarities[position]
			pick := recommendationDiversityPick(row, candidate, counts, adjusted)
			if position == 0 || pick.before(best) {
				bestIndex, best = position, pick
			}
		}
		chosen := remaining[bestIndex]
		best.record(row, &chosen.scored, counts)
		selected = append(selected, chosen.scored.RankedRecommendation)
		latest = s.catalog.entry(chosen.index)
		remaining = append(remaining[:bestIndex], remaining[bestIndex+1:]...)
		maxSimilarities = append(maxSimilarities[:bestIndex], maxSimilarities[bestIndex+1:]...)
	}
	return selected, nil
}

type recommendationBoundEntry struct {
	index int32
	bound float64
}

// recommendationBoundHeap pops the highest bound first.
type recommendationBoundHeap []recommendationBoundEntry

func (h recommendationBoundHeap) Len() int           { return len(h) }
func (h recommendationBoundHeap) Less(i, j int) bool { return h[i].bound > h[j].bound }
func (h recommendationBoundHeap) Swap(i, j int)      { h[i], h[j] = h[j], h[i] }
func (h *recommendationBoundHeap) Push(value any) {
	*h = append(*h, value.(recommendationBoundEntry))
}
func (h *recommendationBoundHeap) Pop() any {
	old := *h
	last := old[len(old)-1]
	*h = old[:len(old)-1]
	return last
}

// preparedRecommendationSeeds holds the seeds that may name a Because You
// Watched row, indexed by the catalog features they have.
type preparedRecommendationSeeds struct {
	seeds []preparedRecommendationSeed
	// postings lists, per catalog feature, the seeds that have it; content
	// lists only the features that connect content.
	postings map[uint32][]int32
	content  map[uint32][]int32
	// unionIDs marks catalog features any seed has; contentWeight holds, per
	// content feature, the heaviest seed weight among seeds that have it.
	unionIDs      []bool
	contentWeight []float64
	shared        []float64
	touched       []uint32
	connected     []uint32
	epoch         uint32
	reached       []int32
}

type preparedRecommendationSeed struct {
	workID string
	weight float64
	// total is the similarity weight of all the seed's content features,
	// including those no catalog work has.
	total float64
}

func (s *recommendationRankSession) seedsFor(includeLocked bool) *preparedRecommendationSeeds {
	slot := 0
	if includeLocked {
		slot = 1
	}
	if s.seeds[slot] != nil {
		return s.seeds[slot]
	}
	workIDs := make([]string, 0, len(s.profile.SeedWeights))
	for workID := range s.profile.SeedWeights {
		workIDs = append(workIDs, workID)
	}
	sort.Strings(workIDs)
	prepared := &preparedRecommendationSeeds{
		postings:      make(map[uint32][]int32),
		content:       make(map[uint32][]int32),
		unionIDs:      make([]bool, s.catalog.featureCount()),
		contentWeight: make([]float64, s.catalog.featureCount()),
	}
	for _, workID := range workIDs {
		weight := s.profile.SeedWeights[workID]
		if weight <= 0 || s.seedSource == nil {
			continue
		}
		work, found := s.seedSource(workID)
		if !found || work.Hidden || (!includeLocked && work.Locked) {
			continue
		}
		signature := s.seedSignature(work)
		seedIndex := int32(len(prepared.seeds))
		prepared.seeds = append(prepared.seeds, preparedRecommendationSeed{
			workID: workID, weight: weight, total: recommendationSignatureContentTotal(signature),
		})
		// Seeds are compared by content alone: sharing a language, country,
		// decade or provider label (AR-SUBS, 4K) says nothing about whether
		// one story follows from another.
		for _, feature := range signature.features {
			if !recommendationFeatureIsContent(feature) {
				continue
			}
			id, inCatalog := s.catalog.featureID(feature.Key)
			if !inCatalog || int(id) >= len(prepared.unionIDs) {
				continue
			}
			prepared.postings[id] = append(prepared.postings[id], seedIndex)
			prepared.unionIDs[id] = true
			prepared.content[id] = append(prepared.content[id], seedIndex)
			prepared.contentWeight[id] = math.Max(prepared.contentWeight[id], weight)
		}
	}
	prepared.shared = make([]float64, len(prepared.seeds))
	prepared.touched = make([]uint32, len(prepared.seeds))
	prepared.connected = make([]uint32, len(prepared.seeds))
	s.seeds[slot] = prepared
	return prepared
}

// bonusBound bounds the Because You Watched seed bonus and reports whether any
// seed shares content with the candidate at all. A seed's similarity is its
// shared content weight over the union, and the union is at least the
// candidate's own content total, so no seed is more similar than the share of
// the candidate's content weight found in any seed. Only seeds sharing content
// count, so the heaviest of those caps the weight.
func (p *preparedRecommendationSeeds) bonusBound(entry *recommendationCatalogWork, view *recommendationCatalogView) (float64, bool) {
	heaviest := 0.0
	covered := 0.0
	for _, id := range entry.features {
		if !p.unionIDs[id] {
			continue
		}
		covered += view.similarityWeight(id)
		heaviest = math.Max(heaviest, p.contentWeight[id])
	}
	if heaviest <= 0 {
		return 0, false
	}
	if entry.contentTotal <= 0 {
		return 0, true
	}
	return math.Min(heaviest, 4) * math.Min(1, covered/entry.contentTotal), true
}

// best mirrors the seed choice of the exhaustive ranker: the highest
// similarity times seed weight among seeds sharing content, ties to the
// smaller work id. One pass over the candidate's features accumulates its
// shared weight with every seed; the union is then the two totals less the
// shared weight. Feature weights are multiples of a quarter, so both are
// exactly what a feature-by-feature comparison computes.
func (p *preparedRecommendationSeeds) best(
	ctx context.Context,
	session *recommendationRankSession,
	candidate *recommendationCatalogWork,
) (string, float64, error) {
	if err := ctx.Err(); err != nil {
		return "", 0, err
	}
	p.epoch++
	if p.epoch == 0 {
		clear(p.touched)
		clear(p.connected)
		p.epoch = 1
	}
	p.reached = p.reached[:0]
	for _, id := range candidate.features {
		weight := session.catalog.similarityWeight(id)
		for _, seedIndex := range p.postings[id] {
			if p.touched[seedIndex] != p.epoch {
				p.touched[seedIndex] = p.epoch
				p.shared[seedIndex] = 0
				p.reached = append(p.reached, seedIndex)
			}
			p.shared[seedIndex] += weight
		}
		for _, seedIndex := range p.content[id] {
			p.connected[seedIndex] = p.epoch
		}
	}
	bestID := ""
	best := 0.0
	bestSimilarity := 0.0
	diagnostics := session.diagnostics
	for _, seedIndex := range p.reached {
		if p.connected[seedIndex] != p.epoch {
			continue
		}
		if diagnostics != nil {
			diagnostics.SimilarityComparisons++
			if diagnostics.onSimilarityComparison != nil {
				diagnostics.onSimilarityComparison(diagnostics.SimilarityComparisons)
			}
			if err := ctx.Err(); err != nil {
				return "", 0, err
			}
		}
		seed := &p.seeds[seedIndex]
		similarity := 0.0
		if candidate.contentTotal > 0 {
			shared := p.shared[seedIndex]
			if union := seed.total + candidate.contentTotal - shared; union > 0 {
				similarity = clamp01(shared / union)
			}
		}
		weighted := similarity * seed.weight
		if weighted > best || (weighted == best && weighted > 0 && seed.workID < bestID) {
			bestID = seed.workID
			best = weighted
			bestSimilarity = similarity
		}
	}
	if bestID == "" {
		return "", 0, nil
	}
	return bestID, bestSimilarity, nil
}
