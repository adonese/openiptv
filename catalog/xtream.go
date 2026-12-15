package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"maps"
	"math"
	"net/http"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"time"
	"unicode"
)

var xtreamRetryDelay = func(attempt int) time.Duration {
	return time.Duration(attempt) * 2 * time.Second
}

type XtreamClient struct {
	baseURL       string
	username      string
	password      string
	userAgent     string
	sourceHeaders map[string]string
	client        *http.Client
}

func NewXtreamClient(cfg Config) *XtreamClient {
	client := &http.Client{Timeout: 10 * time.Minute}
	if cfg.UpstreamProxyURL != "" {
		transport := http.DefaultTransport.(*http.Transport).Clone()
		transport.Proxy = nil
		transport.DialContext = upstreamEgressDialContext(cfg.UpstreamProxyURL, transport.DialContext)
		client.Transport = transport
	}
	return &XtreamClient{
		baseURL:       normalizeBaseURL(cfg.UpstreamBaseURL),
		username:      cfg.UpstreamUsername,
		password:      cfg.UpstreamPassword,
		userAgent:     cfg.UserAgent,
		sourceHeaders: maps.Clone(cfg.managedSourceHeaders),
		client:        client,
	}
}

func (x *XtreamClient) FetchCategories(ctx context.Context) ([]Category, map[string]map[string]string, error) {
	type spec struct {
		action string
		typ    string
	}
	specs := []spec{
		{"get_live_categories", ContentLive},
		{"get_vod_categories", ContentMovie},
		{"get_series_categories", ContentSeries},
	}
	var out []Category
	names := map[string]map[string]string{
		ContentLive:   {},
		ContentMovie:  {},
		ContentSeries: {},
	}
	for _, item := range specs {
		index := 0
		err := x.streamObjects(ctx, item.action, nil, func(raw map[string]any, _ int) error {
			id := text(raw, "category_id", "id")
			if id == "" {
				id = strconv.Itoa(index)
			}
			name := text(raw, "category_name", "name")
			if name == "" {
				name = "Uncategorized"
			}
			category := Category{
				ProviderID: defaultProviderID,
				RemoteID:   id,
				Name:       name,
				Type:       item.typ,
				SortOrder:  index,
				Locked:     isAdultCategory(name),
			}
			populateCategoryNameParts(&category)
			out = append(out, category)
			names[item.typ][id] = name
			index++
			return nil
		})
		if err != nil {
			return nil, nil, fmt.Errorf("%s: %w", item.action, err)
		}
	}
	return out, names, nil
}

func (x *XtreamClient) StreamMedia(ctx context.Context, categoryNames map[string]map[string]string, write func(Media) error) (CountSet, error) {
	var counts CountSet
	if err := x.streamLive(ctx, categoryNames[ContentLive], write, &counts); err != nil {
		return counts, err
	}
	if err := x.streamMovies(ctx, categoryNames[ContentMovie], write, &counts); err != nil {
		return counts, err
	}
	if err := x.streamSeries(ctx, categoryNames[ContentSeries], write, &counts); err != nil {
		return counts, err
	}
	return counts, nil
}

func (x *XtreamClient) streamLive(ctx context.Context, known map[string]string, write func(Media) error, counts *CountSet) error {
	return x.streamObjects(ctx, "get_live_streams", nil, func(item map[string]any, index int) error {
		id := text(item, "stream_id", "id")
		if id == "" {
			return nil
		}
		name := firstNonBlank(text(item, "name"), "Channel "+id)
		categoryIDs := texts(item, "category_id")
		categoryID := first(categoryIDs)
		categoryNameText := categoryNames(categoryIDs, known)
		extension := firstNonBlank(text(item, "container_extension"), "ts")
		direct := text(item, "direct_source")
		channel := intPtr(intValue(item, "num"))
		if channel == nil {
			value := index + 1
			channel = &value
		}
		media := Media{
			ID:                 stableMediaID(defaultProviderID, ContentLive, id),
			ProviderID:         defaultProviderID,
			RemoteID:           id,
			Type:               ContentLive,
			CategoryRemoteID:   categoryID,
			Name:               name,
			StreamURL:          firstNonBlank(direct, x.streamURL("live", id, extension)),
			LogoURL:            x.artworkURL(text(item, "stream_icon", "logo"), false),
			AddedAt:            epochMillisFromUnixSeconds(text(item, "added")),
			ContainerExtension: extension,
			// Empty when the provider has no guide for the channel. A name is
			// not a guide identity: clients merge channels by this value.
			// Publication also empties an id shared by implausibly many
			// channels (clearSharedGuideIDs).
			EPGChannelID:  text(item, "epg_channel_id", "tvg_id"),
			ChannelNumber: channel,
			HasCatchup:    intValue(item, "tv_archive") == 1,
			CatchupDays:   intValue(item, "tv_archive_duration"),
			Headers:       x.defaultHeaders(),
			Metadata:      compactMetadata("xtream:direct_source", direct, "xtream:category_names", categoryNameText),
			Locked:        intValue(item, "is_adult") == 1 || isAdult(name, categoryNameText),
		}
		counts.Live++
		return write(media)
	})
}

