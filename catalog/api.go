package main

import (
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"mime"
	"net/http"
	"strconv"
	"strings"
	"time"
)

func (s *Service) Routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", s.healthz)
	mux.HandleFunc("GET /openapi.yaml", s.openapi)
	mux.HandleFunc("GET /v1/app/releases/latest", s.appReleaseLatest)
	mux.HandleFunc("GET /v1/app/releases/{filename}", s.appReleaseAPK)
	mux.HandleFunc("GET /v1/status", s.readAuth(s.status))
	mux.HandleFunc("GET /v1/catalog", s.readAuth(s.catalogSnapshot))
	mux.HandleFunc("GET /v1/categories", s.readAuth(s.categories))
	mux.HandleFunc("GET /v1/genres", s.readAuth(s.genres))
	mux.HandleFunc("GET /v1/football/fixtures", s.readAuth(s.footballFixtures))
	mux.HandleFunc("GET /v1/football/fixtures/{id}/match", s.readAuth(s.footballMatch))
	mux.HandleFunc("GET /v1/sports/events", s.readAuth(s.sportsEvents))
	mux.HandleFunc("GET /v1/media", s.readAuth(s.mediaList))
	mux.HandleFunc("GET /v1/media/now-next", s.readAuth(s.mediaNowNext))
	mux.HandleFunc("GET /v1/live/directory", s.readAuth(s.liveDirectoryIndex))
	mux.HandleFunc("GET /v1/live/channels", s.readAuth(s.liveChannels))
	mux.HandleFunc("GET /v1/live/channels/{id}", s.readAuth(s.liveChannel))
	mux.HandleFunc("GET /v1/media/{series_id}/versions", s.readAuth(s.seriesVersions))
	mux.HandleFunc("GET /v1/media/{series_id}/episodes/{episode_id}", s.readAuth(s.seriesEpisode))
	mux.HandleFunc("GET /v1/media/", s.readAuth(s.mediaDetail))
	mux.HandleFunc("GET /v1/feed", s.legacyPersonalizationAuth(s.feed))
	mux.HandleFunc("POST /v1/interactions", s.legacyPersonalizationAuth(s.interactions))
	mux.HandleFunc("PUT /v1/progress/", s.legacyPersonalizationAuth(s.progressPut))
	mux.HandleFunc("DELETE /v1/progress/", s.legacyPersonalizationAuth(s.progressDelete))
	mux.HandleFunc("PUT /v1/video-observations/{media_id}", s.readAuth(s.catalogVideoTrackObservationPut))
	mux.HandleFunc("GET /v1/me/search/suggestions", s.accountAuth(s.accountSearchSuggestions))
	mux.HandleFunc("GET /v1/me/devices", s.remoteAuth(s.listTVDevices))
	mux.HandleFunc("PUT /v1/me/devices/{device}", s.remoteAuth(s.registerTVDevice))
	mux.HandleFunc("POST /v1/me/devices/{device}/commands", s.remoteAuth(s.sendTVCommand))
	mux.HandleFunc("GET /v1/me/devices/{device}/commands", s.remoteAuth(s.pollTVCommand))
	mux.HandleFunc("POST /v1/me/devices/{device}/commands/{command}/ack", s.remoteAuth(s.ackTVCommand))
	mux.HandleFunc("GET /v1/me/profiles", s.viewerProfilesAuth(s.viewerProfilesList))
	mux.HandleFunc("POST /v1/me/profiles", s.viewerProfilesAuth(s.viewerProfilesCreate))
	mux.HandleFunc("PATCH /v1/me/profiles/{profile}", s.viewerProfilesAuth(s.viewerProfilesRename))
	mux.HandleFunc("DELETE /v1/me/profiles/{profile}", s.viewerProfilesAuth(s.viewerProfilesDelete))
	mux.HandleFunc("POST /v1/me/search/history", s.accountAuth(s.accountSearchHistoryPost))
	mux.HandleFunc("DELETE /v1/me/search/history", s.accountAuth(s.accountSearchHistoryDelete))
	mux.HandleFunc("GET /v1/me/progress", s.accountAuth(s.accountProgressList))
	mux.HandleFunc("GET /v1/me/progress/{media_id}", s.accountAuth(s.accountProgressGet))
	mux.HandleFunc("PUT /v1/me/progress/{media_id}", s.accountAuth(s.accountProgressPut))
	mux.HandleFunc("DELETE /v1/me/progress/{media_id}", s.accountAuth(s.accountProgressDelete))
	mux.HandleFunc("GET /v1/me/subtitle-preferences", s.accountAuth(s.accountSubtitlePreferenceList))
	mux.HandleFunc("GET /v1/me/vod-preferences/{media_id}", s.authenticatedViewer(s.vodPreferencesGet))
	mux.HandleFunc("PUT /v1/me/vod-preferences/{media_id}/audio", s.authenticatedViewer(s.vodAudioPut))
	mux.HandleFunc("GET /v1/me/subtitle-preferences/{media_id}", s.accountAuth(s.accountSubtitlePreferenceGet))
	mux.HandleFunc("PUT /v1/me/subtitle-preferences/{media_id}", s.accountAuth(s.accountSubtitlePreferencePut))
	mux.HandleFunc("DELETE /v1/me/subtitle-preferences/{media_id}", s.accountAuth(s.accountSubtitlePreferenceDelete))
	mux.HandleFunc("GET /v1/me/subtitle-translations", s.accountAuth(s.accountSubtitleTranslationList))
	mux.HandleFunc("POST /v1/me/subtitle-translations", s.accountAuth(s.accountSubtitleTranslationCreate))
	mux.HandleFunc("GET /v1/me/subtitle-translations/cues", s.accountAuth(s.accountSubtitleTranslationCuesGet))
	mux.HandleFunc("POST /v1/me/subtitle-translations/cues", s.accountAuth(s.accountSubtitleTranslationCuesPost))
	mux.HandleFunc("GET /v1/me/subtitle-translations/{id}", s.accountAuth(s.accountSubtitleTranslationGet))
	mux.HandleFunc("GET /v1/me/subtitle-translations/{id}/content", s.accountAuth(s.accountSubtitleTranslationContent))
	mux.HandleFunc("GET /v1/me/subtitle-search", s.accountAuth(s.accountSubtitleSearch))
	mux.HandleFunc("GET /v1/me/subtitle-files/{file_id}", s.accountAuth(s.accountSubtitleFile))
	mux.HandleFunc("GET /v1/me/hidden-channels", s.accountAuth(s.accountHiddenChannelList))
	mux.HandleFunc("GET /v1/me/hidden-channels/{media_id}", s.accountAuth(s.accountHiddenChannelGet))
	mux.HandleFunc("PUT /v1/me/hidden-channels/{media_id}", s.accountAuth(s.accountHiddenChannelPut))
	mux.HandleFunc("DELETE /v1/me/hidden-channels/{media_id}", s.accountAuth(s.accountHiddenChannelDelete))
	for _, method := range []string{"GET", "POST", "PUT", "DELETE"} {
		mux.HandleFunc(method+" /v1/me/viewing-context", s.authenticatedViewer(s.accountViewingContext))
	}
	mux.HandleFunc("PUT /v1/me/video-observations/{media_id}", s.accountAuth(s.accountVideoTrackObservationPut))
	mux.HandleFunc("POST /v1/me/interactions", s.accountAuth(s.accountInteractions))
	mux.HandleFunc("POST /v1/me/sync", s.accountAuth(s.accountSync))
	mux.HandleFunc("GET /v1/me/stream-observations", s.streamObservationAuth(s.accountStreamObservationsGet))
	mux.HandleFunc("POST /v1/me/stream-observations", s.streamObservationAuth(s.accountStreamObservationsPost))
	mux.HandleFunc("POST /v1/me/playback-sessions", s.streamObservationAuth(s.accountPlaybackSessionsPost))
	mux.HandleFunc("GET /v1/me/continue-watching", s.accountAuth(s.accountContinueWatching))
	mux.HandleFunc("GET /v1/me/recommendations", s.accountAuth(s.accountRecommendations))
	mux.HandleFunc("GET /v1/me/home", s.accountAuth(s.accountHome))
	mux.HandleFunc("GET /v1/me/favorites", s.accountAuth(s.accountFavorites))
	mux.HandleFunc("PUT /v1/me/favorites/{media_id}", s.accountAuth(s.accountFavoritePut))
	mux.HandleFunc("DELETE /v1/me/favorites/{media_id}", s.accountAuth(s.accountFavoriteDelete))
	mux.HandleFunc("POST /admin/sync", s.adminAuth(s.adminSync))
	mux.HandleFunc("POST /admin/checks/run", s.adminAuth(s.adminChecksRun))
	mux.HandleFunc("POST /admin/guide/refresh", s.adminAuth(s.adminGuideRefresh))
	mux.HandleFunc("POST /admin/provider-account/refresh", s.adminAuth(s.adminProviderAccountRefresh))
	mux.HandleFunc("GET /admin/stream-observations/summary", s.adminAuth(s.adminStreamObservationSummary))
	mux.HandleFunc("GET /admin/playback-sessions/summary", s.adminAuth(s.adminPlaybackSessionSummary))
	mux.HandleFunc("GET /admin/workflows", s.adminAuth(s.adminWorkflowJobs))
	mux.HandleFunc("POST /admin/workflows/{id}/requeue", s.adminAuth(s.adminWorkflowRequeue))
	mux.HandleFunc("GET /admin/episode-metadata/backfill", s.adminAuth(s.adminEpisodeMetadataBackfill))
	mux.HandleFunc("POST /admin/episode-metadata/backfill", s.adminAuth(s.adminEpisodeMetadataBackfill))
	if s.cfg.StreamProbes.Enabled {
		mux.HandleFunc("POST /internal/v1/stream-probes/warm", s.streamProbeAuth(s.streamProbeWarm))
		mux.HandleFunc("POST /internal/v1/stream-probes/warm-movie", s.streamProbeAuth(s.streamProbeWarmMovie))
		mux.HandleFunc("POST /internal/v1/stream-probes/claim", s.streamProbeAuth(s.streamProbeClaim))
		mux.HandleFunc("POST /internal/v1/stream-probes/complete", s.streamProbeAuth(s.streamProbeComplete))
	}
	return requestDiagnostics(personalizedNoStore(jsonMuxErrors(mux)))
}

