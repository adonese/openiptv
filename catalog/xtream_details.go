package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/url"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"
)

const (
	maximumVODPlotBytes          = 32 << 10
	maximumVODTextBytes          = 4 << 10
	maximumVODURLBytes           = 4096
	maximumVODBackdropURLs       = 8
	maximumVODRuntimeMS    int64 = 24 * 60 * 60 * 1000
)

var safeTrailerKey = regexp.MustCompile(`^[A-Za-z0-9_-]{1,128}$`)

// VODDetails fetches and allowlists the normalized portion of Xtream's
// get_vod_info response. The raw response is never persisted or returned.
func (x *XtreamClient) VODDetails(ctx context.Context, vodRemoteID string) (VODDetails, error) {
	root, err := x.fetchObject(ctx, "get_vod_info", map[string]string{"vod_id": vodRemoteID})
	if err != nil {
		return VODDetails{}, err
	}
	maps := make([]map[string]any, 0, 3)
	if info, ok := root["info"].(map[string]any); ok {
		maps = append(maps, info)
	}
	if movieData, ok := root["movie_data"].(map[string]any); ok {
		maps = append(maps, movieData)
	}
	maps = append(maps, root)

	duration := detailDurationMS(maps)
	year := detailIntPtr(maps, "year")
	if year == nil {
		releaseDate := detailText(maps, "release_date", "releasedate")
		if len(releaseDate) >= 4 {
			year = intPtr(intValue(map[string]any{"year": releaseDate[:4]}, "year"))
		}
	}
	details := VODDetails{
		Plot:         detailText(maps, "plot", "description"),
		RuntimeMS:    duration,
		PosterURL:    x.artworkURL(detailText(maps, "movie_image", "cover_big", "cover", "poster", "stream_icon", "image"), true),
		BackdropURLs: x.detailArtworkURLs(maps, "backdrop_path", "backdrop", "background", "fanart"),
		Trailer:      detailText(maps, "youtube_trailer", "trailer"),
		Genre:        detailText(maps, "genre"),
		Cast:         detailText(maps, "cast", "actors"),
		Director:     detailText(maps, "director"),
		ReleaseDate:  detailText(maps, "release_date", "releasedate"),
		Year:         year,
		Rating:       detailRatingPtr(maps),
		ExternalIDs: externalIDsFromMetadata(map[string]string{
			"tmdb_id": detailText(maps, "tmdb_id", "tmdb"),
			"imdb_id": detailText(maps, "imdb_id", "imdb"),
			"tvdb_id": detailText(maps, "tvdb_id", "tvdb"),
		}),
		TechnicalInfo: technicalInfoFromNativeFields(
			maps, TechnicalInfoSourceXtreamVODInfo, TechnicalInfoScopeMedia, time.Now().UTC(),
		),
	}
	details = normalizeVODDetails(details)
	if vodDetailsEmpty(details) {
		return VODDetails{}, &UpstreamError{
			Action: "get_vod_info", Kind: upstreamFailureInvalidResponse,
			Err: errors.New("response contains no usable VOD detail fields"),
		}
	}
	return details, nil
}

func detailText(maps []map[string]any, keys ...string) string {
	for _, values := range maps {
		if value := text(values, keys...); value != "" {
			return value
		}
	}
	return ""
}

func detailDurationMS(maps []map[string]any) *int64 {
	for _, values := range maps {
		if duration := parseDurationMS(text(values, "duration"), int64Value(values, "duration_secs")); duration != nil {
			return duration
		}
	}
	return nil
}

func detailIntPtr(maps []map[string]any, keys ...string) *int {
	for _, values := range maps {
		if value := intValue(values, keys...); value != 0 {
			return intPtr(value)
		}
	}
	return nil
}

func detailRatingPtr(maps []map[string]any) *float64 {
	for _, values := range maps {
		if rating := xtreamRating(values); rating > 0 {
			return floatPtr(rating)
		}
	}
	return nil
}

func (x *XtreamClient) detailArtworkURLs(maps []map[string]any, keys ...string) []string {
	seen := make(map[string]struct{})
	result := make([]string, 0, 2)
	for _, values := range maps {
		for _, key := range keys {
			for _, raw := range stringValues(values[key]) {
				candidate := normalizeHTTPURL(x.artworkURL(raw, true))
				if candidate == "" {
					continue
				}
				if _, duplicate := seen[candidate]; duplicate {
					continue
				}
				seen[candidate] = struct{}{}
				result = append(result, candidate)
				if len(result) == maximumVODBackdropURLs {
					return result
				}
			}
		}
	}
	return result
}

