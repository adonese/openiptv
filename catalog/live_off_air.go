package main

import (
	"context"
	"database/sql"
	"log"
	"net/url"
	"slices"
	"strings"
	"time"
)

// Some provider live channels carry nothing most of the time. The provider
// then redirects the live URL to a fixed static clip instead of a /live/
// stream, and its channel listing has no flag for it. Clients report each
// playback request, so a placeholder answer marks the channel off air and a
// later real live read clears it. A mark is shown only while it is recent.
const liveOffAirFreshness = 30 * time.Minute

// liveOffAirSelectColumn is the last column of mediaSelectColumns. Each LIVE
// row probes the live_off_air primary key; other rows skip the subquery. The
// freshness cutoff is applied by scanMedia.
const liveOffAirSelectColumn = `CASE WHEN m.type='LIVE' THEN (SELECT lo.off_air_at FROM live_off_air lo WHERE lo.media_id=m.id) END`

func freshLiveOffAir(offAirAt sql.NullInt64, now time.Time) *time.Time {
	if !offAirAt.Valid {
		return nil
	}
	markedAt := time.UnixMilli(offAirAt.Int64).UTC()
	if now.Sub(markedAt) > liveOffAirFreshness {
		return nil
	}
	return &markedAt
}

// liveAirSignal is what one playback observation says about its live channel.
type liveAirSignal int

const (
	liveAirUnknown liveAirSignal = iota
	liveAirOff
	liveAirOn
)

// classifyLiveAir reads only the observation's own fields. Clients that know
// the placeholder report error_code OFF_AIR; older clients report the plain
// redirect, recognised by a resolved path that is neither a /live/ path nor
// names the requested stream. HLS manifests legitimately redirect elsewhere,
// so the redirect rule never applies to them.
func classifyLiveAir(o StreamObservation) liveAirSignal {
	if o.ContentType != "LIVE" {
		return liveAirUnknown
	}
	if o.ErrorCode == "OFF_AIR" {
		return liveAirOff
	}
	request, err := url.Parse(o.RequestURL)
	if err != nil {
		return liveAirUnknown
	}
	streamID := liveStreamID(request.Path)
	resolvedPath := request.Path
	redirected := o.ResolvedURL != "" && o.ResolvedURL != o.RequestURL
	if redirected {
		resolved, err := url.Parse(o.ResolvedURL)
		if err != nil {
			return liveAirUnknown
		}
		resolvedPath = resolved.Path
	}
	live := strings.Contains(strings.ToLower(resolvedPath), "/live/") ||
		(streamID != "" && strings.Contains(resolvedPath, streamID))
	hls := strings.HasSuffix(strings.ToLower(request.Path), ".m3u8")
	if redirected && !live && streamID != "" && !hls {
		return liveAirOff
	}
	if live && (o.Outcome == "partial" || o.Outcome == "completed") && o.BytesRead > 0 {
		return liveAirOn
	}
	return liveAirUnknown
}

// liveStreamID is the last path segment without its extension, which is the
// provider stream ID in Xtream live URLs (/live/<user>/<pass>/<id>.ts).
func liveStreamID(path string) string {
	segment := path[strings.LastIndex(path, "/")+1:]
	if dot := strings.LastIndex(segment, "."); dot >= 0 {
		segment = segment[:dot]
	}
	return segment
}

// liveStreamIdentity names the provider stream a URL addresses: its origin
// without a default port and its stream ID. Credentials and other path
// segments are not part of it, so different accounts on one provider agree.
func liveStreamIdentity(raw string) (string, bool) {
	u, err := url.Parse(raw)
	if err != nil || u.Hostname() == "" {
		return "", false
	}
	scheme, port := strings.ToLower(u.Scheme), u.Port()
	if (scheme == "http" && port == "80") || (scheme == "https" && port == "443") {
		port = ""
	}
	id := liveStreamID(u.Path)
	if id == "" {
		return "", false
	}
	return scheme + "://" + strings.ToLower(u.Hostname()) + ":" + port + "/" + id, true
}