func jsonMuxErrors(mux *http.ServeMux) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, pattern := mux.Handler(r)
		if pattern != "" {
			// ServeMux.ServeHTTP, unlike Handler, populates wildcard path values
			// before dispatching the selected handler.
			mux.ServeHTTP(w, r)
			return
		}
		allowed := make([]string, 0, 5)
		for _, method := range []string{http.MethodGet, http.MethodPost, http.MethodPut, http.MethodDelete, http.MethodPatch} {
			candidate := r.Clone(r.Context())
			candidate.Method = method
			_, candidatePattern := mux.Handler(candidate)
			if candidatePattern == "" {
				continue
			}
			allowed = append(allowed, method)
			if method == http.MethodGet {
				allowed = append(allowed, http.MethodHead)
			}
		}
		if len(allowed) != 0 {
			w.Header().Set("Allow", strings.Join(allowed, ", "))
			writeErrorMessage(w, http.StatusMethodNotAllowed, "method not allowed")
			return
		}
		writeErrorMessage(w, http.StatusNotFound, "not found")
	})
}

// Personalized responses default to no-store. Home deliberately replaces this
// with private revalidation after authentication so its account-scoped ETag is
// usable. Keep the default outside authentication so 401/405 responses on the
// same paths carry the restrictive policy too.
func personalizedNoStore(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/v1/feed" || r.URL.Path == "/v1/interactions" ||
			strings.HasPrefix(r.URL.Path, "/v1/progress/") ||
			strings.HasPrefix(r.URL.Path, "/v1/video-observations/") ||
			strings.HasPrefix(r.URL.Path, "/v1/me/") ||
			r.URL.Path == "/admin/stream-observations/summary" ||
			r.URL.Path == "/admin/playback-sessions/summary" {
			setPrivateNoStore(w)
		}
		next.ServeHTTP(w, r)
	})
}

func (s *Service) openapi(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "application/yaml; charset=utf-8")
	w.WriteHeader(http.StatusOK)
	_, _ = w.Write(openAPISpec)
}

