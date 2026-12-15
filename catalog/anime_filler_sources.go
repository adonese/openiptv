package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"html"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"

	"golang.org/x/text/unicode/norm"

	"openiptv/server/iptv-catalog/internal/myanimelist"
)

const (
	AnimeSourceFribb           = "fribb"
	AnimeSourceAnimeFillerList = "animefillerlist"
	AnimeSourceMyAnimeList     = "myanimelist"
	AnimeSourceAniSkip         = "aniskip"

	AnimeFillerCanon      = myanimelist.Canon
	AnimeFillerMixed      = "MIXED"
	AnimeFillerFiller     = myanimelist.Filler
	AnimeFillerRecap      = myanimelist.Recap
	AnimeFillerAnimeCanon = "ANIME_CANON"

	MyAnimeListSourceAuto  = myanimelist.Auto
	MyAnimeListSourceJikan = myanimelist.Jikan
	MyAnimeListSourceHTML  = myanimelist.HTML

	// A generic client name: the sources need no contact details, and this
	// private installation sends none.
	animeFillerUserAgent = myanimelist.UserAgent

	maximumFribbResponseBytes = 64 << 20
	maximumAnimePageBytes     = 8 << 20
	maximumAnimeJSONBytes     = 2 << 20
	maximumAnimeEpisodeNumber = myanimelist.MaximumEpisodeNumber
	maximumAniSkipIntervals   = 16
)

// animeFillerEndpoints are the remote origins; tests point them at fixtures.
type animeFillerEndpoints struct {
	Fribb           string
	AnimeFillerList string
	AniSkip         string
}

var defaultAnimeFillerEndpoints = animeFillerEndpoints{
	Fribb:           "https://raw.githubusercontent.com/Fribb/anime-lists/master/anime-list-full.json",
	AnimeFillerList: "https://www.animefillerlist.com",
	AniSkip:         "https://api.aniskip.com/v2",
}

// Minimum spacing between two requests to one source. AnimeFillerList's
// robots.txt asks for Crawl-delay: 10.
var animeSourceRequestSpacing = map[string]time.Duration{
	AnimeSourceFribb:           time.Second,
	AnimeSourceAnimeFillerList: 11 * time.Second,
	AnimeSourceAniSkip:         3 * time.Second,
}

type animeMapping struct {
	MALID      int64
	TMDBID     int64
	TMDBSeason *int
	TMDBOffset int
	Type       string
}

type animeSourceEpisode = myanimelist.Episode

type animeFillerShow struct {
	Slug string
	Name string
}

type aniSkipInterval struct {
	Type            string `json:"type"`
	StartMS         int64  `json:"start_ms"`
	EndMS           int64  `json:"end_ms"`
	EpisodeLengthMS int64  `json:"episode_length_ms"`
}

// animeSourceError is a remote failure other than "not found". It pauses the
// source; RetryAfter comes from the response when it names one.
type animeSourceError struct {
	Source     string
	Message    string
	RetryAfter time.Duration
}

func (err *animeSourceError) Error() string { return err.Source + ": " + err.Message }

// requestGate spaces requests to one host. Callers reserve the next slot and
// sleep outside the lock.
type requestGate struct {
	mu       sync.Mutex
	interval time.Duration
	next     time.Time
}

func (g *requestGate) wait(ctx context.Context, now func() time.Time) error {
	g.mu.Lock()
	current := now()
	slot := g.next
	if slot.Before(current) {
		slot = current
	}
	g.next = slot.Add(g.interval)
	g.mu.Unlock()
	delay := slot.Sub(current)
	if delay <= 0 {
		return ctx.Err()
	}
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return ctx.Err()
	case <-timer.C:
		return nil
	}
}

