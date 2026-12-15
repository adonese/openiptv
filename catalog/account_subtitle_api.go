package main

import (
	"errors"
	"fmt"
	"net/http"
	"strings"
	"time"
)

func (s *Service) accountSubtitlePreferenceList(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	limit, err := strictLimitQuery(r, "limit", 100, 500)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	preferences, err := s.store.AccountSubtitlePreferences(r.Context(), scope, limit)
	if err != nil {
		writeSubtitlePreferenceError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, ListResponse[AccountSubtitlePreference]{Items: preferences})
}

func (s *Service) accountSubtitlePreferenceGet(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	mediaID, ok := subtitlePreferencePathID(r)
	if !ok {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	read := s.store.AccountSubtitlePreference
	if r.URL.Query().Get("follow_versions") == "1" {
		read = s.store.playbackSubtitlePreference
	}
	preference, err := read(r.Context(), scope, mediaID)
	if err != nil {
		writeSubtitlePreferenceError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, preference)
}

func (s *Service) accountSubtitlePreferencePut(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	mediaID, ok := subtitlePreferencePathID(r)
	if !ok {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	request, err := decodeSubtitlePreferencePutRequest(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	preference, applied, err := s.store.PutAccountSubtitlePreference(r.Context(), scope, mediaID, request)
	if err != nil {
		writeSubtitlePreferenceError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, SubtitlePreferenceMutationResponse{
		Applied: applied, Preference: preference,
	})
}

func (s *Service) accountSubtitlePreferenceDelete(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	mediaID, ok := subtitlePreferencePathID(r)
	if !ok {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	request, err := decodeSubtitlePreferenceDeleteRequest(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	preference, applied, err := s.store.RemoveAccountSubtitlePreference(r.Context(), scope, mediaID, request)
	if err != nil {
		writeSubtitlePreferenceError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, SubtitlePreferenceMutationResponse{
		Applied: applied, Preference: preference,
	})
}

func subtitlePreferencePathID(r *http.Request) (string, bool) {
	mediaID := strings.TrimSpace(r.PathValue("media_id"))
	return mediaID, mediaID != "" && len(mediaID) <= 512 && !strings.Contains(mediaID, "/")
}

func decodeSubtitlePreferencePutRequest(r *http.Request) (SubtitlePreferencePutRequest, error) {
	var wire struct {
		Selection *SubtitleSelection `json:"selection"`
		DelayMS   *int64             `json:"delay_ms"`
		ChangedAt *time.Time         `json:"changed_at"`
		EventID   *string            `json:"event_id"`
	}
	if err := decodeStrictJSON(r, &wire); err != nil {
		return SubtitlePreferencePutRequest{}, err
	}
	missing := make([]string, 0, 4)
	if wire.Selection == nil {
		missing = append(missing, "selection")
	}
	if wire.DelayMS == nil {
		missing = append(missing, "delay_ms")
	}
	if wire.ChangedAt == nil {
		missing = append(missing, "changed_at")
	}
	if wire.EventID == nil {
		missing = append(missing, "event_id")
	}
	if len(missing) != 0 {
		return SubtitlePreferencePutRequest{}, fmt.Errorf("missing required fields: %s", strings.Join(missing, ", "))
	}
	return SubtitlePreferencePutRequest{
		Selection: *wire.Selection,
		DelayMS:   *wire.DelayMS,
		ChangedAt: *wire.ChangedAt,
		EventID:   *wire.EventID,
	}, nil
}

func decodeSubtitlePreferenceDeleteRequest(r *http.Request) (SubtitlePreferenceDeleteRequest, error) {
	var wire struct {
		ChangedAt *time.Time `json:"changed_at"`
		EventID   *string    `json:"event_id"`
	}
	if err := decodeStrictJSON(r, &wire); err != nil {
		return SubtitlePreferenceDeleteRequest{}, err
	}
	missing := make([]string, 0, 2)
	if wire.ChangedAt == nil {
		missing = append(missing, "changed_at")
	}
	if wire.EventID == nil {
		missing = append(missing, "event_id")
	}
	if len(missing) != 0 {
		return SubtitlePreferenceDeleteRequest{}, fmt.Errorf("missing required fields: %s", strings.Join(missing, ", "))
	}
	return SubtitlePreferenceDeleteRequest{ChangedAt: *wire.ChangedAt, EventID: *wire.EventID}, nil
}

func writeSubtitlePreferenceError(w http.ResponseWriter, err error) {
	switch {
	case isTransientStorageError(err):
		w.Header().Set("Retry-After", "1")
		annotateStorageContention(w, err)
		writeErrorMessage(w, http.StatusServiceUnavailable, "subtitle preference storage is temporarily unavailable")
	case errors.Is(err, ErrSubtitlePreferenceMediaNotFound), errors.Is(err, ErrSubtitlePreferenceNotFound):
		writeErrorMessage(w, http.StatusNotFound, err.Error())
	case errors.Is(err, ErrUnsupportedSubtitleMediaType):
		writeErrorMessage(w, http.StatusUnprocessableEntity, err.Error())
	case errors.Is(err, ErrSubtitlePreferenceEventConflict):
		writeErrorMessage(w, http.StatusConflict, err.Error())
	case errors.Is(err, ErrInvalidSubtitlePreference):
		writeErrorMessage(w, http.StatusBadRequest, err.Error())
	default:
		writeError(w, http.StatusInternalServerError, err)
	}
}
