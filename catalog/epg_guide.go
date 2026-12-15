package main

import (
	"context"
	"database/sql"
	"encoding/xml"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strings"
	"time"
)

// The provider's bulk XMLTV guide (xmltv.php) replaces per-channel EPG calls.
// Measured 2026-11-05: 75 MB, about 9 s, 4,424 channels and 214k programmes
// covering roughly one day back and one to three days ahead. Per-channel
// get_short_epg/get_simple_data_table read the same guide database: channels
// without guide data return nothing there too, so they no longer wait on the
// provider. Catch-up channels still revalidate their per-channel listing in
// the background, because only it carries has_archive. Archives reach 3 to 7
// days back, so each import keeps the archived programmes the feed no longer
// lists (carryArchiveHistory).
const (
	guideAction            = "xmltv"
	guideRefreshInterval   = 4 * time.Hour
	guideFetchTimeout      = 5 * time.Minute
	guideInsertBatch       = 400
	guideMaximumTitleBytes = 512
	guideMaximumDescBytes  = 4 << 10
	guideMaximumChannelKey = 512
	guideMaximumProgrammes = 2_000_000
	guideMaximumBytes      = 1 << 30
	guideKeepPast          = 8 * 24 * time.Hour
	guideKeepFuture        = 15 * 24 * time.Hour
	guideArchiveMaximum    = 7 * 24 * time.Hour // deepest archive kept; production has 3 and 7 days
	guideCacheHeaderValue  = "guide"
)

type GuideStatus struct {
	Generation  int64     `json:"generation"`
	FetchedAt   time.Time `json:"fetched_at"`
	Channels    int64     `json:"channels"`
	Programmes  int64     `json:"programmes"`
	SourceBytes int64     `json:"source_bytes"`
}

func (g *GuideStatus) refreshDue(now time.Time) bool {
	return g == nil || now.Sub(g.FetchedAt) >= guideRefreshInterval
}

type guideProgramme struct {
	ChannelKey  string
	StartAt     time.Time
	EndAt       time.Time
	Title       string
	Description string
}

// fixtureTitleSeparator finds titles shaped like a match listing.
var fixtureTitleSeparator = regexp.MustCompile(`(?i)\s(?:-|–|—|/|v|vs|vs\.|v\.|x)\s`)

// A few broadcasters write "Liverpool-Leeds" as a single token.
var compactFixtureTitle = regexp.MustCompile(`^[\p{L}]{3,}-[\p{L}]{3,}$`)

func guideFixtureCandidateTitle(title string) bool {
	return fixtureTitleSeparator.MatchString(title) || compactFixtureTitle.MatchString(title)
}

// Some international guides title every game with just its competition.
// Only derive a match from an explicit live listing with two named sides.
var liveCoverageTeams = regexp.MustCompile(`(?i)^live coverage of [^.!?]{0,140}\bbetween ([^.!?]{2,50}?) and ([^.!?]{2,50}?) (?:at|from) `)

func guideFixtureTitle(title, description string) string {
	if !guideFixtureCandidateTitle(title) {
		if m := liveCoverageTeams.FindStringSubmatch(description); m != nil {
			return m[1] + " v " + m[2]
		}
	}
	return title
}

// StreamGuide downloads xmltv.php and calls emit for each usable programme.
// It returns the number of body bytes read.
func (x *XtreamClient) StreamGuide(ctx context.Context, fallback *time.Location, emit func(guideProgramme) error) (int64, int, error) {
	values := url.Values{}
	values.Set("username", x.username)
	values.Set("password", x.password)
	guideURL := x.baseURL + "/xmltv.php?" + values.Encode()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, guideURL, nil)
	if err != nil {
		return 0, 0, &UpstreamError{Action: guideAction, Kind: upstreamFailureRequest, Err: err}
	}
	x.applyRequestHeaders(req)
	resp, err := x.doRequest(req, guideAction)
	if err != nil {
		return 0, 0, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return 0, 0, &UpstreamError{Action: guideAction, Kind: upstreamFailureHTTPStatus, StatusCode: resp.StatusCode}
	}
	counter := &countingReader{reader: io.LimitReader(resp.Body, guideMaximumBytes)}
	channels, err := decodeXMLTV(counter, fallback, emit)
	if err != nil {
		var consumer *streamConsumerError
		if errors.As(err, &consumer) {
			return counter.count, channels, consumer.err
		}
		if ctxErr := ctx.Err(); ctxErr != nil {
			return counter.count, channels, wrapUpstreamTransportError(guideAction, ctxErr)
		}
		return counter.count, channels, wrapUpstreamResponseError(guideAction, err)
	}
	return counter.count, channels, nil
}

