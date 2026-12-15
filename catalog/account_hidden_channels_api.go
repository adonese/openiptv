package main

import (
	"errors"
	"fmt"
	"net/http"
	"strings"
	"time"
)

func (s *Service) accountHiddenChannelList(w http.ResponseWriter, r *http.Request) {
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
	cursorValues := r.URL.Query()["cursor"]
	if len(cursorValues) > 1 {
		writeErrorMessage(w, http.StatusBadRequest, "cursor must be specified once")
		return
	}
	cursor, err := parseAccountHiddenChannelCursor(r.URL.Query().Get("cursor"), scope)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	states, nextCursor, err := s.store.AccountHiddenChannelsPage(
		r.Context(), scope, limit, cursor,
	)
	if err != nil {
		writeHiddenChannelError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, ListResponse[AccountHiddenChannel]{
		Items: states, NextCursor: nextCursor,
	})
}

func (s *Service) accountHiddenChannelGet(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	mediaID, ok := hiddenChannelPathID(r)
	if !ok {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	state, err := s.store.AccountHiddenChannel(r.Context(), scope, mediaID)
	if err != nil {
		writeHiddenChannelError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, state)
}

func (s *Service) accountHiddenChannelPut(w http.ResponseWriter, r *http.Request) {
	s.accountHiddenChannelMutation(w, r, false)
}

func (s *Service) accountHiddenChannelDelete(w http.ResponseWriter, r *http.Request) {
	s.accountHiddenChannelMutation(w, r, true)
}

func (s *Service) accountHiddenChannelMutation(
	w http.ResponseWriter,
	r *http.Request,
	remove bool,
) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	mediaID, ok := hiddenChannelPathID(r)
	if !ok {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	request, err := decodeHiddenChannelMutationRequest(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	var state AccountHiddenChannel
	var applied bool
	if remove {
		state, applied, err = s.store.RemoveAccountHiddenChannel(r.Context(), scope, mediaID, request)
	} else {
		state, applied, err = s.store.PutAccountHiddenChannel(r.Context(), scope, mediaID, request)
	}
	if err != nil {
		writeHiddenChannelError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, HiddenChannelMutationResponse{Applied: applied, State: state})
}

func hiddenChannelPathID(r *http.Request) (string, bool) {
	mediaID := strings.TrimSpace(r.PathValue("media_id"))
	return mediaID, mediaID != "" && len(mediaID) <= 512 && !strings.Contains(mediaID, "/")
}

func decodeHiddenChannelMutationRequest(r *http.Request) (HiddenChannelMutationRequest, error) {
	var wire struct {
		ChangedAt *time.Time `json:"changed_at"`
		EventID   *string    `json:"event_id"`
	}
	if err := decodeStrictJSON(r, &wire); err != nil {
		return HiddenChannelMutationRequest{}, err
	}
	missing := make([]string, 0, 2)
	if wire.ChangedAt == nil {
		missing = append(missing, "changed_at")
	}
	if wire.EventID == nil {
		missing = append(missing, "event_id")
	}
	if len(missing) != 0 {
		return HiddenChannelMutationRequest{}, fmt.Errorf(
			"missing required fields: %s", strings.Join(missing, ", "),
		)
	}
	return HiddenChannelMutationRequest{ChangedAt: *wire.ChangedAt, EventID: *wire.EventID}, nil
}

func writeHiddenChannelError(w http.ResponseWriter, err error) {
	switch {
	case isTransientStorageError(err):
		w.Header().Set("Retry-After", "1")
		annotateStorageContention(w, err)
		writeErrorMessage(w, http.StatusServiceUnavailable, "hidden channel storage is temporarily unavailable")
	case errors.Is(err, ErrHiddenChannelMediaNotFound), errors.Is(err, ErrHiddenChannelStateNotFound):
		writeErrorMessage(w, http.StatusNotFound, err.Error())
	case errors.Is(err, ErrUnsupportedHiddenChannelMediaType):
		writeErrorMessage(w, http.StatusUnprocessableEntity, err.Error())
	case errors.Is(err, ErrHiddenChannelEventConflict):
		writeErrorCode(w, http.StatusConflict, "event_id_conflict", err.Error())
	case errors.Is(err, ErrInvalidHiddenChannel):
		writeErrorMessage(w, http.StatusBadRequest, err.Error())
	default:
		writeError(w, http.StatusInternalServerError, err)
	}
}