// animeSourceGet fetches one document. A 404 returns found=false; every other
// non-200 answer or transport error is an animeSourceError.
func animeSourceGet(ctx context.Context, client *http.Client, source, rawURL, accept string, maximum int64) ([]byte, bool, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, rawURL, nil)
	if err != nil {
		return nil, false, err
	}
	request.Header.Set("User-Agent", animeFillerUserAgent)
	request.Header.Set("Accept", accept)
	response, err := client.Do(request)
	if err != nil {
		if ctx.Err() != nil {
			return nil, false, ctx.Err()
		}
		return nil, false, &animeSourceError{Source: source, Message: "request failed"}
	}
	defer response.Body.Close()
	if response.StatusCode == http.StatusNotFound {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 64<<10))
		return nil, false, nil
	}
	if response.StatusCode != http.StatusOK {
		return nil, false, &animeSourceError{
			Source: source, Message: fmt.Sprintf("HTTP %d", response.StatusCode),
			RetryAfter: parseRetryAfter(response.Header.Get("Retry-After"), time.Now().UTC()),
		}
	}
	body, err := readBoundedBody(response.Body, maximum)
	if err != nil {
		if ctx.Err() != nil {
			return nil, false, ctx.Err()
		}
		return nil, false, &animeSourceError{Source: source, Message: "response could not be read"}
	}
	return body, true, nil
}

// parseFribbAnimeList keeps the entries that name a TMDB show. Entries are
// decoded one by one so one odd record cannot reject the whole list.
func parseFribbAnimeList(body []byte) ([]animeMapping, error) {
	var raw []json.RawMessage
	if err := json.Unmarshal(body, &raw); err != nil {
		return nil, fmt.Errorf("fribb anime list is not a JSON array: %w", err)
	}
	seen := make(map[int64]struct{}, len(raw)/4)
	mappings := make([]animeMapping, 0, len(raw)/4)
	for _, item := range raw {
		var entry struct {
			MALID       *int64          `json:"mal_id"`
			Type        string          `json:"type"`
			TheMovieDB  json.RawMessage `json:"themoviedb_id"`
			Season      json.RawMessage `json:"season"`
			EpisodeOffs json.RawMessage `json:"episode_offset"`
		}
		if json.Unmarshal(item, &entry) != nil || entry.MALID == nil || *entry.MALID < 1 || *entry.MALID > 9999999999 {
			continue
		}
		var tmdb struct {
			TV *int64 `json:"tv"`
		}
		if json.Unmarshal(entry.TheMovieDB, &tmdb) != nil || tmdb.TV == nil || *tmdb.TV < 1 || *tmdb.TV > 9999999999 {
			continue
		}
		kind := strings.ToUpper(strings.TrimSpace(entry.Type))
		if kind == "MOVIE" || len(kind) > 16 {
			continue
		}
		if _, duplicate := seen[*entry.MALID]; duplicate {
			continue
		}
		mapping := animeMapping{MALID: *entry.MALID, TMDBID: *tmdb.TV, Type: kind}
		var season, offset struct {
			TMDB *int `json:"tmdb"`
		}
		if json.Unmarshal(entry.Season, &season) == nil && season.TMDB != nil {
			if *season.TMDB < 0 || *season.TMDB > maximumEpisodeMetadataSeason {
				continue
			}
			value := *season.TMDB
			mapping.TMDBSeason = &value
		}
		if json.Unmarshal(entry.EpisodeOffs, &offset) == nil && offset.TMDB != nil {
			if *offset.TMDB < 0 || *offset.TMDB > maximumAnimeEpisodeNumber {
				continue
			}
			mapping.TMDBOffset = *offset.TMDB
		}
		seen[mapping.MALID] = struct{}{}
		mappings = append(mappings, mapping)
	}
	if len(mappings) == 0 {
		return nil, errors.New("fribb anime list names no TMDB shows")
	}
	return mappings, nil
}

var (
	animeFillerShowLink = regexp.MustCompile(`<a href="/shows/([A-Za-z0-9%._-]{1,200})">([^<]{1,500})</a>`)
	animeFillerRow      = regexp.MustCompile(`(?s)<tr class="([^"]+)"[^>]*>(.*?)</tr>`)
	animeFillerNumber   = regexp.MustCompile(`<td class="Number">\s*([0-9]{1,6})\s*</td>`)
	animeFillerDate     = regexp.MustCompile(`<td class="Date">\s*([0-9]{4}-[0-9]{2}-[0-9]{2})\s*</td>`)
)