func (s *Service) healthz(w http.ResponseWriter, r *http.Request) {
	if err := r.Context().Err(); err != nil {
		writeError(w, http.StatusServiceUnavailable, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
}

func (s *Service) status(w http.ResponseWriter, r *http.Request) {
	if scope, ok := accountScopeFromRequest(r); ok {
		s.accountCatalogStatus(w, r, scope)
		return
	}
	provider, err := s.store.Provider(r.Context())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	counts, healthCounts, err := s.store.Counts(r.Context())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	workflowCounts, err := s.store.WorkflowCounts(r.Context())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	interactionCounts, err := s.store.InteractionCounts(r.Context())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	recommendationEngagement, err := s.store.RecommendationEngagementStatus(r.Context())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	now := time.Now().UTC().Truncate(time.Millisecond)
	metadataCounts, err := s.store.MetadataPersistenceCounts(r.Context(), now)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	metadataSources, err := s.store.MetadataSourceStatuses(r.Context(), now)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	recommendationStatus, err := s.store.RecommendationSnapshotStatus(r.Context(), defaultProfileID, now)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	skipDBSnapshot, err := s.store.SkipDBSnapshot(r.Context())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	var recommendationPipelineStatus *RecommendationPipelineStatus
	if provider != nil {
		status, statusErr := s.store.RecommendationPipelineStatusForProfile(
			r.Context(), defaultProfileID, provider.ID,
		)
		if statusErr != nil {
			writeError(w, http.StatusInternalServerError, statusErr)
			return
		}
		recommendationPipelineStatus = &status
	}
	statusProvider := provider
	if provider != nil {
		copy := *provider
		copy.BaseURL = statusSafeUpstreamOrigin(provider.BaseURL)
		statusProvider = &copy
	}
	lastRun, err := s.store.LastSyncRun(r.Context())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	writeJSON(w, http.StatusOK, StatusResponse{
		Provider:                 statusProvider,
		Counts:                   counts,
		HealthCounts:             healthCounts,
		WorkflowCounts:           workflowCounts,
		InteractionCounts:        interactionCounts,
		MetadataCounts:           metadataCounts,
		MetadataSources:          metadataSources,
		Recommendation:           recommendationStatus,
		RecommendationPipeline:   recommendationPipelineStatus,
		RecommendationEngagement: recommendationEngagement,
		SkipDB:                   skipDBSnapshot,
		SyncRunning:              s.syncRunning.Load(),
		ChecksRunning:            s.checksRunning.Load(),
		LastSyncRun:              lastRun,
		ProviderAccount:          s.cachedProviderAccount(r.Context()),
		Guide:                    s.publishedGuide(r.Context()),
		Features:                 catalogFeatures,
		Config: map[string]string{
			"sync_interval":                    s.cfg.SyncInterval.String(),
			"validate_interval":                s.cfg.ValidateInterval.String(),
			"validate_timeout":                 s.cfg.ValidateTimeout.String(),
			"minimum_catalog_retained_ratio":   formatMinimumCatalogRetainedRatio(s.cfg.MinimumCatalogRetainedRatio),
			"recommendation_refresh_interval":  recommendationRefreshBucket.String(),
			"recommendation_snapshot_lifetime": recommendationSnapshotLifetime.String(),
			"recommendation_ai_enabled":        strconv.FormatBool(s.cfg.Recommendations.AIReranker.Enabled),
			"recommendation_ai_model":          s.cfg.Recommendations.AIReranker.Model,
			"tmdb_discovery_enabled":           strconv.FormatBool(s.cfg.MetadataEnrichment.TMDB.DiscoveryEnabled()),
			"tmdb_episode_metadata_enabled":    strconv.FormatBool(s.cfg.MetadataEnrichment.TMDB.EpisodesEnabled()),
		},
	})
}

func (s *Service) adminWorkflowJobs(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	limit, err := strictLimitQuery(r, "limit", 50, 200)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	state := WorkflowJobState(strings.ToUpper(strings.TrimSpace(r.URL.Query().Get("state"))))
	if state == "" {
		state = WorkflowJobDead
	}
	if !validWorkflowState(state) {
		writeErrorMessage(w, http.StatusBadRequest, "state must be PENDING, LEASED, RETRY_WAIT, SUCCEEDED, or DEAD")
		return
	}
	jobs, err := s.store.WorkflowJobs(r.Context(), state, limit)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	writeJSON(w, http.StatusOK, ListResponse[WorkflowJobSummary]{Items: jobs})
}

// adminEpisodeMetadataBackfill reports or changes the persisted TMDB episode
// metadata backfill cursor. POST takes action=start|pause|restart; the serving
// process advances a running backfill only while the feature is enabled.
func (s *Service) adminEpisodeMetadataBackfill(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	if r.Method == http.MethodPost {
		values := r.URL.Query()["action"]
		if len(values) != 1 {
			writeErrorMessage(w, http.StatusBadRequest, "action must be start, pause, or restart")
			return
		}
		action := strings.TrimSpace(values[0])
		switch action {
		case EpisodeBackfillActionStart, EpisodeBackfillActionPause, EpisodeBackfillActionRestart:
		default:
			writeErrorMessage(w, http.StatusBadRequest, "action must be start, pause, or restart")
			return
		}
		if err := s.store.ApplyEpisodeMetadataBackfillAction(r.Context(), action, time.Now()); err != nil {
			writeError(w, http.StatusInternalServerError, err)
			return
		}
	}
	status, err := s.store.EpisodeMetadataBackfillStatus(
		r.Context(), s.cfg.MetadataEnrichment.TMDB.EpisodesEnabled(), time.Now(),
	)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	writeJSON(w, http.StatusOK, status)
}

func (s *Service) adminWorkflowRequeue(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	jobID, err := strconv.ParseInt(strings.TrimSpace(r.PathValue("id")), 10, 64)
	if err != nil || jobID <= 0 {
		writeErrorMessage(w, http.StatusBadRequest, "workflow job id must be a positive integer")
		return
	}
	// Reject indeterminate/chunked bodies too; this command has no body contract.
	if r.ContentLength != 0 {
		writeErrorMessage(w, http.StatusBadRequest, "workflow requeue request must not contain a body")
		return
	}
	if err := s.store.RequeueDeadWorkflowJob(r.Context(), jobID, time.Now().UTC()); err != nil {
		if errors.Is(err, ErrWorkflowLeaseLost) {
			writeErrorMessage(w, http.StatusConflict, "workflow job is not dead")
			return
		}
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"job_id": jobID, "requeued": true})
}

func (s *Service) categories(w http.ResponseWriter, r *http.Request) {
	typ := normalizeType(r.URL.Query().Get("type"))
	if r.URL.Query().Get("type") != "" && typ == "" {
		writeErrorMessage(w, http.StatusBadRequest, "invalid type")
		return
	}
	includeLocked := queryBool(r, "include_locked", true)
	includeStale := queryBool(r, "include_stale", false)
	expectedGeneration, err := optionalCatalogGenerationQuery(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	categories, generation, err := s.store.ListCategories(r.Context(), typ, includeLocked, includeStale)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	if expectedGeneration != nil && *expectedGeneration != generation {
		writeCatalogGenerationConflict(w, generation)
		return
	}
	writeJSON(w, http.StatusOK, ListResponse[Category]{Items: categories, CatalogGeneration: &generation})
}

// genres lists the movie or series genres with the number of works
// /v1/media?type=..&genre=.. would list for each.
func browseIncludesLocked(r *http.Request) bool {
	scope, _ := accountScopeFromRequest(r)
	return !scope.isKids && queryBool(r, "include_locked", true)
}

func (s *Service) genres(w http.ResponseWriter, r *http.Request) {
	typ := normalizeType(r.URL.Query().Get("type"))
	if typ != ContentMovie && typ != ContentSeries {
		writeErrorMessage(w, http.StatusBadRequest, "type must be MOVIE or SERIES")
		return
	}
	items, generation, err := s.store.ListMediaGenres(r.Context(), typ, browseIncludesLocked(r))
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	writeJSON(w, http.StatusOK, ListResponse[MediaGenreCount]{Items: items, CatalogGeneration: &generation})
}

func (s *Service) footballFixtures(w http.ResponseWriter, r *http.Request) {
	now := time.Now().UTC().Truncate(time.Millisecond)
	from, err := optionalTimeQuery(r, "from", now.Add(-6*time.Hour))
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	to, err := optionalTimeQuery(r, "to", now.Add(14*24*time.Hour))
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	if !to.After(from) {
		writeErrorMessage(w, http.StatusBadRequest, "to must be after from")
		return
	}
	if to.Sub(from) > 31*24*time.Hour {
		writeErrorMessage(w, http.StatusBadRequest, "fixture window cannot exceed 31 days")
		return
	}
	leagueID := strings.TrimSpace(r.URL.Query().Get("league_id"))
	if leagueID != "" && (len([]byte(leagueID)) > 256 || footballLeagueID(leagueID) != leagueID) {
		writeErrorMessage(w, http.StatusBadRequest, "league_id must be a normalized league identifier")
		return
	}
	ctx, cancel := context.WithTimeout(r.Context(), sportsListTimeout)
	defer cancel()
	items, err := s.store.ListFootballFixtures(ctx, from, to, maximumFootballFixtures)
	if err != nil {
		writeSportsListError(w, err)
		return
	}
	if err := s.attachFixtureGuideChannels(ctx, items, now); err != nil && ctx.Err() == nil {
		// Channel links are an enhancement; fixtures stay useful without them.
		log.Printf("fixture guide channels unavailable: %v", redactError(err))
	}
	if ctx.Err() == nil {
		s.attachListedBroadcasts(ctx, items, now)
	}
	if err := ctx.Err(); err != nil {
		writeSportsListError(w, err)
		return
	}
	if leagueID != "" {
		filtered := make([]FootballFixture, 0, len(items))
		for _, item := range items {
			if item.LeagueID == leagueID {
				filtered = append(filtered, item)
			}
		}
		items = filtered
	}
	writeJSON(w, http.StatusOK, FootballFixturesResponse{Items: items, GeneratedAt: now})
}

func optionalTimeQuery(r *http.Request, name string, fallback time.Time) (time.Time, error) {
	raw := strings.TrimSpace(r.URL.Query().Get(name))
	if raw == "" {
		return fallback.UTC(), nil
	}
	value, err := time.Parse(time.RFC3339, raw)
	if err != nil {
		return time.Time{}, fmt.Errorf("%s must be RFC3339", name)
	}
	return value.UTC(), nil
}

func (s *Service) catalogSnapshot(w http.ResponseWriter, r *http.Request) {
	typ := normalizeType(r.URL.Query().Get("type"))
	if r.URL.Query().Get("type") != "" && typ == "" {
		writeErrorMessage(w, http.StatusBadRequest, "invalid type")
		return
	}
	sortMode, err := parseMediaSort(r.URL.Query().Get("sort"))
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	health, err := validateHealth(r.URL.Query().Get("health"))
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	limit, err := strictLimitQuery(r, "limit", 100, 500)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	includeLocked := queryBool(r, "include_locked", true)
	expectedGeneration, err := optionalCatalogGenerationQuery(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	categoryID := strings.TrimSpace(r.URL.Query().Get("category_id"))
	query := strings.TrimSpace(r.URL.Query().Get("q"))
	categoryPrefix, err := categoryPrefixQuery(r, typ, categoryID)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	guideFilter, ok := s.mediaGuideFilter(w, r, typ)
	if !ok {
		return
	}
	perCategory := 0
	if _, present := r.URL.Query()["per_category"]; present {
		if perCategory, err = strictLimitQuery(r, "per_category", 0, maxMediaPerCategory); err != nil {
			writeError(w, http.StatusBadRequest, err)
			return
		}
		if query != "" || categoryID != "" {
			writeError(w, http.StatusBadRequest, errPerCategoryWithQuery)
			return
		}
	}
	snapshot, err := s.store.ReadCatalogSnapshot(r.Context(), CatalogSnapshotOptions{
		CategoryType: typ, CategoryIncludeLocked: includeLocked,
		Media: ListMediaOptions{
			Type: typ, CategoryID: categoryID, CategoryPrefix: categoryPrefix, PerCategory: perCategory,
			Query: query, Health: health, Guide: guideFilter,
			Sort: sortMode, Limit: limit, IncludeLocked: includeLocked,
			IncludeStale: queryBool(r, "include_stale", false),
		},
	})
	if err != nil {
		if errors.Is(err, context.Canceled) {
			return // the client left; a 500 would only count it as a server failure
		}
		log.Printf("event=catalog_snapshot_failed type=%q error=%q", typ, redactError(err))
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	if expectedGeneration != nil && *expectedGeneration != snapshot.CatalogGeneration {
		writeCatalogGenerationConflict(w, snapshot.CatalogGeneration)
		return
	}
	s.overlayCachedVODDetails(r.Context(), snapshot.Media)
	writeJSON(w, http.StatusOK, CatalogSnapshotResponse{
		CatalogGeneration: snapshot.CatalogGeneration,
		Categories:        snapshot.Categories,
		Media: ListResponse[Media]{
			Items: s.mediaListWithPlaybackHeaders(snapshot.Media), NextCursor: snapshot.NextCursor,
			CatalogGeneration: &snapshot.CatalogGeneration,
		},
	})
}

func (s *Service) mediaList(w http.ResponseWriter, r *http.Request) {
	typ := normalizeType(r.URL.Query().Get("type"))
	if r.URL.Query().Get("type") != "" && typ == "" {
		writeErrorMessage(w, http.StatusBadRequest, "invalid type")
		return
	}
	sortMode, err := parseMediaSort(r.URL.Query().Get("sort"))
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	health, err := validateHealth(r.URL.Query().Get("health"))
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	cursor, err := parseMediaCursor(r.URL.Query().Get("cursor"))
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	expectedGeneration, err := optionalCatalogGenerationQuery(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	if expectedGeneration != nil {
		if cursor.generation != nil && *cursor.generation != *expectedGeneration {
			writeErrorMessage(w, http.StatusBadRequest, "cursor and catalog_generation do not match")
			return
		}
		cursor.generation = expectedGeneration
	}
	categoryID := strings.TrimSpace(r.URL.Query().Get("category_id"))
	categoryPrefix, err := categoryPrefixQuery(r, typ, categoryID)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	guideFilter, ok := s.mediaGuideFilter(w, r, typ)
	if !ok {
		return
	}
	genre := strings.TrimSpace(r.URL.Query().Get("genre"))
	if genre != "" && !mediaGenreKnown(genre) {
		writeError(w, http.StatusBadRequest, fmt.Errorf("invalid genre %q", genre))
		return
	}
	if genre != "" && typ == ContentLive {
		writeErrorMessage(w, http.StatusBadRequest, "genre applies to MOVIE and SERIES")
		return
	}
	items, next, generation, err := s.store.ListMedia(r.Context(), ListMediaOptions{
		Type:             typ,
		Genre:            genre,
		Guide:            guideFilter,
		CategoryID:       categoryID,
		CategoryPrefix:   categoryPrefix,
		Query:            strings.TrimSpace(r.URL.Query().Get("q")),
		Health:           health,
		Sort:             sortMode,
		Limit:            parseLimit(r.URL.Query().Get("limit"), 100),
		Offset:           cursor.offset,
		CursorGeneration: cursor.generation,
		CursorVersion:    cursor.version,
		CursorOrdering:   cursor.orderingBinding,
		IncludeLocked:    browseIncludesLocked(r),
		IncludeStale:     queryBool(r, "include_stale", false),
	})
	if err != nil {
		var staleCursor *StaleMediaCursorError
		if errors.As(err, &staleCursor) {
			writeJSON(w, http.StatusConflict, map[string]any{
				"error":              staleCursor.Error(),
				"code":               "stale_cursor",
				"catalog_generation": staleCursor.ActiveGeneration,
			})
			return
		}
		if r.Context().Err() != nil {
			// Search drops each request when the viewer types on; the query then
			// fails as canceled or on a finished transaction. Not a server failure.
			return
		}
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	s.overlayCachedVODDetails(r.Context(), items)
	if strings.TrimSpace(r.URL.Query().Get("q")) != "" {
		s.enqueueSeriesStreamProbeRequest(items, streamProbeSearchPriority)
	}
	writeJSON(w, http.StatusOK, ListResponse[Media]{Items: s.mediaListWithPlaybackHeaders(items), NextCursor: next, CatalogGeneration: &generation})
}

func optionalCatalogGenerationQuery(r *http.Request) (*int64, error) {
	values, present := r.URL.Query()["catalog_generation"]
	if !present {
		return nil, nil
	}
	if len(values) != 1 {
		return nil, errors.New("catalog_generation must be specified once")
	}
	value, err := strconv.ParseInt(strings.TrimSpace(values[0]), 10, 64)
	if err != nil || value < 0 {
		return nil, errors.New("catalog_generation must be a non-negative integer")
	}
	return &value, nil
}

func writeCatalogGenerationConflict(w http.ResponseWriter, activeGeneration int64) {
	writeJSON(w, http.StatusConflict, map[string]any{
		"error":              "catalog changed; refresh categories and the first media page",
		"code":               "stale_catalog_generation",
		"catalog_generation": activeGeneration,
	})
}

func (s *Service) mediaDetail(w http.ResponseWriter, r *http.Request) {
	tail := strings.TrimPrefix(r.URL.Path, "/v1/media/")
	tail = strings.Trim(tail, "/")
	if tail == "" {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	if strings.HasSuffix(tail, "/episodes") {
		id := strings.TrimSuffix(tail, "/episodes")
		id = strings.TrimSuffix(id, "/")
		s.seriesEpisodes(w, r, id)
		return
	}
	if strings.HasSuffix(tail, "/programs") {
		id := strings.TrimSuffix(tail, "/programs")
		id = strings.TrimSuffix(id, "/")
		s.mediaPrograms(w, r, id)
		return
	}
	if strings.HasSuffix(tail, "/catchup") {
		id := strings.TrimSuffix(tail, "/catchup")
		id = strings.TrimSuffix(id, "/")
		s.mediaCatchup(w, r, id)
		return
	}
	if strings.HasSuffix(tail, "/segments") {
		id := strings.TrimSuffix(tail, "/segments")
		id = strings.TrimSuffix(id, "/")
		s.episodeSegments(w, r, id)
		return
	}
	if strings.HasSuffix(tail, "/tracks") {
		id := strings.TrimSuffix(tail, "/tracks")
		id = strings.TrimSuffix(id, "/")
		s.episodeStreamTracks(w, r, id)
		return
	}
	if strings.HasSuffix(tail, "/epg") {
		id := strings.TrimSuffix(tail, "/epg")
		id = strings.TrimSuffix(id, "/")
		s.mediaPrograms(w, r, id)
		return
	}
	media, err := s.store.MediaByID(r.Context(), tail)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	if media == nil {
		writeErrorMessage(w, http.StatusNotFound, "media not found")
		return
	}
	if media.Type == ContentMovie {
		s.serveMovieDetail(w, r, media)
		return
	}
	s.writeMediaDetail(w, r, media)
}

func (s *Service) writeMediaDetail(w http.ResponseWriter, r *http.Request, media *Media) {
	items := []Media{*media}
	if err := s.store.annotateMediaExactWork(r.Context(), items); err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	media.ExactWork = items[0].ExactWork
	writeJSON(w, http.StatusOK, s.mediaWithPlaybackHeaders(media))
}

func (s *Service) seriesEpisodes(w http.ResponseWriter, r *http.Request, id string) {
	// Age schedules maintenance; it does not invalidate a complete, source-bound
	// episode collection. A newer provider listing revision is revalidated in
	// the background while the stored collection is served. Only an explicit
	// refresh/failed-playback repair, or a missing or incomplete collection,
	// waits for the provider, and those still fall back to a complete snapshot.
	refresh := false
	if values, found := r.URL.Query()["refresh"]; found {
		if len(values) != 1 || (values[0] != "true" && values[0] != "false") {
			writeErrorMessage(w, http.StatusBadRequest, "refresh must be true or false")
			return
		}
		refresh = values[0] == "true"
	}
	media, err := s.store.MediaByID(r.Context(), id)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	if media == nil {
		writeErrorMessage(w, http.StatusNotFound, "media not found")
		return
	}
	if media.Type != ContentSeries {
		writeErrorMessage(w, http.StatusBadRequest, "media is not a series")
		return
	}
	cached, complete, err := s.store.seriesEpisodesWithExactWork(r.Context(), *media, 0)
	if err != nil {
		writeSeriesEpisodeReadError(w, err)
		return
	}
	if complete && !refresh {
		// Cached reads must not acquire workflow/identity write locks. Enrichment
		// is queued when a collection is populated and by background maintenance.
		if err := s.attachEpisodeDetails(r.Context(), cached.Items); err != nil {
			writeError(w, http.StatusInternalServerError, err)
			return
		}
		if cached.NeedsRefresh {
			s.revalidateSeriesEpisodes(r.Context(), *media)
			w.Header().Set("Warning", revalidatingEpisodeWarning)
			w.Header().Set(episodeCacheHeader, "stale")
		} else {
			w.Header().Set(episodeCacheHeader, "hit")
		}
		cached.Items = s.episodesWithPlaybackHeaders(cached.Items)
		writeJSON(w, http.StatusOK, cached)
		return
	}
	response, err := s.loadSeriesEpisodes(r.Context(), *media, refresh)
	if err != nil {
		if errors.Is(err, context.Canceled) {
			return
		}
		if errors.Is(err, errInflightCapacity) || errors.Is(err, errInflightClosed) {
			w.Header().Set("Retry-After", "1")
			writeErrorMessage(w, http.StatusServiceUnavailable, "episode details are temporarily unavailable")
			return
		}
		var upstreamErr *UpstreamError
		if !errors.As(err, &upstreamErr) {
			writeError(w, http.StatusInternalServerError, err)
			return
		}
		cached, complete, cacheErr := s.store.seriesEpisodesWithExactWork(r.Context(), *media, 0)
		if cacheErr != nil {
			writeSeriesEpisodeReadError(w, cacheErr)
			return
		}
		if complete {
			if err := s.attachEpisodeDetails(r.Context(), cached.Items); err != nil {
				writeError(w, http.StatusInternalServerError, err)
				return
			}
			w.Header().Set("Warning", staleEpisodeWarning)
			w.Header().Set(episodeCacheHeader, "stale")
			cached.Items = s.episodesWithPlaybackHeaders(cached.Items)
			writeJSON(w, http.StatusOK, cached)
			return
		}
		writeUpstreamError(w, "series_episodes", err)
		return
	}
	if response.CacheHit {
		w.Header().Set(episodeCacheHeader, "hit")
	}
	current, complete, err := s.store.seriesEpisodesWithExactWork(r.Context(), *media, 0)
	if err != nil {
		writeSeriesEpisodeReadError(w, err)
		return
	}
	if !complete {
		writeSeriesEpisodeReadError(w, errEpisodeSnapshotSourceChanged)
		return
	}
	// The refresh worker prepared its shared result before publication. Re-read
	// the durable collection for one coherent root proof, then attach its segments.
	if err := s.attachEpisodeDetails(r.Context(), current.Items); err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	current.Items = s.episodesWithPlaybackHeaders(current.Items)
	writeJSON(w, http.StatusOK, current)
}

func writeSeriesEpisodeReadError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, ErrProgressTargetNotFound):
		writeErrorMessage(w, http.StatusNotFound, "media not found")
	case errors.Is(err, ErrUnsupportedProgressType):
		writeErrorMessage(w, http.StatusBadRequest, "media is not a series")
	case errors.Is(err, errEpisodeSnapshotSourceChanged):
		w.Header().Set("Retry-After", "1")
		writeErrorMessage(w, http.StatusServiceUnavailable, "episode details changed while loading")
	default:
		writeError(w, http.StatusInternalServerError, err)
	}
}

// seriesEpisode serves one already-discovered episode without loading and
// serializing its entire parent series. Episode IDs are accepted only when the
// current durable snapshot binds them to the requested parent series.
func (s *Service) seriesEpisode(w http.ResponseWriter, r *http.Request) {
	seriesID := strings.TrimSpace(r.PathValue("series_id"))
	episodeID := strings.TrimSpace(r.PathValue("episode_id"))
	if seriesID == "" || episodeID == "" || len(seriesID) > 512 || len(episodeID) > 512 ||
		strings.Contains(seriesID, "/") || strings.Contains(episodeID, "/") {
		writeErrorCode(w, http.StatusNotFound, "episode_not_found", "episode not found")
		return
	}
	episode, err := s.store.seriesEpisodeWithExactWork(r.Context(), seriesID, episodeID)
	if errors.Is(err, ErrProgressTargetNotFound) {
		writeErrorCode(w, http.StatusNotFound, "series_not_found", "series not found")
		return
	}
	if errors.Is(err, ErrUnsupportedProgressType) {
		writeErrorMessage(w, http.StatusBadRequest, "media is not a series")
		return
	}
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	if episode == nil {
		writeErrorCode(w, http.StatusNotFound, "episode_not_found", "episode not found")
		return
	}
	items := []Episode{*episode}
	if err := s.attachEpisodeDetails(r.Context(), items); err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	writeJSON(w, http.StatusOK, s.episodeWithPlaybackHeaders(&items[0]))
}

// attachEpisodeDetails adds read-time enrichment to episodes that are about to
// be serialized. Display metadata and filler labels are best-effort: a failure
// there never fails an otherwise playable episode response.
func (s *Service) attachEpisodeDetails(ctx context.Context, episodes []Episode) error {
	if err := s.store.AttachMediaSegments(ctx, episodes); err != nil {
		return err
	}
	if err := s.store.AttachAnimeFillerLabels(ctx, episodes); err != nil {
		log.Printf("anime filler label attach failed: %v", redactError(err))
	}
	if s.cfg.MetadataEnrichment.TMDB.EpisodesEnabled() {
		if err := s.store.AttachEpisodeExternalMetadata(ctx, episodes, time.Now()); err != nil {
			log.Printf("episode metadata attach failed: %v", redactError(err))
		}
	}
	return nil
}

// Run when a collection is populated, never on a normal cached read.
func (s *Service) enqueueSeriesEnrichment(ctx context.Context, series Media, episodes []Episode) {
	s.enqueueSeriesCollectionWork(ctx, series, episodes)
	s.enqueueSeriesStreamProbeRequest([]Media{series}, streamProbeDetailsPriority)
}

// enqueueSeriesCollectionWork queues segment and episode-metadata work for a
// populated collection, without requesting stream probes.
func (s *Service) enqueueSeriesCollectionWork(ctx context.Context, series Media, episodes []Episode) {
	if s.mediaSegments != nil {
		if err := s.mediaSegments.EnqueueSeries(ctx, series, episodes); err != nil {
			// Segment work is auxiliary and must never make an otherwise playable
			// episode response fail. A later refresh or maintenance pass retries it.
			log.Printf("media segment enqueue failed series=%s: %v", series.ID, redactError(err))
		}
	}
	if s.episodeMetadata != nil {
		if _, err := s.episodeMetadata.EnqueueSeries(ctx, series, episodes); err != nil {
			log.Printf("episode metadata enqueue failed series=%s: %v", series.ID, redactError(err))
		}
	}
	if s.animeFiller != nil {
		if err := s.animeFiller.EnqueueSeries(ctx, series, episodes); err != nil {
			log.Printf("anime filler enqueue failed series=%s: %v", series.ID, redactError(err))
		}
	}
}

func (s *Service) episodeSegments(w http.ResponseWriter, r *http.Request, id string) {
	episode, err := s.store.EpisodeByID(r.Context(), strings.TrimSpace(id))
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	if episode == nil {
		writeErrorMessage(w, http.StatusNotFound, "episode not found")
		return
	}
	segments, err := s.store.MediaSegments(r.Context(), episode.ID)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	writeJSON(w, http.StatusOK, ListResponse[MediaSegment]{Items: segments})
}

func (s *Service) feed(w http.ResponseWriter, r *http.Request) {
	setPrivateNoStore(w)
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
	profileID, err := explicitDefaultProfileQuery(r)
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
	recommendationCursor, err := parseRecommendationCursor(r.URL.Query().Get("cursor"))
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	response, err := s.store.Feed(r.Context(), feedOptions{
		Limit:                limit,
		IncludeLocked:        includeLocked,
		ProfileID:            profileID,
		ContentType:          contentType,
		RecommendationCursor: recommendationCursor,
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
	writeJSON(w, http.StatusOK, s.feedWithPlaybackHeaders(response))
}

func (s *Service) interactions(w http.ResponseWriter, r *http.Request) {
	setPrivateNoStore(w)
	var request InteractionBatchRequest
	if err := decodeStrictInteractionJSON(w, r, &request, 128<<10); err != nil {
		var maximumBytesError *http.MaxBytesError
		switch {
		case errors.As(err, &maximumBytesError):
			writeError(w, http.StatusRequestEntityTooLarge, err)
		case errors.Is(err, errInteractionMediaType):
			writeError(w, http.StatusUnsupportedMediaType, err)
		default:
			writeError(w, http.StatusBadRequest, err)
		}
		return
	}
	if strings.TrimSpace(request.ProfileID) != defaultProfileID {
		writeError(w, http.StatusBadRequest, invalidInteractionf("profile_id must be default"))
		return
	}
	response, err := s.store.RecordInteractionBatch(r.Context(), request)
	if err != nil {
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
		case errors.Is(err, ErrInvalidInteraction):
			writeError(w, http.StatusBadRequest, err)
		default:
			writeError(w, http.StatusInternalServerError, err)
		}
		return
	}
	writeJSON(w, http.StatusOK, response)
}

func (s *Service) progressPut(w http.ResponseWriter, r *http.Request) {
	setPrivateNoStore(w)
	mediaID, ok := progressPathID(r.URL.Path)
	if !ok {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	request, err := decodeProgressMutationRequest(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	state, applied, err := s.store.PutProgress(r.Context(), mediaID, request)
	if err != nil {
		writeProgressError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, ProgressMutationResponse{Applied: applied, State: state})
}

func (s *Service) progressDelete(w http.ResponseWriter, r *http.Request) {
	setPrivateNoStore(w)
	mediaID, ok := progressPathID(r.URL.Path)
	if !ok {
		writeErrorMessage(w, http.StatusNotFound, "not found")
		return
	}
	request, err := decodeRemoveProgressRequest(r)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	state, applied, err := s.store.RemoveProgress(r.Context(), mediaID, request)
	if err != nil {
		writeProgressError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, ProgressMutationResponse{Applied: applied, State: state})
}

func setPrivateNoStore(w http.ResponseWriter) {
	w.Header().Set("Cache-Control", "private, no-store")
	w.Header().Set("Vary", "Authorization")
}

func decodeProgressMutationRequest(r *http.Request) (ProgressMutationRequest, error) {
	var input struct {
		PositionMS *int64     `json:"position_ms"`
		DurationMS *int64     `json:"duration_ms"`
		Completed  *bool      `json:"completed"`
		PlayedAt   *time.Time `json:"played_at"`
		EventID    *string    `json:"event_id"`
	}
	if err := decodeStrictJSON(r, &input); err != nil {
		return ProgressMutationRequest{}, err
	}
	missing := make([]string, 0, 5)
	if input.PositionMS == nil {
		missing = append(missing, "position_ms")
	}
	if input.DurationMS == nil {
		missing = append(missing, "duration_ms")
	}
	if input.Completed == nil {
		missing = append(missing, "completed")
	}
	if input.PlayedAt == nil {
		missing = append(missing, "played_at")
	}
	if input.EventID == nil {
		missing = append(missing, "event_id")
	}
	if len(missing) != 0 {
		return ProgressMutationRequest{}, fmt.Errorf("missing required fields: %s", strings.Join(missing, ", "))
	}
	return ProgressMutationRequest{
		PositionMS: *input.PositionMS,
		DurationMS: *input.DurationMS,
		Completed:  *input.Completed,
		PlayedAt:   *input.PlayedAt,
		EventID:    *input.EventID,
	}, nil
}

func decodeRemoveProgressRequest(r *http.Request) (RemoveProgressRequest, error) {
	var input struct {
		PlayedAt *time.Time `json:"played_at"`
		EventID  *string    `json:"event_id"`
	}
	if err := decodeStrictJSON(r, &input); err != nil {
		return RemoveProgressRequest{}, err
	}
	missing := make([]string, 0, 2)
	if input.PlayedAt == nil {
		missing = append(missing, "played_at")
	}
	if input.EventID == nil {
		missing = append(missing, "event_id")
	}
	if len(missing) != 0 {
		return RemoveProgressRequest{}, fmt.Errorf("missing required fields: %s", strings.Join(missing, ", "))
	}
	return RemoveProgressRequest{PlayedAt: *input.PlayedAt, EventID: *input.EventID}, nil
}

func progressPathID(path string) (string, bool) {
	tail := strings.Trim(strings.TrimPrefix(path, "/v1/progress/"), "/")
	return tail, tail != "" && !strings.Contains(tail, "/")
}

func decodeStrictJSON(r *http.Request, value any) error {
	return decodeStrictJSONWithLimit(r, value, 64<<10)
}

func decodeStrictJSONWithLimit(r *http.Request, value any, maximum int64) error {
	decoder := json.NewDecoder(io.LimitReader(r.Body, maximum+1))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(value); err != nil {
		return fmt.Errorf("invalid JSON: %w", err)
	}
	if decoder.InputOffset() > maximum {
		return errors.New("invalid JSON: request body too large")
	}
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		if err == nil {
			return errors.New("invalid JSON: multiple values")
		}
		return fmt.Errorf("invalid JSON: %w", err)
	}
	return nil
}

var errInteractionMediaType = errors.New("Content-Type must be application/json")

func decodeStrictInteractionJSON(w http.ResponseWriter, r *http.Request, value any, maximum int64) error {
	contentType, _, err := mime.ParseMediaType(r.Header.Get("Content-Type"))
	if err != nil || contentType != "application/json" {
		return errInteractionMediaType
	}
	r.Body = http.MaxBytesReader(w, r.Body, maximum)
	decoder := json.NewDecoder(r.Body)
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(value); err != nil {
		return fmt.Errorf("invalid JSON: %w", err)
	}
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		if err == nil {
			return errors.New("invalid JSON: multiple values")
		}
		return fmt.Errorf("invalid JSON: %w", err)
	}
	return nil
}

func explicitDefaultProfileQuery(r *http.Request) (string, error) {
	values, present := r.URL.Query()["profile_id"]
	if !present {
		return defaultProfileID, nil
	}
	if len(values) != 1 || strings.TrimSpace(values[0]) != defaultProfileID {
		return "", errors.New("profile_id must be default")
	}
	return defaultProfileID, nil
}

func writeProgressError(w http.ResponseWriter, err error) {
	switch {
	case isTransientStorageError(err):
		w.Header().Set("Retry-After", "1")
		annotateStorageContention(w, err)
		writeErrorMessage(w, http.StatusServiceUnavailable, "progress storage is temporarily unavailable")
	case errors.Is(err, ErrProgressTargetNotFound), errors.Is(err, ErrProgressStateNotFound):
		writeErrorMessage(w, http.StatusNotFound, err.Error())
	case errors.Is(err, ErrUnsupportedProgressType):
		writeErrorMessage(w, http.StatusUnprocessableEntity, err.Error())
	case errors.Is(err, ErrProgressEventConflict):
		writeErrorMessage(w, http.StatusConflict, err.Error())
	default:
		message := err.Error()
		if strings.Contains(message, "required") || strings.Contains(message, "must not") || strings.Contains(message, "at most") {
			writeErrorMessage(w, http.StatusBadRequest, message)
			return
		}
		writeError(w, http.StatusInternalServerError, err)
	}
}

// categoryPrefixQuery reads the optional category_prefix filter. It narrows a
// typed media list to the provider categories sharing that prefix.
func categoryPrefixQuery(r *http.Request, typ, categoryID string) (string, error) {
	values, present := r.URL.Query()["category_prefix"]
	if !present {
		return "", nil
	}
	if len(values) != 1 {
		return "", errors.New("category_prefix must be specified once")
	}
	prefix, err := normalizeCategoryPrefix(values[0])
	if err != nil || prefix == "" {
		return "", errors.New("invalid category_prefix")
	}
	if typ == "" {
		return "", errCategoryPrefixNeedsType
	}
	if categoryID != "" {
		return "", errCategoryPrefixAndID
	}
	return prefix, nil
}

func strictLimitQuery(r *http.Request, name string, fallback, maximum int) (int, error) {
	values, present := r.URL.Query()[name]
	if present && len(values) != 1 {
		return 0, fmt.Errorf("%s must be specified once", name)
	}
	raw := strings.TrimSpace(r.URL.Query().Get(name))
	if raw == "" {
		return fallback, nil
	}
	value, err := strconv.Atoi(raw)
	if err != nil || value < 1 || value > maximum {
		return 0, fmt.Errorf("%s must be between 1 and %d", name, maximum)
	}
	return value, nil
}

func strictOptionalQueryBoolWithFallback(r *http.Request, name string, fallback bool) (bool, error) {
	if _, present := r.URL.Query()[name]; !present {
		return fallback, nil
	}
	return strictOptionalQueryBool(r, name)
}

func strictOptionalFeedContentType(r *http.Request) (string, error) {
	values, present := r.URL.Query()["content_type"]
	if !present {
		return "", nil
	}
	if len(values) != 1 {
		return "", errors.New("content_type must be specified once as MOVIE or SERIES")
	}
	contentType := strings.ToUpper(strings.TrimSpace(values[0]))
	if contentType != ContentMovie && contentType != ContentSeries {
		return "", errors.New("content_type must be MOVIE or SERIES")
	}
	return contentType, nil
}

// strictOptionalFeedLayout accepts only layout=browse. Absent keeps the
// ranked-row representation unchanged for existing clients.
func strictOptionalFeedLayout(r *http.Request) (string, error) {
	values, present := r.URL.Query()["layout"]
	if !present {
		return "", nil
	}
	if len(values) != 1 || strings.TrimSpace(values[0]) != feedLayoutBrowse {
		return "", errors.New("layout must be specified once as browse")
	}
	return feedLayoutBrowse, nil
}

func (s *Service) mediaPrograms(w http.ResponseWriter, r *http.Request, id string) {
	media, err := s.store.MediaByID(r.Context(), id)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	if media == nil {
		writeErrorMessage(w, http.StatusNotFound, "media not found")
		return
	}
	if media.Type != ContentLive {
		writeErrorMessage(w, http.StatusBadRequest, "media is not live")
		return
	}
	source := strings.ToLower(strings.TrimSpace(r.URL.Query().Get("source")))
	if source == "" {
		source = "short"
	}
	if source != "short" && source != "simple" {
		writeErrorMessage(w, http.StatusBadRequest, "invalid source")
		return
	}
	limit := parseLimit(r.URL.Query().Get("limit"), 50)
	if limit > 500 {
		limit = 500
	}
	s.serveEPGPrograms(w, r, *media, source, limit)
}

// catalogFeatures tells clients which optional endpoints this catalog serves.
var catalogFeatures = []string{"catchup", "guide", "now_next", "guide_filter", "live_directory"}

func (s *Service) adminGuideRefresh(w http.ResponseWriter, r *http.Request) {
	status, err := s.RefreshGuide(r.Context(), "admin")
	if err != nil {
		writeError(w, http.StatusBadGateway, err)
		return
	}
	writeJSON(w, http.StatusOK, status)
}

func (s *Service) adminProviderAccountRefresh(w http.ResponseWriter, r *http.Request) {
	account, err := s.ProviderAccountStatus(r.Context(), 0)
	if err != nil {
		writeError(w, http.StatusBadGateway, err)
		return
	}
	writeJSON(w, http.StatusOK, account)
}

func (s *Service) adminSync(w http.ResponseWriter, r *http.Request) {
	allowDestructiveShrink, err := strictOptionalQueryBool(r, "allow_destructive_shrink")
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	go func() {
		if err := s.SyncWithOptions(context.Background(), "admin", SyncOptions{
			AllowDestructiveShrink: allowDestructiveShrink,
		}); err != nil {
			httpErrLog("admin sync", err)
		}
	}()
	writeJSON(w, http.StatusAccepted, map[string]any{
		"status":                   "accepted",
		"sync_running":             true,
		"allow_destructive_shrink": allowDestructiveShrink,
	})
}

func (s *Service) adminChecksRun(w http.ResponseWriter, r *http.Request) {
	force := r.URL.Query()["force"]
	if !s.cfg.ScheduledStreamChecks && !(len(force) == 1 && force[0] == "1") {
		writeErrorCode(w, http.StatusConflict, "stream_checks_paused",
			"Stream checks are paused by configuration; use ?force=1 to run one batch explicitly.")
		return
	}
	go func() {
		if _, err := s.RunCheckBatch(context.Background()); err != nil {
			httpErrLog("admin check batch", err)
		}
	}()
	writeJSON(w, http.StatusAccepted, map[string]any{"status": "accepted", "checks_running": true})
}

func (s *Service) readAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		setPrivateNoStore(w)
		if s.authorizedRead(r) {
			next(w, r)
			return
		}
		if s.accountVerifier != nil {
			s.accountAuth(next)(w, r)
			return
		}
		writeUnauthorized(w)
	}
}

func (s *Service) adminAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if s.authorizedAdmin(r) {
			next(w, r)
			return
		}
		writeUnauthorized(w)
	}
}

func (s *Service) authorizedRead(r *http.Request) bool {
	return basicAuthMatches(r, s.cfg.ReadUsername, s.cfg.ReadPassword) ||
		bearerMatches(r, s.cfg.ReadToken)
}

func (s *Service) authorizedAdmin(r *http.Request) bool {
	if s.cfg.AdminUsername != "" || s.cfg.AdminPassword != "" || s.cfg.AdminToken != "" {
		return basicAuthMatches(r, s.cfg.AdminUsername, s.cfg.AdminPassword) ||
			bearerMatches(r, s.cfg.AdminToken)
	}
	return s.authorizedRead(r)
}

func basicAuthMatches(r *http.Request, expectedUsername, expectedPassword string) bool {
	if expectedUsername == "" || expectedPassword == "" {
		return false
	}
	username, password, ok := r.BasicAuth()
	if !ok {
		return false
	}
	return secureEqual(username, expectedUsername) && secureEqual(password, expectedPassword)
}

func bearerMatches(r *http.Request, expectedToken string) bool {
	if expectedToken == "" {
		return false
	}
	return secureEqual(bearerToken(r), expectedToken)
}

func bearerToken(r *http.Request) string {
	value := r.Header.Get("Authorization")
	if strings.HasPrefix(strings.ToLower(value), "bearer ") {
		return strings.TrimSpace(value[7:])
	}
	return ""
}

func secureEqual(left, right string) bool {
	leftHash := sha256.Sum256([]byte(left))
	rightHash := sha256.Sum256([]byte(right))
	return subtle.ConstantTimeCompare(leftHash[:], rightHash[:]) == 1
}

func queryBool(r *http.Request, name string, fallback bool) bool {
	raw := strings.TrimSpace(r.URL.Query().Get(name))
	if raw == "" {
		return fallback
	}
	switch strings.ToLower(raw) {
	case "1", "true", "yes", "on":
		return true
	case "0", "false", "no", "off":
		return false
	default:
		return fallback
	}
}

func strictOptionalQueryBool(r *http.Request, name string) (bool, error) {
	values, present := r.URL.Query()[name]
	if !present {
		return false, nil
	}
	if len(values) != 1 {
		return false, fmt.Errorf("%s must be specified once as true or false", name)
	}
	switch strings.ToLower(strings.TrimSpace(values[0])) {
	case "true":
		return true, nil
	case "false":
		return false, nil
	default:
		return false, fmt.Errorf("%s must be true or false", name)
	}
}

func writeJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	encoder := json.NewEncoder(w)
	encoder.SetEscapeHTML(false)
	_ = encoder.Encode(value)
}