func (x *XtreamClient) streamMovies(ctx context.Context, known map[string]string, write func(Media) error, counts *CountSet) error {
	return x.streamObjects(ctx, "get_vod_streams", nil, func(item map[string]any, _ int) error {
		id := text(item, "stream_id", "id")
		if id == "" {
			return nil
		}
		name := firstNonBlank(text(item, "name"), "Movie "+id)
		categoryIDs := texts(item, "category_id")
		categoryID := first(categoryIDs)
		categoryNameText := categoryNames(categoryIDs, known)
		extension := firstNonBlank(text(item, "container_extension"), "mp4")
		direct := text(item, "direct_source")
		media := Media{
			ID:                 stableMediaID(defaultProviderID, ContentMovie, id),
			ProviderID:         defaultProviderID,
			RemoteID:           id,
			Type:               ContentMovie,
			CategoryRemoteID:   categoryID,
			Name:               name,
			StreamURL:          firstNonBlank(direct, x.streamURL("movie", id, extension)),
			LogoURL:            x.artworkURL(text(item, "stream_icon", "movie_image", "cover_big", "cover", "poster", "image"), true),
			BackdropURL:        x.artworkURL(text(item, "backdrop_path", "backdrop", "background", "fanart"), true),
			Plot:               text(item, "plot"),
			Cast:               text(item, "cast"),
			Director:           text(item, "director"),
			Genre:              text(item, "genre"),
			ReleaseDate:        text(item, "release_date"),
			Year:               intPtr(intValue(item, "year")),
			Rating:             floatPtr(xtreamRating(item)),
			DurationMS:         parseDurationMS(text(item, "duration"), int64Value(item, "duration_secs")),
			AddedAt:            epochMillisFromUnixSeconds(text(item, "added")),
			ContainerExtension: extension,
			Headers:            x.defaultHeaders(),
			Metadata:           xtreamListingMetadata(item, direct, categoryNameText),
			Locked:             intValue(item, "is_adult") == 1 || isAdult(name, categoryNameText),
		}
		counts.Movie++
		return write(media)
	})
}

func (x *XtreamClient) streamSeries(ctx context.Context, known map[string]string, write func(Media) error, counts *CountSet) error {
	return x.streamObjects(ctx, "get_series", nil, func(item map[string]any, _ int) error {
		id := text(item, "series_id", "id")
		if id == "" {
			return nil
		}
		name := firstNonBlank(text(item, "name", "title"), "Series "+id)
		categoryIDs := texts(item, "category_id")
		categoryID := first(categoryIDs)
		categoryNameText := categoryNames(categoryIDs, known)
		releaseDate := text(item, "releaseDate", "release_date")
		var year *int
		if len(releaseDate) >= 4 {
			value, err := strconv.Atoi(releaseDate[:4])
			if err == nil {
				year = &value
			}
		}
		media := Media{
			ID:               stableMediaID(defaultProviderID, ContentSeries, id),
			ProviderID:       defaultProviderID,
			RemoteID:         id,
			Type:             ContentSeries,
			CategoryRemoteID: categoryID,
			Name:             name,
			LogoURL:          x.artworkURL(text(item, "cover", "stream_icon", "cover_big", "poster", "image"), true),
			BackdropURL:      x.artworkURL(text(item, "backdrop_path", "backdrop", "background", "fanart"), true),
			Plot:             text(item, "plot"),
			Cast:             text(item, "cast"),
			Director:         text(item, "director"),
			Genre:            text(item, "genre"),
			ReleaseDate:      releaseDate,
			Year:             year,
			Rating:           floatPtr(xtreamRating(item)),
			AddedAt:          epochMillisFromUnixSeconds(text(item, "last_modified", "added")),
			Headers:          x.defaultHeaders(),
			Metadata:         xtreamListingMetadata(item, "", categoryNameText),
			Locked:           intValue(item, "is_adult") == 1 || isAdult(name, categoryNameText),
		}
		counts.Series++
		return write(media)
	})
}

