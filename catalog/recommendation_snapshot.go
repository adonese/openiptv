package main

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"math"
	"sort"
	"strconv"
	"strings"
	"time"
)

const (
	snapshotInteractionLimit      = 5000
	snapshotFeedbackLimit         = 2000
	maximumSnapshotRows           = 8
	maximumSnapshotItemsPerRow    = 100
	maximumSnapshotItems          = 500
	maximumSnapshotCandidateWorks = 5000
	maximumCanonicalAliases       = 16
	maximumCanonicalExternalIDs   = 16
	maximumCanonicalFeatureValues = 64
	stablePersonalizedItemsPerRow = 6
)

const activeRecommendationSnapshotSQL = `
	SELECT s.snapshot_id, s.profile_id, s.revision, s.model_version,
		s.generated_at, s.expires_at
	FROM recommendation_active_snapshots a
	JOIN recommendation_snapshots s
		ON s.profile_id=a.profile_id AND s.snapshot_id=a.snapshot_id
	WHERE a.profile_id=? AND s.status='COMPLETE'
`

const recommendationSnapshotRowsSQL = `
	SELECT row_index, row_id, row_kind, title
	FROM recommendation_snapshot_rows
	WHERE snapshot_id=?
	ORDER BY row_index
`

const recommendationSnapshotItemsSQL = `
	SELECT row_index, rank, item_id, delivery_id, work_id, offer_id, media_id,
		provider_id, score, reason_code, reason_params_json, allowed_actions_json,
		media_type, genres_json, original_language, origin_country, rating,
		popularity, added_at, attributions_json
	FROM recommendation_snapshot_items
	WHERE snapshot_id=?
	ORDER BY row_index, rank
`

var (
	ErrRecommendationSnapshotNotFound = errors.New("recommendation snapshot not found")
	ErrInvalidRecommendationSnapshot  = errors.New("invalid recommendation snapshot")
	ErrCatalogOfferingNotFound        = errors.New("catalog offering not found")
)

type CatalogOfferingIndexInput struct {
	ProviderID  int64
	MediaID     string
	Aliases     []string
	ExternalIDs []ExternalIdentity
	Language    string
	Country     string
	Genres      []string
	Tags        []string
	Cast        []string
	Creators    []string
	Franchise   string
	Collection  string
	Popularity  float64
	Editorial   bool
	ObservedAt  time.Time
}

type CatalogOfferingRecord struct {
	OfferID               string
	WorkID                string
	ProviderID            int64
	MediaID               string
	MatchMethod           CanonicalMatchMethod
	MatchConfidence       float64
	MatchAlgorithmVersion string
}

type RecommendationSnapshotRowSpec struct {
	Kind  RecommendationRowKind
	Title string
	Limit int
}

type RecommendationSnapshotBuildRequest struct {
	ProfileID      string
	ModelVersion   string
	BuildKey       string
	GeneratedAt    time.Time
	ExpiresAt      time.Time
	Rows           []RecommendationSnapshotRowSpec
	ProviderIDs    []int64
	IncludeLocked  bool
	CandidateLimit int
	Weights        RecommendationWeights
	AlgorithmSalt  string
	Reranker       RecommendationSnapshotReranker
	// AllowStaleCatalog lets the build rank an existing catalog index while a
	// newer one builds, instead of waiting for it.
	AllowStaleCatalog bool
}

type MaterializedRecommendationSnapshot struct {
	SnapshotID   string                          `json:"snapshot_id"`
	ProfileID    string                          `json:"profile_id"`
	Revision     int64                           `json:"revision"`
	ModelVersion string                          `json:"model_version"`
	GeneratedAt  time.Time                       `json:"generated_at"`
	ExpiresAt    time.Time                       `json:"expires_at"`
	Stale        bool                            `json:"stale"`
	Rows         []MaterializedRecommendationRow `json:"rows"`
}

type MaterializedRecommendationRow struct {
	RowIndex int                              `json:"row_index"`
	RowID    string                           `json:"row_id"`
	Kind     RecommendationRowKind            `json:"row_kind"`
	Title    string                           `json:"title"`
	Items    []MaterializedRecommendationItem `json:"items"`
}

type MaterializedRecommendationItem struct {
	Rank            int                              `json:"rank"`
	ItemID          string                           `json:"item_id"`
	DeliveryID      string                           `json:"delivery_id"`
	CanonicalWorkID string                           `json:"canonical_work_id"`
	OfferID         string                           `json:"offer_id"`
	MediaID         string                           `json:"media_id"`
	ProviderID      int64                            `json:"provider_id"`
	Score           float64                          `json:"score"`
	ReasonCode      RecommendationReasonCode         `json:"reason_code"`
	ReasonParams    map[string]string                `json:"reason_params"`
	AllowedActions  []string                         `json:"allowed_actions"`
	Discovery       *RecommendationDiscoveryMetadata `json:"discovery,omitempty"`
}

type RecommendationDiscoveryMetadata struct {
	MediaType        string     `json:"media_type"`
	Genres           []string   `json:"genres"`
	OriginalLanguage string     `json:"original_language,omitempty"`
	OriginCountry    string     `json:"origin_country,omitempty"`
	Rating           float64    `json:"rating,omitempty"`
	Popularity       float64    `json:"popularity,omitempty"`
	AddedAt          *time.Time `json:"added_at,omitempty"`
	Attributions     []string   `json:"attributions"`
}

type canonicalProviderMedia struct {
	ProviderID int64
	MediaID    string
	MediaType  string
	Title      string
	Year       int
	RuntimeMS  int64
	Genre      string
	Cast       string
	Director   string
	Rating     float64
	AddedAt    time.Time
}

type persistedWorkFeatures struct {
	RecommendationWorkFeatures
	DisplayTitle string
	RuntimeMS    int64
	// The provider copy these features came from. Its rating is the incoming
	// value; the stored rating is the median across all of the work's copies.
	sourceProviderID int64
	sourceMediaID    string
}

type snapshotOffer struct {
	OfferID    string
	WorkID     string
	MediaID    string
	ProviderID int64
	Health     RecommendationOfferHealth
}

type plannedSnapshotRow struct {
	Spec  RecommendationSnapshotRowSpec
	Items []plannedSnapshotItem
}

type plannedSnapshotItem struct {
	Ranked   RankedRecommendation
	Offer    snapshotOffer
	Features RecommendationWorkFeatures
}

// IndexCatalogOffering creates a durable canonical identity and a separate
// mapping to provider-owned media. It only reads media; enriched features are
// persisted in content_works and never written back into provider columns.
func (s *Store) IndexCatalogOffering(ctx context.Context, input CatalogOfferingIndexInput) (CatalogOfferingRecord, error) {
	if s == nil || s.db == nil {
		return CatalogOfferingRecord{}, fmt.Errorf("index catalog offering: nil store")
	}
	var result CatalogOfferingRecord
	err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		var err error
		result, err = indexCatalogOfferingTx(ctx, tx, input)
		return err
	})
	if err != nil {
		return CatalogOfferingRecord{}, fmt.Errorf("index catalog offering: %w", err)
	}
	s.invalidateRecommendationCatalogIndex()
	return result, nil
}

func indexCatalogOfferingTx(
	ctx context.Context,
	tx *sql.Tx,
	input CatalogOfferingIndexInput,
) (CatalogOfferingRecord, error) {
	if tx == nil {
		return CatalogOfferingRecord{}, errors.New("index catalog offering: nil transaction")
	}
	input.MediaID = strings.TrimSpace(input.MediaID)
	if input.ProviderID <= 0 || input.MediaID == "" || len(input.MediaID) > 256 {
		return CatalogOfferingRecord{}, fmt.Errorf("%w: provider_id and media_id are required", ErrInvalidRecommendationSnapshot)
	}
	if len(input.Aliases) > maximumCanonicalAliases || len(input.ExternalIDs) > maximumCanonicalExternalIDs {
		return CatalogOfferingRecord{}, fmt.Errorf("%w: canonical identity input is too large", ErrInvalidRecommendationSnapshot)
	}
	if err := validateCatalogOfferingIndexInput(input); err != nil {
		return CatalogOfferingRecord{}, err
	}
	if input.ObservedAt.IsZero() {
		input.ObservedAt = time.Now().UTC()
	}
	input.ObservedAt = input.ObservedAt.UTC().Truncate(time.Millisecond)

	var result CatalogOfferingRecord
	err := func() error {
		media, err := loadCanonicalProviderMedia(ctx, tx, input.ProviderID, input.MediaID)
		if err != nil {
			return err
		}
		var existingMethod string
		err = tx.QueryRowContext(ctx, `
			SELECT offer_id, work_id, provider_id, media_id, match_method,
				match_confidence, match_algorithm_version
			FROM catalog_offerings
			WHERE provider_id=? AND media_id=?
		`, input.ProviderID, input.MediaID).Scan(
			&result.OfferID, &result.WorkID, &result.ProviderID, &result.MediaID,
			&existingMethod, &result.MatchConfidence, &result.MatchAlgorithmVersion,
		)
		if err == nil {
			media, input = canonicalizeProviderIdentityInput(media, input)
			result.MatchMethod = CanonicalMatchMethod(existingMethod)
			features := providerMediaFeatures(media, input)
			identity := CanonicalIdentityInput{
				MediaType: media.MediaType, Title: media.Title, Aliases: boundedStrings(input.Aliases, maximumCanonicalAliases),
				Year: media.Year, RuntimeMS: media.RuntimeMS, Language: input.Language,
				ExternalIDs: boundedExternalIdentities(input.ExternalIDs, maximumCanonicalExternalIDs),
			}
			if err := mergePersistedWorkFeatures(ctx, tx, result.WorkID, features, input.ObservedAt); err != nil {
				return err
			}
			return persistCanonicalIdentityFacts(ctx, tx, result.WorkID, identity)
		}
		if !errors.Is(err, sql.ErrNoRows) {
			return err
		}

		media, input = canonicalizeProviderIdentityInput(media, input)

		identity := CanonicalIdentityInput{
			MediaType: media.MediaType, Title: media.Title, Aliases: boundedStrings(input.Aliases, maximumCanonicalAliases),
			Year: media.Year, RuntimeMS: media.RuntimeMS, Language: input.Language,
			ExternalIDs: boundedExternalIdentities(input.ExternalIDs, maximumCanonicalExternalIDs),
		}
		candidates, err := loadCanonicalIdentityCandidates(ctx, tx, identity)
		if err != nil {
			return err
		}
		decision := MatchCanonicalWork(identity, candidates)
		workID := decision.WorkID
		if workID == "" {
			workID = stableUnmatchedWorkID(identity, input.ProviderID, input.MediaID, decision)
		}
		features := providerMediaFeatures(media, input)
		if err := insertOrMergeContentWork(ctx, tx, workID, identity, features, input.ObservedAt); err != nil {
			return err
		}
		if err := persistCanonicalIdentityFacts(ctx, tx, workID, identity); err != nil {
			return err
		}
		offerID := stableIdentifier("offer", strconv.FormatInt(input.ProviderID, 10), input.MediaID)
		method := decision.Method
		if method == "" {
			method = CanonicalMatchUnmatched
		}
		_, err = tx.ExecContext(ctx, `
			INSERT INTO catalog_offerings(
				offer_id, work_id, provider_id, media_id, match_method,
				match_confidence, match_algorithm_version, created_at, updated_at
			) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)
		`, offerID, workID, input.ProviderID, input.MediaID, method,
			decision.Confidence, canonicalMatchAlgorithmVersion, input.ObservedAt.UnixMilli(), input.ObservedAt.UnixMilli())
		if err != nil {
			return err
		}
		result = CatalogOfferingRecord{
			OfferID: offerID, WorkID: workID, ProviderID: input.ProviderID, MediaID: input.MediaID,
			MatchMethod: method, MatchConfidence: decision.Confidence,
			MatchAlgorithmVersion: canonicalMatchAlgorithmVersion,
		}
		return nil
	}()
	if err != nil {
		return CatalogOfferingRecord{}, err
	}
	return result, nil
}