func writeError(w http.ResponseWriter, status int, err error) {
	annotateStorageContention(w, err)
	transient := status >= http.StatusInternalServerError && isTransientStorageError(err)
	if transient {
		status = http.StatusServiceUnavailable
	}
	if status >= http.StatusInternalServerError {
		// The access log has only the status; this joins it by request_id.
		log.Printf("event=http_error status=%d request_id=%s error=%q",
			status, w.Header().Get(requestIDHeader), redactError(err))
	}
	if transient {
		w.Header().Set("Retry-After", "1")
		writeErrorMessage(w, status, "storage is temporarily unavailable")
		return
	}
	code := errorCodeForStatus(status)
	switch {
	case errors.Is(err, ErrProgressEventConflict), errors.Is(err, ErrInteractionEventConflict),
		errors.Is(err, ErrSubtitlePreferenceEventConflict), errors.Is(err, ErrAccountSyncEventConflict):
		code = "event_id_conflict"
	case errors.Is(err, ErrInvalidInteraction), errors.Is(err, ErrInvalidSubtitlePreference):
		code = "invalid_request"
	}
	writeErrorCode(w, status, code, redactError(err))
}

func writeUpstreamError(w http.ResponseWriter, operation string, err error) {
	details := upstreamFailureDetails(err)
	code := "upstream_unavailable"
	message := "upstream service is unavailable"
	switch details.Kind {
	case upstreamFailureTimeout:
		code = "upstream_timeout"
		message = "upstream request timed out"
	case upstreamFailureHTTPStatus:
		code = "upstream_http_status"
		message = "upstream service returned an error"
	case upstreamFailureInvalidResponse:
		code = "upstream_invalid_response"
		message = "upstream service returned an invalid response"
	}
	incident := makeUpstreamIncident(operation, "", err, time.Now())
	response := map[string]any{
		"error":    message,
		"code":     code,
		"incident": incident.Fingerprint,
	}
	if details.Action != "" {
		response["upstream_action"] = details.Action
	}
	if details.StatusCode != 0 {
		response["upstream_status"] = details.StatusCode
	}
	writeJSON(w, http.StatusBadGateway, response)
}