func (x *XtreamClient) SeriesEpisodes(ctx context.Context, seriesRemoteID string) ([]Episode, error) {
	root, err := x.fetchObject(ctx, "get_series_info", map[string]string{"series_id": seriesRemoteID})
	if err != nil {
		return nil, err
	}
	episodes := root["episodes"]
	if _, series := root["info"].(map[string]any); series && (episodes == nil || episodes == false || episodes == "") {
		// A series with no episodes yet ("coming soon") is answered with its info
		// and an empty episodes value. An error page has no info and still fails.
		episodes = []any{}
	}
	seasons, err := xtreamIndexedCollection(episodes)
	if err != nil {
		return nil, wrapUpstreamResponseError("get_series_info", fmt.Errorf("invalid episodes collection of type %T: %w", episodes, err))
	}
	observedAt := time.Now().UTC()
	var out []Episode
	seen := make(map[string]struct{})
	for _, season := range seasons {
		items, err := xtreamIndexedCollection(season.Value)
		if err != nil {
			return nil, wrapUpstreamResponseError("get_series_info", fmt.Errorf("invalid season episode collection: %w", err))
		}
		for _, raw := range items {
			item, ok := raw.Value.(map[string]any)
			if !ok || item == nil {
				return nil, wrapUpstreamResponseError("get_series_info", errors.New("episode entry must be an object"))
			}
			id, err := xtreamEpisodeIdentifier(item)
			if err != nil {
				return nil, wrapUpstreamResponseError("get_series_info", err)
			}
			if _, duplicate := seen[id]; duplicate {
				return nil, wrapUpstreamResponseError("get_series_info", errors.New("response contains duplicate episode identifiers"))
			}
			seen[id] = struct{}{}
			extension := firstNonBlank(text(item, "container_extension"), "mp4")
			info, _ := item["info"].(map[string]any)
			episode := Episode{
				ID:                 stableMediaID(defaultProviderID, "EPISODE", id),
				ProviderID:         defaultProviderID,
				SeriesID:           stableMediaID(defaultProviderID, ContentSeries, seriesRemoteID),
				SeriesRemoteID:     seriesRemoteID,
				SeasonNumber:       firstNonZero(intValue(item, "season"), season.Index),
				EpisodeNumber:      firstNonZero(intValue(item, "episode_num", "episode"), raw.Index+1),
				Name:               firstNonBlank(text(item, "title"), fmt.Sprintf("Episode %d", raw.Index+1)),
				StreamURL:          x.streamURL("series", id, extension),
				ContainerExtension: extension,
				Plot:               text(info, "plot", "description"),
				ImageURL:           x.artworkURL(text(info, "movie_image", "cover_big", "cover", "image", "thumbnail", "thumb", "poster"), true),
				DurationMS:         parseDurationMS(text(info, "duration"), int64Value(info, "duration_secs")),
				Rating:             floatPtr(floatValue(info, "rating")),
				Headers:            x.defaultHeaders(),
				TechnicalInfo: technicalInfoFromNativeFields(
					[]map[string]any{info, item}, TechnicalInfoSourceXtreamSeriesInfo,
					TechnicalInfoScopeEpisode, observedAt,
				),
			}
			out = append(out, episode)
		}
	}
	return out, nil
}

