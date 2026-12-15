package main

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"time"
)

func (s *Service) accountSync(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	var request AccountSyncBatchRequest
	if err := decodeStrictInteractionJSON(w, r, &request, 512<<10); err != nil {
		writeInteractionDecodeError(w, err)
		return
	}
	items, err := s.prepareAccountSyncWork(r.Context(), scope, request)
	if err != nil {
		writeAccountSyncError(w, err)
		return
	}
	response := AccountSyncBatchResponse{
		Results: make([]AccountSyncMutationResult, 0, len(items)),
	}
	for _, item := range items {
		claim, err := s.store.claimAccountSyncEvent(
			r.Context(), scope, item.eventID, item.kind, item.payloadHash,
		)
		if err != nil {
			writeAccountSyncError(w, err)
			return
		}
		if claim.accepted {
			response.Results = append(response.Results, AccountSyncMutationResult{
				EventID: item.eventID, Kind: item.kind, Accepted: true,
				AlreadyAccepted: true, StateApplied: claim.stateApplied,
			})
			continue
		}
		stateApplied, err := item.apply(r.Context())
		if err != nil {
			writeAccountSyncError(w, err)
			return
		}
		stateApplied, err = s.store.acceptAccountSyncEvent(
			r.Context(), scope, item.eventID, item.kind, item.payloadHash, stateApplied,
		)
		if err != nil {
			writeAccountSyncError(w, err)
			return
		}
		response.Results = append(response.Results, AccountSyncMutationResult{
			EventID: item.eventID, Kind: item.kind, Accepted: true,
			AlreadyAccepted: claim.existed, StateApplied: stateApplied,
		})
	}
	if err := s.store.attachAccountSyncSourceOrigins(r.Context(), scope, request.Progress, response.Results); err != nil {
		writeAccountSyncError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, response)
}