func (s *Store) RecordRecommendationOfferPlayback(ctx context.Context, offerID string, succeeded bool, occurredAt time.Time) error {
	offerID = strings.TrimSpace(offerID)
	if offerID == "" || len(offerID) > 128 || occurredAt.IsZero() {
		return fmt.Errorf("%w: offer_id and occurred_at are required", ErrInvalidRecommendationSnapshot)
	}
	occurredAt = occurredAt.UTC().Truncate(time.Millisecond)
	var result sql.Result
	var err error
	if succeeded {
		result, err = s.db.ExecContext(ctx, `
			UPDATE catalog_offerings
			SET last_playback_success_at=?, consecutive_playback_failures=0, updated_at=?
			WHERE offer_id=?
			  AND ? >= COALESCE(last_playback_success_at, 0)
			  AND ? >= COALESCE(last_playback_failure_at, 0)
		`, occurredAt.UnixMilli(), occurredAt.UnixMilli(), offerID,
			occurredAt.UnixMilli(), occurredAt.UnixMilli())
	} else {
		result, err = s.db.ExecContext(ctx, `
			UPDATE catalog_offerings
			SET last_playback_failure_at=?,
				consecutive_playback_failures=consecutive_playback_failures+1,
				updated_at=?
			WHERE offer_id=?
			  AND ? > COALESCE(last_playback_success_at, 0)
			  AND ? > COALESCE(last_playback_failure_at, 0)
		`, occurredAt.UnixMilli(), occurredAt.UnixMilli(), offerID,
			occurredAt.UnixMilli(), occurredAt.UnixMilli())
	}
	if err != nil {
		return err
	}
	changed, err := result.RowsAffected()
	if err != nil {
		return err
	}
	if changed == 1 {
		return nil
	}
	var exists bool
	if err := s.db.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM catalog_offerings WHERE offer_id=?)`, offerID).Scan(&exists); err != nil {
		return err
	}
	if !exists {
		return ErrCatalogOfferingNotFound
	}
	// Playback outcomes may arrive after an offline retry. An older outcome is a
	// successful no-op so it cannot overwrite newer health evidence.
	return nil
}

func (s *Store) BuildRecommendationSnapshot(ctx context.Context, request RecommendationSnapshotBuildRequest) (MaterializedRecommendationSnapshot, error) {
	return s.buildRecommendationSnapshot(ctx, request, nil)
}

func (s *Store) buildRecommendationSnapshot(
	ctx context.Context,
	request RecommendationSnapshotBuildRequest,
	beforePublish func(*sql.Tx) error,
) (MaterializedRecommendationSnapshot, error) {
	kids, err := viewerProfileIsKids(ctx, s.db, request.ProfileID)
	if err != nil {
		return MaterializedRecommendationSnapshot{}, err
	}
	if kids {
		request.IncludeLocked = false
	}
	request, snapshotID, buildKeyHash, err := normalizeSnapshotBuildRequest(request)
	if err != nil {
		return MaterializedRecommendationSnapshot{}, err
	}
	if _, err := profileByID(ctx, s.db, request.ProfileID); err != nil {
		return MaterializedRecommendationSnapshot{}, err
	}
	if existing, err := s.loadRecommendationSnapshotByID(ctx, snapshotID, request.GeneratedAt); err == nil {
		return existing, nil
	} else if !errors.Is(err, ErrRecommendationSnapshotNotFound) {
		return MaterializedRecommendationSnapshot{}, err
	}
	previousSnapshot, previousErr := loadActiveRecommendationSnapshot(
		ctx, s.db, request.ProfileID, request.GeneratedAt,
	)
	if previousErr != nil && !errors.Is(previousErr, ErrRecommendationSnapshotNotFound) {
		return MaterializedRecommendationSnapshot{}, fmt.Errorf("load previous recommendation snapshot: %w", previousErr)
	}

	behaviors, err := s.loadRecommendationBehaviors(ctx, request.ProfileID)
	if err != nil {
		return MaterializedRecommendationSnapshot{}, fmt.Errorf("load recommendation behavior: %w", err)
	}
	index, changes, err := s.recommendationCatalogIndexFor(ctx, !request.AllowStaleCatalog)
	if err != nil {
		return MaterializedRecommendationSnapshot{}, fmt.Errorf("load recommendation catalog index: %w", err)
	}
	catalog, err := s.recommendationCatalogViewFor(ctx, index, changes, request.GeneratedAt)
	if err != nil {
		return MaterializedRecommendationSnapshot{}, fmt.Errorf("refresh changed recommendation works: %w", err)
	}
	history, err := s.loadRecommendationHistoryWorks(ctx, catalog, behaviors, request.GeneratedAt)
	if err != nil {
		return MaterializedRecommendationSnapshot{}, fmt.Errorf("load recommendation history works: %w", err)
	}
	works := snapshotWorkLookup{catalog: catalog, history: history, request: request}
	if kids {
		// Out-of-policy plays cannot pull a kids profile toward adult genres.
		eligible := behaviors[:0]
		for _, behavior := range behaviors {
			if works.kidsEligible(behavior.WorkID) {
				eligible = append(eligible, behavior)
			}
		}
		behaviors = eligible
	}
	if err := ctx.Err(); err != nil {
		return MaterializedRecommendationSnapshot{}, err
	}
	profile := buildTasteProfile(behaviors, works.featuresOf, request.GeneratedAt, request.Weights)
	works.collapseSeedEditions(profile)
	profile.RecentRecommendations, err = s.loadRecentRecommendationCounts(ctx, request.ProfileID, request.GeneratedAt)
	if err != nil {
		return MaterializedRecommendationSnapshot{}, err
	}
	pool, err := works.pool(ctx, profile, kids)
	if err != nil {
		return MaterializedRecommendationSnapshot{}, err
	}
	sectionPlays, err := s.recommendationPlayedSections(ctx, behaviors)
	if err != nil {
		return MaterializedRecommendationSnapshot{}, fmt.Errorf("load recommendation playback sections: %w", err)
	}
	copies := newRecommendationTitleCopies(catalog, pool, profile.RecentRecommendations, sectionPlays)
	copies.spreadRecentCounts(catalog, profile.RecentRecommendations)
	session := newRecommendationRankSession(catalog, profile, request.GeneratedAt, request.Weights, nil)
	session.seedSource = works.seed
	session.seedSignature = func(work RecommendationWorkFeatures) recommendationFeatureSignature {
		if index, found := catalog.byID[work.WorkID]; found {
			return session.signature(index)
		}
		return buildRecommendationFeatureSignature(work, nil)
	}
	// A work is ranked only while it has an offer that can be played now.
	offers := make(map[string]snapshotOffer)
	session.prepare = func(ctx context.Context, indexes []int32) ([]bool, error) {
		workIDs := make([]string, len(indexes))
		for position, index := range indexes {
			workIDs[position] = catalog.works[index].workID
		}
		loaded, err := s.loadBestSnapshotOffers(
			ctx, request.ProfileID, workIDs, request.ProviderIDs, request.IncludeLocked, request.GeneratedAt,
		)
		if err != nil {
			return nil, err
		}
		admitted := make([]bool, len(indexes))
		for position, workID := range workIDs {
			if offer, found := loaded[workID]; found {
				offers[workID] = offer
				admitted[position] = true
			}
		}
		return admitted, nil
	}
	rows, err := planSnapshotRows(ctx, request, profile, snapshotRowPlanner{
		session: session, pool: pool,
		offer: func(workID string) (snapshotOffer, bool) {
			offer, found := offers[workID]
			return offer, found
		},
	})
	if err != nil {
		return MaterializedRecommendationSnapshot{}, fmt.Errorf("plan recommendation snapshot rows: %w", err)
	}
	workByID, err := s.hydrateSnapshotRows(ctx, rows, profile, history, request.GeneratedAt)
	if err != nil {
		return MaterializedRecommendationSnapshot{}, fmt.Errorf("load recommended work features: %w", err)
	}
	if request.Reranker != nil && len(rows) > 0 {
		reranked, rerankErr := request.Reranker.Rerank(ctx, RecommendationRerankRequest{
			Profile: profile, Weights: request.Weights, Rows: rows, WorkByID: workByID,
		})
		if rerankErr != nil {
			// A remote model is an optional quality layer. The deterministic local
			// ordering remains publishable when it times out or returns invalid IDs.
			log.Printf("recommendation AI rerank unavailable; using deterministic ranking: %v", redactError(rerankErr))
		} else {
			rows = reranked
		}
	}
	// Choose the playback tuple after the reranker has seen the ranked work.
	if err := s.chooseSnapshotCopies(ctx, rows, catalog, copies, sectionPlays, session.admit,
		func(workID string) (snapshotOffer, bool) {
			offer, found := offers[workID]
			return offer, found
		},
	); err != nil {
		return MaterializedRecommendationSnapshot{}, fmt.Errorf("choose recommended copies: %w", err)
	}
	if previousErr == nil && rankingModel(previousSnapshot.ModelVersion) == rankingModel(request.ModelVersion) {
		rows = stabilizePersonalizedRecommendationRows(
			rows, previousSnapshot, request.GeneratedAt, stablePersonalizedItemsPerRow,
		)
	}

	spreadBecauseYouWatchedSeeds(rows, becauseYouWatchedSeedSpread)

	publishErr := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		revision, err := nextRecommendationSnapshotRevision(ctx, tx, request.ProfileID, snapshotID)
		if err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `DELETE FROM recommendation_snapshots WHERE snapshot_id=? AND status='FAILED'`, snapshotID); err != nil {
			return err
		}
		_, err = tx.ExecContext(ctx, `
			INSERT INTO recommendation_snapshots(
				snapshot_id, profile_id, status, revision, model_version, build_key_hash,
				generated_at, expires_at, created_at
			) VALUES(?, ?, 'BUILDING', ?, ?, ?, ?, ?, ?)
		`, snapshotID, request.ProfileID, revision, request.ModelVersion, buildKeyHash,
			request.GeneratedAt.UnixMilli(), request.ExpiresAt.UnixMilli(), request.GeneratedAt.UnixMilli())
		if err != nil {
			return err
		}
		deliveryID := stableIdentifier("delivery", snapshotID)
		for rowIndex, row := range rows {
			rowID := stableIdentifier("row", snapshotID, string(row.Spec.Kind))
			if _, err := tx.ExecContext(ctx, `
				INSERT INTO recommendation_snapshot_rows(snapshot_id, row_index, row_id, row_kind, title)
				VALUES(?, ?, ?, ?, ?)
			`, snapshotID, rowIndex, rowID, row.Spec.Kind, row.Spec.Title); err != nil {
				return err
			}
			for rank, item := range row.Items {
				paramsJSON, err := marshalStringMap(item.Ranked.ReasonParams)
				if err != nil {
					return err
				}
				actionsJSON, err := json.Marshal(recommendationAllowedActions())
				if err != nil {
					return err
				}
				genresJSON, err := json.Marshal(append([]string{}, item.Features.Genres...))
				if err != nil {
					return err
				}
				attributionsJSON, err := json.Marshal(append([]string{}, item.Features.Attributions...))
				if err != nil {
					return err
				}
				var addedAt any
				if !item.Features.AddedAt.IsZero() {
					addedAt = item.Features.AddedAt.UnixMilli()
				}
				originCountry := normalizeDiscoveryOriginCountry(item.Features.Country)
				itemID := stableIdentifier("item", snapshotID, rowID, item.Ranked.WorkID, item.Offer.OfferID)
				_, err = tx.ExecContext(ctx, `
					INSERT INTO recommendation_snapshot_items(
						snapshot_id, row_index, rank, item_id, delivery_id, work_id,
						offer_id, media_id, provider_id, score, reason_code,
						reason_params_json, allowed_actions_json, media_type, genres_json,
						original_language, origin_country, rating, popularity, added_at,
						attributions_json
					) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				`, snapshotID, rowIndex, rank, itemID, deliveryID, item.Ranked.WorkID,
					item.Offer.OfferID, item.Offer.MediaID, item.Offer.ProviderID,
					item.Ranked.Score, item.Ranked.ReasonCode, paramsJSON, string(actionsJSON),
					item.Features.MediaType, string(genresJSON), item.Features.Language,
					originCountry, item.Features.Rating, item.Features.Popularity,
					addedAt, string(attributionsJSON))
				if err != nil {
					return err
				}
			}
		}
		if beforePublish != nil {
			if err := beforePublish(tx); err != nil {
				return err
			}
		}
		completedAt := time.Now().UTC().Truncate(time.Millisecond)
		if completedAt.Before(request.GeneratedAt) {
			completedAt = request.GeneratedAt
		}
		result, err := tx.ExecContext(ctx, `
			UPDATE recommendation_snapshots
			SET status='COMPLETE', completed_at=?, failed_at=NULL, failure_category=''
			WHERE snapshot_id=? AND status='BUILDING'
		`, completedAt.UnixMilli(), snapshotID)
		if err != nil {
			return err
		}
		changed, err := result.RowsAffected()
		if err != nil || changed != 1 {
			if err != nil {
				return err
			}
			return errors.New("snapshot publication lost BUILDING state")
		}
		_, err = tx.ExecContext(ctx, `
			INSERT INTO recommendation_active_snapshots(profile_id, snapshot_id, updated_at)
			VALUES(?, ?, ?)
			ON CONFLICT(profile_id) DO UPDATE SET
				snapshot_id=excluded.snapshot_id,
				updated_at=excluded.updated_at
		`, request.ProfileID, snapshotID, completedAt.UnixMilli())
		return err
	})
	if publishErr != nil {
		if completed, loadErr := s.loadRecommendationSnapshotByID(ctx, snapshotID, request.GeneratedAt); loadErr == nil {
			return completed, nil
		}
		_ = s.recordRecommendationSnapshotFailure(ctx, request, snapshotID, buildKeyHash, "BUILD_FAILED")
		return MaterializedRecommendationSnapshot{}, fmt.Errorf("publish recommendation snapshot: %w", publishErr)
	}
	return s.loadRecommendationSnapshotByID(ctx, snapshotID, request.GeneratedAt)
}

func (s *Store) LoadActiveRecommendationSnapshot(ctx context.Context, profileID string, now time.Time) (MaterializedRecommendationSnapshot, error) {
	return loadActiveRecommendationSnapshot(ctx, s.db, profileID, now)
}

func loadActiveRecommendationSnapshot(
	ctx context.Context,
	queryer sqlQueryer,
	profileID string,
	now time.Time,
) (MaterializedRecommendationSnapshot, error) {
	header, err := loadActiveRecommendationSnapshotHeader(ctx, queryer, profileID, now)
	if err != nil {
		return MaterializedRecommendationSnapshot{}, err
	}
	if err := loadRecommendationSnapshotRows(ctx, queryer, &header); err != nil {
		return MaterializedRecommendationSnapshot{}, err
	}
	return header, nil
}

func loadActiveRecommendationSnapshotHeader(
	ctx context.Context,
	queryer sqlQueryer,
	profileID string,
	now time.Time,
) (MaterializedRecommendationSnapshot, error) {
	profileID = strings.TrimSpace(profileID)
	if profileID == "" {
		profileID = defaultProfileID
	}
	if now.IsZero() {
		now = time.Now().UTC()
	}
	var header MaterializedRecommendationSnapshot
	var generatedAt, expiresAt int64
	err := queryer.QueryRowContext(ctx, activeRecommendationSnapshotSQL, profileID).Scan(
		&header.SnapshotID, &header.ProfileID, &header.Revision, &header.ModelVersion,
		&generatedAt, &expiresAt,
	)
	if errors.Is(err, sql.ErrNoRows) {
		err = queryer.QueryRowContext(ctx, `
			SELECT snapshot_id, profile_id, revision, model_version, generated_at, expires_at
			FROM recommendation_snapshots
			WHERE profile_id=? AND status='COMPLETE'
			ORDER BY completed_at DESC, snapshot_id DESC
			LIMIT 1
		`, profileID).Scan(
			&header.SnapshotID, &header.ProfileID, &header.Revision, &header.ModelVersion,
			&generatedAt, &expiresAt,
		)
	}
	if errors.Is(err, sql.ErrNoRows) {
		return MaterializedRecommendationSnapshot{}, ErrRecommendationSnapshotNotFound
	}
	if err != nil {
		return MaterializedRecommendationSnapshot{}, err
	}
	header.GeneratedAt = time.UnixMilli(generatedAt).UTC()
	header.ExpiresAt = time.UnixMilli(expiresAt).UTC()
	header.Stale = !now.Before(header.ExpiresAt)
	return header, nil
}

func normalizeSnapshotBuildRequest(request RecommendationSnapshotBuildRequest) (RecommendationSnapshotBuildRequest, string, string, error) {
	request.ProfileID = strings.TrimSpace(request.ProfileID)
	if request.ProfileID == "" {
		request.ProfileID = defaultProfileID
	}
	request.ModelVersion = strings.TrimSpace(request.ModelVersion)
	if request.ModelVersion == "" || len(request.ModelVersion) > 128 || !safeSnapshotIdentifier(request.ModelVersion) {
		return request, "", "", fmt.Errorf("%w: model_version is required and must be an opaque identifier", ErrInvalidRecommendationSnapshot)
	}
	if len(request.ProfileID) > 64 || !safeSnapshotIdentifier(request.ProfileID) {
		return request, "", "", fmt.Errorf("%w: invalid profile_id", ErrInvalidRecommendationSnapshot)
	}
	if request.GeneratedAt.IsZero() {
		request.GeneratedAt = time.Now().UTC()
	}
	request.GeneratedAt = request.GeneratedAt.UTC().Truncate(time.Millisecond)
	if request.ExpiresAt.IsZero() {
		request.ExpiresAt = request.GeneratedAt.Add(recommendationSnapshotLifetime)
	}
	request.ExpiresAt = request.ExpiresAt.UTC().Truncate(time.Millisecond)
	if !request.ExpiresAt.After(request.GeneratedAt) || request.ExpiresAt.Sub(request.GeneratedAt) > 7*24*time.Hour {
		return request, "", "", fmt.Errorf("%w: expires_at must be within seven days after generated_at", ErrInvalidRecommendationSnapshot)
	}
	request.BuildKey = strings.TrimSpace(request.BuildKey)
	if request.BuildKey == "" {
		request.BuildKey = request.GeneratedAt.Format(time.RFC3339Nano)
	}
	if len(request.BuildKey) > 512 {
		return request, "", "", fmt.Errorf("%w: build_key is too long", ErrInvalidRecommendationSnapshot)
	}
	if request.CandidateLimit <= 0 {
		request.CandidateLimit = 2000
	}
	if request.CandidateLimit > maximumSnapshotCandidateWorks {
		request.CandidateLimit = maximumSnapshotCandidateWorks
	}
	request.ProviderIDs = normalizedProviderIDs(request.ProviderIDs)
	if len(request.ProviderIDs) > 64 {
		return request, "", "", fmt.Errorf("%w: too many provider filters", ErrInvalidRecommendationSnapshot)
	}
	if len(request.Rows) > maximumSnapshotRows {
		return request, "", "", fmt.Errorf("%w: at most %d rows are allowed", ErrInvalidRecommendationSnapshot, maximumSnapshotRows)
	}
	seenRowKinds := make(map[RecommendationRowKind]struct{}, len(request.Rows))
	for index := range request.Rows {
		if !validRecommendationRowKind(request.Rows[index].Kind) {
			return request, "", "", fmt.Errorf("%w: invalid row kind %q", ErrInvalidRecommendationSnapshot, request.Rows[index].Kind)
		}
		if _, duplicate := seenRowKinds[request.Rows[index].Kind]; duplicate {
			return request, "", "", fmt.Errorf("%w: duplicate row kind %q", ErrInvalidRecommendationSnapshot, request.Rows[index].Kind)
		}
		seenRowKinds[request.Rows[index].Kind] = struct{}{}
		request.Rows[index].Title = strings.TrimSpace(request.Rows[index].Title)
		if request.Rows[index].Title == "" {
			request.Rows[index].Title = defaultRecommendationRowTitle(request.Rows[index].Kind)
		}
		if len(request.Rows[index].Title) > 256 {
			return request, "", "", fmt.Errorf("%w: row title is too long", ErrInvalidRecommendationSnapshot)
		}
		if request.Rows[index].Limit <= 0 {
			request.Rows[index].Limit = 15
		}
		if request.Rows[index].Limit > maximumSnapshotItemsPerRow {
			request.Rows[index].Limit = maximumSnapshotItemsPerRow
		}
	}
	buildHash := sha256.Sum256([]byte(request.BuildKey))
	buildKeyHash := hex.EncodeToString(buildHash[:])
	snapshotID := stableIdentifier("snapshot", request.ProfileID, request.ModelVersion, buildKeyHash)
	if request.AlgorithmSalt == "" {
		request.AlgorithmSalt = snapshotID
	}
	return request, snapshotID, buildKeyHash, nil
}

// planRecommendationSnapshotRows plans rows from an in-memory candidate list
// whose offers are already known.
func planRecommendationSnapshotRows(
	ctx context.Context,
	request RecommendationSnapshotBuildRequest,
	profile TasteProfile,
	candidates []RecommendationWorkFeatures,
	workByID map[string]RecommendationWorkFeatures,
	offers map[string]snapshotOffer,
) ([]plannedSnapshotRow, error) {
	featureCache := newRecommendationFeatureCache()
	compiled, pool, err := compileRecommendationCandidates(ctx, profile, candidates, request.IncludeLocked, featureCache, nil)
	if err != nil {
		return nil, err
	}
	session := newRecommendationRankSession(newRecommendationCatalogView(compiled), profile, request.GeneratedAt, request.Weights, nil)
	session.seedSource = func(workID string) (RecommendationWorkFeatures, bool) {
		work, found := workByID[workID]
		return work, found
	}
	session.seedSignature = func(work RecommendationWorkFeatures) recommendationFeatureSignature {
		return featureCache.seed(work, nil)
	}
	return planSnapshotRows(ctx, request, profile, snapshotRowPlanner{
		session: session, pool: pool,
		offer: func(workID string) (snapshotOffer, bool) {
			offer, found := offers[workID]
			return offer, found
		},
	})
}

type snapshotRowPlanner struct {
	session *recommendationRankSession
	// pool is every catalog work this profile may be recommended.
	pool  []int32
	offer func(workID string) (snapshotOffer, bool)
}

func planSnapshotRows(
	ctx context.Context,
	request RecommendationSnapshotBuildRequest,
	profile TasteProfile,
	planner snapshotRowPlanner,
) ([]plannedSnapshotRow, error) {
	catalog := planner.session.catalog
	specs := request.Rows
	usingDefaultRows := len(specs) == 0
	if len(specs) == 0 {
		specs = defaultRecommendationRowSpecs(profile.Warm())
	}
	used := make(map[int32]struct{})
	usedEditions := make(map[uint64]bool)
	rows := make([]plannedSnapshotRow, 0, len(specs))
	total := 0
	for _, spec := range specs {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		if total >= maximumSnapshotItems {
			break
		}
		// Remove already claimed works before ranking. Otherwise each row
		// ranks the same top works and discovery shelves starve afterwards.
		remaining := make([]int32, 0, len(planner.pool))
		for _, index := range planner.pool {
			if _, found := used[index]; found {
				continue
			}
			if usedEditions[catalog.entry(index).editionKey] {
				continue
			}
			remaining = append(remaining, index)
		}
		ranked, err := rankSnapshotCandidatesByType(ctx, planner.session, remaining, RankRecommendationOptions{
			RowKind: spec.Kind, Limit: 100, IncludeLocked: request.IncludeLocked,
			AlgorithmSalt: request.AlgorithmSalt + "\x00" + string(spec.Kind),
		})
		if err != nil {
			return nil, err
		}
		row := plannedSnapshotRow{Spec: spec, Items: make([]plannedSnapshotItem, 0, spec.Limit)}
		for _, item := range ranked {
			if len(row.Items) >= spec.Limit || total >= maximumSnapshotItems {
				break
			}
			index := catalog.byID[item.WorkID]
			if _, duplicate := used[index]; duplicate {
				continue
			}
			key := catalog.entry(index).editionKey
			if usedEditions[key] {
				continue
			}
			offer, found := planner.offer(item.WorkID)
			if !found {
				continue
			}
			used[index] = struct{}{}
			if key != 0 {
				usedEditions[key] = true
			}
			row.Items = append(row.Items, plannedSnapshotItem{Ranked: item, Offer: offer, Features: catalog.work(index)})
			total++
		}
		if usingDefaultRows && len(row.Items) == 1 {
			removed := catalog.byID[row.Items[0].Ranked.WorkID]
			delete(used, removed)
			delete(usedEditions, catalog.entry(removed).editionKey)
			total--
			continue
		}
		if len(row.Items) > 0 {
			row.Spec.Limit = len(row.Items)
			rows = append(rows, row)
		}
	}
	return rows, nil
}

// Movies and Series filter the same published snapshot. Rank each independently
// so stronger affinity for one type cannot leave the other view without picks.
func rankSnapshotCandidatesByType(
	ctx context.Context,
	session *recommendationRankSession,
	pool []int32,
	options RankRecommendationOptions,
) ([]RankedRecommendation, error) {
	catalog := session.catalog
	groups := make(map[string][]int32)
	for _, index := range pool {
		mediaType := catalog.mediaType(index)
		groups[mediaType] = append(groups[mediaType], index)
	}
	if len(groups) <= 1 {
		return session.rank(ctx, pool, options)
	}
	types := make([]string, 0, len(groups))
	for kind := range groups {
		types = append(types, kind)
	}
	sort.Strings(types)
	rankedByType := make([][]RankedRecommendation, 0, len(types))
	for _, kind := range types {
		ranked, err := session.rank(ctx, groups[kind], options)
		if err != nil {
			return nil, err
		}
		if len(ranked) > 0 {
			rankedByType = append(rankedByType, ranked)
		}
	}
	sort.SliceStable(rankedByType, func(i, j int) bool { return rankedByType[i][0].Score > rankedByType[j][0].Score })
	result := make([]RankedRecommendation, 0, options.Limit)
	for depth := 0; len(result) < options.Limit; depth++ {
		added := false
		for _, ranked := range rankedByType {
			if depth < len(ranked) && len(result) < options.Limit {
				result = append(result, ranked[depth])
				added = true
			}
		}
		if !added {
			break
		}
	}
	return result, nil
}

// recommendationExternalEditionSignature names the title by its TMDB id,
// which every enriched provider copy shares whatever language its title is
// in. Movie and TV ids are separate TMDB namespaces, hence the media type.
func recommendationExternalEditionSignature(work RecommendationWorkFeatures) string {
	mediaType := strings.ToUpper(strings.TrimSpace(work.MediaType))
	tmdbID := strings.TrimSpace(work.TMDBID)
	if !validTMDBID.MatchString(tmdbID) || (mediaType != ContentMovie && mediaType != ContentSeries) {
		return ""
	}
	return "tmdb\x00" + mediaType + "\x00" + tmdbID
}

// recommendationEditionSignature catches provider-decorated duplicates that
// could not be canonically merged because one offer lacked strong identifiers.
// Requiring the same media type and a credible release year keeps remakes and
// movie/series adaptations distinct.
func recommendationEditionSignature(work RecommendationWorkFeatures) string {
	mediaType := strings.ToUpper(strings.TrimSpace(work.MediaType))
	if mediaType != ContentMovie && mediaType != ContentSeries {
		return ""
	}
	presentation := parseProviderIdentityTitle(work.Title)
	if presentation.Prefix == "" {
		// Composite locale prefixes sometimes end in opaque edition markers.
		// Strip those only for duplicate matching, without claiming that they
		// establish an audio language, subtitle, or stream-quality property.
		if separator, width := providerTitleSeparator(work.Title); separator > 0 {
			parts := providerPrefixParts(work.Title[:separator])
			if len(parts) > 1 {
				last := normalizeProviderToken(parts[len(parts)-1])
				if last == "D" || last == "S" {
					prefix := strings.Join(parts[:len(parts)-1], "-")
					parsed := parseProviderIdentityTitle(prefix + " - " + work.Title[separator+width:])
					if parsed.Prefix != "" {
						presentation = parsed
					}
				}
			}
		}
	}
	title := normalizeCanonicalTitle(presentation.CanonicalTitle)
	if title == "" {
		return ""
	}
	year := work.Year
	if (year < 1880 || year > 2200) && presentation.Year != nil {
		year = *presentation.Year
	}
	if year < 1880 || year > 2200 {
		return ""
	}
	return mediaType + "\x00" + title + "\x00" + strconv.Itoa(year)
}

// becauseYouWatchedSeedSpread is how many leading Because You Watched items of
// each media type come from distinct seeds.
const becauseYouWatchedSeedSpread = 12

// spreadBecauseYouWatchedSeeds lets every seed lead with its best title before
// any seed shows a second, over the first items of each media type. A heavily
// weighted seed otherwise filled the front with its own neighbours (16 of 95
// items in production explained by one show). Each type keeps its slots, so
// the row's movie/series interleave and each library tab's order hold.
func spreadBecauseYouWatchedSeeds(rows []plannedSnapshotRow, spread int) {
	for rowIndex := range rows {
		if rows[rowIndex].Spec.Kind != RowBecauseYouWatched {
			continue
		}
		items := rows[rowIndex].Items
		slotsByType := make(map[string][]int)
		for position, item := range items {
			kind := strings.ToUpper(strings.TrimSpace(item.Features.MediaType))
			slotsByType[kind] = append(slotsByType[kind], position)
		}
		reordered := make([]plannedSnapshotItem, len(items))
		for _, slots := range slotsByType {
			head := make([]plannedSnapshotItem, 0, len(slots))
			rest := make([]plannedSnapshotItem, 0, len(slots))
			seeds := make(map[string]struct{}, spread)
			for _, position := range slots {
				item := items[position]
				seed := item.Ranked.ReasonParams["seed_work_id"]
				if _, repeat := seeds[seed]; len(head) < spread && !repeat {
					seeds[seed] = struct{}{}
					head = append(head, item)
					continue
				}
				rest = append(rest, item)
			}
			for index, item := range append(head, rest...) {
				reordered[slots[index]] = item
			}
		}
		rows[rowIndex].Items = reordered
	}
}

// stabilizePersonalizedRecommendationRows keeps a small, recognizable core
// within one UTC day. Every nightly build can refresh all rows, while
// watched, suppressed, or unavailable works naturally
// fall out because they are absent from the newly planned candidates.
func stabilizePersonalizedRecommendationRows(
	rows []plannedSnapshotRow,
	previous MaterializedRecommendationSnapshot,
	generatedAt time.Time,
	limit int,
) []plannedSnapshotRow {
	if limit <= 0 || len(rows) == 0 || previous.SnapshotID == "" ||
		!previous.GeneratedAt.UTC().Truncate(24*time.Hour).Equal(generatedAt.UTC().Truncate(24*time.Hour)) {
		return rows
	}
	previousByKind := make(map[RecommendationRowKind][]string, len(previous.Rows))
	for _, row := range previous.Rows {
		if row.Kind != RowBecauseYouWatched && row.Kind != RowYourGenres {
			continue
		}
		for _, item := range row.Items {
			if item.CanonicalWorkID != "" {
				previousByKind[row.Kind] = append(previousByKind[row.Kind], item.CanonicalWorkID)
			}
		}
	}
	result := clonePlannedSnapshotRows(rows)
	for rowIndex := range result {
		kind := result[rowIndex].Spec.Kind
		if kind != RowBecauseYouWatched && kind != RowYourGenres {
			continue
		}
		byID := make(map[string]plannedSnapshotItem, len(result[rowIndex].Items))
		for _, item := range result[rowIndex].Items {
			byID[item.Ranked.WorkID] = item
		}
		stable := make([]plannedSnapshotItem, 0, min(limit, len(result[rowIndex].Items)))
		used := make(map[string]struct{}, limit)
		for _, workID := range previousByKind[kind] {
			item, found := byID[workID]
			if !found {
				continue
			}
			stable = append(stable, item)
			used[workID] = struct{}{}
			if len(stable) >= limit {
				break
			}
		}
		if len(stable) == 0 {
			continue
		}
		for _, item := range result[rowIndex].Items {
			if _, preserved := used[item.Ranked.WorkID]; !preserved {
				stable = append(stable, item)
			}
		}
		result[rowIndex].Items = stable
	}
	return result
}

func defaultRecommendationRowSpecs(warm bool) []RecommendationSnapshotRowSpec {
	if !warm {
		return []RecommendationSnapshotRowSpec{
			{Kind: RowDiversePopular, Title: defaultRecommendationRowTitle(RowDiversePopular), Limit: maximumSnapshotItemsPerRow},
			{Kind: RowNewForYou, Title: defaultRecommendationRowTitle(RowNewForYou), Limit: maximumSnapshotItemsPerRow},
			{Kind: RowExplore, Title: defaultRecommendationRowTitle(RowExplore), Limit: maximumSnapshotItemsPerRow},
		}
	}
	return []RecommendationSnapshotRowSpec{
		{Kind: RowBecauseYouWatched, Title: defaultRecommendationRowTitle(RowBecauseYouWatched), Limit: maximumSnapshotItemsPerRow},
		{Kind: RowYourGenres, Title: defaultRecommendationRowTitle(RowYourGenres), Limit: maximumSnapshotItemsPerRow},
		{Kind: RowNewForYou, Title: defaultRecommendationRowTitle(RowNewForYou), Limit: maximumSnapshotItemsPerRow},
		{Kind: RowExplore, Title: defaultRecommendationRowTitle(RowExplore), Limit: maximumSnapshotItemsPerRow},
		{Kind: RowDiversePopular, Title: defaultRecommendationRowTitle(RowDiversePopular), Limit: maximumSnapshotItemsPerRow},
	}
}

func defaultRecommendationRowTitle(kind RecommendationRowKind) string {
	switch kind {
	case RowBecauseYouWatched:
		return "Because You Watched"
	case RowYourGenres:
		return "Your Genres"
	case RowNewForYou:
		return "Modern Picks"
	case RowHiddenGems:
		return "Hidden Gems"
	case RowExplore:
		return "Explore Something Different"
	case RowDiversePopular:
		return "Around the World"
	default:
		return "Recommendations"
	}
}

func validRecommendationRowKind(kind RecommendationRowKind) bool {
	switch kind {
	case RowBecauseYouWatched, RowYourGenres, RowNewForYou, RowHiddenGems, RowExplore, RowDiversePopular:
		return true
	default:
		return false
	}
}

// loadSnapshotCandidates samples a bounded candidate set for offline
// evaluation. Snapshot builds rank the whole catalog index instead.
func (s *Store) loadSnapshotCandidates(
	ctx context.Context,
	request RecommendationSnapshotBuildRequest,
	seedWorkIDs []string,
) ([]RecommendationWorkFeatures, map[string]snapshotOffer, error) {
	kids, err := viewerProfileIsKids(ctx, s.db, request.ProfileID)
	if err != nil {
		return nil, nil, err
	}
	if len(seedWorkIDs) > request.CandidateLimit {
		seedWorkIDs = seedWorkIDs[:request.CandidateLimit]
	}
	candidateLimit := request.CandidateLimit - len(seedWorkIDs)
	if candidateLimit < 0 {
		candidateLimit = 0
	}
	providerArguments := make([]any, 0, len(request.ProviderIDs))
	providerClause := ""
	if len(request.ProviderIDs) > 0 {
		placeholders := make([]string, 0, len(request.ProviderIDs))
		for _, providerID := range request.ProviderIDs {
			placeholders = append(placeholders, "?")
			providerArguments = append(providerArguments, providerID)
		}
		providerClause = `
		WHERE EXISTS (
			SELECT 1
			FROM catalog_offerings co
			JOIN media m ON m.id=co.media_id AND m.provider_id=co.provider_id
			JOIN providers p ON p.id=co.provider_id AND m.generation=p.generation
			WHERE co.work_id=w.work_id
				AND co.provider_id IN (` + strings.Join(placeholders, ",") + `)
		)`
	}
	works := make([]RecommendationWorkFeatures, 0, request.CandidateLimit)
	seenWorks := make(map[string]struct{}, request.CandidateLimit)
	queryCandidates := func(filter, order string, filterArguments []any, limit int) ([]RecommendationWorkFeatures, error) {
		if limit <= 0 {
			return nil, nil
		}
		where := providerClause
		if kids {
			if filter != "" {
				filter = "(" + filter + ") AND " + kidsRecommendationCandidateSQL()
			} else {
				filter = kidsRecommendationCandidateSQL()
			}
		}
		if filter != "" {
			if where == "" {
				where = "\n\t\tWHERE (" + filter + ")"
			} else {
				where += "\n\t\t\tAND (" + filter + ")"
			}
		}
		arguments := append([]any(nil), providerArguments...)
		arguments = append(arguments, filterArguments...)
		arguments = append(arguments, limit)
		rows, err := s.db.QueryContext(ctx, `
			SELECT w.work_id, w.display_title, w.media_type, w.genres_json, w.tags_json, w.cast_json, w.directors_json,
				w.creators_json, w.language, w.country, w.identity_year, w.franchise, w.collection_name,
				w.rating, w.popularity, w.added_at, w.editorial
			FROM content_works w
			`+where+`
			ORDER BY `+order+`
			LIMIT ?
		`, arguments...)
		if err != nil {
			return nil, err
		}
		batch := make([]RecommendationWorkFeatures, 0, limit)
		batchSeen := make(map[string]struct{}, limit)
		if err := scanSnapshotWorkRows(rows, &batch, batchSeen); err != nil {
			return nil, err
		}
		return batch, nil
	}
	appendCandidates := func(batch []RecommendationWorkFeatures, limit int) {
		added := 0
		for _, work := range batch {
			if added >= limit || len(works) >= candidateLimit {
				break
			}
			if _, duplicate := seenWorks[work.WorkID]; duplicate {
				continue
			}
			seenWorks[work.WorkID] = struct{}{}
			works = append(works, work)
			added++
		}
	}
	loadCandidates := func(filter, order string, filterArguments []any, limit int) error {
		batch, err := queryCandidates(filter, order, filterArguments, limit)
		if err != nil {
			return err
		}
		appendCandidates(batch, limit)
		return nil
	}
	regionalLimit := min(1000, candidateLimit/4)
	modernLimit := min(500, candidateLimit/10)
	tasteLimit := 0
	if len(seedWorkIDs) > 0 {
		tasteLimit = candidateLimit / 3
	}
	discoveryLimit := candidateLimit / 5
	globalLimit := candidateLimit - modernLimit - regionalLimit - tasteLimit - discoveryLimit
	if globalLimit < 0 {
		globalLimit = 0
	}
	// Provider ratings have no vote counts and often contain thousands of 10s.
	// Reserve candidates for the viewer's genres and a daily catalog sample so
	// those ratings cannot prevent ordinary, relevant titles reaching the ranker.
	rotation := int(request.GeneratedAt.UTC().Unix()/86400)%24 + 6
	rotatingOrder := fmt.Sprintf("substr(w.work_id, %d), w.work_id", rotation)
	if tasteLimit > 0 {
		query, arguments := snapshotMediaIDQuery(`SELECT genres_json FROM content_works WHERE work_id IN (`, seedWorkIDs)
		seedRows, err := s.db.QueryContext(ctx, query, arguments...)
		if err != nil {
			return nil, nil, err
		}
		genres := make(map[string]int)
		for seedRows.Next() {
			var raw string
			if err := seedRows.Scan(&raw); err != nil {
				seedRows.Close()
				return nil, nil, err
			}
			var values []string
			if err := json.Unmarshal([]byte(raw), &values); err != nil {
				seedRows.Close()
				return nil, nil, err
			}
			for _, genre := range expandedRecommendationGenres(values) {
				genres[normalizeRecommendationValue(genre)]++
			}
		}
		if err := seedRows.Err(); err != nil {
			seedRows.Close()
			return nil, nil, err
		}
		seedRows.Close()
		// The genres most of the viewer's titles share, not the first in the
		// alphabet, fill the taste slice.
		orderedGenres := make([]string, 0, len(genres))
		for genre := range genres {
			orderedGenres = append(orderedGenres, genre)
		}
		sort.Slice(orderedGenres, func(i, j int) bool {
			if genres[orderedGenres[i]] != genres[orderedGenres[j]] {
				return genres[orderedGenres[i]] > genres[orderedGenres[j]]
			}
			return orderedGenres[i] < orderedGenres[j]
		})
		clauses := make([]string, 0, len(orderedGenres))
		genreArguments := make([]any, 0, len(orderedGenres))
		for _, genre := range orderedGenres[:min(len(orderedGenres), 12)] {
			if genre == "" {
				continue
			}
			clauses = append(clauses, `LOWER(w.genres_json) LIKE ? ESCAPE '\'`)
			escaped := strings.NewReplacer(`\`, `\\`, `%`, `\%`, `_`, `\_`).Replace(genre)
			genreArguments = append(genreArguments, "%"+escaped+"%")
		}
		if len(clauses) > 0 {
			if err := loadCandidates("("+strings.Join(clauses, " OR ")+") AND w.rating>=5",
				rotatingOrder, genreArguments, tasteLimit); err != nil {
				return nil, nil, err
			}
		}
	}
	// Keep both media types in discovery even when the viewer mostly watches TV.
	for _, mediaType := range []string{ContentMovie, ContentSeries} {
		if err := loadCandidates("w.media_type=? AND w.rating>=5", rotatingOrder,
			[]any{mediaType}, discoveryLimit/2); err != nil {
			return nil, nil, err
		}
	}
	if err := loadCandidates("", "popularity DESC, rating DESC, added_at DESC, work_id", nil, globalLimit); err != nil {
		return nil, nil, err
	}
	if modernLimit > 0 {
		// Overfetch because the highest-ranked modern works may already be in the
		// global slice. The append budget, not the query size, controls the quota.
		modernSourceLimit := min(max(1000, modernLimit*8), maximumSnapshotCandidateWorks)
		modernSource, err := queryCandidates(
			"w.identity_year BETWEEN ? AND ?",
			"identity_year DESC, rating DESC, popularity DESC, added_at DESC, work_id",
			[]any{request.GeneratedAt.Year() - 6, request.GeneratedAt.Year() + 2}, modernSourceLimit,
		)
		if err != nil {
			return nil, nil, err
		}
		appendCandidates(modernSource, modernLimit)
	}
	if regionalLimit > 0 {
		regionalSourceLimit := min(max(2000, regionalLimit*8), maximumSnapshotCandidateWorks*2)
		regionalSource, err := queryCandidates(
			`TRIM(w.country)<>'' OR TRIM(w.language)<>'' OR
				LOWER(w.tags_json) LIKE '%language:%' OR LOWER(w.tags_json) LIKE '%region:%' OR
				w.display_title LIKE '% - %'`,
			"rating DESC, identity_year DESC, popularity DESC, added_at DESC, work_id",
			nil, regionalSourceLimit,
		)
		if err != nil {
			return nil, nil, err
		}
		regionalGroups := make(map[string][]RecommendationWorkFeatures)
		for _, work := range regionalSource {
			if key := recommendationLocaleGroupKey(work); key != "" {
				regionalGroups[key] = append(regionalGroups[key], work)
			}
		}
		regionalKeys := make([]string, 0, len(regionalGroups))
		for key := range regionalGroups {
			regionalKeys = append(regionalKeys, key)
		}
		sort.Strings(regionalKeys)
		selectedRegional := 0
		for depth := 0; selectedRegional < regionalLimit; depth++ {
			advanced := false
			for _, key := range regionalKeys {
				group := regionalGroups[key]
				if depth >= len(group) || selectedRegional >= regionalLimit {
					continue
				}
				advanced = true
				before := len(works)
				appendCandidates(group[depth:depth+1], 1)
				if len(works) > before {
					selectedRegional++
				}
			}
			if !advanced {
				break
			}
		}
	}
	if remaining := candidateLimit - len(works); remaining > 0 {
		// Sparse locale or modern cohorts should not shrink the overall candidate
		// pool. Backfill from the catalog-wide order after the reserved slices.
		fallbackSourceLimit := min(max(candidateLimit, remaining*2), maximumSnapshotCandidateWorks*2)
		fallback, err := queryCandidates(
			"", "popularity DESC, rating DESC, added_at DESC, work_id", nil, fallbackSourceLimit,
		)
		if err != nil {
			return nil, nil, err
		}
		appendCandidates(fallback, remaining)
	}
	const seedBatchSize = 300
	for start := 0; start < len(seedWorkIDs); start += seedBatchSize {
		end := min(start+seedBatchSize, len(seedWorkIDs))
		placeholders := make([]string, 0, end-start)
		seedArguments := make([]any, 0, end-start)
		for _, workID := range seedWorkIDs[start:end] {
			placeholders = append(placeholders, "?")
			seedArguments = append(seedArguments, workID)
		}
		seedRows, err := s.db.QueryContext(ctx, `
			SELECT work_id, display_title, media_type, genres_json, tags_json, cast_json, directors_json,
				creators_json, language, country, identity_year, franchise, collection_name,
				rating, popularity, added_at, editorial
			FROM content_works
			WHERE work_id IN (`+strings.Join(placeholders, ",")+`)
			ORDER BY work_id
		`, seedArguments...)
		if err != nil {
			return nil, nil, err
		}
		if err := scanSnapshotWorkRows(seedRows, &works, seenWorks); err != nil {
			return nil, nil, err
		}
	}
	if err := mergeCachedMovieDetailFeatures(ctx, s.db, works, request.GeneratedAt); err != nil {
		return nil, nil, err
	}
	if err := mergeRecommendationMetadataFeatures(
		ctx, s.db, works, request.GeneratedAt, MetadataResolutionPolicy{},
	); err != nil {
		return nil, nil, err
	}
	if kids {
		eligible := works[:0]
		for _, work := range works {
			if kidsRecommendationEligible(work) {
				eligible = append(eligible, work)
			}
		}
		works = eligible
		request.IncludeLocked = false
	}
	workIDs := make([]string, len(works))
	for index := range works {
		workIDs[index] = works[index].WorkID
	}
	offers, err := s.loadBestSnapshotOffers(ctx, request.ProfileID, workIDs, request.ProviderIDs, request.IncludeLocked, request.GeneratedAt)
	if err != nil {
		return nil, nil, err
	}
	eligibleWorks := works[:0]
	for _, work := range works {
		offer, found := offers[work.WorkID]
		if !found {
			if containsSortedString(seedWorkIDs, work.WorkID) {
				work.Active = true
				work.Hidden = true
				work.Locked = true
				eligibleWorks = append(eligibleWorks, work)
			}
			continue
		}
		work.Active = true
		work.Hidden = offer.Health.Hidden
		work.Locked = offer.Health.Locked
		eligibleWorks = append(eligibleWorks, work)
	}
	return eligibleWorks, offers, nil
}

func containsSortedString(values []string, target string) bool {
	index := sort.SearchStrings(values, target)
	return index < len(values) && values[index] == target
}

func scanSnapshotWorkRows(rows *sql.Rows, works *[]RecommendationWorkFeatures, seen map[string]struct{}) error {
	defer rows.Close()
	for rows.Next() {
		var work RecommendationWorkFeatures
		var genresJSON, tagsJSON, castJSON, directorsJSON, creatorsJSON string
		var addedAt sql.NullInt64
		var editorial int
		if err := rows.Scan(
			&work.WorkID, &work.Title, &work.MediaType, &genresJSON, &tagsJSON, &castJSON, &directorsJSON,
			&creatorsJSON, &work.Language, &work.Country, &work.Year, &work.Franchise,
			&work.Collection, &work.Rating, &work.Popularity, &addedAt, &editorial,
		); err != nil {
			return err
		}
		if _, duplicate := seen[work.WorkID]; duplicate {
			continue
		}
		if err := unmarshalFeatureLists(&work, genresJSON, tagsJSON, castJSON, directorsJSON, creatorsJSON); err != nil {
			return fmt.Errorf("decode features for work %s: %w", work.WorkID, err)
		}
		// Provider territory hints can inform ranking, but must not become the
		// production-country claim published in Discovery.OriginCountry.
		work.Language, _ = inferredRecommendationLocales(work)
		work.Country = normalizeDiscoveryOriginCountry(work.Country)
		if addedAt.Valid {
			work.AddedAt = time.UnixMilli(addedAt.Int64).UTC()
		}
		work.Editorial = editorial != 0
		seen[work.WorkID] = struct{}{}
		*works = append(*works, work)
	}
	return rows.Err()
}

func (s *Store) loadBestSnapshotOffers(
	ctx context.Context,
	profileID string,
	workIDs []string,
	providerIDs []int64,
	includeLocked bool,
	now time.Time,
) (map[string]snapshotOffer, error) {
	scopedHealth, err := profileHasPersonalOfferHealth(ctx, s.db, profileID)
	if err != nil {
		return nil, err
	}
	best := make(map[string]snapshotOffer)
	const batchSize = 300
	for start := 0; start < len(workIDs); start += batchSize {
		end := min(start+batchSize, len(workIDs))
		arguments := make([]any, 0, end-start+len(providerIDs))
		workPlaceholders := make([]string, 0, end-start)
		for _, workID := range workIDs[start:end] {
			workPlaceholders = append(workPlaceholders, "?")
			arguments = append(arguments, workID)
		}
		providerClause := ""
		if len(providerIDs) > 0 {
			providerPlaceholders := make([]string, 0, len(providerIDs))
			for _, providerID := range providerIDs {
				providerPlaceholders = append(providerPlaceholders, "?")
				arguments = append(arguments, providerID)
			}
			providerClause = " AND co.provider_id IN (" + strings.Join(providerPlaceholders, ",") + ")"
		}
		healthColumns := "co.last_playback_success_at, co.last_playback_failure_at, co.consecutive_playback_failures"
		healthJoin := ""
		if scopedHealth {
			healthColumns = "ph.last_success_at, ph.last_failure_at, COALESCE(ph.consecutive_failures, 0)"
			healthJoin = " LEFT JOIN profile_offer_health ph ON ph.offer_id=co.offer_id AND ph.profile_id=? "
			arguments = append([]any{profileID}, arguments...)
		}
		query := `
			SELECT co.offer_id, co.work_id, co.media_id, co.provider_id,
				m.hidden, m.locked, COALESCE(c.hidden, 0), COALESCE(c.locked, 0),
				COALESCE(sc.status, 'unknown'), sc.checked_at,
				COALESCE(sc.consecutive_failures, 0),
				` + healthColumns + `
			FROM catalog_offerings co
			JOIN recommendation_catalog_index_state index_state
				ON index_state.provider_id=co.provider_id
				AND index_state.media_id=co.media_id
				AND index_state.state='INDEXED'
				AND index_state.work_id=co.work_id
				AND index_state.offer_id=co.offer_id
			JOIN media m ON m.id=co.media_id AND m.provider_id=co.provider_id
			JOIN providers p ON p.id=co.provider_id AND m.generation=p.generation
			LEFT JOIN categories c
				ON c.provider_id=m.provider_id AND c.type=m.type
				AND c.remote_id=m.category_remote_id AND c.generation=p.generation
			LEFT JOIN stream_checks sc ON sc.media_id=m.id
			` + healthJoin + `
			WHERE co.work_id IN (` + strings.Join(workPlaceholders, ",") + `)` + providerClause + `
			ORDER BY co.work_id, co.provider_id, co.media_id
		`
		rows, err := s.db.QueryContext(ctx, query, arguments...)
		if err != nil {
			return nil, err
		}
		for rows.Next() {
			var offer snapshotOffer
			var mediaHidden, mediaLocked, categoryHidden, categoryLocked int
			var checkedAt, successAt, failureAt sql.NullInt64
			if err := rows.Scan(
				&offer.OfferID, &offer.WorkID, &offer.MediaID, &offer.ProviderID,
				&mediaHidden, &mediaLocked, &categoryHidden, &categoryLocked,
				&offer.Health.ProbeStatus, &checkedAt, &offer.Health.ConsecutiveProbeFailures,
				&successAt, &failureAt, &offer.Health.ConsecutivePlaybackFailures,
			); err != nil {
				rows.Close()
				return nil, err
			}
			offer.Health.Active = true
			offer.Health.Hidden = mediaHidden != 0 || categoryHidden != 0
			offer.Health.Locked = mediaLocked != 0 || categoryLocked != 0
			if checkedAt.Valid {
				offer.Health.ProbeCheckedAt = time.UnixMilli(checkedAt.Int64).UTC()
			}
			if successAt.Valid {
				offer.Health.LastPlaybackSuccessAt = time.UnixMilli(successAt.Int64).UTC()
			}
			if failureAt.Valid {
				offer.Health.LastPlaybackFailureAt = time.UnixMilli(failureAt.Int64).UTC()
			}
			if !RecommendationOfferEligible(offer.Health, includeLocked, now) {
				continue
			}
			prior, found := best[offer.WorkID]
			if !found || betterSnapshotOffer(offer, prior, now) {
				best[offer.WorkID] = offer
			}
		}
		if err := rows.Close(); err != nil {
			return nil, err
		}
	}
	return best, nil
}

func betterSnapshotOffer(left, right snapshotOffer, now time.Time) bool {
	leftScore := snapshotOfferHealthScore(left.Health, now)
	rightScore := snapshotOfferHealthScore(right.Health, now)
	if leftScore != rightScore {
		return leftScore > rightScore
	}
	if left.ProviderID != right.ProviderID {
		return left.ProviderID < right.ProviderID
	}
	return left.MediaID < right.MediaID
}

func snapshotOfferHealthScore(health RecommendationOfferHealth, now time.Time) int {
	score := 0
	if !health.Locked {
		score += 1000
	}
	if !health.LastPlaybackSuccessAt.IsZero() && now.Sub(health.LastPlaybackSuccessAt) <= 30*24*time.Hour {
		score += 500
	}
	if strings.EqualFold(health.ProbeStatus, "ok") && !health.ProbeCheckedAt.IsZero() && now.Sub(health.ProbeCheckedAt) <= 24*time.Hour {
		score += 200
	}
	score -= min(health.ConsecutivePlaybackFailures, 20) * 20
	score -= min(health.ConsecutiveProbeFailures, 20) * 5
	return score
}

func (s *Store) loadRecentRecommendationCounts(ctx context.Context, profileID string, now time.Time) (map[string]int, error) {
	day := now.UTC().Truncate(24 * time.Hour)
	rows, err := s.db.QueryContext(ctx, `
		SELECT i.work_id, COUNT(DISTINCT s.generated_at / 86400000)
		FROM recommendation_snapshots s
		JOIN recommendation_snapshot_items i ON i.snapshot_id=s.snapshot_id
		WHERE s.profile_id=? AND s.status='COMPLETE' AND s.generated_at>=? AND s.generated_at<?
			AND i.rank<12
		GROUP BY i.work_id
	`, profileID, day.Add(-7*24*time.Hour).UnixMilli(), day.UnixMilli())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	counts := make(map[string]int)
	for rows.Next() {
		var workID string
		var count int
		if err := rows.Scan(&workID, &count); err != nil {
			return nil, err
		}
		counts[workID] = count
	}
	return counts, rows.Err()
}

func (s *Store) loadRecommendationBehaviors(ctx context.Context, profileID string) ([]RecommendationBehavior, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT ie.event_id,
			COALESCE(NULLIF(ie.canonical_work_id, ''), oo.work_id, om.work_id, os.work_id, ''),
			ie.event_type, ie.event_at, ie.position_ms, ie.duration_ms, ie.engaged_ms,
			ie.installation_id, ie.session_id, COALESCE(NULLIF(ie.media_id, ''), ie.offer_id)
		FROM (
			SELECT *
			FROM interaction_events
			WHERE profile_id=? AND event_type NOT IN (
				'favorite', 'more_like_this', 'not_interested', 'undo_feedback', 'already_watched',
				'loved_it', 'liked_it', 'not_my_thing', 'clear_rating',
				'recommendation_exposure', 'playback_start', 'playback_failure'
			)
			ORDER BY event_at DESC, event_id DESC
			LIMIT ?
		) ie
		LEFT JOIN catalog_offerings oo ON oo.offer_id=ie.offer_id
		LEFT JOIN catalog_offerings om ON om.media_id=ie.media_id
		LEFT JOIN episodes episode ON episode.id=ie.media_id
		LEFT JOIN catalog_offerings os ON os.media_id=episode.series_id
		ORDER BY ie.event_at, ie.event_id
	`, profileID, snapshotInteractionLimit)
	if err != nil {
		return nil, err
	}
	behaviors := make([]RecommendationBehavior, 0)
	for rows.Next() {
		var behavior RecommendationBehavior
		var eventType string
		var occurredAt int64
		var positionMS, durationMS, engagedMS sql.NullInt64
		if err := rows.Scan(&behavior.EventID, &behavior.WorkID, &eventType, &occurredAt, &positionMS, &durationMS,
			&engagedMS, &behavior.InstallationID, &behavior.SessionID, &behavior.PlaybackTarget); err != nil {
			rows.Close()
			return nil, err
		}
		behavior.EventType = RecommendationEventType(eventType)
		behavior.OccurredAt = time.UnixMilli(occurredAt).UTC()
		if positionMS.Valid {
			behavior.PositionMS = positionMS.Int64
		}
		if durationMS.Valid {
			behavior.DurationMS = durationMS.Int64
		}
		if engagedMS.Valid {
			value := engagedMS.Int64
			behavior.EngagedMS = &value
		}
		behavior.PlaybackFailed = behavior.EventType == PlaybackFailure
		if behavior.WorkID != "" {
			behaviors = append(behaviors, behavior)
		}
	}
	if err := rows.Close(); err != nil {
		return nil, err
	}
	behaviors = collapseRecommendationBehaviors(behaviors)
	// Deduplicate historical checkpoints only against signals in this bounded
	// window. An all-time anti-join would erase history once its rich telemetry
	// falls outside the 5,000-event sample.
	richWorks, richTargets := make(map[string]bool), make(map[string]bool)
	for _, behavior := range behaviors {
		if behavior.EventType == QualifiedPlay || behavior.EventType == ProgressEvent || behavior.EventType == CompletionEvent {
			richWorks[behavior.WorkID] = true
			if behavior.PlaybackTarget != "" {
				richTargets[behavior.PlaybackTarget] = true
			}
		}
	}
	historyCovered := func(mediaID, mediaType, workID string) bool {
		if mediaType == MediaTypeEpisode {
			return richTargets[mediaID]
		}
		return richWorks[workID]
	}
	// Shared progress copies one viewing to every provider edition of the same
	// episode or movie under the same event ID (4,707 rows for 498 viewings in
	// production). Count each viewing once, so a title's weight does not grow
	// with how many editions the provider carries.
	seenProgressEvents := make(map[string]bool)
	firstProgressEvent := func(eventID string) bool {
		if seenProgressEvents[eventID] {
			return false
		}
		seenProgressEvents[eventID] = true
		return true
	}
	// Playback progress is an ordinary recommendation signal. Resolve ownership
	// before choosing a source: the one-time migration intentionally maps its
	// account owner to storage profile "default", so profileID alone cannot
	// distinguish post-cutover account progress from legacy household progress.
	var accountSubject, accountProfileID string
	accountMappingErr := s.db.QueryRowContext(ctx, `
		SELECT subject_id,profile_id FROM account_profiles WHERE storage_profile_id=?
	`, profileID).Scan(&accountSubject, &accountProfileID)
	accountMapped := accountMappingErr == nil
	if accountMappingErr != nil && !errors.Is(accountMappingErr, sql.ErrNoRows) {
		return nil, accountMappingErr
	}
	// Rich telemetry replaces the matching playable checkpoint. A new episode
	// must not erase the older history of every sibling episode in its series.
	if !accountMapped && profileID == defaultProfileID {
		progressRows, err := s.db.QueryContext(ctx, `
			SELECT 'legacy-progress:' || pp.event_id, co.work_id,
				CASE WHEN pp.completed=1 THEN 'completion' ELSE 'progress' END,
				pp.played_at, pp.position_ms, pp.duration_ms, pp.media_id, pp.media_type
			FROM playback_progress pp
			JOIN catalog_offerings co
				ON co.media_id=CASE
					WHEN pp.media_type='EPISODE' AND pp.parent_series_id<>'' THEN pp.parent_series_id
					ELSE pp.media_id
				END
			WHERE pp.removed=0 AND (pp.completed=1 OR pp.position_ms>=30000)
			ORDER BY pp.played_at, pp.event_id
		`)
		if err != nil {
			return nil, err
		}
		for progressRows.Next() {
			var behavior RecommendationBehavior
			var eventType, mediaID, mediaType string
			var occurredAt int64
			if err := progressRows.Scan(
				&behavior.EventID, &behavior.WorkID, &eventType, &occurredAt,
				&behavior.PositionMS, &behavior.DurationMS, &mediaID, &mediaType,
			); err != nil {
				progressRows.Close()
				return nil, err
			}
			if historyCovered(mediaID, mediaType, behavior.WorkID) || !firstProgressEvent(behavior.EventID) {
				continue
			}
			behavior.EventType = RecommendationEventType(eventType)
			behavior.OccurredAt = time.UnixMilli(occurredAt).UTC()
			behaviors = append(behaviors, behavior)
		}
		if err := progressRows.Close(); err != nil {
			return nil, err
		}
	} else if accountMapped {
		progressRows, err := s.db.QueryContext(ctx, `
			SELECT 'account-progress:' || pp.event_id, co.work_id,
				CASE WHEN pp.completed=1 THEN 'completion' ELSE 'progress' END,
				pp.played_at, pp.position_ms, pp.duration_ms, pp.media_id, pp.media_type
			FROM account_playback_progress pp
			JOIN catalog_offerings co
				ON co.media_id=CASE
					WHEN pp.media_type='EPISODE' AND pp.parent_series_id<>'' THEN pp.parent_series_id
					ELSE pp.media_id
				END
			WHERE pp.subject_id=? AND pp.profile_id=?
				AND pp.removed=0 AND (pp.completed=1 OR pp.position_ms>=30000)
			ORDER BY pp.played_at, pp.event_id
		`, accountSubject, accountProfileID)
		if err != nil {
			return nil, err
		}
		for progressRows.Next() {
			var behavior RecommendationBehavior
			var eventType, mediaID, mediaType string
			var occurredAt int64
			if err := progressRows.Scan(
				&behavior.EventID, &behavior.WorkID, &eventType, &occurredAt,
				&behavior.PositionMS, &behavior.DurationMS, &mediaID, &mediaType,
			); err != nil {
				progressRows.Close()
				return nil, err
			}
			if historyCovered(mediaID, mediaType, behavior.WorkID) || !firstProgressEvent(behavior.EventID) {
				continue
			}
			behavior.EventType = RecommendationEventType(eventType)
			behavior.OccurredAt = time.UnixMilli(occurredAt).UTC()
			behaviors = append(behaviors, behavior)
		}
		if err := progressRows.Close(); err != nil {
			return nil, err
		}
	}
	feedback, err := loadEffectiveRecommendationFeedback(ctx, s.db, profileID, snapshotFeedbackLimit)
	if err != nil {
		return nil, err
	}
	for _, item := range feedback {
		if item.WorkID != "" {
			behaviors = append(behaviors, item.RecommendationBehavior)
		}
	}
	return behaviors, nil
}

