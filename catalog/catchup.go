package main

import (
	"errors"
	"maps"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// Catch-up (Xtream "timeshift") replays a live channel's archive:
//
//	{base}/timeshift/{username}/{password}/{minutes}/{YYYY-MM-DD:HH-MM}/{stream_id}.ts
//
// The start is written in the provider's own timezone (server_info.timezone),
// so the catalog builds these URLs instead of the client: it knows the zone
// and keeps the URL shape in one place. An unknown zone refuses the request;
// guessing UTC would start the replay an hour or more off.
const (
	catchupMaximumDuration = 12 * time.Hour
	catchupMinimumDuration = time.Minute
	// Clients' clocks and guide times drift a little.
	catchupClockSlack = 5 * time.Minute
	// The timezone is stable; one account read a day is enough.
	catchupAccountMaxAge = 24 * time.Hour
)

type CatchupPlayback struct {
	MediaID            string            `json:"media_id"`
	StreamURL          string            `json:"stream_url"`
	ContainerExtension string            `json:"container_extension"`
	Headers            map[string]string `json:"headers,omitempty"`
	StartAt            time.Time         `json:"start_at"`
	EndAt              time.Time         `json:"end_at"`
	DurationMinutes    int               `json:"duration_minutes"`
	// Live is true when the requested programme has not ended yet: playback
	// starts at its beginning and runs into the live edge.
	Live bool `json:"live"`
}

var errCatchupWindow = errors.New("catch-up window is unavailable")

func catchupTimeQuery(r *http.Request, name string) (time.Time, error) {
	raw := strings.TrimSpace(r.URL.Query().Get(name))
	if raw == "" {
		return time.Time{}, errors.New(name + " is required")
	}
	if millis, err := strconv.ParseInt(raw, 10, 64); err == nil && millis > 0 {
		return time.UnixMilli(millis).UTC(), nil
	}
	value, err := time.Parse(time.RFC3339, raw)
	if err != nil {
		return time.Time{}, errors.New(name + " must be RFC3339 or Unix milliseconds")
	}
	return value.UTC(), nil
}

// buildCatchupPlayback validates a replay window against the channel's
// archive and returns the provider URL for it.
func (x *XtreamClient) buildCatchupPlayback(media Media, location *time.Location, startAt, endAt, now time.Time) (CatchupPlayback, error) {
	if media.Type != ContentLive || !media.HasCatchup || media.CatchupDays <= 0 {
		return CatchupPlayback{}, errCatchupWindow
	}
	startAt, endAt = startAt.UTC().Truncate(time.Minute), endAt.UTC()
	if !endAt.After(startAt) {
		return CatchupPlayback{}, errors.New("end must be after start")
	}
	if endAt.Sub(startAt) > catchupMaximumDuration {
		endAt = startAt.Add(catchupMaximumDuration)
	}
	if endAt.Sub(startAt) < catchupMinimumDuration {
		endAt = startAt.Add(catchupMinimumDuration)
	}
	archiveFrom := now.Add(-time.Duration(media.CatchupDays) * 24 * time.Hour)
	if startAt.Before(archiveFrom.Add(-catchupClockSlack)) || !startAt.Before(now.Add(catchupClockSlack)) {
		return CatchupPlayback{}, errCatchupWindow
	}
	minutes := int((endAt.Sub(startAt) + time.Minute - 1) / time.Minute)
	stamp := startAt.In(location).Format("2006-01-02:15-04")
	streamURL := x.baseURL + "/timeshift/" + pathEscape(x.username) + "/" + pathEscape(x.password) + "/" +
		strconv.Itoa(minutes) + "/" + stamp + "/" + pathEscape(media.RemoteID) + ".ts"
	return CatchupPlayback{
		MediaID: media.ID, StreamURL: streamURL, ContainerExtension: "ts",
		StartAt: startAt, EndAt: startAt.Add(time.Duration(minutes) * time.Minute),
		DurationMinutes: minutes, Live: endAt.After(now),
	}, nil
}

func (s *Service) mediaCatchup(w http.ResponseWriter, r *http.Request, id string) {
	w.Header().Set("Cache-Control", "private, no-store")
	startAt, err := catchupTimeQuery(r, "start")
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	endAt, err := catchupTimeQuery(r, "end")
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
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
	account, accountErr := s.ProviderAccountStatus(r.Context(), catchupAccountMaxAge)
	var location *time.Location
	if account != nil {
		location = account.location()
	}
	if location == nil {
		if accountErr != nil {
			s.reportUpstreamFailure("catchup_timezone", media.ID, accountErr)
		}
		w.Header().Set("Retry-After", "60")
		writeErrorCode(w, http.StatusServiceUnavailable, "catchup_timezone_unknown",
			"catch-up is unavailable until the provider reports its timezone")
		return
	}
	playback, err := s.upstream.buildCatchupPlayback(*media, location, startAt, endAt, time.Now().UTC())
	if errors.Is(err, errCatchupWindow) {
		writeErrorCode(w, http.StatusConflict, "catchup_unavailable", "this programme is not in the channel's archive")
		return
	}
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	if headers := s.mediaWithPlaybackHeaders(media).Headers; len(headers) > 0 {
		playback.Headers = maps.Clone(headers)
	}
	writeJSON(w, http.StatusOK, playback)
}