// Unlike descriptive text, an identity must never be fabricated by stringifying
// an object, array or boolean. A bad identity invalidates the whole collection
// so it cannot replace a complete episode cache with unplayable entries.
func xtreamEpisodeIdentifier(item map[string]any) (string, error) {
	for _, key := range []string{"id", "episode_id"} {
		raw, found := item[key]
		if !found {
			continue
		}
		switch value := raw.(type) {
		case string:
			id := strings.TrimSpace(value)
			if id != "" && id != "null" {
				return id, nil
			}
		case json.Number:
			// fetchObject uses Decoder.UseNumber. Preserve the integer text
			// exactly, including values beyond float64's exact integer range.
			id := value.String()
			if strings.ContainsAny(id, ".eE") {
				return "", errors.New("episode numeric identifier must be an integer")
			}
			return id, nil
		default:
			return "", errors.New("episode identifier must be a string or integer")
		}
	}
	return "", errors.New("episode entry is missing its identifier")
}

type xtreamIndexedValue struct {
	Index int
	Value any
}

// PHP serializes a collection as either a JSON array or a numerically keyed
// object, depending on whether its keys are consecutive and start at zero.
// This applies to both seasons (including season zero) and filtered episode
// lists. Invalid entries must fail the entire refresh: publishing a partial
// collection would mark the omitted cached episodes unavailable.
func xtreamIndexedCollection(value any) ([]xtreamIndexedValue, error) {
	switch values := value.(type) {
	case []any:
		out := make([]xtreamIndexedValue, len(values))
		for index, item := range values {
			out[index] = xtreamIndexedValue{Index: index, Value: item}
		}
		return out, nil
	case map[string]any:
		out := make([]xtreamIndexedValue, 0, len(values))
		seen := make(map[int]struct{}, len(values))
		for key, item := range values {
			index, err := strconv.Atoi(key)
			if err != nil || index < 0 {
				return nil, errors.New("collection keys must be nonnegative integers")
			}
			if _, duplicate := seen[index]; duplicate {
				return nil, errors.New("collection contains duplicate numeric keys")
			}
			seen[index] = struct{}{}
			out = append(out, xtreamIndexedValue{Index: index, Value: item})
		}
		sort.Slice(out, func(i, j int) bool { return out[i].Index < out[j].Index })
		return out, nil
	default:
		return nil, errors.New("collection must be an array or object")
	}
}

func (x *XtreamClient) EPGPrograms(ctx context.Context, media Media, limit int, source string) ([]Program, error) {
	extra := map[string]string{"stream_id": media.RemoteID}
	action := "get_short_epg"
	if source == "simple" {
		action = "get_simple_data_table"
	} else if limit > 0 {
		extra["limit"] = strconv.Itoa(limit)
	}
	root, err := x.fetchObject(ctx, action, extra)
	if err != nil {
		return nil, err
	}
	items := epgItems(root)
	if limit > 0 && len(items) > limit {
		items = items[:limit]
	}
	now := time.Now().UTC()
	out := make([]Program, 0, len(items))
	for index, item := range items {
		program := programFromXtream(item, media, index, now)
		if program.Title == "" && program.Description == "" && program.Start == "" && program.End == "" {
			continue
		}
		out = append(out, program)
	}
	return out, nil
}

func epgItems(root map[string]any) []map[string]any {
	for _, key := range []string{"epg_listings", "programs", "programmes", "items", "data"} {
		if items := mapItems(root[key]); len(items) > 0 {
			return items
		}
	}
	if text(root, "title", "name") == "" && text(root, "start", "start_timestamp") == "" {
		return nil
	}
	return []map[string]any{root}
}

func mapItems(value any) []map[string]any {
	switch typed := value.(type) {
	case []any:
		out := make([]map[string]any, 0, len(typed))
		for _, item := range typed {
			if mapped, ok := item.(map[string]any); ok {
				out = append(out, mapped)
			}
		}
		return out
	case map[string]any:
		out := make([]map[string]any, 0, len(typed))
		keys := make([]string, 0, len(typed))
		for key := range typed {
			keys = append(keys, key)
		}
		sort.Strings(keys)
		for _, key := range keys {
			if mapped, ok := typed[key].(map[string]any); ok {
				out = append(out, mapped)
			}
		}
		return out
	default:
		return nil
	}
}