func recommendationEventForFeedback(value string) RecommendationEventType {
	switch value {
	case "FAVORITE":
		return FavoriteEvent
	case "MORE_LIKE_THIS":
		return MoreLikeThisEvent
	case "NOT_INTERESTED":
		return NotInterestedEvent
	case "ALREADY_WATCHED":
		return AlreadyWatchedEvent
	default:
		return ""
	}
}

func (s *Store) loadRecommendationSnapshotByID(ctx context.Context, snapshotID string, now time.Time) (MaterializedRecommendationSnapshot, error) {
	return loadRecommendationSnapshotByID(ctx, s.db, snapshotID, now)
}

func loadRecommendationSnapshotByID(
	ctx context.Context,
	queryer sqlQueryer,
	snapshotID string,
	now time.Time,
) (MaterializedRecommendationSnapshot, error) {
	var snapshot MaterializedRecommendationSnapshot
	var generatedAt, expiresAt int64
	err := queryer.QueryRowContext(ctx, `
		SELECT snapshot_id, profile_id, revision, model_version, generated_at, expires_at
		FROM recommendation_snapshots
		WHERE snapshot_id=? AND status='COMPLETE'
	`, snapshotID).Scan(
		&snapshot.SnapshotID, &snapshot.ProfileID, &snapshot.Revision, &snapshot.ModelVersion,
		&generatedAt, &expiresAt,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return MaterializedRecommendationSnapshot{}, ErrRecommendationSnapshotNotFound
	}
	if err != nil {
		return MaterializedRecommendationSnapshot{}, err
	}
	snapshot.GeneratedAt = time.UnixMilli(generatedAt).UTC()
	snapshot.ExpiresAt = time.UnixMilli(expiresAt).UTC()
	snapshot.Stale = !now.Before(snapshot.ExpiresAt)
	if err := loadRecommendationSnapshotRows(ctx, queryer, &snapshot); err != nil {
		return MaterializedRecommendationSnapshot{}, err
	}
	return snapshot, nil
}