// parseAnimeFillerShows reads the /shows index.
func parseAnimeFillerShows(body []byte) []animeFillerShow {
	page := string(body)
	if start := strings.Index(page, `id="ShowList"`); start >= 0 {
		page = page[start:]
	}
	seen := make(map[string]struct{})
	var shows []animeFillerShow
	for _, match := range animeFillerShowLink.FindAllStringSubmatch(page, -1) {
		slug := match[1]
		name := strings.TrimSpace(html.UnescapeString(match[2]))
		if name == "" {
			continue
		}
		if _, duplicate := seen[slug]; duplicate {
			continue
		}
		seen[slug] = struct{}{}
		shows = append(shows, animeFillerShow{Slug: slug, Name: boundedUTF8(name, 512)})
	}
	return shows
}

// parseAnimeFillerEpisodes reads a show page's EpisodeList table. A number
// listed twice with different kinds is dropped.
func parseAnimeFillerEpisodes(body []byte) []animeSourceEpisode {
	page := string(body)
	start := strings.Index(page, `<table class="EpisodeList"`)
	if start < 0 {
		return nil
	}
	page = page[start:]
	if end := strings.Index(page, "</table>"); end >= 0 {
		page = page[:end]
	}
	byNumber := make(map[int]animeSourceEpisode)
	conflicted := make(map[int]bool)
	for _, row := range animeFillerRow.FindAllStringSubmatch(page, -1) {
		classes := strings.Fields(row[1])
		if len(classes) == 0 {
			continue
		}
		kind := ""
		switch classes[0] {
		case "manga_canon":
			kind = AnimeFillerCanon
		case "mixed_canon/filler":
			kind = AnimeFillerMixed
		case "filler":
			kind = AnimeFillerFiller
		case "anime_canon":
			kind = AnimeFillerAnimeCanon
		default:
			continue
		}
		numberMatch := animeFillerNumber.FindStringSubmatch(row[2])
		if numberMatch == nil {
			continue
		}
		number, err := strconv.Atoi(numberMatch[1])
		if err != nil || number < 1 || number > maximumAnimeEpisodeNumber {
			continue
		}
		episode := animeSourceEpisode{Number: number, Kind: kind}
		if dateMatch := animeFillerDate.FindStringSubmatch(row[2]); dateMatch != nil {
			episode.Aired = validTMDBDate(dateMatch[1])
		}
		if existing, found := byNumber[number]; found && existing.Kind != kind {
			conflicted[number] = true
		}
		byNumber[number] = episode
	}
	return myanimelist.SortedEpisodes(byNumber, conflicted)
}

// normalizeAnimeTitle folds case, accents, apostrophes, and punctuation so
// "Hunter × Hunter" and "Hunter x Hunter" compare equal. Nothing fuzzier.
func normalizeAnimeTitle(value string) string {
	var builder strings.Builder
	spacePending := false
	for _, r := range norm.NFKD.String(strings.ToLower(strings.TrimSpace(value))) {
		switch {
		case unicode.Is(unicode.Mn, r) || r == '\'' || r == '’' || r == '`':
			continue
		case r == '×':
			r = 'x'
		case r == '&':
			if builder.Len() > 0 {
				builder.WriteByte(' ')
			}
			builder.WriteString("and")
			spacePending = true
			continue
		}
		if unicode.IsLetter(r) || unicode.IsDigit(r) {
			if spacePending && builder.Len() > 0 {
				builder.WriteByte(' ')
			}
			builder.WriteRune(r)
			spacePending = false
			continue
		}
		spacePending = builder.Len() > 0
	}
	return builder.String()
}

var yearOnly = regexp.MustCompile(`^[0-9]{4}$`)

