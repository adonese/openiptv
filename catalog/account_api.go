package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"mime"
	"net/http"
	"strings"
	"time"
)

type accountScopeContextKey struct{}

type AccountInteractionBatchResponse struct {
	Results []InteractionResult `json:"results"`
}

type AccountFeedResponse struct {
	GeneratedAt       time.Time     `json:"generated_at"`
	SnapshotID        string        `json:"snapshot_id,omitempty"`
	FeedRevision      string        `json:"feed_revision,omitempty"`
	CatalogGeneration int64         `json:"catalog_generation"`
	AlgorithmVersion  string        `json:"algorithm_version,omitempty"`
	ExpiresAt         *time.Time    `json:"expires_at,omitempty"`
	Stale             bool          `json:"stale"`
	Layout            string        `json:"layout,omitempty"`
	Sections          []FeedSection `json:"sections"`
}

func accountFeedResponse(feed FeedResponse, sections []FeedSection) AccountFeedResponse {
	if sections == nil {
		sections = []FeedSection{}
	}
	return AccountFeedResponse{
		GeneratedAt: feed.GeneratedAt, SnapshotID: feed.SnapshotID,
		FeedRevision: feed.FeedRevision, AlgorithmVersion: feed.AlgorithmVersion,
		CatalogGeneration: feed.CatalogGeneration, ExpiresAt: feed.ExpiresAt,
		Stale: feed.Stale, Sections: sections,
	}
}

type AccountHomeResponse struct {
	ViewingContextVersion int           `json:"viewing_context_version,omitempty"`
	ExperimentArm         string        `json:"experiment_arm,omitempty"`
	SnapshotID            string        `json:"snapshot_id"`
	FeedRevision          string        `json:"feed_revision"`
	CatalogGeneration     int64         `json:"catalog_generation"`
	GeneratedAt           time.Time     `json:"generated_at"`
	ExpiresAt             time.Time     `json:"expires_at"`
	AlgorithmVersion      string        `json:"algorithm_version,omitempty"`
	Stale                 bool          `json:"stale"`
	Layout                string        `json:"layout,omitempty"`
	Sections              []FeedSection `json:"sections"`
}

const homeFallbackFreshness = 5 * time.Minute
const maximumPersonalizedHomeItems = 20
const minimumPersonalizedHomeItems = 2
const personalizedHomePickFreshness = 365 * 24 * time.Hour

func accountHomeResponse(feed FeedResponse, now time.Time) AccountHomeResponse {
	return accountHomeLayoutResponse(feed, now, "")
}

// accountHomeLayoutResponse projects a feed for Home. The browse layout has no
// PERSONALIZED rail and echoes layout so a client can tell that the server
// honored the request.
func accountHomeLayoutResponse(feed FeedResponse, now time.Time, layout string) AccountHomeResponse {
	// Without a recommendation snapshot there is no materialized expiry. Use a
	// bounded freshness window so expires_at remains meaningful while identical
	// refreshes within the window can still receive a 304.
	expiresAt := now.UTC().Truncate(homeFallbackFreshness).Add(homeFallbackFreshness)
	if feed.ExpiresAt != nil {
		expiresAt = *feed.ExpiresAt
	}
	sections := feed.Sections
	if sections == nil {
		sections = []FeedSection{}
	}
	if layout != feedLayoutBrowse {
		sections = personalizedHomeSections(sections, now)
	}
	return AccountHomeResponse{
		SnapshotID: feed.SnapshotID, FeedRevision: feed.FeedRevision,
		CatalogGeneration: feed.CatalogGeneration, GeneratedAt: feed.GeneratedAt,
		ExpiresAt: expiresAt, AlgorithmVersion: feed.AlgorithmVersion,
		Stale: feed.Stale, Layout: layout, Sections: sections,
	}
}