func loadRecommendationSnapshotRows(
	ctx context.Context,
	queryer sqlQueryer,
	snapshot *MaterializedRecommendationSnapshot,
) error {
	rows, err := queryer.QueryContext(ctx, recommendationSnapshotRowsSQL, snapshot.SnapshotID)
	if err != nil {
		return err
	}
	for rows.Next() {
		var row MaterializedRecommendationRow
		if err := rows.Scan(&row.RowIndex, &row.RowID, &row.Kind, &row.Title); err != nil {
			rows.Close()
			return err
		}
		row.Items = make([]MaterializedRecommendationItem, 0)
		snapshot.Rows = append(snapshot.Rows, row)
	}
	if err := rows.Close(); err != nil {
		return err
	}
	items, err := queryer.QueryContext(ctx, recommendationSnapshotItemsSQL, snapshot.SnapshotID)
	if err != nil {
		return err
	}
	defer items.Close()
	rowByIndex := make(map[int]int, len(snapshot.Rows))
	for index := range snapshot.Rows {
		rowByIndex[snapshot.Rows[index].RowIndex] = index
	}
	for items.Next() {
		var item MaterializedRecommendationItem
		var rowIndex int
		var reasonParamsJSON, allowedActionsJSON string
		var mediaType, genresJSON, originalLanguage, originCountry, attributionsJSON string
		var rating, popularity float64
		var addedAt sql.NullInt64
		if err := items.Scan(
			&rowIndex, &item.Rank, &item.ItemID, &item.DeliveryID, &item.CanonicalWorkID,
			&item.OfferID, &item.MediaID, &item.ProviderID, &item.Score, &item.ReasonCode,
			&reasonParamsJSON, &allowedActionsJSON, &mediaType, &genresJSON,
			&originalLanguage, &originCountry, &rating, &popularity, &addedAt,
			&attributionsJSON,
		); err != nil {
			return err
		}
		if err := json.Unmarshal([]byte(reasonParamsJSON), &item.ReasonParams); err != nil {
			return err
		}
		if err := json.Unmarshal([]byte(allowedActionsJSON), &item.AllowedActions); err != nil {
			return err
		}
		if mediaType != "" {
			discovery := RecommendationDiscoveryMetadata{
				MediaType: mediaType, OriginalLanguage: originalLanguage,
				OriginCountry: originCountry, Rating: rating, Popularity: popularity,
			}
			if err := json.Unmarshal([]byte(genresJSON), &discovery.Genres); err != nil {
				return err
			}
			if err := json.Unmarshal([]byte(attributionsJSON), &discovery.Attributions); err != nil {
				return err
			}
			if addedAt.Valid {
				value := time.UnixMilli(addedAt.Int64).UTC()
				discovery.AddedAt = &value
			}
			item.Discovery = &discovery
		}
		rowPosition, found := rowByIndex[rowIndex]
		if !found {
			return fmt.Errorf("snapshot item references missing row %d", rowIndex)
		}
		snapshot.Rows[rowPosition].Items = append(snapshot.Rows[rowPosition].Items, item)
	}
	return items.Err()
}