type countingReader struct {
	reader io.Reader
	count  int64
}

func (r *countingReader) Read(buffer []byte) (int, error) {
	n, err := r.reader.Read(buffer)
	r.count += int64(n)
	return n, err
}

type xmltvProgrammeElement struct {
	Start       string `xml:"start,attr"`
	Stop        string `xml:"stop,attr"`
	Channel     string `xml:"channel,attr"`
	Title       string `xml:"title"`
	Description string `xml:"desc"`
}

// decodeXMLTV streams <programme> elements. It reports the number of
// <channel> elements. Malformed programmes are skipped; a malformed document
// fails the import so the previous guide stays published.
func decodeXMLTV(reader io.Reader, fallback *time.Location, emit func(guideProgramme) error) (int, error) {
	if fallback == nil {
		fallback = time.UTC
	}
	decoder := xml.NewDecoder(reader)
	decoder.CharsetReader = func(label string, input io.Reader) (io.Reader, error) {
		switch strings.ToLower(strings.TrimSpace(label)) {
		case "", "utf-8", "utf8", "us-ascii":
			return input, nil
		}
		return nil, fmt.Errorf("unsupported XMLTV charset %q", label)
	}
	channels := 0
	for {
		token, err := decoder.Token()
		if errors.Is(err, io.EOF) {
			return channels, nil
		}
		if err != nil {
			return channels, err
		}
		start, ok := token.(xml.StartElement)
		if !ok {
			continue
		}
		switch start.Name.Local {
		case "channel":
			channels++
			if err := decoder.Skip(); err != nil {
				return channels, err
			}
		case "programme":
			var element xmltvProgrammeElement
			if err := decoder.DecodeElement(&element, &start); err != nil {
				return channels, err
			}
			programme, ok := element.normalize(fallback)
			if !ok {
				continue
			}
			if err := emit(programme); err != nil {
				return channels, &streamConsumerError{err: err}
			}
		}
	}
}

func (e xmltvProgrammeElement) normalize(fallback *time.Location) (guideProgramme, bool) {
	channel := strings.TrimSpace(e.Channel)
	startAt, startOK := parseXMLTVTime(e.Start, fallback)
	endAt, endOK := parseXMLTVTime(e.Stop, fallback)
	title := boundedUTF8(strings.TrimSpace(e.Title), guideMaximumTitleBytes)
	if channel == "" || len(channel) > guideMaximumChannelKey || !startOK || !endOK || !endAt.After(startAt) || title == "" {
		return guideProgramme{}, false
	}
	return guideProgramme{
		ChannelKey: channel, StartAt: startAt, EndAt: endAt, Title: title,
		Description: boundedUTF8(strings.TrimSpace(e.Description), guideMaximumDescBytes),
	}, true
}

// parseXMLTVTime reads "YYYYMMDDhhmmss +hhmm". A time without an offset is
// in the provider's timezone.
func parseXMLTVTime(raw string, fallback *time.Location) (time.Time, bool) {
	raw = strings.TrimSpace(raw)
	if len(raw) < 12 {
		return time.Time{}, false
	}
	if parsed, err := time.Parse("20060102150405 -0700", raw); err == nil {
		return parsed.UTC(), true
	}
	digits := raw
	if index := strings.IndexByte(raw, ' '); index >= 0 {
		digits = raw[:index]
	}
	for _, layout := range []string{"20060102150405", "200601021504"} {
		if len(digits) == len(layout) {
			if parsed, err := time.ParseInLocation(layout, digits, fallback); err == nil {
				return parsed.UTC(), true
			}
		}
	}
	return time.Time{}, false
}