func (s *Service) prepareAccountSyncWork(
	ctx context.Context,
	scope AccountScope,
	request AccountSyncBatchRequest,
) ([]accountSyncWorkItem, error) {
	total := len(request.Progress) + len(request.Favorites) +
		len(request.SubtitlePreferences) + len(request.HiddenChannels) +
		len(request.RecommendationEvents)
	if total < 1 || total > maximumAccountSyncBatchSize {
		return nil, fmt.Errorf(
			"sync batch must contain between 1 and %d mutations", maximumAccountSyncBatchSize,
		)
	}
	items := make([]accountSyncWorkItem, 0, total)
	seenEventIDs := make(map[string]struct{}, total)
	appendItem := func(eventID, kind string, payload any, apply func(context.Context) (bool, error)) error {
		eventID = strings.TrimSpace(eventID)
		if err := validateInteractionIdentifier(
			"event_id", eventID, maximumInteractionEventIDLength, true,
		); err != nil {
			return err
		}
		if _, duplicate := seenEventIDs[eventID]; duplicate {
			return fmt.Errorf("event_id %q is repeated within the sync batch", eventID)
		}
		payloadHash, err := accountSyncPayloadHash(kind, payload)
		if err != nil {
			return err
		}
		seenEventIDs[eventID] = struct{}{}
		items = append(items, accountSyncWorkItem{
			eventID: eventID, kind: kind, payloadHash: payloadHash, apply: apply,
		})
		return nil
	}

	for index := range request.Progress {
		mutation := request.Progress[index]
		mutation.EventID = strings.TrimSpace(mutation.EventID)
		mutation.MediaID = strings.TrimSpace(mutation.MediaID)
		operation, err := normalizeSyncOperation(mutation.Operation, progressOperationUpsert, progressOperationRemove)
		if err != nil {
			return nil, fmt.Errorf("progress[%d]: %w", index, err)
		}
		mutation.Operation = operation
		mutation.PlayedAt = mutation.PlayedAt.UTC().Truncate(time.Millisecond)
		if mutation.MediaID == "" || strings.Contains(mutation.MediaID, "/") {
			return nil, fmt.Errorf("progress[%d]: media_id is invalid", index)
		}
		if operation == progressOperationUpsert &&
			(mutation.PositionMS == nil || mutation.DurationMS == nil || mutation.Completed == nil) {
			return nil, fmt.Errorf(
				"progress[%d]: UPSERT requires position_ms, duration_ms, and completed", index,
			)
		}
		if operation == progressOperationRemove &&
			(mutation.PositionMS != nil || mutation.DurationMS != nil || mutation.Completed != nil) {
			return nil, fmt.Errorf(
				"progress[%d]: REMOVE must omit position_ms, duration_ms, and completed", index,
			)
		}
		progressRequest := ProgressMutationRequest{
			PlayedAt: mutation.PlayedAt, EventID: mutation.EventID,
		}
		if operation == progressOperationUpsert {
			progressRequest.PositionMS = *mutation.PositionMS
			progressRequest.DurationMS = *mutation.DurationMS
			progressRequest.Completed = *mutation.Completed
		}
		if err := validatePlaybackMutation(playbackMutation{
			Operation: operation, PositionMS: progressRequest.PositionMS,
			DurationMS: progressRequest.DurationMS, Completed: progressRequest.Completed,
			PlayedAt: progressRequest.PlayedAt, EventID: progressRequest.EventID,
		}); err != nil {
			return nil, fmt.Errorf("progress[%d]: %w", index, err)
		}
		if operation == progressOperationUpsert {
			if _, err := s.store.resolveProgressTarget(ctx, mutation.MediaID, false); err != nil {
				return nil, fmt.Errorf("progress[%d]: %w", index, err)
			}
		} else if _, err := s.store.resolveProgressTarget(ctx, mutation.MediaID, true); err != nil {
			if !errors.Is(err, ErrProgressTargetNotFound) {
				return nil, fmt.Errorf("progress[%d]: %w", index, err)
			}
			if _, stateErr := s.store.AccountPlaybackState(ctx, scope, mutation.MediaID); stateErr != nil {
				return nil, fmt.Errorf("progress[%d]: %w", index, stateErr)
			}
		}
		mediaID := mutation.MediaID
		if err := appendItem(mutation.EventID, accountSyncKindProgress, mutation,
			func(ctx context.Context) (bool, error) {
				if operation == progressOperationRemove {
					_, applied, err := s.store.AccountRemoveProgress(ctx, scope, mediaID, RemoveProgressRequest{
						PlayedAt: progressRequest.PlayedAt, EventID: progressRequest.EventID,
					})
					return applied, err
				}
				_, applied, err := s.store.AccountPutProgress(ctx, scope, mediaID, progressRequest)
				return applied, err
			},
		); err != nil {
			return nil, fmt.Errorf("progress[%d]: %w", index, err)
		}
	}

	for index := range request.Favorites {
		mutation := request.Favorites[index]
		mutation.EventID = strings.TrimSpace(mutation.EventID)
		mutation.MediaID = strings.TrimSpace(mutation.MediaID)
		mutation.InstallationID = strings.TrimSpace(mutation.InstallationID)
		mutation.SessionID = strings.TrimSpace(mutation.SessionID)
		mutation.EventAt = mutation.EventAt.UTC().Truncate(time.Millisecond)
		operation := strings.ToUpper(strings.TrimSpace(mutation.Operation))
		if operation == "ADD" {
			operation = progressOperationUpsert
		}
		operation, err := normalizeSyncOperation(operation, progressOperationUpsert, progressOperationRemove)
		if err != nil {
			return nil, fmt.Errorf("favorites[%d]: %w", index, err)
		}
		mutation.Operation = operation
		favoriteRequest := FavoriteMutationRequest{
			EventID: mutation.EventID, InstallationID: mutation.InstallationID,
			SessionID: mutation.SessionID, EventAt: mutation.EventAt,
		}
		if err := validateFavoriteMutationRequest(scope, mutation.MediaID, favoriteRequest); err != nil {
			return nil, fmt.Errorf("favorites[%d]: %w", index, err)
		}
		if operation == progressOperationUpsert {
			media, err := s.store.MediaByID(ctx, mutation.MediaID)
			if err != nil {
				return nil, err
			}
			if media == nil {
				return nil, fmt.Errorf("favorites[%d]: %w", index, ErrProgressTargetNotFound)
			}
		}
		mediaID := mutation.MediaID
		if err := appendItem(mutation.EventID, accountSyncKindFavorite, mutation,
			func(ctx context.Context) (bool, error) {
				var response FavoriteMutationResponse
				var err error
				if operation == progressOperationRemove {
					response, err = s.store.DeleteAccountFavorite(ctx, scope, mediaID, favoriteRequest)
				} else {
					response, err = s.store.PutAccountFavorite(ctx, scope, mediaID, favoriteRequest)
				}
				return response.Applied, err
			},
		); err != nil {
			return nil, fmt.Errorf("favorites[%d]: %w", index, err)
		}
	}

	for index := range request.SubtitlePreferences {
		mutation := request.SubtitlePreferences[index]
		mutation.EventID = strings.TrimSpace(mutation.EventID)
		mediaID, err := validateSubtitlePreferenceMediaID(mutation.MediaID)
		if err != nil {
			return nil, fmt.Errorf("subtitle_preferences[%d]: %w", index, err)
		}
		mutation.MediaID = mediaID
		mutation.ChangedAt = mutation.ChangedAt.UTC().Truncate(time.Millisecond)
		operation, err := normalizeSyncOperation(mutation.Operation, progressOperationUpsert, progressOperationRemove)
		if err != nil {
			return nil, fmt.Errorf("subtitle_preferences[%d]: %w", index, err)
		}
		mutation.Operation = operation
		if operation == progressOperationUpsert && (mutation.Selection == nil || mutation.DelayMS == nil) {
			return nil, fmt.Errorf(
				"subtitle_preferences[%d]: UPSERT requires selection and delay_ms", index,
			)
		}
		if operation == progressOperationRemove && (mutation.Selection != nil || mutation.DelayMS != nil) {
			return nil, fmt.Errorf(
				"subtitle_preferences[%d]: REMOVE must omit selection and delay_ms", index,
			)
		}
		if operation == progressOperationUpsert {
			selection, selectorJSON, err := normalizeSubtitleSelection(*mutation.Selection)
			if err != nil {
				return nil, fmt.Errorf("subtitle_preferences[%d]: %w", index, err)
			}
			mutation.Selection = &selection
			if err := validateSubtitlePreferenceMutation(subtitlePreferenceMutation{
				Operation: operation, Selection: selection, SelectorJSON: selectorJSON,
				DelayMS: *mutation.DelayMS, ChangedAt: mutation.ChangedAt,
				EventID: mutation.EventID,
			}); err != nil {
				return nil, fmt.Errorf("subtitle_preferences[%d]: %w", index, err)
			}
			target, err := s.store.resolveSubtitlePreferenceTarget(ctx, mediaID)
			if err != nil {
				return nil, fmt.Errorf("subtitle_preferences[%d]: %w", index, err)
			}
			if err := validateSubtitlePreferenceSelectionForTarget(target, selection); err != nil {
				return nil, fmt.Errorf("subtitle_preferences[%d]: %w", index, err)
			}
			putRequest := SubtitlePreferencePutRequest{
				Selection: selection, DelayMS: *mutation.DelayMS,
				ChangedAt: mutation.ChangedAt, EventID: mutation.EventID,
			}
			if err := appendItem(mutation.EventID, accountSyncKindSubtitlePreference, mutation,
				func(ctx context.Context) (bool, error) {
					_, applied, err := s.store.PutAccountSubtitlePreference(ctx, scope, mediaID, putRequest)
					return applied, err
				},
			); err != nil {
				return nil, fmt.Errorf("subtitle_preferences[%d]: %w", index, err)
			}
			continue
		}
		off, selectorJSON, err := normalizeSubtitleSelection(SubtitleSelection{Kind: subtitleSelectionOff})
		if err != nil {
			return nil, fmt.Errorf("subtitle_preferences[%d]: %w", index, err)
		}
		if err := validateSubtitlePreferenceMutation(subtitlePreferenceMutation{
			Operation: operation, Selection: off, SelectorJSON: selectorJSON,
			ChangedAt: mutation.ChangedAt, EventID: mutation.EventID,
		}); err != nil {
			return nil, fmt.Errorf("subtitle_preferences[%d]: %w", index, err)
		}
		if _, targetErr := s.store.resolveSubtitlePreferenceTarget(ctx, mediaID); targetErr != nil {
			if !errors.Is(targetErr, ErrSubtitlePreferenceMediaNotFound) {
				return nil, targetErr
			}
			if _, preferenceErr := s.store.AccountSubtitlePreference(ctx, scope, mediaID); preferenceErr != nil {
				return nil, fmt.Errorf("subtitle_preferences[%d]: %w", index, preferenceErr)
			}
		}
		removeRequest := SubtitlePreferenceDeleteRequest{
			ChangedAt: mutation.ChangedAt, EventID: mutation.EventID,
		}
		if err := appendItem(mutation.EventID, accountSyncKindSubtitlePreference, mutation,
			func(ctx context.Context) (bool, error) {
				_, applied, err := s.store.RemoveAccountSubtitlePreference(ctx, scope, mediaID, removeRequest)
				return applied, err
			},
		); err != nil {
			return nil, fmt.Errorf("subtitle_preferences[%d]: %w", index, err)
		}
	}

	for index := range request.HiddenChannels {
		mutation := request.HiddenChannels[index]
		mutation.EventID = strings.TrimSpace(mutation.EventID)
		mediaID, err := validateHiddenChannelMediaID(mutation.MediaID)
		if err != nil {
			return nil, fmt.Errorf("hidden_channels[%d]: %w", index, err)
		}
		mutation.MediaID = mediaID
		mutation.ChangedAt = mutation.ChangedAt.UTC().Truncate(time.Millisecond)
		operation, err := normalizeSyncOperation(
			mutation.Operation, hiddenChannelOperationUpsert, hiddenChannelOperationRemove,
		)
		if err != nil {
			return nil, fmt.Errorf("hidden_channels[%d]: %w", index, err)
		}
		mutation.Operation = operation
		if err := validateHiddenChannelMutation(hiddenChannelMutation{
			Operation: operation, ChangedAt: mutation.ChangedAt,
			ClientChangedAt: mutation.ChangedAt, EventID: mutation.EventID,
		}); err != nil {
			return nil, fmt.Errorf("hidden_channels[%d]: %w", index, err)
		}
		if err := s.store.validateHiddenChannelTarget(ctx, scope, mediaID); err != nil {
			return nil, fmt.Errorf("hidden_channels[%d]: %w", index, err)
		}
		request := HiddenChannelMutationRequest{
			ChangedAt: mutation.ChangedAt, EventID: mutation.EventID,
		}
		if err := appendItem(mutation.EventID, accountSyncKindHiddenChannel, mutation,
			func(ctx context.Context) (bool, error) {
				if operation == hiddenChannelOperationRemove {
					_, applied, err := s.store.RemoveAccountHiddenChannel(ctx, scope, mediaID, request)
					return applied, err
				}
				_, applied, err := s.store.PutAccountHiddenChannel(ctx, scope, mediaID, request)
				return applied, err
			},
		); err != nil {
			return nil, fmt.Errorf("hidden_channels[%d]: %w", index, err)
		}
	}

	now := time.Now().UTC().Truncate(time.Millisecond)
	for index := range request.RecommendationEvents {
		event := request.RecommendationEvents[index].interactionEvent()
		normalized, err := normalizeInteraction(event, scope.StorageProfileID, now)
		if err != nil {
			return nil, fmt.Errorf("recommendation_events[%d]: %w", index, err)
		}
		event = normalized.InteractionEvent
		event.ProfileID = ""
		event.EventAt = normalized.ClientEventAt
		if err := appendItem(event.EventID, accountSyncKindRecommendationEvent, event,
			func(ctx context.Context) (bool, error) {
				response, err := s.store.AccountRecordInteractionBatch(ctx, scope, InteractionBatchRequest{
					Events: []InteractionEvent{event},
				})
				if err != nil {
					return false, err
				}
				return response.Results[0].StateApplied, nil
			},
		); err != nil {
			return nil, fmt.Errorf("recommendation_events[%d]: %w", index, err)
		}
	}
	return items, nil
}