func personalizedHomeSections(sections []FeedSection, now time.Time) []FeedSection {
	var continuation []FeedItem
	picks := make([]FeedItem, 0, maximumPersonalizedHomeItems)
	seenPicks := make(map[string]struct{})
	appendPick := func(item FeedItem, sectionID string) {
		key := item.CanonicalWorkID
		if key == "" {
			key = item.MediaID
		}
		if key == "" {
			return
		}
		if _, duplicate := seenPicks[key]; duplicate {
			return
		}
		seenPicks[key] = struct{}{}
		item.SourceSectionID = sectionID
		picks = append(picks, item)
	}
	for _, section := range sections {
		switch {
		case section.ID == FeedSectionContinuation:
			continuation = section.Items
		case section.ID == strings.ToLower(string(RowNewForYou)):
			for _, item := range section.Items {
				if len(picks) == maximumPersonalizedHomeItems {
					break
				}
				if highQualityNewHomePick(item, now, true) {
					appendPick(item, section.ID)
				}
			}
		}
	}
	for _, section := range sections {
		if len(picks) == maximumPersonalizedHomeItems {
			break
		}
		if section.ID == FeedSectionContinuation || section.Semantic != nil ||
			section.ID == strings.ToLower(string(RowNewForYou)) {
			continue
		}
		for _, item := range section.Items {
			if len(picks) == maximumPersonalizedHomeItems {
				break
			}
			if highQualityNewHomePick(item, now, false) {
				appendPick(item, section.ID)
			}
		}
	}
	if len(picks) == 0 {
		return sections
	}
	items := make([]FeedItem, 0, min(maximumPersonalizedHomeItems, len(continuation)+len(picks)))
	for continuationIndex, pickIndex := 0, 0; len(items) < maximumPersonalizedHomeItems; {
		added := false
		if continuationIndex < len(continuation) {
			item := continuation[continuationIndex]
			item.SourceSectionID = FeedSectionContinuation
			items = append(items, item)
			continuationIndex++
			added = true
		}
		if len(items) < maximumPersonalizedHomeItems && pickIndex < len(picks) {
			items = append(items, picks[pickIndex])
			pickIndex++
			added = true
		}
		if !added {
			break
		}
	}
	if len(items) < minimumPersonalizedHomeItems {
		return sections
	}
	result := make([]FeedSection, 0, len(sections)+1)
	result = append(result, FeedSection{ID: FeedSectionPersonalized, Title: "For You", Items: items})
	return append(result, sections...)
}

func highQualityNewHomePick(item FeedItem, now time.Time, fromNewForYou bool) bool {
	discovery := item.Discovery
	if discovery == nil {
		return fromNewForYou
	}
	quality := discovery.Rating >= 6.5 || discovery.Popularity >= 0.35
	if !quality {
		return false
	}
	if discovery.AddedAt == nil {
		// The dedicated row remains useful for snapshots created before added_at
		// was frozen; fallback ranking rows must prove that they are recent.
		return fromNewForYou
	}
	if now.IsZero() {
		now = time.Now()
	}
	return !discovery.AddedAt.Before(now.UTC().Add(-personalizedHomePickFreshness))
}

func (s *Service) accountAuth(next http.HandlerFunc) http.HandlerFunc {
	return s.authenticatedViewer(func(w http.ResponseWriter, r *http.Request) {
		scope, _ := accountScopeFromRequest(r)
		s.serveAccountHomeMutation(w, r, scope, next)
	})
}

func (s *Service) authenticatedViewer(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		setPrivateNoStore(w)
		if _, supplied := r.URL.Query()["profile_id"]; supplied {
			writeErrorMessage(w, http.StatusBadRequest, "profile_id must not be supplied")
			return
		}
		token, ok := strictBearerCredential(r)
		if !ok || s.accountVerifier == nil {
			writeBearerUnauthorized(w)
			return
		}
		claims, err := s.accountVerifier.Verify(r.Context(), token)
		if err != nil {
			writeCatalogVerificationError(w, r, err)
			return
		}
		if !s.requireCatalogAccess(w, r, claims.Subject) {
			return
		}
		scope, err := s.resolveViewerScope(r, claims.Subject)
		if err != nil {
			writeViewerProfileError(w, err)
			return
		}
		next(w, r.WithContext(context.WithValue(r.Context(), accountScopeContextKey{}, scope)))
	}
}

func (s *Service) legacyPersonalizationAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		setPrivateNoStore(w)
		legacy := s.cfg.LegacyPersonalization
		if !legacy.Enabled || !basicAuthMatches(r, s.cfg.ReadUsername, s.cfg.ReadPassword) {
			writeUnauthorized(w)
			return
		}
		if _, err := explicitDefaultProfileQuery(r); err != nil {
			writeError(w, http.StatusBadRequest, err)
			return
		}
		blocked, err := s.store.LegacyPersonalizationBlocked(r.Context())
		if err != nil {
			writeErrorMessage(w, http.StatusServiceUnavailable, "legacy personalization status is temporarily unavailable")
			return
		}
		if blocked {
			writeUnauthorized(w)
			return
		}
		next(w, r)
	}
}

func accountScopeFromRequest(request *http.Request) (AccountScope, bool) {
	scope, ok := request.Context().Value(accountScopeContextKey{}).(AccountScope)
	return scope, ok && validateAccountScope(scope) == nil
}