func programFromXtream(item map[string]any, media Media, index int, now time.Time) Program {
	remoteID := text(item, "id", "program_id", "epg_id")
	title := decodeMaybeBase64(text(item, "title", "name"))
	description := decodeMaybeBase64(text(item, "description", "desc", "plot"))
	start := text(item, "start", "start_time", "start_date")
	end := text(item, "end", "stop", "stop_time", "end_time", "end_date")
	startAt := parseProgramTime(
		item,
		[]string{"start_timestamp", "start_unix", "start_ts"},
		[]string{"start", "start_time", "start_date"},
	)
	endAt := parseProgramTime(
		item,
		[]string{"stop_timestamp", "end_timestamp", "stop_unix", "end_unix", "end_ts"},
		[]string{"end", "stop", "stop_time", "end_time", "end_date"},
	)
	id := remoteID
	if id == "" {
		id = stringHash(media.ID + ":" + start + ":" + end + ":" + title + ":" + strconv.Itoa(index))
	}
	program := Program{
		ID:             id,
		MediaID:        media.ID,
		StreamRemoteID: media.RemoteID,
		EPGChannelID:   media.EPGChannelID,
		ChannelID:      text(item, "channel_id", "epg_channel_id", "channel"),
		Title:          title,
		Description:    description,
		Start:          start,
		End:            end,
		StartAt:        startAt,
		EndAt:          endAt,
		Lang:           text(item, "lang", "language"),
		HasArchive:     intValue(item, "has_archive", "archive") == 1,
	}
	if program.EPGChannelID == "" {
		program.EPGChannelID = program.ChannelID
	}
	if startAt != nil && endAt != nil {
		program.NowPlaying = !now.Before(*startAt) && now.Before(*endAt)
	}
	return program
}

func parseProgramTime(item map[string]any, timestampKeys, textKeys []string) *time.Time {
	for _, key := range timestampKeys {
		raw := text(item, key)
		if raw == "" {
			continue
		}
		value, err := strconv.ParseInt(raw, 10, 64)
		if err != nil || value <= 0 {
			continue
		}
		if value > 1_000_000_000_000 {
			value /= 1000
		}
		parsed := time.Unix(value, 0).UTC()
		return &parsed
	}
	raw := text(item, textKeys...)
	if raw == "" {
		return nil
	}
	for _, layout := range []string{
		time.RFC3339,
		"2006-01-02 15:04:05",
		"2006-01-02T15:04:05",
		"2006-01-02 15:04",
		"2006-01-02",
	} {
		parsed, err := time.ParseInLocation(layout, raw, time.UTC)
		if err == nil {
			parsed = parsed.UTC()
			return &parsed
		}
	}
	return nil
}

func decodeMaybeBase64(value string) string {
	value = strings.TrimSpace(value)
	if value == "" {
		return ""
	}
	for _, decoder := range []*base64.Encoding{
		base64.StdEncoding,
		base64.RawStdEncoding,
		base64.URLEncoding,
		base64.RawURLEncoding,
	} {
		decoded, err := decoder.DecodeString(value)
		if err != nil {
			continue
		}
		text := strings.TrimSpace(string(decoded))
		if text != "" && mostlyPrintable(text) {
			return text
		}
	}
	return value
}

func mostlyPrintable(value string) bool {
	printable := 0
	total := 0
	for _, r := range value {
		total++
		if r == '\n' || r == '\r' || r == '\t' || (r >= 32 && r != 127) {
			printable++
		}
	}
	return total > 0 && printable*100/total >= 90
}

func (x *XtreamClient) fetchObject(ctx context.Context, action string, extra map[string]string) (map[string]any, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, x.apiURL(action, extra), nil)
	if err != nil {
		return nil, &UpstreamError{Action: action, Kind: upstreamFailureRequest, Err: err}
	}
	x.applyRequestHeaders(req)
	resp, err := x.doRequest(req, action)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return nil, &UpstreamError{Action: action, Kind: upstreamFailureHTTPStatus, StatusCode: resp.StatusCode}
	}
	var out map[string]any
	dec := json.NewDecoder(resp.Body)
	dec.UseNumber()
	if err := dec.Decode(&out); err != nil {
		return nil, wrapUpstreamResponseError(action, err)
	}
	if out == nil {
		return nil, wrapUpstreamResponseError(action, errors.New("response must be an object"))
	}
	if err := dec.Decode(new(any)); !errors.Is(err, io.EOF) {
		if err == nil {
			err = errors.New("response contains more than one JSON value")
		}
		return nil, wrapUpstreamResponseError(action, err)
	}
	return out, nil
}

