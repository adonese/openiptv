package main

import (
	"context"
	"math"
	"sort"
	"strings"
	"time"
)

// The reference ranker scores every candidate, compares every seed and
// diversifies the eligible set exhaustively. Model changes apply here as well
// as in the engine. The oracle uses the same first-screen policy, with its
// own scoring, similarity calculation and exhaustive selection loop.

// oracleShortlist, when positive, limits diversity to the best-scoring
// candidates. Zero reproduces the original ranker.
var oracleShortlist int

func oracleRankRecommendationCandidates(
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
	if options.Limit > 100 {
		options.Limit = 100
	}
	if options.RowKind == "" {
		options.RowKind = RowBecauseYouWatched
	}
	if featureCache == nil {
		featureCache = newRecommendationFeatureCache()
	}
	seen := make(map[string]struct{}, len(candidates))
	scored := make([]scoredRecommendation, 0, len(candidates))
	for index, candidate := range candidates {
		if index&63 == 0 {
			if err := ctx.Err(); err != nil {
				return nil, err
			}
		}
		candidate.WorkID = strings.TrimSpace(candidate.WorkID)
		if candidate.WorkID == "" || candidate.Hidden || !candidate.Active || (!options.IncludeLocked && candidate.Locked) {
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
		score, err := oracleScoreRecommendationCandidate(
			ctx, profile, candidate, signature, workByID, now, weights, options,
			featureCache, diagnostics,
		)
		if err != nil {
			return nil, err
		}
		if !recommendationEligibleForRow(score, profile.Warm(), now, weights, options.RowKind) {
			continue
		}
		scored = append(scored, score)
	}
	sort.Slice(scored, func(i, j int) bool {
		if scored[i].Score != scored[j].Score {
			return scored[i].Score > scored[j].Score
		}
		return scored[i].WorkID < scored[j].WorkID
	})
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	// At scale the engine diversifies among the best-scoring playable candidates.
	if oracleShortlist > 0 && len(scored) > oracleShortlist {
		scored = scored[:oracleShortlist]
	}
	selected, err := diversifyRecommendationsContext(ctx, scored, options, weights.DiversityPenalty, diagnostics)
	if err != nil {
		return nil, err
	}
	result := make([]RankedRecommendation, len(selected))
	for index := range selected {
		result[index] = selected[index].RankedRecommendation
	}
	return result, nil
}

func oracleScoreRecommendationCandidate(
	ctx context.Context,
	profile TasteProfile,
	candidate RecommendationWorkFeatures,
	candidateSignature recommendationFeatureSignature,
	workByID map[string]RecommendationWorkFeatures,
	now time.Time,
	weights RecommendationWeights,
	options RankRecommendationOptions,
	featureCache *recommendationFeatureCache,
	diagnostics *recommendationRankDiagnostics,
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
		qualitySignal, noveltySignal := clamp01(candidate.Rating/10), 1-clamp01(candidate.Popularity)
		if candidate.Popularity <= 0 {
			noveltySignal = 0.5
			if candidate.Rating > 0 {
				qualitySignal = 0.5 + (qualitySignal-0.5)/4
			}
		}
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

	topSeedID, topSeedSimilarity, err := oracleBestRecommendationSeed(
		ctx, profile, candidateSignature, workByID, options.IncludeLocked, featureCache, diagnostics,
	)
	if err != nil {
		return scoredRecommendation{}, err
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

func oracleBestRecommendationSeed(
	ctx context.Context,
	profile TasteProfile,
	candidate recommendationFeatureSignature,
	workByID map[string]RecommendationWorkFeatures,
	includeLocked bool,
	featureCache *recommendationFeatureCache,
	diagnostics *recommendationRankDiagnostics,
) (string, float64, error) {
	bestID := ""
	best := 0.0
	bestSimilarity := 0.0
	for workID, seedWeight := range profile.SeedWeights {
		if err := ctx.Err(); err != nil {
			return "", 0, err
		}
		seed, found := workByID[workID]
		if !found || seed.Hidden || (!includeLocked && seed.Locked) || seedWeight <= 0 {
			continue
		}
		seedSignature := featureCache.seed(seed, diagnostics)
		if !recommendationSignaturesShareContent(seedSignature, candidate) {
			continue
		}
		// content-v10: seeds are compared by content features alone.
		similarity, err := trackedRecommendationContentSimilarity(ctx, seedSignature, candidate, diagnostics)
		if err != nil {
			return "", 0, err
		}
		weighted := similarity * seedWeight
		if weighted > best || (weighted == best && weighted > 0 && workID < bestID) {
			bestID = workID
			best = weighted
			bestSimilarity = similarity
		}
	}
	if bestID == "" {
		return "", 0, nil
	}
	return bestID, bestSimilarity, nil
}

// The exhaustive ranker's diversity selection and seed connection check,
// which the engine replaced with interned-id equivalents.

// Shared presentation metadata can refine a relevant match, but cannot explain
// why watching one title implies interest in another. Check each seed before
// selecting the best match so a metadata-heavy seed cannot mask a related one.
func recommendationSignaturesShareContent(left, right recommendationFeatureSignature) bool {
	for _, feature := range left.features {
		if !recommendationFeatureIsContent(feature) {
			continue
		}
		if _, shared := right.similarityWeights[feature.Key]; shared {
			return true
		}
	}
	return false
}

func trackedRecommendationContentSimilarity(
	ctx context.Context,
	left recommendationFeatureSignature,
	right recommendationFeatureSignature,
	diagnostics *recommendationRankDiagnostics,
) (float64, error) {
	if _, err := trackedRecommendationSimilarity(ctx, left, right, diagnostics); err != nil {
		return 0, err
	}
	return recommendationSignatureContentSimilarity(left, right), nil
}

func trackedRecommendationSimilarity(
	ctx context.Context,
	left recommendationFeatureSignature,
	right recommendationFeatureSignature,
	diagnostics *recommendationRankDiagnostics,
) (float64, error) {
	if err := ctx.Err(); err != nil {
		return 0, err
	}
	if diagnostics != nil {
		diagnostics.SimilarityComparisons++
		if diagnostics.onSimilarityComparison != nil {
			diagnostics.onSimilarityComparison(diagnostics.SimilarityComparisons)
		}
	}
	if err := ctx.Err(); err != nil {
		return 0, err
	}
	return recommendationSignatureSimilarity(left, right), nil
}

func diversifyRecommendationsContext(
	ctx context.Context,
	candidates []scoredRecommendation,
	options RankRecommendationOptions,
	penalty float64,
	diagnostics *recommendationRankDiagnostics,
) ([]scoredRecommendation, error) {
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	limit := options.Limit
	row := options.RowKind
	counts := make(map[string]int)
	remaining := append([]scoredRecommendation(nil), candidates...)
	maxSimilarities := make([]float64, len(remaining))
	selected := make([]scoredRecommendation, 0, min(limit, len(remaining)))
	for len(remaining) > 0 && len(selected) < limit {
		// Each pair only needs to be compared once. Updating the cached maximum
		// with the newest selection is algebraically identical to rescanning all
		// prior selections for every remaining candidate on every iteration.
		if len(selected) > 0 {
			latest := selected[len(selected)-1]
			for index := range remaining {
				similarity, err := trackedRecommendationSimilarity(
					ctx, remaining[index].signature, latest.signature, diagnostics,
				)
				if err != nil {
					return nil, err
				}
				maxSimilarities[index] = math.Max(maxSimilarities[index], similarity)
			}
		}
		if len(selected) == recommendationFirstScreen {
			row = ""
		}
		bestIndex := 0
		var best recommendationPick
		for index, candidate := range remaining {
			if index&63 == 0 {
				if err := ctx.Err(); err != nil {
					return nil, err
				}
			}
			adjusted := candidate.Score - penalty*maxSimilarities[index]
			pick := recommendationDiversityPick(row, &candidate, counts, adjusted)
			if index == 0 || pick.before(best) {
				bestIndex, best = index, pick
			}
		}
		best.record(row, &remaining[bestIndex], counts)
		selected = append(selected, remaining[bestIndex])
		remaining = append(remaining[:bestIndex], remaining[bestIndex+1:]...)
		maxSimilarities = append(maxSimilarities[:bestIndex], maxSimilarities[bestIndex+1:]...)
	}
	return selected, nil
}