// Every account posts telemetry to the root service, while managed accounts
// browse their own provider catalogs whose media IDs repeat the root IDs. A
// signal therefore applies only when the observed stream is this catalog's
// stream for that media ID.
func liveObservationMatchesStream(o StreamObservation, catalogStreamURL string) bool {
	catalog, ok := liveStreamIdentity(catalogStreamURL)
	if !ok {
		return false
	}
	for _, raw := range []string{o.StreamURL, o.RequestURL} {
		if observed, ok := liveStreamIdentity(raw); ok && observed == catalog {
			return true
		}
	}
	return false
}

type liveAirEvidence struct {
	offAt, onAt int64
}

// recordLiveAirSignals applies newly accepted observations after their batch
// committed. It is best effort: telemetry ingest never fails because of it,
// and failures are logged without URLs. Each write is one single-row
// statement, so concurrent batches cannot deadlock on marks.
func (s *Store) recordLiveAirSignals(ctx context.Context, observations []StreamObservation, now time.Time) {
	type candidate struct {
		observation StreamObservation
		signal      liveAirSignal
	}
	candidates := make([]candidate, 0, len(observations))
	ids := make([]string, 0, len(observations))
	for _, o := range observations {
		if o.MediaID == "" {
			continue
		}
		if signal := classifyLiveAir(o); signal != liveAirUnknown {
			candidates = append(candidates, candidate{o, signal})
			if !slices.Contains(ids, o.MediaID) {
				ids = append(ids, o.MediaID)
			}
		}
	}
	if len(candidates) == 0 {
		return
	}
	ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
	defer cancel()
	failed := func(err error) {
		log.Printf("event=live_off_air_update_failed media=%d error=%q", len(ids), redactError(err))
	}
	query, arguments := snapshotMediaIDQuery(`SELECT id, stream_url FROM media WHERE type='LIVE' AND id IN (`, ids)
	rows, err := s.db.QueryContext(ctx, query, arguments...)
	if err != nil {
		failed(err)
		return
	}
	streams := make(map[string]string, len(ids))
	for rows.Next() {
		var id, streamURL string
		if err := rows.Scan(&id, &streamURL); err != nil {
			_ = rows.Close()
			failed(err)
			return
		}
		streams[id] = streamURL
	}
	if err := rows.Close(); err != nil {
		failed(err)
		return
	}
	if err := rows.Err(); err != nil {
		failed(err)
		return
	}
	evidence := make(map[string]*liveAirEvidence, len(ids))
	nowMS := now.UnixMilli()
	for _, c := range candidates {
		streamURL, found := streams[c.observation.MediaID]
		if !found || !liveObservationMatchesStream(c.observation, streamURL) {
			continue
		}
		// Client clocks may run ahead; a mark never starts in the future.
		at := min(c.observation.ObservedAt, nowMS)
		item := evidence[c.observation.MediaID]
		if item == nil {
			item = &liveAirEvidence{}
			evidence[c.observation.MediaID] = item
		}
		if c.signal == liveAirOff {
			item.offAt = max(item.offAt, at)
		} else {
			item.onAt = max(item.onAt, at)
		}
	}
	mediaIDs := make([]string, 0, len(evidence))
	for id := range evidence {
		mediaIDs = append(mediaIDs, id)
	}
	slices.Sort(mediaIDs)
	for _, id := range mediaIDs {
		item := evidence[id]
		var err error
		if item.offAt > 0 && item.offAt >= item.onAt {
			// An on-air read older than this batch's latest placeholder cannot
			// clear the newer mark, so only the mark is written.
			_, err = s.db.ExecContext(ctx, `INSERT INTO live_off_air(media_id, off_air_at, updated_at) VALUES(?, ?, ?)
				ON CONFLICT(media_id) DO UPDATE SET off_air_at=excluded.off_air_at, updated_at=excluded.updated_at
				WHERE excluded.off_air_at>live_off_air.off_air_at`, id, item.offAt, nowMS)
		} else {
			_, err = s.db.ExecContext(ctx, `DELETE FROM live_off_air WHERE media_id=? AND off_air_at<?`, id, item.onAt)
		}
		if err != nil {
			failed(err)
			return
		}
	}
}