func writeBearerUnauthorized(w http.ResponseWriter) {
	w.Header().Set("WWW-Authenticate", `Bearer realm="OpenIPTV", error="invalid_token"`)
	writeErrorMessage(w, http.StatusUnauthorized, "unauthorized")
}

func (s *Service) accountProgressList(w http.ResponseWriter, r *http.Request) {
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
	cursor, err := parseAccountProgressCursor(r.URL.Query().Get("cursor"), scope)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	var snapshot *progressSnapshotRequest
	if r.URL.Query().Get("snapshot") == "1" {
		snapshot = &progressSnapshotRequest{known: r.URL.Query().Get("known_revision")}
	}
	states, nextCursor, err := s.store.accountPlaybackStatesPage(r.Context(), scope, limit, cursor, snapshot)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	if snapshot != nil && snapshot.revision != "" {
		w.Header().Set("Cache-Control", "private, no-store")
		if snapshot.unchanged {
			writeJSON(w, http.StatusOK, map[string]any{"snapshot_revision": snapshot.revision, "unchanged": true})
			return
		}
		writeJSON(w, http.StatusOK, ListResponse[PlaybackState]{
			Items: states, NextCursor: nextCursor, SnapshotRevision: snapshot.revision,
		})
		return
	}
	writeJSON(w, http.StatusOK, ListResponse[PlaybackState]{Items: states, NextCursor: nextCursor})
}