func (x *XtreamClient) streamObjects(ctx context.Context, action string, extra map[string]string, onObject func(map[string]any, int) error) error {
	start := time.Now()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, x.apiURL(action, extra), nil)
	if err != nil {
		return &UpstreamError{Action: action, Kind: upstreamFailureRequest, Err: err}
	}
	x.applyRequestHeaders(req)
	resp, err := x.doRequest(req, action)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return &UpstreamError{Action: action, Kind: upstreamFailureHTTPStatus, StatusCode: resp.StatusCode}
	}
	count, err := decodeObjectStream(resp.Body, func(item map[string]any, index int) error {
		if err := onObject(item, index); err != nil {
			return &streamConsumerError{err: err}
		}
		return nil
	})
	if err != nil {
		var consumerErr *streamConsumerError
		if errors.As(err, &consumerErr) {
			return consumerErr.err
		}
		return wrapUpstreamResponseError(action, err)
	}
	log.Printf("xtream action=%s count=%d duration=%s", action, count, time.Since(start).Round(time.Millisecond))
	return nil
}

type streamConsumerError struct {
	err error
}

func (e *streamConsumerError) Error() string {
	return e.err.Error()
}

func (e *streamConsumerError) Unwrap() error {
	return e.err
}

func (x *XtreamClient) doRequest(req *http.Request, action string) (*http.Response, error) {
	var lastErr error
	for attempt := 1; attempt <= 3; attempt++ {
		resp, err := x.client.Do(req.Clone(req.Context()))
		if err == nil {
			return resp, nil
		}
		if req.Context().Err() != nil {
			return nil, wrapUpstreamTransportError(action, err)
		}
		lastErr = err
		if attempt == 3 {
			break
		}
		delay := xtreamRetryDelay(attempt)
		log.Printf(
			"event=upstream_retry action=%q attempt=%d retry_in=%q kind=%q error=%q",
			action,
			attempt,
			delay.String(),
			classifyUpstreamTransportError(err),
			redactError(err),
		)
		timer := time.NewTimer(delay)
		select {
		case <-req.Context().Done():
			timer.Stop()
			return nil, wrapUpstreamTransportError(action, req.Context().Err())
		case <-timer.C:
		}
	}
	return nil, wrapUpstreamTransportError(action, lastErr)
}

func decodeObjectStream(reader io.Reader, onObject func(map[string]any, int) error) (int, error) {
	dec := json.NewDecoder(reader)
	dec.UseNumber()
	tok, err := dec.Token()
	if err != nil {
		return 0, err
	}
	delim, ok := tok.(json.Delim)
	if !ok {
		return 0, nil
	}
	switch delim {
	case '[':
		return decodeArrayObjects(dec, onObject)
	case '{':
		total := 0
		for dec.More() {
			keyTok, err := dec.Token()
			if err != nil {
				return total, err
			}
			key, _ := keyTok.(string)
			if key == "data" || key == "items" {
				tok, err := dec.Token()
				if err != nil {
					return total, err
				}
				if nested, ok := tok.(json.Delim); ok && nested == '[' {
					count, err := decodeArrayObjects(dec, func(item map[string]any, index int) error {
						return onObject(item, total+index)
					})
					total += count
					if err != nil {
						return total, err
					}
				} else {
					var discard any
					if err := dec.Decode(&discard); err != nil {
						return total, err
					}
				}
				continue
			}
			var discard any
			if err := dec.Decode(&discard); err != nil {
				return total, err
			}
		}
		_, err := dec.Token()
		return total, err
	default:
		return 0, nil
	}
}

func decodeArrayObjects(dec *json.Decoder, onObject func(map[string]any, int) error) (int, error) {
	count := 0
	for dec.More() {
		var item map[string]any
		if err := dec.Decode(&item); err != nil {
			return count, err
		}
		if err := onObject(item, count); err != nil {
			return count, err
		}
		count++
	}
	_, err := dec.Token()
	return count, err
}

func (x *XtreamClient) apiURL(action string, extra map[string]string) string {
	values := url.Values{}
	values.Set("username", x.username)
	values.Set("password", x.password)
	if action != "" {
		values.Set("action", action)
	}
	for key, value := range extra {
		values.Set(key, value)
	}
	return x.baseURL + "/player_api.php?" + values.Encode()
}

func (x *XtreamClient) streamURL(kind string, remoteID string, extension string) string {
	return x.baseURL + "/" + kind + "/" + pathEscape(x.username) + "/" + pathEscape(x.password) + "/" + pathEscape(remoteID) + "." + extension
}