func (s *Store) recordRecommendationSnapshotFailure(
	ctx context.Context,
	request RecommendationSnapshotBuildRequest,
	snapshotID string,
	buildKeyHash string,
	category string,
) error {
	return withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		revision, err := nextRecommendationSnapshotRevision(ctx, tx, request.ProfileID, snapshotID)
		if err != nil {
			return err
		}
		now := time.Now().UTC().Truncate(time.Millisecond)
		_, err = tx.ExecContext(ctx, `
			INSERT INTO recommendation_snapshots(
				snapshot_id, profile_id, status, revision, model_version, build_key_hash,
				generated_at, expires_at, failed_at, failure_category, created_at
			) VALUES(?, ?, 'FAILED', ?, ?, ?, ?, ?, ?, ?, ?)
			ON CONFLICT(snapshot_id) DO UPDATE SET
				status=CASE WHEN recommendation_snapshots.status='COMPLETE' THEN 'COMPLETE' ELSE 'FAILED' END,
				failed_at=CASE WHEN recommendation_snapshots.status='COMPLETE' THEN recommendation_snapshots.failed_at ELSE excluded.failed_at END,
				failure_category=CASE WHEN recommendation_snapshots.status='COMPLETE' THEN recommendation_snapshots.failure_category ELSE excluded.failure_category END
		`, snapshotID, request.ProfileID, revision, request.ModelVersion, buildKeyHash,
			request.GeneratedAt.UnixMilli(), request.ExpiresAt.UnixMilli(), now.UnixMilli(), category,
			request.GeneratedAt.UnixMilli())
		return err
	})
}

