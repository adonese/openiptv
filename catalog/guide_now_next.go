package main

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"strings"
	"time"
)

// Live cards, the player's Now/Next banner and the TV guide each need what is
// on now and next for many channels. One read of the imported guide answers a
// whole screen instead of one /programs request per channel.
const (
	maximumNowNextIDs = 200
	// A programme starting later than this is not "next" for a card.
	nowNextHorizon = 24 * time.Hour
	// Room for placeholder blocks that servedProgram drops, and for the
	// programmes a timeshifted copy has not reached yet.
	nowNextRowsPerChannel = 8
)

type NowNextItem struct {
	MediaID string   `json:"media_id"`
	Now     *Program `json:"now,omitempty"`
	Next    *Program `json:"next,omitempty"`
}

type NowNextResponse struct {
	Items           []NowNextItem `json:"items"`
	GuideGeneration int64         `json:"guide_generation"`
	GeneratedAt     time.Time     `json:"generated_at"`
}

// guideChannelSchedule is one live channel and its leading unended programmes.
type guideChannelSchedule struct {
	media      Media
	programmes []guideProgramme
}

// nowNextIDs reads ids as comma-separated values, optionally repeated. Order
// is kept and duplicates are dropped.
func nowNextIDs(values []string) ([]string, error) {
	seen := make(map[string]struct{})
	var ids []string
	for _, value := range values {
		for _, id := range strings.Split(value, ",") {
			id = strings.TrimSpace(id)
			if id == "" {
				continue
			}
			if _, duplicate := seen[id]; duplicate {
				continue
			}
			seen[id] = struct{}{}
			ids = append(ids, id)
		}
	}
	if len(ids) == 0 {
		return nil, errors.New("ids must name at least one live media id")
	}
	if len(ids) > maximumNowNextIDs {
		return nil, fmt.Errorf("ids accepts at most %d media ids per request", maximumNowNextIDs)
	}
	return ids, nil
}

