package main

import (
	"context"
	"database/sql"
	"errors"
	"slices"
	"sort"
	"strings"
	"time"
)

// maximumFavoriteRowsScanned bounds one My list read. Copies of one work
// collapse into one entry, so the read looks past the requested limit.
const maximumFavoriteRowsScanned = 5000

type AccountFavorite struct {
	MediaID  string    `json:"media_id"`
	EventAt  time.Time `json:"event_at"`
	Revision int64     `json:"revision"`
	Media    *Media    `json:"media,omitempty"`
}

type FavoriteMutationRequest struct {
	EventID        string    `json:"event_id"`
	InstallationID string    `json:"installation_id"`
	SessionID      string    `json:"session_id"`
	EventAt        time.Time `json:"event_at"`
}

type FavoriteMutationResponse struct {
	Applied  bool             `json:"applied"`
	Favorite *AccountFavorite `json:"favorite,omitempty"`
}

func (s *Store) AccountRecordInteractionBatch(
	ctx context.Context,
	scope AccountScope,
	request InteractionBatchRequest,
) (InteractionBatchResponse, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return InteractionBatchResponse{}, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	if request.ProfileID != "" {
		return InteractionBatchResponse{}, invalidInteractionf("profile_id must not be supplied")
	}
	request.ProfileID = scope.StorageProfileID
	// The caller may reuse its batch after a retry or account switch. Never
	// stamp the caller-owned event slice with this account's storage profile.
	request.Events = append([]InteractionEvent(nil), request.Events...)
	for index := range request.Events {
		if request.Events[index].ProfileID != "" {
			return InteractionBatchResponse{}, invalidInteractionf(
				"events[%d].profile_id must not be supplied", index,
			)
		}
		request.Events[index].ProfileID = scope.StorageProfileID
	}
	return s.RecordInteractionBatch(ctx, request)
}