func (x *XtreamClient) defaultHeaders() map[string]string {
	// Managed headers may contain provider credentials. Attach them only to
	// outgoing requests/responses, never the models imported into durable state.
	if x.sourceHeaders != nil {
		return nil
	}
	if x.userAgent == "" {
		return nil
	}
	return map[string]string{"User-Agent": x.userAgent}
}

func (x *XtreamClient) applyRequestHeaders(req *http.Request) {
	if x.sourceHeaders == nil {
		req.Header.Set("User-Agent", x.userAgent)
		return
	}
	for name, value := range x.sourceHeaders {
		req.Header.Set(name, value)
	}
}

func (x *XtreamClient) artworkURL(value string, tmdbPath bool) string {
	value = strings.TrimSpace(value)
	if value == "" || value == "null" || value == "[]" {
		return ""
	}
	if strings.HasPrefix(value, "[") {
		var values []string
		if err := json.Unmarshal([]byte(value), &values); err == nil {
			for _, candidate := range values {
				if strings.TrimSpace(candidate) != "" {
					value = strings.TrimSpace(candidate)
					break
				}
			}
		}
	}
	if strings.HasPrefix(value, "http://") || strings.HasPrefix(value, "https://") {
		return value
	}
	if tmdbPath && strings.HasPrefix(value, "/") {
		return "https://image.tmdb.org/t/p/w500" + value
	}
	base, err := url.Parse(x.baseURL + "/")
	if err != nil {
		return value
	}
	relative, err := url.Parse(value)
	if err != nil {
		return value
	}
	return base.ResolveReference(relative).String()
}

func normalizeBaseURL(raw string) string {
	raw = strings.TrimSpace(raw)
	raw = strings.TrimRight(raw, "/")
	raw = strings.TrimSuffix(raw, "/player_api.php")
	raw = strings.TrimSuffix(raw, "/get.php")
	return raw
}

func text(values map[string]any, keys ...string) string {
	if values == nil {
		return ""
	}
	for _, key := range keys {
		value, ok := values[key]
		if !ok || value == nil {
			continue
		}
		switch typed := value.(type) {
		case string:
			if strings.TrimSpace(typed) != "" && typed != "null" {
				return strings.TrimSpace(typed)
			}
		case json.Number:
			return typed.String()
		case float64:
			return strconv.FormatFloat(typed, 'f', -1, 64)
		case bool:
			return strconv.FormatBool(typed)
		case []any:
			for _, item := range typed {
				if item == nil {
					continue
				}
				text := strings.TrimSpace(fmt.Sprint(item))
				if text != "" && text != "null" {
					return text
				}
			}
		default:
			text := strings.TrimSpace(fmt.Sprint(typed))
			if text != "" && text != "null" {
				return text
			}
		}
	}
	return ""
}

func texts(values map[string]any, keys ...string) []string {
	for _, key := range keys {
		value, ok := values[key]
		if !ok || value == nil {
			continue
		}
		var out []string
		switch typed := value.(type) {
		case []any:
			for _, item := range typed {
				text := strings.TrimSpace(fmt.Sprint(item))
				if text != "" && text != "null" {
					out = append(out, text)
				}
			}
		default:
			text := strings.TrimSpace(fmt.Sprint(typed))
			if text != "" && text != "null" {
				out = append(out, text)
			}
		}
		if len(out) > 0 {
			return out
		}
	}
	return nil
}

func intValue(values map[string]any, keys ...string) int {
	raw := text(values, keys...)
	if raw == "" {
		return 0
	}
	if value, err := strconv.Atoi(raw); err == nil {
		return value
	}
	if value, err := strconv.ParseFloat(raw, 64); err == nil {
		return int(value)
	}
	return 0
}

func int64Value(values map[string]any, keys ...string) int64 {
	raw := text(values, keys...)
	if raw == "" {
		return 0
	}
	if value, err := strconv.ParseInt(raw, 10, 64); err == nil {
		return value
	}
	if value, err := strconv.ParseFloat(raw, 64); err == nil {
		return int64(value)
	}
	return 0
}

func floatValue(values map[string]any, keys ...string) float64 {
	raw := text(values, keys...)
	if raw == "" {
		return 0
	}
	value, _ := strconv.ParseFloat(raw, 64)
	return value
}