func stringValues(value any) []string {
	switch typed := value.(type) {
	case string:
		trimmed := strings.TrimSpace(typed)
		if strings.HasPrefix(trimmed, "[") {
			var decoded []any
			if json.Unmarshal([]byte(trimmed), &decoded) == nil {
				return stringValues(decoded)
			}
		}
		if trimmed != "" && trimmed != "null" {
			return []string{trimmed}
		}
	case []any:
		result := make([]string, 0, len(typed))
		for _, item := range typed {
			result = append(result, stringValues(item)...)
		}
		return result
	case []string:
		result := make([]string, 0, len(typed))
		for _, item := range typed {
			result = append(result, stringValues(item)...)
		}
		return result
	}
	return nil
}

func normalizeVODDetails(details VODDetails) VODDetails {
	details.Plot = boundedUTF8(strings.TrimSpace(details.Plot), maximumVODPlotBytes)
	details.Genre = boundedUTF8(strings.TrimSpace(details.Genre), maximumVODTextBytes)
	details.Cast = boundedUTF8(strings.TrimSpace(details.Cast), maximumVODTextBytes)
	details.Director = boundedUTF8(strings.TrimSpace(details.Director), maximumVODTextBytes)
	details.ReleaseDate = boundedUTF8(strings.TrimSpace(details.ReleaseDate), 128)
	details.PosterURL = normalizeHTTPURL(details.PosterURL)
	seenBackdrops := make(map[string]struct{})
	backdrops := make([]string, 0, min(len(details.BackdropURLs), maximumVODBackdropURLs))
	for _, raw := range details.BackdropURLs {
		candidate := normalizeHTTPURL(raw)
		if candidate == "" {
			continue
		}
		if _, duplicate := seenBackdrops[candidate]; duplicate {
			continue
		}
		seenBackdrops[candidate] = struct{}{}
		backdrops = append(backdrops, candidate)
		if len(backdrops) == maximumVODBackdropURLs {
			break
		}
	}
	if len(backdrops) == 0 {
		details.BackdropURLs = nil
	} else {
		details.BackdropURLs = backdrops
	}
	if details.RuntimeMS != nil && (*details.RuntimeMS <= 0 || *details.RuntimeMS > maximumVODRuntimeMS) {
		details.RuntimeMS = nil
	}
	if details.Year != nil && (*details.Year < 1800 || *details.Year > 2200) {
		details.Year = nil
	}
	if details.Rating != nil && (*details.Rating < 0 || *details.Rating > 10) {
		details.Rating = nil
	}
	details.Trailer = normalizeTrailer(details.Trailer)
	if len(details.ExternalIDs) != 0 {
		normalized := make(map[string]string, len(details.ExternalIDs))
		for _, key := range []string{"imdb", "tmdb", "tvdb"} {
			value := strings.TrimSpace(details.ExternalIDs[key])
			if value != "" && len(value) <= 128 && metadataOpaqueIdentifier.MatchString(value) {
				normalized[key] = value
			}
		}
		if len(normalized) == 0 {
			details.ExternalIDs = nil
		} else {
			details.ExternalIDs = normalized
		}
	}
	details.TechnicalInfo = normalizeTechnicalInfo(details.TechnicalInfo, time.Time{})
	return details
}

func vodDetailsEmpty(details VODDetails) bool {
	return details.Plot == "" && details.RuntimeMS == nil && details.PosterURL == "" &&
		len(details.BackdropURLs) == 0 && details.Trailer == "" && details.Genre == "" &&
		details.Cast == "" && details.Director == "" && details.ReleaseDate == "" &&
		details.Year == nil && details.Rating == nil && len(details.ExternalIDs) == 0 &&
		details.TechnicalInfo == nil
}

func normalizeHTTPURL(raw string) string {
	raw = strings.TrimSpace(raw)
	if raw == "" || len(raw) > maximumVODURLBytes {
		return ""
	}
	parsed, err := url.Parse(raw)
	if err != nil || (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.Host == "" ||
		parsed.User != nil || redactURL(raw) != raw {
		return ""
	}
	return parsed.String()
}

func normalizeTrailer(raw string) string {
	raw = strings.TrimSpace(raw)
	if raw == "" || len(raw) > maximumVODURLBytes {
		return ""
	}
	if safeTrailerKey.MatchString(raw) {
		return raw
	}
	return normalizeHTTPURL(raw)
}

func boundedUTF8(value string, maximum int) string {
	if maximum <= 0 || len(value) <= maximum {
		return value
	}
	value = value[:maximum]
	for !utf8.ValidString(value) {
		value = value[:len(value)-1]
	}
	return value
}