func writeAccountSyncError(w http.ResponseWriter, err error) {
	switch {
	case isTransientStorageError(err):
		w.Header().Set("Retry-After", "1")
		annotateStorageContention(w, err)
		writeErrorMessage(w, http.StatusServiceUnavailable, "sync storage is temporarily unavailable")
	case errors.Is(err, ErrAccountSyncEventConflict), errors.Is(err, ErrProgressEventConflict),
		errors.Is(err, ErrInteractionEventConflict), errors.Is(err, ErrSubtitlePreferenceEventConflict),
		errors.Is(err, ErrHiddenChannelEventConflict):
		writeErrorCode(w, http.StatusConflict, "event_id_conflict", err.Error())
	case errors.Is(err, ErrProgressTargetNotFound), errors.Is(err, ErrProgressStateNotFound),
		errors.Is(err, ErrSubtitlePreferenceMediaNotFound), errors.Is(err, ErrSubtitlePreferenceNotFound),
		errors.Is(err, ErrHiddenChannelMediaNotFound), errors.Is(err, ErrHiddenChannelStateNotFound):
		writeError(w, http.StatusNotFound, err)
	case errors.Is(err, ErrUnsupportedProgressType), errors.Is(err, ErrUnsupportedSubtitleMediaType),
		errors.Is(err, ErrUnsupportedHiddenChannelMediaType), errors.Is(err, ErrInteractionUndoTarget):
		writeError(w, http.StatusUnprocessableEntity, err)
	case errors.Is(err, ErrInvalidInteraction), errors.Is(err, ErrInvalidSubtitlePreference),
		errors.Is(err, ErrInvalidHiddenChannel),
		strings.Contains(err.Error(), "required"), strings.Contains(err.Error(), "must"),
		strings.Contains(err.Error(), "invalid"), strings.Contains(err.Error(), "batch"):
		writeError(w, http.StatusBadRequest, err)
	default:
		writeError(w, http.StatusInternalServerError, err)
	}
}