func (s *Store) GuideStatus(ctx context.Context, providerID int64) (*GuideStatus, error) {
	var status GuideStatus
	var fetchedAt int64
	err := s.db.QueryRowContext(ctx, `
		SELECT generation, fetched_at, channel_count, programme_count, source_bytes
		FROM epg_guide_state WHERE provider_id=?`, providerID,
	).Scan(&status.Generation, &fetchedAt, &status.Channels, &status.Programmes, &status.SourceBytes)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	status.FetchedAt = time.UnixMilli(fetchedAt).UTC()
	return &status, nil
}

// guideImport writes one guide generation inside a transaction. Nothing is
// visible to readers until publish commits the new generation.
type guideImport struct {
	tx         *sql.Tx
	providerID int64
	generation int64
	pending    []guideProgramme
	channels   map[string]struct{}
	written    int64
	carried    int64
	now        time.Time
}

func (s *Store) beginGuideImport(ctx context.Context, providerID int64, now time.Time) (*guideImport, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	var generation int64
	err = tx.QueryRowContext(ctx, `SELECT generation FROM epg_guide_state WHERE provider_id=?`, providerID).Scan(&generation)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		_ = tx.Rollback()
		return nil, err
	}
	// A failed earlier import may have left rows for the next generation.
	if _, err := tx.ExecContext(ctx, `DELETE FROM epg_guide_programmes WHERE provider_id=? AND generation>?`,
		providerID, generation); err != nil {
		_ = tx.Rollback()
		return nil, err
	}
	return &guideImport{
		tx: tx, providerID: providerID, generation: generation + 1,
		channels: make(map[string]struct{}), now: now,
	}, nil
}

func (g *guideImport) add(ctx context.Context, programme guideProgramme) error {
	if programme.EndAt.Before(g.now.Add(-guideKeepPast)) || programme.StartAt.After(g.now.Add(guideKeepFuture)) {
		return nil
	}
	if g.written+int64(len(g.pending)) >= guideMaximumProgrammes {
		return errors.New("guide exceeds the programme limit")
	}
	g.pending = append(g.pending, programme)
	if len(g.pending) >= guideInsertBatch {
		return g.flush(ctx)
	}
	return nil
}

func (g *guideImport) flush(ctx context.Context) error {
	if len(g.pending) == 0 {
		return nil
	}
	var query strings.Builder
	query.WriteString(`INSERT INTO epg_guide_programmes(provider_id, generation, channel_key, start_at, end_at, title, description, fixture_candidate) VALUES `)
	args := make([]any, 0, len(g.pending)*8)
	for index, programme := range g.pending {
		if index > 0 {
			query.WriteByte(',')
		}
		query.WriteString("(?,?,?,?,?,?,?,?)")
		args = append(args, g.providerID, g.generation, programme.ChannelKey,
			programme.StartAt.UnixMilli(), programme.EndAt.UnixMilli(), programme.Title,
			programme.Description, guideFixtureCandidateTitle(programme.Title) || liveCoverageTeams.MatchString(programme.Description))
		g.channels[programme.ChannelKey] = struct{}{}
	}
	query.WriteString(` ON CONFLICT(provider_id, generation, channel_key, start_at) DO NOTHING`)
	result, err := g.tx.ExecContext(ctx, query.String(), args...)
	if err != nil {
		return err
	}
	if affected, err := result.RowsAffected(); err == nil {
		g.written += affected
	}
	g.pending = g.pending[:0]
	return nil
}