// xtreamRating returns a rating on the 0-10 scale, or 0 when unknown. Xtream
// "rating" is already 0-10 and an out-of-range value is untrusted;
// "rating_5based" is the 0-5 fallback, doubled and clamped to 10.
func xtreamRating(values map[string]any) float64 {
	if rating := floatValue(values, "rating"); rating > 0 && rating <= 10 {
		return rating
	}
	rating := floatValue(values, "rating_5based") * 2
	if math.IsNaN(rating) || rating <= 0 {
		return 0
	}
	return math.Min(rating, 10)
}

func intPtr(value int) *int {
	if value == 0 {
		return nil
	}
	return &value
}

func floatPtr(value float64) *float64 {
	if value == 0 {
		return nil
	}
	return &value
}

func first(values []string) string {
	if len(values) == 0 {
		return ""
	}
	return values[0]
}

func firstNonBlank(values ...string) string {
	for _, value := range values {
		if strings.TrimSpace(value) != "" {
			return strings.TrimSpace(value)
		}
	}
	return ""
}

func firstNonZero(values ...int) int {
	for _, value := range values {
		if value != 0 {
			return value
		}
	}
	return 0
}

func categoryNames(ids []string, known map[string]string) string {
	if len(ids) == 0 || len(known) == 0 {
		return ""
	}
	seen := map[string]bool{}
	var out []string
	for _, id := range ids {
		name := known[id]
		if name != "" && !seen[name] {
			seen[name] = true
			out = append(out, name)
		}
	}
	return strings.Join(out, " ")
}

func compactMetadata(pairs ...string) map[string]string {
	out := map[string]string{}
	for i := 0; i+1 < len(pairs); i += 2 {
		key := pairs[i]
		value := strings.TrimSpace(pairs[i+1])
		if key != "" && value != "" {
			out[key] = value
		}
	}
	if len(out) == 0 {
		return nil
	}
	return out
}

func xtreamListingMetadata(item map[string]any, directSource, categoryNameText string) map[string]string {
	return compactMetadata(
		"xtream:direct_source", directSource,
		"xtream:category_names", categoryNameText,
		"tmdb_id", text(item, "tmdb_id", "tmdb"),
		"imdb_id", text(item, "imdb_id", "imdb"),
		"tvdb_id", text(item, "tvdb_id", "tvdb"),
		"original_title", text(item, "original_title"),
		"original_language", text(item, "original_language", "language"),
		"trailer", text(item, "youtube_trailer", "trailer"),
		"episode_runtime", text(item, "episode_run_time", "episode_runtime"),
	)
}

func isAdult(name string, categoryNames ...string) bool {
	if hasAdultMarker(name, false) {
		return true
	}
	for _, categoryName := range categoryNames {
		if hasAdultMarker(categoryName, true) {
			return true
		}
	}
	return false
}

func isAdultCategory(name string) bool {
	return hasAdultMarker(name, true)
}

func hasAdultMarker(value string, category bool) bool {
	tokens := strings.FieldsFunc(strings.ToLower(value), func(r rune) bool {
		return r != '+' && !unicode.IsLetter(r) && !unicode.IsDigit(r) && !unicode.IsMark(r)
	})
	for index, token := range tokens {
		switch token {
		case "adult", "adults", "xxx", "porn", "porno", "pornography", "pornhub",
			"erotic", "erotica", "erotique", "erótico", "erotico", "erotik",
			"sex", "playboy", "18+", "+18", "adulte", "erwachsene",
			"للكبار", "بالغين", "اباحي", "إباحي", "اباحية", "إباحية",
			"взросл", "взрослые", "взрослый", "взрослых", "порно",
			"成人", "情色", "성인":
			return true
		case "hot":
			// "Hot" is too ambiguous for a title, but some providers use it as
			// the complete category label for adult content.
			if category && len(tokens) == 1 {
				return true
			}
		}
		if token == "private" && index+1 < len(tokens) && tokens[index+1] == "spice" {
			return true
		}
		if (token == "18" && index+1 < len(tokens) && tokens[index+1] == "+") ||
			(token == "+" && index+1 < len(tokens) && tokens[index+1] == "18") {
			return true
		}
	}
	return false
}