// GuideNowNext reads, in one query, the first unended programmes of each
// requested live channel that has a guide id. Channels without a guide id,
// unknown ids and other media types are absent.
func (s *Store) GuideNowNext(ctx context.Context, generation int64, ids []string, now time.Time) ([]guideChannelSchedule, error) {
	if len(ids) == 0 {
		return nil, nil
	}
	// Rank each supported offset's window separately. On short-programme
	// channels, two hours of finished listings could fill every slot before
	// the current programme even for a channel with no timeshift.
	args := []any{now.Add(-time.Hour).UnixMilli(), now.UnixMilli(), defaultProviderID, generation, defaultProviderID}
	for _, id := range ids {
		args = append(args, id)
	}
	// A timeshifted copy airs its guide up to maximumTimeshift later.
	args = append(args, now.Add(-maximumTimeshift).UnixMilli(), now.Add(nowNextHorizon).UnixMilli(), nowNextRowsPerChannel)
	rows, err := s.db.QueryContext(ctx, `
		SELECT media_id, remote_id, name, epg_channel_id, has_catchup, catchup_days,
			start_at, end_at, title, description
		FROM (
			SELECT m.id AS media_id, m.remote_id, m.name, m.epg_channel_id, m.has_catchup, m.catchup_days,
				g.start_at, g.end_at, g.title, g.description,
				ROW_NUMBER() OVER (PARTITION BY m.id,
					CASE WHEN g.end_at<=? THEN 0 WHEN g.end_at<=? THEN 1 ELSE 2 END
					ORDER BY g.start_at) AS position
			FROM media m
			JOIN epg_guide_programmes g
				ON g.provider_id=? AND g.generation=? AND g.channel_key=m.epg_channel_id
			WHERE m.provider_id=? AND m.type='LIVE'
				AND m.id IN (`+strings.TrimSuffix(strings.Repeat("?,", len(ids)), ",")+`)
				AND m.epg_channel_id<>'' AND m.epg_channel_id<>m.name
				AND g.end_at>? AND g.start_at<?
		) ranked
		WHERE position<=?
		ORDER BY media_id, start_at`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []guideChannelSchedule
	for rows.Next() {
		var media Media
		var hasCatchup int
		var startAt, endAt int64
		var programme guideProgramme
		if err := rows.Scan(&media.ID, &media.RemoteID, &media.Name, &media.EPGChannelID, &hasCatchup,
			&media.CatchupDays, &startAt, &endAt, &programme.Title, &programme.Description); err != nil {
			return nil, err
		}
		media.Type, media.HasCatchup = ContentLive, hasCatchup != 0
		programme.ChannelKey = media.EPGChannelID
		programme.StartAt, programme.EndAt = time.UnixMilli(startAt).UTC(), time.UnixMilli(endAt).UTC()
		if len(out) == 0 || out[len(out)-1].media.ID != media.ID {
			out = append(out, guideChannelSchedule{media: media})
		}
		last := &out[len(out)-1]
		last.programmes = append(last.programmes, programme)
	}
	return out, rows.Err()
}

// nowNextFor picks the programme airing at now and the one after it from a
// channel's leading unended programmes, after the same placeholder rules as
// /programs. A channel between programmes has only a next one.
func nowNextFor(schedule guideChannelSchedule, now time.Time) (NowNextItem, bool) {
	item := NowNextItem{MediaID: schedule.media.ID}
	if conflictingGuideEdition(schedule.media.Name, schedule.media.EPGChannelID) {
		return item, false
	}
	for _, program := range guideProgramsForMedia(schedule.media, schedule.programmes, now) {
		switch {
		case item.Now == nil && item.Next == nil && program.NowPlaying:
			item.Now = &program
		case item.Next == nil && program.StartAt != nil && program.StartAt.After(now):
			item.Next = &program
		}
	}
	return item, item.Now != nil || item.Next != nil
}

// mediaNowNext answers GET /v1/media/now-next?ids=a,b,c from the imported
// guide and broadcaster schedules. Clients can use /programs for missing listings.
func (s *Service) mediaNowNext(w http.ResponseWriter, r *http.Request) {
	ids, err := nowNextIDs(r.URL.Query()["ids"])
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	now := time.Now().UTC()
	guide := s.publishedGuide(r.Context())
	// Channels linked to a broadcaster's schedule answer from it; fallback
	// non-sports schedules fill only channels without real provider XMLTV.
	snapshot := s.sportsGuide(r.Context(), now)
	sports := snapshot.nowNext(ids, now)
	byID := make(map[string]NowNextItem, len(ids))
	var generation int64
	if guide != nil {
		generation = guide.Generation
		schedules, err := s.store.GuideNowNext(r.Context(), guide.Generation, ids, now)
		if err != nil {
			if errors.Is(err, context.Canceled) {
				return
			}
			writeError(w, http.StatusInternalServerError, err)
			return
		}
		for _, schedule := range schedules {
			if s.conflictingCoastGuide(schedule.media) {
				continue
			}
			if item, ok := nowNextFor(schedule, now); ok {
				byID[item.MediaID] = item
			}
		}
	}
	for id, item := range sports {
		if snapshot.isFallback(id) {
			if _, exists := byID[id]; exists {
				continue
			}
		}
		byID[id] = item
	}
	if len(byID) == 0 && guide.refreshDue(now) {
		w.Header().Set("Retry-After", "300")
		writeErrorCode(w, http.StatusServiceUnavailable, "guide_unavailable",
			"no current guide; read /v1/media/{media_id}/programs instead")
		return
	}
	items := make([]NowNextItem, 0, len(byID))
	for _, id := range ids {
		if item, ok := byID[id]; ok {
			items = append(items, item)
		}
	}
	w.Header().Set(epgCacheHeader, guideCacheHeaderValue)
	writeJSON(w, http.StatusOK, NowNextResponse{
		Items: items, GuideGeneration: generation, GeneratedAt: now.Truncate(time.Second),
	})
}

// MediaGuideFilter keeps live channels whose guide id has a programme in the
// published guide that had not ended at the start of the current refresh window.
// The cutoff stays fixed during pagination and is bound into the cursor.
type MediaGuideFilter struct {
	Generation int64
	EndsAfter  int64 // Unix ms
}

func appendMediaGuideFilter(clauses []string, args []any, filter *MediaGuideFilter) ([]string, []any) {
	if filter == nil {
		return clauses, args
	}
	clauses = append(clauses, "m.type='LIVE'", "m.epg_channel_id<>''", "m.epg_channel_id<>m.name", `EXISTS (
			SELECT 1 FROM epg_guide_programmes g
			WHERE g.provider_id=? AND g.generation=? AND g.channel_key=m.epg_channel_id AND g.end_at>?
		)`)
	return clauses, append(args, defaultProviderID, filter.Generation, filter.EndsAfter)
}

// mediaGuideFilter reads guide=true for a live listing. It reports false
// after writing an error response.
func (s *Service) mediaGuideFilter(w http.ResponseWriter, r *http.Request, typ string) (*MediaGuideFilter, bool) {
	enabled, err := strictOptionalQueryBool(r, "guide")
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return nil, false
	}
	if !enabled {
		return nil, true
	}
	if typ != ContentLive {
		writeErrorMessage(w, http.StatusBadRequest, "guide=true requires type=live")
		return nil, false
	}
	guide := s.publishedGuide(r.Context())
	if guide == nil {
		w.Header().Set("Retry-After", "300")
		writeErrorCode(w, http.StatusServiceUnavailable, "guide_unavailable",
			"no current guide; list live channels without guide=true")
		return nil, false
	}
	// Advance the cutoff in refresh intervals during an outage so exhausted
	// channels age out while clients paging within a window see a stable list.
	elapsed := max(time.Since(guide.FetchedAt), 0).Truncate(guideRefreshInterval)
	return &MediaGuideFilter{Generation: guide.Generation, EndsAfter: guide.FetchedAt.Add(elapsed).UnixMilli()}, true
}