// AccountFavorites lists My list, most recently saved first. Favorites of
// copies of one exact work (as Other versions groups them) are one entry: the
// most recently saved copy.
func (s *Store) AccountFavorites(
	ctx context.Context,
	scope AccountScope,
	limit int,
) ([]AccountFavorite, error) {
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return nil, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	if limit < 1 {
		limit = 100
	}
	if limit > 500 {
		limit = 500
	}
	if err := s.ensureContentIdentities(ctx); err != nil {
		return nil, err
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	rows, err := tx.QueryContext(ctx, `
		SELECT COALESCE(NULLIF(rf.media_id, ''), (
			SELECT offering.media_id
			FROM catalog_offerings AS offering
			WHERE (rf.offer_id<>'' AND offering.offer_id=rf.offer_id)
				OR (rf.canonical_work_id<>'' AND offering.work_id=rf.canonical_work_id)
			ORDER BY offering.provider_id, offering.media_id
			LIMIT 1
		)), rf.event_at, rf.revision
		FROM recommendation_feedback AS rf
		WHERE rf.profile_id=? AND rf.feedback_type='FAVORITE' AND rf.active=1
		ORDER BY rf.event_at DESC, rf.source_event_id DESC
		LIMIT ?
	`, scope.StorageProfileID, maximumFavoriteRowsScanned)
	if err != nil {
		return nil, err
	}
	saved := make([]AccountFavorite, 0)
	for rows.Next() {
		var mediaID sql.NullString
		var eventAt int64
		var favorite AccountFavorite
		if err := rows.Scan(&mediaID, &eventAt, &favorite.Revision); err != nil {
			_ = rows.Close()
			return nil, err
		}
		if !mediaID.Valid || strings.TrimSpace(mediaID.String) == "" {
			continue
		}
		favorite.MediaID = mediaID.String
		favorite.EventAt = time.UnixMilli(eventAt).UTC()
		saved = append(saved, favorite)
	}
	if err := rows.Err(); err != nil {
		_ = rows.Close()
		return nil, err
	}
	if err := rows.Close(); err != nil {
		return nil, err
	}
	if len(saved) == 0 {
		return []AccountFavorite{}, tx.Commit()
	}
	roots := make(map[string]bool, len(saved))
	for _, favorite := range saved {
		roots[favorite.MediaID] = true
	}
	copies, err := exactWorkContexts(ctx, tx, roots)
	if err != nil {
		return nil, err
	}
	favorites := make([]AccountFavorite, 0, min(len(saved), limit))
	listed := make(map[string]bool)
	covered := make(map[string]bool)
	for _, favorite := range saved {
		if len(favorites) >= limit {
			break
		}
		work := copies[favorite.MediaID]
		if covered[favorite.MediaID] || work != nil && slices.ContainsFunc(work.RootIDs, func(id string) bool { return listed[id] }) {
			continue
		}
		media, err := currentMediaByID(ctx, tx, favorite.MediaID)
		if err != nil {
			return nil, err
		}
		listed[favorite.MediaID], covered[favorite.MediaID] = true, true
		if work != nil {
			for _, id := range work.RootIDs {
				covered[id] = true
			}
			if media != nil {
				media.ExactWork = work
			}
		}
		favorite.Media = media
		favorites = append(favorites, favorite)
	}
	return favorites, tx.Commit()
}

func (s *Store) exactWorkCopies(ctx context.Context, mediaIDs []string) (map[string]*ExactWorkContext, error) {
	if len(mediaIDs) == 0 {
		return nil, nil
	}
	if err := s.ensureContentIdentities(ctx); err != nil {
		return nil, err
	}
	tx, err := s.db.BeginTx(ctx, &sql.TxOptions{Isolation: sql.LevelRepeatableRead, ReadOnly: true})
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	roots := make(map[string]bool, len(mediaIDs))
	for _, id := range mediaIDs {
		roots[id] = true
	}
	contexts, err := exactWorkContexts(ctx, tx, roots)
	if err != nil {
		return nil, err
	}
	return contexts, tx.Commit()
}

func (s *Store) PutAccountFavorite(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
	request FavoriteMutationRequest,
) (FavoriteMutationResponse, error) {
	mediaID = strings.TrimSpace(mediaID)
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return FavoriteMutationResponse{}, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	if err := validateFavoriteMutationRequest(scope, mediaID, request); err != nil {
		return FavoriteMutationResponse{}, err
	}
	if media, err := s.MediaByID(ctx, mediaID); err != nil {
		return FavoriteMutationResponse{}, err
	} else if media == nil {
		return FavoriteMutationResponse{}, ErrProgressTargetNotFound
	}
	response, err := s.AccountRecordInteractionBatch(ctx, scope, InteractionBatchRequest{
		Events: []InteractionEvent{{
			EventID: request.EventID, InstallationID: request.InstallationID,
			SessionID: request.SessionID, MediaID: mediaID,
			EventType: InteractionFavorite, EventAt: request.EventAt,
		}},
	})
	if err != nil {
		return FavoriteMutationResponse{}, err
	}
	favorite, err := s.accountFavoriteByMediaID(ctx, scope, mediaID)
	if err != nil {
		return FavoriteMutationResponse{}, err
	}
	return FavoriteMutationResponse{
		Applied:  response.Results[0].StateApplied,
		Favorite: favorite,
	}, nil
}

func (s *Store) DeleteAccountFavorite(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
	request FavoriteMutationRequest,
) (FavoriteMutationResponse, error) {
	mediaID = strings.TrimSpace(mediaID)
	if err := s.validateAccountScope(ctx, scope); err != nil {
		return FavoriteMutationResponse{}, err
	}
	ctx = context.WithValue(ctx, accountScopeContextKey{}, scope)
	if err := validateFavoriteMutationRequest(scope, mediaID, request); err != nil {
		return FavoriteMutationResponse{}, err
	}
	saved, err := s.activeMediaFavorites(ctx, scope)
	if err != nil {
		return FavoriteMutationResponse{}, err
	}
	// My list shows one entry per work, so removing it removes every saved copy
	// of that work. Otherwise an older copy would take its place.
	ids := []string{mediaID}
	for id := range saved {
		if id != mediaID {
			ids = append(ids, id)
		}
	}
	copies, err := s.exactWorkCopies(ctx, ids)
	if err != nil {
		return FavoriteMutationResponse{}, err
	}
	targets := make([]string, 0, 1)
	for id := range saved {
		if id == mediaID || (copies[mediaID] != nil && slices.Contains(copies[mediaID].RootIDs, id)) ||
			(copies[id] != nil && slices.Contains(copies[id].RootIDs, mediaID)) {
			targets = append(targets, id)
		}
	}
	if len(targets) == 0 {
		return FavoriteMutationResponse{Applied: false}, nil
	}
	sort.Slice(targets, func(i, j int) bool {
		// The requested copy takes the caller's event ID.
		if (targets[i] == mediaID) != (targets[j] == mediaID) {
			return targets[i] == mediaID
		}
		return targets[i] < targets[j]
	})
	events := make([]InteractionEvent, 0, len(targets))
	for index, id := range targets {
		eventID := request.EventID
		if index > 0 {
			// Deterministic, so a retried removal replays the same events. Event
			// IDs allow no underscore.
			eventID = "favorite-copy-undo:" + strings.TrimPrefix(
				stableIdentifier("favorite-copy-undo", request.EventID, id), "favorite-copy-undo_")
		}
		events = append(events, InteractionEvent{
			EventID: eventID, InstallationID: request.InstallationID,
			SessionID: request.SessionID, MediaID: id,
			EventType: InteractionUndoFeedback, EventAt: request.EventAt,
			UndoEventID: saved[id],
		})
	}
	applied := false
	for start := 0; start < len(events); start += maximumInteractionBatchSize {
		response, err := s.AccountRecordInteractionBatch(ctx, scope, InteractionBatchRequest{
			Events: events[start:min(start+maximumInteractionBatchSize, len(events))],
		})
		if err != nil {
			return FavoriteMutationResponse{}, err
		}
		for _, result := range response.Results {
			applied = applied || result.StateApplied
		}
	}
	return FavoriteMutationResponse{Applied: applied}, nil
}

// activeMediaFavorites maps each media ID with an active favorite to the
// event that saved it.
func (s *Store) activeMediaFavorites(ctx context.Context, scope AccountScope) (map[string]string, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT subject_id, source_event_id
		FROM recommendation_feedback
		WHERE profile_id=? AND subject_type='MEDIA' AND feedback_type='FAVORITE' AND active=1
		ORDER BY event_at DESC, source_event_id DESC
		LIMIT ?
	`, scope.StorageProfileID, maximumFavoriteRowsScanned)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	saved := make(map[string]string)
	for rows.Next() {
		var mediaID, sourceEventID string
		if err := rows.Scan(&mediaID, &sourceEventID); err != nil {
			return nil, err
		}
		saved[mediaID] = sourceEventID
	}
	return saved, rows.Err()
}

func validateFavoriteMutationRequest(scope AccountScope, mediaID string, request FavoriteMutationRequest) error {
	if err := validateAccountScope(scope); err != nil {
		return err
	}
	if mediaID == "" {
		return ErrProgressTargetNotFound
	}
	_, err := normalizeInteraction(InteractionEvent{
		EventID: request.EventID, ProfileID: scope.StorageProfileID,
		InstallationID: request.InstallationID, SessionID: request.SessionID,
		MediaID: mediaID, EventType: InteractionFavorite, EventAt: request.EventAt,
	}, scope.StorageProfileID, time.Now().UTC().Truncate(time.Millisecond))
	return err
}

func (s *Store) accountFavoriteByMediaID(
	ctx context.Context,
	scope AccountScope,
	mediaID string,
) (*AccountFavorite, error) {
	var eventAt int64
	favorite := AccountFavorite{MediaID: mediaID}
	err := s.db.QueryRowContext(ctx, `
		SELECT event_at, revision
		FROM recommendation_feedback
		WHERE profile_id=? AND subject_type='MEDIA' AND subject_id=?
			AND feedback_type='FAVORITE' AND active=1
	`, scope.StorageProfileID, mediaID).Scan(&eventAt, &favorite.Revision)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	favorite.EventAt = time.UnixMilli(eventAt).UTC()
	favorite.Media, err = currentMediaByID(ctx, s.db, mediaID)
	return &favorite, err
}