// carryArchiveHistory copies archived programmes from the published
// generation into the new one: the feed reaches about a day back, but
// archives hold 3 to 7 days. Only guide keys of catch-up channels (matched as
// guideChannelKey does) keep history, and only programmes that started inside
// the deepest archive on the key (at most guideArchiveMaximum) and ended
// before both the import and the key's first programme in the new feed, which
// stays authoritative for its own range. A key the new feed omits keeps none.
// Each import carries the last one's history, so it spans the whole window.
func (g *guideImport) carryArchiveHistory(ctx context.Context) error {
	now := g.now.UnixMilli()
	// feed_from is one primary-key probe per key, and the join reads only the
	// key's programmes in [archive start, feed_from) from the primary key.
	result, err := g.tx.ExecContext(ctx, `
		WITH archive_keys AS (
			SELECT epg_channel_id AS channel_key, CAST(? AS BIGINT) - MAX(catchup_days)*86400000 AS archive_from
			FROM media
			WHERE provider_id=? AND type='LIVE' AND has_catchup=1 AND catchup_days>0
				AND epg_channel_id<>'' AND epg_channel_id<>name
			GROUP BY epg_channel_id
		), carried_keys AS MATERIALIZED (
			SELECT k.channel_key, k.archive_from, (
				SELECT MIN(n.start_at) FROM epg_guide_programmes n
				WHERE n.provider_id=? AND n.generation=? AND n.channel_key=k.channel_key
			) AS feed_from
			FROM archive_keys k
		)
		INSERT INTO epg_guide_programmes(provider_id, generation, channel_key, start_at, end_at, title, description, fixture_candidate)
		SELECT p.provider_id, CAST(? AS BIGINT), p.channel_key, p.start_at, p.end_at, p.title, p.description, p.fixture_candidate
		FROM carried_keys k
		JOIN epg_guide_programmes p ON p.provider_id=? AND p.generation=? AND p.channel_key=k.channel_key
		WHERE k.feed_from IS NOT NULL
			AND p.start_at>=k.archive_from AND p.start_at>=? AND p.start_at<k.feed_from
			AND p.end_at<=k.feed_from AND p.end_at<=?
		ON CONFLICT(provider_id, generation, channel_key, start_at) DO NOTHING`,
		now, g.providerID, g.providerID, g.generation, g.generation, g.providerID, g.generation-1,
		g.now.Add(-guideArchiveMaximum).UnixMilli(), now)
	if err != nil {
		return err
	}
	if affected, err := result.RowsAffected(); err == nil {
		g.carried = affected
	}
	return nil
}

func (g *guideImport) publish(ctx context.Context, sourceBytes int64) (GuideStatus, error) {
	if err := g.flush(ctx); err != nil {
		return GuideStatus{}, err
	}
	if err := g.carryArchiveHistory(ctx); err != nil {
		return GuideStatus{}, err
	}
	// The counts describe the imported feed; carried history is logged apart.
	status := GuideStatus{
		Generation: g.generation, FetchedAt: g.now.Truncate(time.Millisecond),
		Channels: int64(len(g.channels)), Programmes: g.written, SourceBytes: sourceBytes,
	}
	if _, err := g.tx.ExecContext(ctx, `
		INSERT INTO epg_guide_state(provider_id, generation, fetched_at, channel_count, programme_count, source_bytes)
		VALUES(?, ?, ?, ?, ?, ?)
		ON CONFLICT(provider_id) DO UPDATE SET generation=excluded.generation, fetched_at=excluded.fetched_at,
			channel_count=excluded.channel_count, programme_count=excluded.programme_count,
			source_bytes=excluded.source_bytes`,
		g.providerID, status.Generation, status.FetchedAt.UnixMilli(), status.Channels, status.Programmes, sourceBytes,
	); err != nil {
		return GuideStatus{}, err
	}
	if _, err := g.tx.ExecContext(ctx, `DELETE FROM epg_guide_programmes WHERE provider_id=? AND generation<?`,
		g.providerID, g.generation); err != nil {
		return GuideStatus{}, err
	}
	if err := g.tx.Commit(); err != nil {
		return GuideStatus{}, err
	}
	return status, nil
}

func (g *guideImport) rollback() { _ = g.tx.Rollback() }

