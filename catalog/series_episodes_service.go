package main

import (
	"context"
	"time"
)

const (
	episodeCacheHeader         = "X-OpenIPTV-Episode-Cache"
	staleEpisodeWarning        = `110 - "Response is stale; upstream episode request failed"`
	revalidatingEpisodeWarning = `110 - "Response is stale; revalidating in the background"`
)

type seriesEpisodeRequestKey struct {
	ID, SourceHash string
	ProviderID     int64
	Refresh        bool
}

type seriesEpisodeResponse struct {
	Episodes []Episode
	CacheHit bool
}

// Completeness and freshness are separate. A provider listing can announce a
// newly added episode while the existing collection remains safe to browse or
// play during an outage. The internal freshness flag never changes the API.
type seriesEpisodeSnapshot struct {
	ListResponse[Episode]
	NeedsRefresh bool `json:"-"`
}

func seriesEpisodeRevisionNeedsRefresh(series Media, fetchedAt time.Time) bool {
	if series.AddedAt == nil || series.AddedAt.IsZero() {
		return false
	}
	// For series, the Xtream listing maps last_modified to AddedAt. Clamp an
	// ahead-of-server provider clock to when the catalog actually observed it,
	// so the same listing cannot force a provider call on every subsequent GET.
	revisionAt := *series.AddedAt
	if !series.UpdatedAt.IsZero() && series.UpdatedAt.Before(revisionAt) {
		revisionAt = series.UpdatedAt
	}
	return revisionAt.After(fetchedAt)
}

// Concurrent requests for the same catalog series share one provider refresh
// and cache write. The bounded worker survives an individual TV request leaving,
// but is cancelled when every waiter has gone. A repurposed series cannot join
// a refresh belonging to its previous catalog source.
func (s *Service) loadSeriesEpisodes(ctx context.Context, series Media, refresh bool) (seriesEpisodeResponse, error) {
	key := seriesEpisodeRequestKey{ID: series.ID, SourceHash: series.SourceHash, ProviderID: series.ProviderID, Refresh: refresh}
	return s.seriesEpisodeCalls.Do(ctx, key, s.episodeFetchTimeout,
		func(ctx context.Context) (seriesEpisodeResponse, error) {
			// A different request may have completed after the handler's cache read
			// and before this worker was registered.
			cached, complete, err := s.store.seriesEpisodesWithExactWork(ctx, series, 0)
			if err != nil {
				return seriesEpisodeResponse{}, err
			}
			episodes := cached.Items
			needsFetch := refresh || !complete || cached.NeedsRefresh
			if needsFetch {
				episodes, err = s.upstream.SeriesEpisodes(ctx, series.RemoteID)
				if err != nil {
					s.reportUpstreamFailure("series_episodes", series.ID, err)
					return seriesEpisodeResponse{}, err
				}
				if err := s.store.CacheEpisodes(ctx, series, episodes); err != nil {
					return seriesEpisodeResponse{}, err
				}
				s.enqueueSeriesEnrichment(ctx, series, episodes)
			}
			if err := s.store.AttachMediaSegments(ctx, episodes); err != nil {
				return seriesEpisodeResponse{}, err
			}
			// Fully prepare the shared slice before publishing it; callers only
			// serialize it and must not attach segments or otherwise mutate it.
			return seriesEpisodeResponse{Episodes: episodes, CacheHit: !needsFetch}, nil
		})
}

// revalidateSeriesEpisodes refreshes a complete collection that a newer
// provider listing revision has outdated, after the request was already
// answered from storage. It joins the same shared worker as a foreground
// load, so a series has at most one ordinary provider refresh in flight.
func (s *Service) revalidateSeriesEpisodes(ctx context.Context, series Media) bool {
	key := seriesEpisodeRequestKey{ID: series.ID, SourceHash: series.SourceHash, ProviderID: series.ProviderID}
	return s.seriesEpisodeRefreshes.start(ctx, key, time.Now(), func(ctx context.Context) error {
		// Wait for the shared worker itself rather than only this waiter:
		// Service.Close cancels it through seriesEpisodeCalls first, so the
		// group's shutdown wait also covers the provider call and cache write.
		_, err := s.loadSeriesEpisodes(context.WithoutCancel(ctx), series, false)
		if providerRefreshInconclusive(ctx, err) {
			return nil
		}
		// loadSeriesEpisodes already reported a provider failure.
		s.requestDurableProviderRefresh(ctx, "series_episodes", series)
		return err
	})
}