func nextRecommendationSnapshotRevision(ctx context.Context, tx *sql.Tx, profileID, snapshotID string) (int64, error) {
	var revision int64
	err := tx.QueryRowContext(ctx, `SELECT revision FROM recommendation_snapshots WHERE snapshot_id=?`, snapshotID).Scan(&revision)
	if err == nil {
		return revision, nil
	}
	if !errors.Is(err, sql.ErrNoRows) {
		return 0, err
	}
	err = tx.QueryRowContext(ctx, `
		SELECT COALESCE(MAX(revision), 0) + 1
		FROM recommendation_snapshots
		WHERE profile_id=?
	`, profileID).Scan(&revision)
	return revision, err
}

func loadCanonicalProviderMedia(ctx context.Context, tx *sql.Tx, providerID int64, mediaID string) (canonicalProviderMedia, error) {
	var media canonicalProviderMedia
	var year, durationMS, addedAt sql.NullInt64
	var ratingFloat sql.NullFloat64
	err := tx.QueryRowContext(ctx, `
		SELECT provider_id, id, type, name, year, duration_ms, genre, cast_names,
			director, rating, added_at
		FROM media
		WHERE provider_id=? AND id=?
	`, providerID, mediaID).Scan(
		&media.ProviderID, &media.MediaID, &media.MediaType, &media.Title, &year,
		&durationMS, &media.Genre, &media.Cast, &media.Director, &ratingFloat, &addedAt,
	)
	if errors.Is(err, sql.ErrNoRows) {
		return canonicalProviderMedia{}, ErrCatalogOfferingNotFound
	}
	if err != nil {
		return canonicalProviderMedia{}, err
	}
	media.MediaType = strings.ToUpper(strings.TrimSpace(media.MediaType))
	if media.MediaType != ContentMovie && media.MediaType != ContentSeries {
		return canonicalProviderMedia{}, fmt.Errorf("%w: only movie and series offerings are supported", ErrInvalidRecommendationSnapshot)
	}
	if normalizeCanonicalTitle(media.Title) == "" {
		return canonicalProviderMedia{}, fmt.Errorf("%w: media title is empty", ErrInvalidRecommendationSnapshot)
	}
	if len(strings.TrimSpace(media.Title)) > 512 || len(normalizeCanonicalTitle(media.Title)) > 512 {
		return canonicalProviderMedia{}, fmt.Errorf("%w: media title is too long", ErrInvalidRecommendationSnapshot)
	}
	if year.Valid && year.Int64 >= 0 && year.Int64 <= 2200 {
		media.Year = int(year.Int64)
	}
	if durationMS.Valid && durationMS.Int64 > 0 {
		media.RuntimeMS = durationMS.Int64
	}
	if ratingFloat.Valid {
		media.Rating = math.Max(0, math.Min(10, ratingFloat.Float64))
	}
	if addedAt.Valid {
		media.AddedAt = time.UnixMilli(addedAt.Int64).UTC()
	}
	return media, nil
}