func writeErrorMessage(w http.ResponseWriter, status int, message string) {
	writeErrorCode(w, status, errorCodeForStatus(status), message)
}

type apiErrorResponse struct {
	Error string `json:"error"`
	Code  string `json:"code"`
}

func writeErrorCode(w http.ResponseWriter, status int, code, message string) {
	if (status == http.StatusTooManyRequests || status == http.StatusServiceUnavailable) &&
		w.Header().Get("Retry-After") == "" {
		w.Header().Set("Retry-After", "1")
	}
	writeJSON(w, status, apiErrorResponse{Error: message, Code: code})
}

func errorCodeForStatus(status int) string {
	switch status {
	case http.StatusBadRequest:
		return "invalid_request"
	case http.StatusUnauthorized:
		return "unauthorized"
	case http.StatusForbidden:
		return "forbidden"
	case http.StatusNotFound:
		return "not_found"
	case http.StatusMethodNotAllowed:
		return "method_not_allowed"
	case http.StatusConflict:
		return "conflict"
	case http.StatusRequestEntityTooLarge:
		return "payload_too_large"
	case http.StatusUnsupportedMediaType:
		return "unsupported_media_type"
	case http.StatusUnprocessableEntity:
		return "unprocessable_entity"
	case http.StatusTooManyRequests:
		return "rate_limited"
	case http.StatusBadGateway:
		return "upstream_unavailable"
	case http.StatusServiceUnavailable:
		return "temporarily_unavailable"
	case http.StatusInternalServerError:
		return "internal_error"
	default:
		return "http_error"
	}
}

func writeUnauthorized(w http.ResponseWriter) {
	w.Header().Set("WWW-Authenticate", `Basic realm="OpenIPTV"`)
	writeErrorMessage(w, http.StatusUnauthorized, "unauthorized")
}

func httpErrLog(prefix string, err error) {
	if err != nil {
		// log package is intentionally not wrapped in the hot path handlers.
		println(prefix + ": " + redactError(err))
	}
}