// GuidePrograms returns one channel's programmes from the published guide.
func (s *Store) GuidePrograms(ctx context.Context, providerID, generation int64, channelKey string) ([]guideProgramme, error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT start_at, end_at, title, description FROM epg_guide_programmes
		WHERE provider_id=? AND generation=? AND channel_key=?
		ORDER BY start_at`, providerID, generation, channelKey)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []guideProgramme
	for rows.Next() {
		var startAt, endAt int64
		programme := guideProgramme{ChannelKey: channelKey}
		if err := rows.Scan(&startAt, &endAt, &programme.Title, &programme.Description); err != nil {
			return nil, err
		}
		programme.StartAt, programme.EndAt = time.UnixMilli(startAt).UTC(), time.UnixMilli(endAt).UTC()
		out = append(out, programme)
	}
	return out, rows.Err()
}

// RefreshGuide imports the provider's XMLTV guide. Only one import runs at a
// time; a failure leaves the previous guide published.
func (s *Service) RefreshGuide(ctx context.Context, reason string) (GuideStatus, error) {
	if !s.guideRunning.CompareAndSwap(false, true) {
		return GuideStatus{}, errors.New("guide refresh already running")
	}
	defer s.guideRunning.Store(false)
	ctx, cancel := context.WithTimeout(ctx, guideFetchTimeout)
	defer cancel()
	started := time.Now()
	var fallback *time.Location
	if account := s.cachedProviderAccount(ctx); account != nil {
		fallback = account.location()
	}
	importer, err := s.store.beginGuideImport(ctx, defaultProviderID, started.UTC())
	if err != nil {
		return GuideStatus{}, err
	}
	sourceBytes, channels, err := s.upstream.StreamGuide(ctx, fallback, func(programme guideProgramme) error {
		return importer.add(ctx, programme)
	})
	if err != nil {
		importer.rollback()
		var upstreamErr *UpstreamError
		if errors.As(err, &upstreamErr) {
			s.reportUpstreamFailure("guide_import", "", err)
		}
		return GuideStatus{}, err
	}
	if importer.written+int64(len(importer.pending)) == 0 {
		importer.rollback()
		return GuideStatus{}, errors.New("provider guide contained no programmes; keeping the previous guide")
	}
	status, err := importer.publish(ctx, sourceBytes)
	if err != nil {
		return GuideStatus{}, err
	}
	s.guideStatus.Store(&status)
	s.fixtureGuideMatches.reset(status.Generation)
	if reason == "startup" {
		// The startup coordinator runs live classification after the guide.
		s.warmFixtureGuideMatches(ctx)
	} else {
		s.queueLiveKindRefresh("guide")
		go func() {
			ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
			defer cancel()
			s.warmFixtureGuideMatches(ctx)
		}()
	}
	log.Printf("event=guide_import reason=%s generation=%d channels_declared=%d channels=%d programmes=%d carried=%d bytes=%d duration=%s",
		reason, status.Generation, channels, status.Channels, status.Programmes, importer.carried, sourceBytes,
		time.Since(started).Round(time.Millisecond))
	return status, nil
}

// publishedGuide returns the last successful import. Its fetch time schedules
// the next refresh. Individual programme times determine what can still air.
func (s *Service) publishedGuide(ctx context.Context) *GuideStatus {
	status := s.guideStatus.Load()
	if status == nil {
		stored, err := s.store.GuideStatus(ctx, defaultProviderID)
		if err != nil {
			log.Printf("guide status read failed: %v", redactError(err))
			return nil
		}
		if stored == nil {
			return nil
		}
		s.guideStatus.CompareAndSwap(nil, stored)
		status = s.guideStatus.Load()
	}
	return status
}

func (s *Service) guideRefreshDue(ctx context.Context, now time.Time) bool {
	return s.publishedGuide(ctx).refreshDue(now)
}

func (s *Service) runGuideRefresh(ctx context.Context, reason string) {
	if !s.guideRefreshDue(ctx, time.Now().UTC()) && reason != "admin" {
		// A restart keeps the published guide but not the in-memory matches.
		if strings.HasSuffix(reason, "startup") && s.publishedGuide(ctx) != nil {
			s.warmFixtureGuideMatches(ctx)
		}
		return
	}
	// A successful import warms the fixture matches itself.
	if _, err := s.RefreshGuide(ctx, reason); err != nil && !errors.Is(err, context.Canceled) {
		log.Printf("guide refresh failed reason=%s: %v", reason, redactError(err))
	}
}

// guideChannelKey is the channel's real XMLTV id; the provider listing leaves
// it empty for channels that have no guide.
func guideChannelKey(media Media) string {
	key := providerGuideKey(media)
	if conflictingGuideEdition(media.Name, key) {
		return ""
	}
	return key
}

// The classifier considers even an imperfect listing as evidence that a
// station is linear. Playback and the directory require an edition match.
func providerGuideKey(media Media) string {
	key := strings.TrimSpace(media.EPGChannelID)
	if key == strings.TrimSpace(media.Name) {
		return ""
	}
	return key
}

// guidePlaceholderTitle matches the hourly "TimeShift 14" blocks the provider
// lists in place of a guide. They name no programme.
var guidePlaceholderTitle = regexp.MustCompile(`(?i)^time\s*shift\s*\d{1,3}$`)

// servedProgram reports whether a programme belongs in a channel's served
// schedule. A placeholder block is kept only once it has ended inside a
// catch-up channel's archive, where it is still the only way to pick an hour
// to replay. It never stands in for what is on now or next.
func servedProgram(media Media, title string, startAt, endAt *time.Time, now time.Time) bool {
	if !guidePlaceholderTitle.MatchString(strings.TrimSpace(title)) {
		return true
	}
	if startAt == nil || endAt == nil || endAt.After(now) || !media.HasCatchup || media.CatchupDays <= 0 {
		return false
	}
	return !startAt.Before(now.Add(-time.Duration(media.CatchupDays) * 24 * time.Hour))
}

// archiveHolds reports whether a catch-up channel's archive holds a
// programme's start: it has started, inside the archive window. A programme
// still on air can then start over from its beginning.
func archiveHolds(media Media, startAt, now time.Time) bool {
	return media.HasCatchup && media.CatchupDays > 0 && startAt.Before(now) &&
		!startAt.Before(now.Add(-time.Duration(media.CatchupDays)*24*time.Hour))
}

// guideProgramsForMedia converts a channel's guide programmes to API programs.
// A catch-up channel marks the programmes its archive holds.
// A timeshifted copy's programmes move by its shift (timeshiftOf).
func guideProgramsForMedia(media Media, programmes []guideProgramme, now time.Time) []Program {
	shift := timeshiftOf(media)
	out := make([]Program, 0, len(programmes))
	for _, programme := range programmes {
		startAt, endAt := programme.StartAt.Add(shift), programme.EndAt.Add(shift)
		if !servedProgram(media, programme.Title, &startAt, &endAt, now) {
			continue
		}
		out = append(out, Program{
			ID:             stringHash(media.ID + ":guide:" + programme.ChannelKey + ":" + startAt.Format(time.RFC3339)),
			MediaID:        media.ID,
			StreamRemoteID: media.RemoteID,
			EPGChannelID:   programme.ChannelKey,
			ChannelID:      programme.ChannelKey,
			Title:          programme.Title,
			Description:    programme.Description,
			Start:          startAt.Format(time.RFC3339),
			End:            endAt.Format(time.RFC3339),
			StartAt:        &startAt,
			EndAt:          &endAt,
			NowPlaying:     !now.Before(startAt) && now.Before(endAt),
			HasArchive:     archiveHolds(media, startAt, now),
		})
	}
	return out
}

// limitPrograms keeps the current and upcoming programs first, then fills the
// remaining budget with the most recent past ones.
func limitPrograms(programs []Program, limit int, now time.Time) []Program {
	if limit <= 0 || len(programs) <= limit {
		return programs
	}
	sort.SliceStable(programs, func(i, j int) bool { return programStart(programs[i]).Before(programStart(programs[j])) })
	firstCurrent := len(programs)
	for index, program := range programs {
		if program.EndAt == nil || program.EndAt.After(now) {
			firstCurrent = index
			break
		}
	}
	upcoming := len(programs) - firstCurrent
	if upcoming >= limit {
		return programs[firstCurrent : firstCurrent+limit]
	}
	return programs[len(programs)-limit:]
}

func programStart(program Program) time.Time {
	if program.StartAt != nil {
		return *program.StartAt
	}
	return time.Time{}
}