func loadCanonicalIdentityCandidates(ctx context.Context, tx *sql.Tx, identity CanonicalIdentityInput) ([]CanonicalWorkIdentity, error) {
	ids := make(map[string]struct{})
	addRows := func(rows *sql.Rows) error {
		defer rows.Close()
		for rows.Next() {
			var workID string
			if err := rows.Scan(&workID); err != nil {
				return err
			}
			if len(ids) < 32 {
				ids[workID] = struct{}{}
			}
		}
		return rows.Err()
	}
	for _, external := range normalizedExternalIdentities(boundedExternalIdentities(identity.ExternalIDs, maximumCanonicalExternalIDs)) {
		source := external.Source
		externalID := external.ID
		if source == "" || externalID == "" {
			continue
		}
		rows, err := tx.QueryContext(ctx, `
			SELECT work_id FROM content_work_external_identities
			WHERE source=? AND external_id=? ORDER BY work_id LIMIT 3
		`, source, externalID)
		if err != nil {
			return nil, err
		}
		if err := addRows(rows); err != nil {
			return nil, err
		}
	}
	if identity.Year > 0 {
		rows, err := tx.QueryContext(ctx, `
			SELECT work_id
			FROM content_works
			WHERE media_type=? AND normalized_title=? AND identity_year=? AND identity_year>0
			ORDER BY work_id LIMIT 3
		`, strings.ToUpper(strings.TrimSpace(identity.MediaType)), normalizeCanonicalTitle(identity.Title), identity.Year)
		if err != nil {
			return nil, err
		}
		if err := addRows(rows); err != nil {
			return nil, err
		}
		primaryTitle := normalizeCanonicalTitle(identity.Title)
		seenLookups := make(map[string]struct{}, len(identity.Aliases)+1)
		aliasLookups := append([]string{identity.Title}, identity.Aliases...)
		for _, raw := range boundedStrings(aliasLookups, maximumCanonicalAliases+1) {
			normalized := normalizeCanonicalTitle(raw)
			if normalized == "" {
				continue
			}
			if _, duplicate := seenLookups[normalized]; duplicate {
				continue
			}
			seenLookups[normalized] = struct{}{}
			if normalized != primaryTitle {
				rows, err := tx.QueryContext(ctx, `
					SELECT work_id
					FROM content_works
					WHERE normalized_title=? AND media_type=? AND identity_year=? AND identity_year>0
					ORDER BY work_id LIMIT 3
				`, normalized, strings.ToUpper(strings.TrimSpace(identity.MediaType)), identity.Year)
				if err != nil {
					return nil, err
				}
				if err := addRows(rows); err != nil {
					return nil, err
				}
			}
			rows, err := tx.QueryContext(ctx, `
				SELECT a.work_id
				FROM content_work_aliases a
				JOIN content_works w ON w.work_id=a.work_id
				WHERE a.normalized_alias=? AND w.media_type=? AND w.identity_year=?
				ORDER BY a.work_id LIMIT 3
			`, normalized, strings.ToUpper(strings.TrimSpace(identity.MediaType)), identity.Year)
			if err != nil {
				return nil, err
			}
			if err := addRows(rows); err != nil {
				return nil, err
			}
		}
	}
	orderedIDs := make([]string, 0, len(ids))
	for workID := range ids {
		orderedIDs = append(orderedIDs, workID)
	}
	sort.Strings(orderedIDs)
	candidates := make([]CanonicalWorkIdentity, 0, len(orderedIDs))
	for _, workID := range orderedIDs {
		candidate, err := loadCanonicalWorkIdentity(ctx, tx, workID)
		if err != nil {
			return nil, err
		}
		candidates = append(candidates, candidate)
	}
	return candidates, nil
}

func loadCanonicalWorkIdentity(ctx context.Context, tx *sql.Tx, workID string) (CanonicalWorkIdentity, error) {
	var candidate CanonicalWorkIdentity
	candidate.WorkID = workID
	err := tx.QueryRowContext(ctx, `
		SELECT media_type, display_title, identity_year, runtime_ms, language
		FROM content_works WHERE work_id=?
	`, workID).Scan(&candidate.MediaType, &candidate.Title, &candidate.Year, &candidate.RuntimeMS, &candidate.Language)
	if err != nil {
		return CanonicalWorkIdentity{}, err
	}
	aliasRows, err := tx.QueryContext(ctx, `
		SELECT alias FROM content_work_aliases WHERE work_id=? ORDER BY normalized_alias
	`, workID)
	if err != nil {
		return CanonicalWorkIdentity{}, err
	}
	for aliasRows.Next() {
		var alias string
		if err := aliasRows.Scan(&alias); err != nil {
			aliasRows.Close()
			return CanonicalWorkIdentity{}, err
		}
		candidate.Aliases = append(candidate.Aliases, alias)
	}
	if err := aliasRows.Close(); err != nil {
		return CanonicalWorkIdentity{}, err
	}
	externalRows, err := tx.QueryContext(ctx, `
		SELECT source, external_id FROM content_work_external_identities
		WHERE work_id=? ORDER BY source, external_id
	`, workID)
	if err != nil {
		return CanonicalWorkIdentity{}, err
	}
	defer externalRows.Close()
	for externalRows.Next() {
		var identity ExternalIdentity
		if err := externalRows.Scan(&identity.Source, &identity.ID); err != nil {
			return CanonicalWorkIdentity{}, err
		}
		candidate.ExternalIDs = append(candidate.ExternalIDs, identity)
	}
	return candidate, externalRows.Err()
}

func insertOrMergeContentWork(
	ctx context.Context,
	tx *sql.Tx,
	workID string,
	identity CanonicalIdentityInput,
	features persistedWorkFeatures,
	now time.Time,
) error {
	genresJSON, _ := json.Marshal(features.Genres)
	tagsJSON, _ := json.Marshal(features.Tags)
	castJSON, _ := json.Marshal(features.Cast)
	directorsJSON, _ := json.Marshal(features.Directors)
	creatorsJSON, _ := json.Marshal(features.Creators)
	var addedAt any
	if !features.AddedAt.IsZero() {
		addedAt = features.AddedAt.UnixMilli()
	}
	_, err := tx.ExecContext(ctx, `
		INSERT INTO content_works(
			work_id, media_type, display_title, normalized_title, identity_year,
			runtime_ms, language, country, genres_json, tags_json, cast_json,
			directors_json, creators_json, franchise, collection_name, rating,
			popularity, added_at, editorial, match_algorithm_version, created_at, updated_at
		) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(work_id) DO NOTHING
	`, workID, strings.ToUpper(strings.TrimSpace(identity.MediaType)), strings.TrimSpace(identity.Title),
		normalizeCanonicalTitle(identity.Title), identity.Year, max(identity.RuntimeMS, int64(0)),
		normalizeCanonicalLanguage(features.Language), normalizeFeatureScalar(features.Country),
		string(genresJSON), string(tagsJSON), string(castJSON), string(directorsJSON), string(creatorsJSON),
		normalizeFeatureScalar(features.Franchise), normalizeFeatureScalar(features.Collection),
		clampRating(features.Rating), clampSnapshotUnit(features.Popularity), addedAt, snapshotBoolInt(features.Editorial),
		canonicalMatchAlgorithmVersion, now.UnixMilli(), now.UnixMilli())
	if err != nil {
		return err
	}
	return mergePersistedWorkFeatures(ctx, tx, workID, features, now)
}

func mergePersistedWorkFeatures(ctx context.Context, tx *sql.Tx, workID string, incoming persistedWorkFeatures, now time.Time) error {
	var current persistedWorkFeatures
	var genresJSON, tagsJSON, castJSON, directorsJSON, creatorsJSON string
	var addedAt sql.NullInt64
	var editorial int
	err := tx.QueryRowContext(ctx, `
		SELECT display_title, media_type, genres_json, tags_json, cast_json, directors_json,
			creators_json, language, country, identity_year, franchise, collection_name,
			rating, popularity, added_at, editorial, runtime_ms
		FROM content_works WHERE work_id=?
	`, workID).Scan(
		&current.DisplayTitle, &current.MediaType, &genresJSON, &tagsJSON, &castJSON, &directorsJSON,
		&creatorsJSON, &current.Language, &current.Country, &current.Year, &current.Franchise,
		&current.Collection, &current.Rating, &current.Popularity, &addedAt, &editorial, &current.RuntimeMS,
	)
	if err != nil {
		return err
	}
	if err := unmarshalFeatureLists(&current.RecommendationWorkFeatures, genresJSON, tagsJSON, castJSON, directorsJSON, creatorsJSON); err != nil {
		return err
	}
	if addedAt.Valid {
		current.AddedAt = time.UnixMilli(addedAt.Int64).UTC()
	}
	current.Editorial = editorial != 0
	current.Genres = mergedFeatureValues(current.Genres, incoming.Genres)
	current.Tags = mergedFeatureValues(current.Tags, incoming.Tags)
	current.Cast = mergedFeatureValues(current.Cast, incoming.Cast)
	current.Directors = mergedFeatureValues(current.Directors, incoming.Directors)
	current.Creators = mergedFeatureValues(current.Creators, incoming.Creators)
	current.Language = deterministicFeatureScalar(current.Language, incoming.Language)
	current.Country = deterministicFeatureScalar(current.Country, incoming.Country)
	current.Franchise = deterministicFeatureScalar(current.Franchise, incoming.Franchise)
	current.Collection = deterministicFeatureScalar(current.Collection, incoming.Collection)
	rating, err := medianWorkCopyRating(ctx, tx, workID, incoming)
	if err != nil {
		return err
	}
	current.Rating = rating
	current.Popularity = math.Max(current.Popularity, clampSnapshotUnit(incoming.Popularity))
	if incoming.AddedAt.After(current.AddedAt) {
		current.AddedAt = incoming.AddedAt
	}
	current.Editorial = current.Editorial || incoming.Editorial
	current.RuntimeMS = max(current.RuntimeMS, incoming.RuntimeMS)
	genresJSONBytes, _ := json.Marshal(current.Genres)
	tagsJSONBytes, _ := json.Marshal(current.Tags)
	castJSONBytes, _ := json.Marshal(current.Cast)
	directorsJSONBytes, _ := json.Marshal(current.Directors)
	creatorsJSONBytes, _ := json.Marshal(current.Creators)
	var mergedAddedAt any
	if !current.AddedAt.IsZero() {
		mergedAddedAt = current.AddedAt.UnixMilli()
	}
	_, err = tx.ExecContext(ctx, `
		UPDATE content_works SET
			runtime_ms=?, language=?, country=?, genres_json=?, tags_json=?, cast_json=?,
			directors_json=?, creators_json=?, franchise=?, collection_name=?, rating=?,
			popularity=?, added_at=?, editorial=?, updated_at=?
		WHERE work_id=?
	`, current.RuntimeMS, current.Language, current.Country, string(genresJSONBytes), string(tagsJSONBytes),
		string(castJSONBytes), string(directorsJSONBytes), string(creatorsJSONBytes), current.Franchise,
		current.Collection, current.Rating, current.Popularity, mergedAddedAt, snapshotBoolInt(current.Editorial),
		now.UnixMilli(), workID)
	return err
}