func (s *Service) accountProgressGet(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	mediaID, ok := accountProgressPathID(r)
	if !ok {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	state, err := s.store.AccountPlaybackState(r.Context(), scope, mediaID)
	if err != nil {
		writeProgressError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, state)
}

func (s *Service) accountProgressPut(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	mediaID, ok := accountProgressPathID(r)
	if !ok {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	request, err := decodeProgressMutationRequest(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	state, applied, err := s.store.AccountPutProgress(r.Context(), scope, mediaID, request)
	if err != nil {
		writeProgressError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, ProgressMutationResponse{Applied: applied, State: state})
}

func (s *Service) accountProgressDelete(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	mediaID, ok := accountProgressPathID(r)
	if !ok {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	request, err := decodeRemoveProgressRequest(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	state, applied, err := s.store.AccountRemoveProgress(r.Context(), scope, mediaID, request)
	if err != nil {
		writeProgressError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, ProgressMutationResponse{Applied: applied, State: state})
}

func accountProgressPathID(r *http.Request) (string, bool) {
	mediaID := strings.TrimSpace(r.PathValue("media_id"))
	return mediaID, mediaID != "" && len(mediaID) <= 512 && !strings.Contains(mediaID, "/")
}

func (s *Service) accountInteractions(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	request, err := decodeAccountInteractionJSON(w, r, 128<<10)
	if err != nil {
		writeInteractionDecodeError(w, err)
		return
	}
	response, err := s.store.AccountRecordInteractionBatch(r.Context(), scope, request)
	if err != nil {
		writeInteractionStoreError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, AccountInteractionBatchResponse{Results: response.Results})
}

func decodeAccountInteractionJSON(w http.ResponseWriter, r *http.Request, maximum int64) (InteractionBatchRequest, error) {
	contentType, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || contentType != "application/json" {
		return InteractionBatchRequest{}, errInteractionMediaType
	}
	r.Body = http.MaxBytesReader(w, r.Body, maximum)
	data, err := io.ReadAll(r.Body)
	if err != nil {
		return InteractionBatchRequest{}, err
	}
	var wire struct {
		Events []json.RawMessage `json:"events"`
	}
	if err = decodeStrictAccountJSON(data, &wire); err != nil {
		return InteractionBatchRequest{}, fmt.Errorf("invalid JSON: %w", err)
	}
	request := InteractionBatchRequest{Events: make([]InteractionEvent, len(wire.Events))}
	for index, raw := range wire.Events {
		var fields map[string]json.RawMessage
		if err = json.Unmarshal(raw, &fields); err != nil {
			return InteractionBatchRequest{}, fmt.Errorf("invalid JSON: events[%d]: %w", index, err)
		}
		if _, supplied := fields["profile_id"]; supplied {
			return InteractionBatchRequest{}, fmt.Errorf("events[%d].profile_id must not be supplied", index)
		}
		if err = decodeStrictAccountJSON(raw, &request.Events[index]); err != nil {
			return InteractionBatchRequest{}, fmt.Errorf("invalid JSON: events[%d]: %w", index, err)
		}
	}
	return request, nil
}

func decodeStrictAccountJSON(data []byte, destination any) error {
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(destination); err != nil {
		return err
	}
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		if err == nil {
			return errors.New("multiple JSON values")
		}
		return err
	}
	return nil
}

func writeInteractionDecodeError(w http.ResponseWriter, err error) {
	var maximumBytesError *http.MaxBytesError
	switch {
	case errors.As(err, &maximumBytesError):
		writeError(w, http.StatusRequestEntityTooLarge, err)
	case errors.Is(err, errInteractionMediaType):
		writeError(w, http.StatusUnsupportedMediaType, err)
	default:
		writeError(w, http.StatusBadRequest, err)
	}
}

func writeInteractionStoreError(w http.ResponseWriter, err error) {
	switch {
	case isTransientStorageError(err):
		w.Header().Set("Retry-After", "1")
		annotateStorageContention(w, err)
		writeErrorMessage(w, http.StatusServiceUnavailable, "interaction storage is temporarily unavailable")
	case errors.Is(err, ErrInteractionEventConflict):
		writeError(w, http.StatusConflict, err)
	case errors.Is(err, ErrInteractionUndoTarget):
		writeError(w, http.StatusUnprocessableEntity, err)
	case errors.Is(err, ErrInteractionProfileNotFound):
		writeError(w, http.StatusNotFound, err)
	case errors.Is(err, ErrProgressTargetNotFound):
		writeError(w, http.StatusNotFound, err)
	case errors.Is(err, ErrInvalidInteraction):
		writeError(w, http.StatusBadRequest, err)
	default:
		writeError(w, http.StatusInternalServerError, err)
	}
}

func (s *Service) accountContinueWatching(w http.ResponseWriter, r *http.Request) {
	s.accountFeedSections(w, r, true)
}

func (s *Service) accountRecommendations(w http.ResponseWriter, r *http.Request) {
	s.accountFeedSections(w, r, false)
}

// All authorization and representation dimensions are part of the coalescing key.
// No tokens, shared default-profile identities, or unscoped global response cache.
type accountHomeRequestKey struct {
	Subject, ProfileID, StorageProfileID, ContentType, Layout string
	Limit                                                     int
	IsKids, IncludeLocked                                     bool
}

type accountHomeRepresentation struct {
	Payload []byte
	ETag    string
}

func (s *Service) accountHome(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	limit, err := strictLimitQuery(r, "limit", 30, 50)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	includeLocked, err := strictOptionalQueryBoolWithFallback(r, "include_locked", false)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	contentType, err := strictOptionalFeedContentType(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	layout, err := strictOptionalFeedLayout(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	key := accountHomeRequestKey{
		Subject: scope.Subject, ProfileID: scope.ProfileID, StorageProfileID: scope.StorageProfileID,
		ContentType: contentType, Layout: layout, Limit: limit, IncludeLocked: includeLocked, IsKids: scope.isKids,
	}
	s.accountHomes.remember(key, time.Now())
	representation, hit, err := s.loadAccountHome(r.Context(), key)
	if err != nil {
		switch {
		case r.Context().Err() != nil:
			// The client left; there is no one to answer.
		case errors.Is(err, errInflightCapacity), errors.Is(err, errInflightClosed), errors.Is(err, errHomeChanged),
			// A detached build was cancelled under a client that is still waiting,
			// as at shutdown or tenant teardown.
			errors.Is(err, context.Canceled):
			w.Header().Set("Retry-After", "1")
			writeError(w, http.StatusServiceUnavailable, err)
		case errors.Is(err, context.DeadlineExceeded):
			writeError(w, http.StatusGatewayTimeout, err)
		default:
			writeError(w, http.StatusInternalServerError, err)
		}
		return
	}
	cacheStatus := "MISS"
	if hit {
		cacheStatus = "HIT"
	}
	w.Header().Set("X-OpenIPTV-Home-Cache", cacheStatus)
	payload, etag := representation.Payload, representation.ETag
	w.Header().Set("Cache-Control", "private, max-age=0, must-revalidate")
	w.Header().Set("Vary", "Authorization, "+viewerProfileHeader)
	w.Header().Set("ETag", etag)
	if ifNoneMatchMatches(r.Header.Values("If-None-Match"), etag) {
		w.WriteHeader(http.StatusNotModified)
		return
	}
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(payload)
}

func accountRepresentationETag(scope AccountScope, payload []byte) string {
	hash := sha256.New()
	_, _ = hash.Write([]byte(scope.Subject))
	_, _ = hash.Write([]byte{0})
	_, _ = hash.Write([]byte(scope.ProfileID))
	_, _ = hash.Write([]byte{0})
	_, _ = hash.Write(payload)
	return `"` + hex.EncodeToString(hash.Sum(nil)) + `"`
}

// If-None-Match uses weak comparison for GET and HEAD. Home emits a strong
// validator, but accepting W/ on the request keeps standard HTTP caches and
// clients interoperable.
func ifNoneMatchMatches(values []string, etag string) bool {
	wanted := strings.TrimPrefix(strings.TrimSpace(etag), "W/")
	for _, value := range values {
		for _, candidate := range strings.Split(value, ",") {
			candidate = strings.TrimSpace(candidate)
			if candidate == "*" || strings.TrimPrefix(candidate, "W/") == wanted {
				return true
			}
		}
	}
	return false
}

func (s *Service) accountFeedSections(w http.ResponseWriter, r *http.Request, continuationOnly bool) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	limit, err := strictLimitQuery(r, "limit", 30, 50)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	includeLocked, err := strictOptionalQueryBoolWithFallback(r, "include_locked", false)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	contentType, err := strictOptionalFeedContentType(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	cursorValues := r.URL.Query()["cursor"]
	if len(cursorValues) > 1 {
		writeErrorMessage(w, http.StatusBadRequest, "cursor must be specified once")
		return
	}
	if continuationOnly && len(cursorValues) > 0 {
		writeErrorMessage(w, http.StatusBadRequest, "cursor is supported only for recommendations")
		return
	}
	cursor, err := parseRecommendationCursor(r.URL.Query().Get("cursor"))
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	layout := ""
	if !continuationOnly {
		if layout, err = strictOptionalFeedLayout(r); err != nil {
			writeError(w, http.StatusBadRequest, err)
			return
		}
		if layout == feedLayoutBrowse && len(cursorValues) > 0 {
			writeError(w, http.StatusBadRequest, ErrBrowseLayoutCursor)
			return
		}
	}
	feed, err := s.store.AccountFeed(r.Context(), scope, feedOptions{
		Limit: limit, IncludeLocked: includeLocked, ContentType: contentType,
		RecommendationCursor: cursor, ContinuationOnly: continuationOnly, Layout: layout,
	})
	if err != nil {
		var staleCursor *StaleRecommendationCursorError
		if errors.As(err, &staleCursor) {
			writeJSON(w, http.StatusConflict, map[string]any{
				"error": staleCursor.Error(), "code": "stale_cursor",
			})
			return
		}
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	feed = s.feedWithPlaybackHeaders(feed)
	sections := make([]FeedSection, 0, len(feed.Sections))
	for _, section := range feed.Sections {
		isContinuation := section.ID == FeedSectionContinuation
		if isContinuation == continuationOnly {
			sections = append(sections, section)
		}
	}
	response := accountFeedResponse(feed, sections)
	response.Layout = layout
	writeJSON(w, http.StatusOK, response)
}

func (s *Service) accountFavorites(w http.ResponseWriter, r *http.Request) {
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
	favorites, err := s.store.AccountFavorites(r.Context(), scope, limit)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	for index := range favorites {
		favorites[index].Media = s.mediaWithPlaybackHeaders(favorites[index].Media)
	}
	writeJSON(w, http.StatusOK, ListResponse[AccountFavorite]{Items: favorites})
}

func (s *Service) accountFavoritePut(w http.ResponseWriter, r *http.Request) {
	s.accountFavoriteMutation(w, r, false)
}

func (s *Service) accountFavoriteDelete(w http.ResponseWriter, r *http.Request) {
	s.accountFavoriteMutation(w, r, true)
}

func (s *Service) accountFavoriteMutation(w http.ResponseWriter, r *http.Request, remove bool) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	mediaID := strings.TrimSpace(r.PathValue("media_id"))
	if mediaID == "" || strings.Contains(mediaID, "/") {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	var request FavoriteMutationRequest
	if err := decodeStrictJSON(r, &request); err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	var response FavoriteMutationResponse
	var err error
	if remove {
		response, err = s.store.DeleteAccountFavorite(r.Context(), scope, mediaID, request)
	} else {
		response, err = s.store.PutAccountFavorite(r.Context(), scope, mediaID, request)
	}
	if err != nil {
		writeInteractionStoreError(w, err)
		return
	}
	if response.Favorite != nil {
		response.Favorite.Media = s.mediaWithPlaybackHeaders(response.Favorite.Media)
	}
	writeJSON(w, http.StatusOK, response)
}