// matchAnimeFillerShow finds the one AnimeFillerList show whose name equals a
// MyAnimeList title after normalization. AnimeFillerList often names a show
// "English (Romaji)"; the full name and the part before the parentheses are
// tried first, then the parenthesized title. A tie at either step is a miss.
func matchAnimeFillerShow(shows []animeFillerShow, titles []string) (string, bool) {
	wanted := make(map[string]struct{}, len(titles))
	for _, title := range titles {
		if normalized := normalizeAnimeTitle(title); normalized != "" {
			wanted[normalized] = struct{}{}
		}
	}
	if len(wanted) == 0 {
		return "", false
	}
	primary := make(map[string]struct{})
	alternate := make(map[string]struct{})
	for _, show := range shows {
		name := strings.TrimSpace(show.Name)
		keys := []string{name}
		var alternates []string
		if open := strings.LastIndex(name, " ("); open > 0 && strings.HasSuffix(name, ")") {
			inner := strings.TrimSpace(name[open+2 : len(name)-1])
			if !yearOnly.MatchString(inner) {
				keys = append(keys, name[:open])
				alternates = append(alternates, inner)
			}
		}
		for _, key := range keys {
			if _, found := wanted[normalizeAnimeTitle(key)]; found {
				primary[show.Slug] = struct{}{}
			}
		}
		for _, key := range alternates {
			if _, found := wanted[normalizeAnimeTitle(key)]; found {
				alternate[show.Slug] = struct{}{}
			}
		}
	}
	for _, matches := range []map[string]struct{}{primary, alternate} {
		if len(matches) == 1 {
			for slug := range matches {
				return slug, true
			}
		}
		if len(matches) > 1 {
			return "", false
		}
	}
	return "", false
}

// parseAniSkip maps AniSkip's op/ed/recap intervals to segment types and
// ignores mixed-op/mixed-ed.
func parseAniSkip(body []byte) ([]aniSkipInterval, error) {
	var response struct {
		Found   bool `json:"found"`
		Results []struct {
			Interval struct {
				StartTime float64 `json:"startTime"`
				EndTime   float64 `json:"endTime"`
			} `json:"interval"`
			SkipType      string  `json:"skipType"`
			EpisodeLength float64 `json:"episodeLength"`
		} `json:"results"`
	}
	if err := json.Unmarshal(body, &response); err != nil {
		return nil, errors.New("aniskip returned invalid JSON")
	}
	if !response.Found {
		return nil, nil
	}
	var intervals []aniSkipInterval
	for _, result := range response.Results {
		segmentType := ""
		switch result.SkipType {
		case "op":
			segmentType = MediaSegmentIntro
		case "ed":
			segmentType = MediaSegmentOutro
		case "recap":
			segmentType = MediaSegmentRecap
		default:
			continue
		}
		interval := aniSkipInterval{
			Type:            segmentType,
			StartMS:         int64(result.Interval.StartTime * 1000),
			EndMS:           int64(result.Interval.EndTime * 1000),
			EpisodeLengthMS: int64(result.EpisodeLength * 1000),
		}
		if interval.StartMS < 0 || interval.EndMS <= interval.StartMS || interval.EpisodeLengthMS < 0 ||
			interval.EndMS > 24*time.Hour.Milliseconds() {
			continue
		}
		intervals = append(intervals, interval)
		if len(intervals) == maximumAniSkipIntervals {
			break
		}
	}
	return intervals, nil
}

// aniSkipSegments picks, per type, the interval measured on an episode whose
// length is within 3% of the provider's duration (the closest one). When the
// provider duration is unknown, the first interval of each type is used.
func aniSkipSegments(intervals []aniSkipInterval, durationMS int64) []MediaSegment {
	best := make(map[string]aniSkipInterval)
	for _, interval := range intervals {
		if interval.EpisodeLengthMS > 0 && interval.EndMS > interval.EpisodeLengthMS+10_000 {
			continue
		}
		current, found := best[interval.Type]
		if durationMS > 0 {
			if interval.EpisodeLengthMS <= 0 || absInt64(interval.EpisodeLengthMS-durationMS)*100 > durationMS*3 {
				continue
			}
			if found && absInt64(interval.EpisodeLengthMS-durationMS) >= absInt64(current.EpisodeLengthMS-durationMS) {
				continue
			}
		} else if found {
			continue
		}
		best[interval.Type] = interval
	}
	segments := make([]MediaSegment, 0, len(best))
	for _, interval := range best {
		segments = append(segments, MediaSegment{
			Type: interval.Type, StartMS: interval.StartMS, EndMS: interval.EndMS,
			SourceDurationMS: interval.EpisodeLengthMS,
		})
	}
	sort.Slice(segments, func(i, j int) bool { return segments[i].StartMS < segments[j].StartMS })
	return segments
}

func aniSkipURL(base string, malID int64, number int) string {
	query := url.Values{"types[]": {"op", "ed", "recap"}, "episodeLength": {"0"}}
	return fmt.Sprintf("%s/skip-times/%d/%d?%s", strings.TrimRight(base, "/"), malID, number, query.Encode())
}