// medianWorkCopyRating is the median provider rating across the work's current
// copies, the incoming copy included. One provider copy with an inflated 10
// (common, and with no vote count) no longer sets the work's rating. Copies
// without a rating do not count. TMDB vote_average still replaces this value
// when the snapshot is built.
func medianWorkCopyRating(ctx context.Context, tx *sql.Tx, workID string, incoming persistedWorkFeatures) (float64, error) {
	rows, err := tx.QueryContext(ctx, `
		SELECT m.rating
		FROM catalog_offerings co
		JOIN media m ON m.id=co.media_id AND m.provider_id=co.provider_id
		JOIN providers p ON p.id=m.provider_id AND p.generation=m.generation
		WHERE co.work_id=? AND NOT (co.provider_id=? AND co.media_id=?)
			AND m.rating IS NOT NULL AND m.rating>0
	`, workID, incoming.sourceProviderID, incoming.sourceMediaID)
	if err != nil {
		return 0, err
	}
	defer rows.Close()
	ratings := make([]float64, 0, 4)
	if rating := clampRating(incoming.Rating); rating > 0 {
		ratings = append(ratings, rating)
	}
	for rows.Next() {
		var rating float64
		if err := rows.Scan(&rating); err != nil {
			return 0, err
		}
		if rating = clampRating(rating); rating > 0 {
			ratings = append(ratings, rating)
		}
	}
	if err := rows.Err(); err != nil {
		return 0, err
	}
	return medianRating(ratings), nil
}

func medianRating(ratings []float64) float64 {
	if len(ratings) == 0 {
		return 0
	}
	sorted := append([]float64(nil), ratings...)
	sort.Float64s(sorted)
	middle := len(sorted) / 2
	if len(sorted)%2 == 1 {
		return sorted[middle]
	}
	return (sorted[middle-1] + sorted[middle]) / 2
}

func persistCanonicalIdentityFacts(ctx context.Context, tx *sql.Tx, workID string, identity CanonicalIdentityInput) error {
	for _, alias := range boundedStrings(identity.Aliases, maximumCanonicalAliases) {
		normalized := normalizeCanonicalTitle(alias)
		if normalized == "" {
			continue
		}
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO content_work_aliases(work_id, alias, normalized_alias)
			VALUES(?, ?, ?)
			ON CONFLICT(work_id, normalized_alias) DO NOTHING
		`, workID, strings.TrimSpace(alias), normalized); err != nil {
			return err
		}
	}
	for _, external := range normalizedExternalIdentities(boundedExternalIdentities(identity.ExternalIDs, maximumCanonicalExternalIDs)) {
		source := external.Source
		externalID := external.ID
		if source == "" || externalID == "" || len(source) > 64 || len(externalID) > 256 {
			continue
		}
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO content_work_external_identities(work_id, source, external_id)
			VALUES(?, ?, ?)
			ON CONFLICT(work_id, source, external_id) DO NOTHING
		`, workID, source, externalID); err != nil {
			return err
		}
	}
	return nil
}

func providerMediaFeatures(media canonicalProviderMedia, input CatalogOfferingIndexInput) persistedWorkFeatures {
	return persistedWorkFeatures{
		DisplayTitle:     media.Title,
		RuntimeMS:        media.RuntimeMS,
		sourceProviderID: media.ProviderID,
		sourceMediaID:    media.MediaID,
		RecommendationWorkFeatures: RecommendationWorkFeatures{
			MediaType: media.MediaType,
			Genres:    mergedFeatureValues(splitProviderFeatureList(media.Genre), input.Genres),
			Tags:      boundedFeatureValues(input.Tags), Cast: mergedFeatureValues(splitProviderFeatureList(media.Cast), input.Cast),
			Directors: mergedFeatureValues(splitProviderFeatureList(media.Director), nil), Creators: boundedFeatureValues(input.Creators),
			Language: input.Language, Country: input.Country, Year: media.Year,
			Franchise: input.Franchise, Collection: input.Collection, Rating: media.Rating,
			Popularity: input.Popularity, AddedAt: media.AddedAt, Editorial: input.Editorial,
		},
	}
}

func stableUnmatchedWorkID(identity CanonicalIdentityInput, providerID int64, mediaID string, decision CanonicalMatchDecision) string {
	if decision.Method != CanonicalMatchAmbiguous {
		external := normalizedExternalIdentities(boundedExternalIdentities(identity.ExternalIDs, maximumCanonicalExternalIDs))
		for _, value := range external {
			if value.Source != "" && value.ID != "" {
				return stableIdentifier("work", "external", value.Source, value.ID, strings.ToUpper(identity.MediaType))
			}
		}
		if identity.Year > 0 {
			return stableIdentifier("work", strings.ToUpper(identity.MediaType), normalizeCanonicalTitle(identity.Title), strconv.Itoa(identity.Year))
		}
	}
	return stableIdentifier("work", "offer-scoped", strconv.FormatInt(providerID, 10), mediaID)
}

func canonicalizeProviderIdentityInput(
	media canonicalProviderMedia,
	input CatalogOfferingIndexInput,
) (canonicalProviderMedia, CatalogOfferingIndexInput) {
	presentation := parseProviderIndexTitle(media.Title)
	input.Tags = mergedFeatureValues(input.Tags, presentation.Tags)
	if strings.TrimSpace(input.Country) == "" && presentation.Country != "" {
		input.Country = presentation.Country
	}
	canonicalTitle := strings.TrimSpace(presentation.CanonicalTitle)
	if canonicalTitle == "" || presentation.Confidence < 0.80 ||
		normalizeCanonicalTitle(canonicalTitle) == normalizeCanonicalTitle(media.Title) {
		return media, input
	}
	rawTitle := media.Title
	media.Title = canonicalTitle
	if media.Year == 0 && presentation.Year != nil {
		media.Year = *presentation.Year
	}
	input.Aliases = append([]string{rawTitle}, input.Aliases...)
	input.Aliases = boundedStrings(input.Aliases, maximumCanonicalAliases)
	return media, input
}

func stableIdentifier(kind string, parts ...string) string {
	hash := sha256.New()
	_, _ = hash.Write([]byte(kind))
	for _, part := range parts {
		_, _ = hash.Write([]byte{0})
		_, _ = hash.Write([]byte(part))
	}
	return kind + "_" + hex.EncodeToString(hash.Sum(nil)[:16])
}

func safeSnapshotIdentifier(value string) bool {
	if value == "" {
		return false
	}
	for _, char := range value {
		if (char >= 'a' && char <= 'z') || (char >= 'A' && char <= 'Z') ||
			(char >= '0' && char <= '9') || strings.ContainsRune("._:~-", char) {
			continue
		}
		return false
	}
	return true
}

func normalizedProviderIDs(values []int64) []int64 {
	seen := make(map[int64]struct{}, len(values))
	result := make([]int64, 0, len(values))
	for _, value := range values {
		if value <= 0 {
			continue
		}
		if _, duplicate := seen[value]; duplicate {
			continue
		}
		seen[value] = struct{}{}
		result = append(result, value)
	}
	sort.Slice(result, func(i, j int) bool { return result[i] < result[j] })
	return result
}

func validateCatalogOfferingIndexInput(input CatalogOfferingIndexInput) error {
	fields := []struct {
		name    string
		value   string
		maximum int
	}{
		{name: "language", value: input.Language, maximum: 64},
		{name: "country", value: input.Country, maximum: 128},
		{name: "franchise", value: input.Franchise, maximum: 256},
		{name: "collection", value: input.Collection, maximum: 256},
	}
	for _, field := range fields {
		if len(strings.TrimSpace(field.value)) > field.maximum {
			return fmt.Errorf("%w: %s is too long", ErrInvalidRecommendationSnapshot, field.name)
		}
	}
	featureGroups := []struct {
		name   string
		values []string
	}{
		{name: "genres", values: input.Genres},
		{name: "tags", values: input.Tags},
		{name: "cast", values: input.Cast},
		{name: "creators", values: input.Creators},
	}
	for _, group := range featureGroups {
		if len(group.values) > maximumCanonicalFeatureValues {
			return fmt.Errorf("%w: %s contains too many values", ErrInvalidRecommendationSnapshot, group.name)
		}
		for _, value := range group.values {
			if len(strings.TrimSpace(value)) > 256 {
				return fmt.Errorf("%w: %s contains an overlong value", ErrInvalidRecommendationSnapshot, group.name)
			}
		}
	}
	for _, alias := range input.Aliases {
		if len(strings.TrimSpace(alias)) > 512 {
			return fmt.Errorf("%w: alias is too long", ErrInvalidRecommendationSnapshot)
		}
	}
	for _, identity := range input.ExternalIDs {
		if err := validateMetadataOpaqueID("external identity source", strings.TrimSpace(identity.Source), 64, false); err != nil {
			return fmt.Errorf("%w: %w", ErrInvalidRecommendationSnapshot, err)
		}
		if err := validateMetadataOpaqueID("external identity id", strings.TrimSpace(identity.ID), 256, false); err != nil {
			return fmt.Errorf("%w: %w", ErrInvalidRecommendationSnapshot, err)
		}
	}
	if math.IsNaN(input.Popularity) || math.IsInf(input.Popularity, 0) {
		return fmt.Errorf("%w: popularity must be finite", ErrInvalidRecommendationSnapshot)
	}
	return nil
}

func boundedStrings(values []string, limit int) []string {
	if len(values) > limit {
		values = values[:limit]
	}
	return append([]string(nil), values...)
}

func boundedExternalIdentities(values []ExternalIdentity, limit int) []ExternalIdentity {
	if len(values) > limit {
		values = values[:limit]
	}
	return append([]ExternalIdentity(nil), values...)
}

func splitProviderFeatureList(value string) []string {
	return boundedFeatureValues(strings.FieldsFunc(value, func(char rune) bool {
		return char == ',' || char == ';' || char == '|' || char == '/'
	}))
}

func boundedFeatureValues(values []string) []string {
	return mergedFeatureValues(nil, values)
}

func mergedFeatureValues(left, right []string) []string {
	unique := make(map[string]struct{}, len(left)+len(right))
	for _, values := range [][]string{left, right} {
		for _, raw := range values {
			value := normalizeFeatureScalar(raw)
			if value != "" && len(value) <= 256 {
				unique[value] = struct{}{}
			}
		}
	}
	result := make([]string, 0, len(unique))
	for value := range unique {
		result = append(result, value)
	}
	sort.Strings(result)
	if len(result) > maximumCanonicalFeatureValues {
		result = result[:maximumCanonicalFeatureValues]
	}
	return result
}

func normalizeFeatureScalar(value string) string {
	return strings.Join(strings.Fields(strings.ToLower(strings.TrimSpace(value))), " ")
}

func deterministicFeatureScalar(left, right string) string {
	left = normalizeFeatureScalar(left)
	right = normalizeFeatureScalar(right)
	if left == "" || (right != "" && right < left) {
		return right
	}
	return left
}

func clampRating(value float64) float64 {
	if math.IsNaN(value) || math.IsInf(value, 0) {
		return 0
	}
	return math.Max(0, math.Min(10, value))
}

func clampSnapshotUnit(value float64) float64 {
	if math.IsNaN(value) || math.IsInf(value, 0) {
		return 0
	}
	return clamp01(value)
}

func snapshotBoolInt(value bool) int {
	if value {
		return 1
	}
	return 0
}

func unmarshalFeatureLists(work *RecommendationWorkFeatures, values ...string) error {
	targets := []*[]string{&work.Genres, &work.Tags, &work.Cast, &work.Directors, &work.Creators}
	if len(values) != len(targets) {
		return errors.New("unexpected feature-list shape")
	}
	for index := range targets {
		if err := json.Unmarshal([]byte(values[index]), targets[index]); err != nil {
			return err
		}
	}
	return nil
}

func marshalStringMap(values map[string]string) (string, error) {
	if values == nil {
		values = map[string]string{}
	}
	encoded, err := json.Marshal(values)
	return string(encoded), err
}

func recommendationAllowedActions() []string {
	return []string{"PLAY", "DETAILS", "MORE_LIKE_THIS", "NOT_INTERESTED", "ALREADY_WATCHED"}
}
