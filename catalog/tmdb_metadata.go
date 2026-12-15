package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
)

const (
	tmdbMetadataSourceName       = "tmdb"
	tmdbMetadataAlgorithmVersion = "tmdb-discovery-v2"
	tmdbMetadataAttribution      = "This product uses the TMDB API but is not endorsed or certified by TMDB."
	tmdbMetadataImageBaseURL     = "https://image.tmdb.org/t/p/w1280"
	maximumTMDBMetadataBodyBytes = 2 << 20
	// maximumTMDBSeasonBodyBytes bounds /tv/{id}/season/{n}. TMDB always
	// embeds every episode's crew and guest stars there (not decoded, but
	// over 90% of the body), so long seasons exceed the general limit:
	// Jujutsu Kaisen S1 is about 2.1 MB and Boruto S1 (293 episodes) about
	// 3.1 MB. 32 MiB leaves room for daily soaps with over 1,000 episodes.
	maximumTMDBSeasonBodyBytes = 32 << 20
)

var (
	validTMDBMetadataImagePath = regexp.MustCompile(`^/[A-Za-z0-9._/-]{1,512}$`)
	validTVDBMetadataID        = regexp.MustCompile(`^[1-9][0-9]{0,11}$`)
	validWikidataMetadataID    = regexp.MustCompile(`(?i)^q[1-9][0-9]{0,11}$`)
)

var tmdbDiscoveryMetadataFields = []MetadataField{
	MetadataTitle, MetadataAliases, MetadataGenres, MetadataTags, MetadataPlot,
	MetadataCast, MetadataDirector, MetadataCreator, MetadataYear, MetadataRuntimeMS,
	MetadataLanguage, MetadataCountry, MetadataCollection, MetadataRating,
	MetadataPopularity, MetadataBackdropURL,
}

type TMDBMetadataAdapter struct {
	baseURL      string
	imageBaseURL string
	token        string
	http         *http.Client
	descriptor   MetadataSourceDescriptor
	now          func() time.Time
}

type tmdbMetadataCandidate struct {
	ID               int64  `json:"id"`
	Title            string `json:"title"`
	Name             string `json:"name"`
	OriginalTitle    string `json:"original_title"`
	OriginalName     string `json:"original_name"`
	ReleaseDate      string `json:"release_date"`
	FirstAirDate     string `json:"first_air_date"`
	OriginalLanguage string `json:"original_language"`
}

type tmdbMetadataSearchResponse struct {
	Page       int                     `json:"page"`
	TotalPages int                     `json:"total_pages"`
	Results    []tmdbMetadataCandidate `json:"results"`
}

type tmdbMetadataFindResponse struct {
	MovieResults []tmdbMetadataCandidate `json:"movie_results"`
	TVResults    []tmdbMetadataCandidate `json:"tv_results"`
}

type tmdbMetadataDetails struct {
	ID               int64    `json:"id"`
	Title            string   `json:"title"`
	Name             string   `json:"name"`
	OriginalTitle    string   `json:"original_title"`
	OriginalName     string   `json:"original_name"`
	Overview         string   `json:"overview"`
	OriginalLanguage string   `json:"original_language"`
	ReleaseDate      string   `json:"release_date"`
	FirstAirDate     string   `json:"first_air_date"`
	Runtime          int64    `json:"runtime"`
	EpisodeRunTime   []int64  `json:"episode_run_time"`
	VoteAverage      float64  `json:"vote_average"`
	VoteCount        int64    `json:"vote_count"`
	Popularity       float64  `json:"popularity"`
	BackdropPath     string   `json:"backdrop_path"`
	OriginCountry    []string `json:"origin_country"`
	Genres           []struct {
		Name string `json:"name"`
	} `json:"genres"`
	ProductionCountries []struct {
		ISOCode string `json:"iso_3166_1"`
	} `json:"production_countries"`
	BelongsToCollection *struct {
		Name string `json:"name"`
	} `json:"belongs_to_collection"`
	CreatedBy []struct {
		Name string `json:"name"`
	} `json:"created_by"`
	Credits struct {
		Cast []struct {
			Name  string `json:"name"`
			Order int    `json:"order"`
		} `json:"cast"`
		Crew []struct {
			Name       string `json:"name"`
			Job        string `json:"job"`
			Department string `json:"department"`
		} `json:"crew"`
	} `json:"credits"`
	AlternativeTitles struct {
		Titles []struct {
			Title string `json:"title"`
		} `json:"titles"`
		Results []struct {
			Title string `json:"title"`
		} `json:"results"`
	} `json:"alternative_titles"`
	Keywords struct {
		Keywords []struct {
			Name string `json:"name"`
		} `json:"keywords"`
		Results []struct {
			Name string `json:"name"`
		} `json:"results"`
	} `json:"keywords"`
}

func NewTMDBMetadataAdapter(config TMDBMetadataConfig) (*TMDBMetadataAdapter, error) {
	return newTMDBMetadataAdapterAt(tmdbAPIBaseURL, tmdbMetadataImageBaseURL, config)
}

func newTMDBMetadataAdapterAt(baseURL, imageBaseURL string, config TMDBMetadataConfig) (*TMDBMetadataAdapter, error) {
	baseURL = strings.TrimRight(strings.TrimSpace(baseURL), "/")
	imageBaseURL = strings.TrimRight(strings.TrimSpace(imageBaseURL), "/")
	if baseURL == "" || imageBaseURL == "" {
		return nil, errors.New("TMDB metadata endpoints are required")
	}
	if strings.TrimSpace(config.ReadToken) == "" {
		return nil, errors.New("TMDB metadata read token is required")
	}
	if config.RequestTimeout <= 0 {
		config.RequestTimeout = defaultTMDBRequestTimeout
	}
	if config.MaximumConcurrency <= 0 {
		config.MaximumConcurrency = 2
	}
	if config.RequestsPerMinute <= 0 {
		config.RequestsPerMinute = 30
	}
	if config.DailyRequestBudget <= 0 {
		config.DailyRequestBudget = 1000
	}
	if config.FactTTL <= 0 {
		config.FactTTL = 180 * 24 * time.Hour
	}
	adapter := &TMDBMetadataAdapter{
		baseURL: baseURL, imageBaseURL: imageBaseURL, token: strings.TrimSpace(config.ReadToken),
		http: &http.Client{
			Timeout: config.RequestTimeout,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return errors.New("TMDB metadata redirects are not allowed")
			},
		},
		descriptor: MetadataSourceDescriptor{
			Name: tmdbMetadataSourceName, Attribution: tmdbMetadataAttribution,
			AlgorithmVersion:   tmdbMetadataAlgorithmVersion,
			MaximumConcurrency: config.MaximumConcurrency, RequestsPerMinute: config.RequestsPerMinute,
			DailyRequestBudget: config.DailyRequestBudget, RequestCost: 2, FactTTL: config.FactTTL,
		},
		now: time.Now,
	}
	if _, err := NewMetadataAdapterRegistry(adapter); err != nil {
		return nil, err
	}
	return adapter, nil
}

func (adapter *TMDBMetadataAdapter) Descriptor() MetadataSourceDescriptor {
	return adapter.descriptor
}

func (adapter *TMDBMetadataAdapter) Enrich(
	ctx context.Context,
	requests []EnrichmentRequest,
) ([]MetadataFact, error) {
	if adapter == nil || adapter.http == nil {
		return nil, errors.New("TMDB metadata adapter is unavailable")
	}
	if len(requests) > 1 {
		return nil, errors.New("TMDB metadata adapter accepts one work per enrichment call")
	}
	facts := make([]MetadataFact, 0, len(requests)*10)
	for _, request := range requests {
		candidate, confidence, found, err := adapter.resolveCandidate(ctx, request)
		if err != nil {
			return nil, err
		}
		if !found {
			continue
		}
		details, found, err := adapter.loadDetails(ctx, request.MediaType, candidate.ID)
		if err != nil {
			return nil, err
		}
		if !found || details.ID != candidate.ID {
			continue
		}
		facts = append(facts, adapter.metadataFacts(request, details, confidence)...)
	}
	return facts, nil
}

func (adapter *TMDBMetadataAdapter) resolveCandidate(
	ctx context.Context,
	request EnrichmentRequest,
) (tmdbMetadataCandidate, float64, bool, error) {
	mediaType := strings.ToUpper(strings.TrimSpace(request.MediaType))
	identities := normalizedExternalIdentities(request.ExternalIDs)
	for _, source := range []string{"tmdb", "imdb", "tvdb", "wikidata"} {
		for _, identity := range identities {
			if identity.Source != source || !validTMDBLookupIdentity(mediaType, identity) {
				continue
			}
			if source == "tmdb" {
				id, _ := strconv.ParseInt(identity.ID, 10, 64)
				return tmdbMetadataCandidate{ID: id}, 1, true, nil
			}
			candidate, found, err := adapter.findByExternalID(ctx, mediaType, identity)
			return candidate, 0.99, found, err
		}
	}
	if request.Year <= 0 || normalizeCanonicalTitle(request.Title) == "" {
		return tmdbMetadataCandidate{}, 0, false, nil
	}
	candidate, found, err := adapter.searchByTitleYear(ctx, mediaType, request.Title, request.Year)
	return candidate, 0.92, found, err
}

func (adapter *TMDBMetadataAdapter) findByExternalID(
	ctx context.Context,
	mediaType string,
	identity ExternalIdentity,
) (tmdbMetadataCandidate, bool, error) {
	externalSource := map[string]string{
		"imdb": "imdb_id", "tvdb": "tvdb_id", "wikidata": "wikidata_id",
	}[identity.Source]
	query := url.Values{"external_source": []string{externalSource}}
	var response tmdbMetadataFindResponse
	found, err := adapter.getJSON(ctx, "/find/"+url.PathEscape(identity.ID), query, &response)
	if err != nil || !found {
		return tmdbMetadataCandidate{}, false, err
	}
	results := response.MovieResults
	if mediaType == ContentSeries {
		results = response.TVResults
	}
	results = uniqueTMDBMetadataCandidates(results)
	if len(results) != 1 || results[0].ID <= 0 {
		return tmdbMetadataCandidate{}, false, nil
	}
	return results[0], true, nil
}

func (adapter *TMDBMetadataAdapter) searchByTitleYear(
	ctx context.Context,
	mediaType string,
	title string,
	year int,
) (tmdbMetadataCandidate, bool, error) {
	path := "/search/movie"
	yearParameter := "primary_release_year"
	if mediaType == ContentSeries {
		path = "/search/tv"
		yearParameter = "first_air_date_year"
	}
	query := url.Values{
		"query":         []string{strings.TrimSpace(title)},
		yearParameter:   []string{strconv.Itoa(year)},
		"include_adult": []string{"false"},
		"page":          []string{"1"},
	}
	var response tmdbMetadataSearchResponse
	found, err := adapter.getJSON(ctx, path, query, &response)
	if err != nil || !found {
		return tmdbMetadataCandidate{}, false, err
	}
	// Search is intentionally one bounded upstream call. If more pages exist,
	// unseen exact duplicates cannot be ruled out conservatively.
	if response.Page != 1 || response.TotalPages != 1 {
		return tmdbMetadataCandidate{}, false, nil
	}
	wantedTitle := normalizeCanonicalTitle(title)
	matches := make([]tmdbMetadataCandidate, 0, 1)
	for _, candidate := range response.Results {
		if candidate.ID <= 0 || tmdbMetadataCandidateYear(candidate, mediaType) != year {
			continue
		}
		candidateTitles := []string{candidate.Title, candidate.Name, candidate.OriginalTitle, candidate.OriginalName}
		exact := false
		for _, candidateTitle := range candidateTitles {
			if normalizeCanonicalTitle(candidateTitle) == wantedTitle {
				exact = true
				break
			}
		}
		if exact {
			matches = append(matches, candidate)
		}
	}
	matches = uniqueTMDBMetadataCandidates(matches)
	if len(matches) != 1 {
		return tmdbMetadataCandidate{}, false, nil
	}
	return matches[0], true, nil
}

func (adapter *TMDBMetadataAdapter) loadDetails(
	ctx context.Context,
	mediaType string,
	id int64,
) (tmdbMetadataDetails, bool, error) {
	pathType := "movie"
	if mediaType == ContentSeries {
		pathType = "tv"
	}
	query := url.Values{
		"append_to_response": []string{"alternative_titles,keywords,credits,external_ids"},
		"language":           {"en-US"},
	}
	var details tmdbMetadataDetails
	found, err := adapter.getJSON(ctx, "/"+pathType+"/"+strconv.FormatInt(id, 10), query, &details)
	return details, found, err
}

func (adapter *TMDBMetadataAdapter) metadataFacts(
	request EnrichmentRequest,
	details tmdbMetadataDetails,
	confidence float64,
) []MetadataFact {
	requested := make(map[MetadataField]struct{}, len(request.Fields))
	for _, field := range request.Fields {
		requested[field] = struct{}{}
	}
	wants := func(field MetadataField) bool {
		if len(requested) == 0 {
			return true
		}
		_, found := requested[field]
		return found
	}
	now := adapter.now().UTC().Truncate(time.Millisecond)
	recordID := strconv.FormatInt(details.ID, 10)
	facts := make([]MetadataFact, 0, len(tmdbDiscoveryMetadataFields))
	appendFact := func(field MetadataField, value any, present bool) {
		if !present || !wants(field) {
			return
		}
		encoded, err := json.Marshal(value)
		if err != nil {
			return
		}
		facts = append(facts, MetadataFact{
			WorkID: request.WorkID, Field: field, ValueJSON: encoded,
			Source: tmdbMetadataSourceName, SourceRecordID: recordID,
			SourceVersion: tmdbMetadataAlgorithmVersion, Confidence: confidence,
			ObservedAt: now, Attribution: tmdbMetadataAttribution,
		})
	}

	title := strings.TrimSpace(details.Title)
	originalTitle := strings.TrimSpace(details.OriginalTitle)
	date := details.ReleaseDate
	if request.MediaType == ContentSeries {
		title = strings.TrimSpace(details.Name)
		originalTitle = strings.TrimSpace(details.OriginalName)
		date = details.FirstAirDate
	}
	appendFact(MetadataTitle, title, title != "")
	aliases := tmdbMetadataAliases(title, originalTitle, details)
	appendFact(MetadataAliases, aliases, len(aliases) > 0)
	genres := make([]string, 0, len(details.Genres))
	for _, genre := range details.Genres {
		genres = append(genres, genre.Name)
	}
	genres = boundedDistinctMetadataStrings(genres, 32)
	appendFact(MetadataGenres, genres, len(genres) > 0)
	keywords := make([]string, 0, len(details.Keywords.Keywords)+len(details.Keywords.Results))
	for _, keyword := range details.Keywords.Keywords {
		keywords = append(keywords, keyword.Name)
	}
	for _, keyword := range details.Keywords.Results {
		keywords = append(keywords, keyword.Name)
	}
	keywords = boundedDistinctMetadataStrings(keywords, 32)
	appendFact(MetadataTags, keywords, len(keywords) > 0)
	appendFact(MetadataPlot, strings.TrimSpace(details.Overview), strings.TrimSpace(details.Overview) != "")

	sort.SliceStable(details.Credits.Cast, func(i, j int) bool {
		if details.Credits.Cast[i].Order != details.Credits.Cast[j].Order {
			return details.Credits.Cast[i].Order < details.Credits.Cast[j].Order
		}
		return details.Credits.Cast[i].Name < details.Credits.Cast[j].Name
	})
	cast := make([]string, 0, min(20, len(details.Credits.Cast)))
	for _, credit := range details.Credits.Cast {
		cast = append(cast, credit.Name)
	}
	cast = boundedDistinctMetadataStrings(cast, 20)
	appendFact(MetadataCast, cast, len(cast) > 0)
	directors := make([]string, 0, 4)
	for _, credit := range details.Credits.Crew {
		if strings.EqualFold(strings.TrimSpace(credit.Job), "Director") {
			directors = append(directors, credit.Name)
		}
	}
	directors = boundedDistinctMetadataStrings(directors, 10)
	appendFact(MetadataDirector, directors, len(directors) > 0)
	creators := make([]string, 0, len(details.CreatedBy))
	for _, creator := range details.CreatedBy {
		creators = append(creators, creator.Name)
	}
	creators = boundedDistinctMetadataStrings(creators, 10)
	appendFact(MetadataCreator, creators, len(creators) > 0)
	if year := metadataYear(date); year > 0 {
		appendFact(MetadataYear, year, true)
	}
	runtimeMinutes := details.Runtime
	if runtimeMinutes <= 0 && len(details.EpisodeRunTime) > 0 {
		runtimeMinutes = details.EpisodeRunTime[0]
	}
	appendFact(MetadataRuntimeMS, runtimeMinutes*60_000, runtimeMinutes > 0)
	language := strings.ToLower(strings.TrimSpace(details.OriginalLanguage))
	appendFact(MetadataLanguage, language, language != "")
	country := tmdbMetadataOriginCountry(details)
	appendFact(MetadataCountry, country, country != "")
	if details.BelongsToCollection != nil {
		collection := strings.TrimSpace(details.BelongsToCollection.Name)
		appendFact(MetadataCollection, collection, collection != "")
	}
	appendFact(MetadataRating, credibleTMDBRating(details.VoteAverage, details.VoteCount), details.VoteCount > 0 &&
		!math.IsNaN(details.VoteAverage) && !math.IsInf(details.VoteAverage, 0) &&
		details.VoteAverage >= 0 && details.VoteAverage <= 10)
	appendFact(MetadataPopularity, normalizeTMDBPopularity(details.Popularity),
		!math.IsNaN(details.Popularity) && !math.IsInf(details.Popularity, 0) && details.Popularity >= 0)
	if validTMDBMetadataImagePath.MatchString(details.BackdropPath) {
		appendFact(MetadataBackdropURL, adapter.imageBaseURL+details.BackdropPath, true)
	}
	return facts
}

func (adapter *TMDBMetadataAdapter) getJSON(
	ctx context.Context,
	path string,
	query url.Values,
	destination any,
) (bool, error) {
	return adapter.getJSONLimited(ctx, path, query, destination, maximumTMDBMetadataBodyBytes)
}

func (adapter *TMDBMetadataAdapter) getJSONLimited(
	ctx context.Context,
	path string,
	query url.Values,
	destination any,
	maximumBodyBytes int,
) (bool, error) {
	endpoint := adapter.baseURL + path
	if encoded := query.Encode(); encoded != "" {
		endpoint += "?" + encoded
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return false, err
	}
	request.Header.Set("Authorization", "Bearer "+adapter.token)
	request.Header.Set("Accept", "application/json")
	response, err := adapter.http.Do(request)
	if err != nil {
		return false, err
	}
	defer response.Body.Close()
	if response.StatusCode == http.StatusNotFound {
		return false, nil
	}
	if response.StatusCode != http.StatusOK {
		return false, &MetadataSourceHTTPError{
			StatusCode: response.StatusCode,
			RetryAfter: ParseMetadataRetryAfter(response.Header.Get("Retry-After"), adapter.now()),
		}
	}
	limited := io.LimitReader(response.Body, int64(maximumBodyBytes)+1)
	body, err := io.ReadAll(limited)
	if err != nil {
		return false, err
	}
	if len(body) > maximumBodyBytes {
		return false, fmt.Errorf("%w: TMDB response exceeded its size limit", ErrMalformedMetadataResponse)
	}
	if err := json.Unmarshal(body, destination); err != nil {
		return false, fmt.Errorf("%w: TMDB returned invalid JSON", ErrMalformedMetadataResponse)
	}
	return true, nil
}

// tmdbTVSeason is the trimmed /tv/{id}/season/{n} contract used for
// display-only episode metadata. Crew and guest stars are not decoded.
type tmdbTVSeason struct {
	ID           int64  `json:"id"`
	SeasonNumber int    `json:"season_number"`
	AirDate      string `json:"air_date"`
	Episodes     []struct {
		ID            int64  `json:"id"`
		EpisodeNumber int    `json:"episode_number"`
		SeasonNumber  int    `json:"season_number"`
		Name          string `json:"name"`
		Overview      string `json:"overview"`
		StillPath     string `json:"still_path"`
		AirDate       string `json:"air_date"`
		Runtime       *int   `json:"runtime"`
	} `json:"episodes"`
}

// tmdbTVSeriesSummary is the trimmed /tv/{id} season list used only to map
// absolute and year-numbered provider seasons.
type tmdbTVSeriesSummary struct {
	ID      int64 `json:"id"`
	Seasons []struct {
		SeasonNumber int    `json:"season_number"`
		EpisodeCount int    `json:"episode_count"`
		AirDate      string `json:"air_date"`
	} `json:"seasons"`
}

// TVSeason loads one TMDB season in one language. A 404 is reported as
// found=false so callers can cache the negative result.
func (adapter *TMDBMetadataAdapter) TVSeason(
	ctx context.Context,
	tvID int64,
	season int,
	language string,
) (tmdbTVSeason, bool, error) {
	var response tmdbTVSeason
	if adapter == nil || adapter.http == nil {
		return response, false, errors.New("TMDB metadata adapter is unavailable")
	}
	if tvID <= 0 || season < 0 {
		return response, false, errors.New("TMDB season coordinates are invalid")
	}
	query := url.Values{"language": []string{language}}
	path := "/tv/" + strconv.FormatInt(tvID, 10) + "/season/" + strconv.Itoa(season)
	found, err := adapter.getJSONLimited(ctx, path, query, &response, maximumTMDBSeasonBodyBytes)
	return response, found, err
}

// TVSeriesSummary loads the language-independent season list of one show.
func (adapter *TMDBMetadataAdapter) TVSeriesSummary(ctx context.Context, tvID int64) (tmdbTVSeriesSummary, bool, error) {
	var response tmdbTVSeriesSummary
	if adapter == nil || adapter.http == nil {
		return response, false, errors.New("TMDB metadata adapter is unavailable")
	}
	if tvID <= 0 {
		return response, false, errors.New("TMDB series id is invalid")
	}
	query := url.Values{"language": []string{tmdbEpisodeFallbackLanguage}}
	found, err := adapter.getJSON(ctx, "/tv/"+strconv.FormatInt(tvID, 10), query, &response)
	return response, found, err
}

func validTMDBLookupIdentity(mediaType string, identity ExternalIdentity) bool {
	switch identity.Source {
	case "tmdb":
		return validTMDBID.MatchString(identity.ID)
	case "imdb":
		return validIMDbID.MatchString(strings.ToLower(identity.ID))
	case "tvdb":
		return mediaType == ContentSeries && validTVDBMetadataID.MatchString(identity.ID)
	case "wikidata":
		return validWikidataMetadataID.MatchString(identity.ID)
	default:
		return false
	}
}

func uniqueTMDBMetadataCandidates(values []tmdbMetadataCandidate) []tmdbMetadataCandidate {
	seen := make(map[int64]struct{}, len(values))
	result := make([]tmdbMetadataCandidate, 0, len(values))
	for _, value := range values {
		if value.ID <= 0 {
			continue
		}
		if _, duplicate := seen[value.ID]; duplicate {
			continue
		}
		seen[value.ID] = struct{}{}
		result = append(result, value)
	}
	sort.Slice(result, func(i, j int) bool { return result[i].ID < result[j].ID })
	return result
}

func tmdbMetadataCandidateYear(candidate tmdbMetadataCandidate, mediaType string) int {
	date := candidate.ReleaseDate
	if mediaType == ContentSeries {
		date = candidate.FirstAirDate
	}
	return metadataYear(date)
}

func metadataYear(value string) int {
	value = strings.TrimSpace(value)
	if len(value) < 4 {
		return 0
	}
	year, err := strconv.Atoi(value[:4])
	if err != nil || year < 1000 || year > 2200 {
		return 0
	}
	return year
}

func tmdbMetadataAliases(title, originalTitle string, details tmdbMetadataDetails) []string {
	values := []string{originalTitle}
	for _, value := range details.AlternativeTitles.Titles {
		values = append(values, value.Title)
	}
	for _, value := range details.AlternativeTitles.Results {
		values = append(values, value.Title)
	}
	aliases := boundedDistinctMetadataStrings(values, maximumCanonicalFeatureValues)
	primary := normalizeCanonicalTitle(title)
	result := aliases[:0]
	for _, alias := range aliases {
		if normalizeCanonicalTitle(alias) != primary {
			result = append(result, alias)
		}
	}
	return result
}

func boundedDistinctMetadataStrings(values []string, limit int) []string {
	seen := make(map[string]struct{}, len(values))
	result := make([]string, 0, min(limit, len(values)))
	for _, raw := range values {
		value := strings.Join(strings.Fields(strings.TrimSpace(raw)), " ")
		key := normalizeCanonicalTitle(value)
		if value == "" || key == "" || len(value) > 512 {
			continue
		}
		if _, duplicate := seen[key]; duplicate {
			continue
		}
		seen[key] = struct{}{}
		result = append(result, value)
		if len(result) == limit {
			break
		}
	}
	return result
}

func tmdbMetadataOriginCountry(details tmdbMetadataDetails) string {
	for _, value := range details.OriginCountry {
		if country := normalizeOriginCountryCode(value); country != "" {
			return country
		}
	}
	for _, value := range details.ProductionCountries {
		if country := normalizeOriginCountryCode(value.ISOCode); country != "" {
			return country
		}
	}
	return ""
}

func normalizeOriginCountryCode(value string) string {
	value = strings.ToUpper(strings.TrimSpace(value))
	if len(value) != 2 || value[0] < 'A' || value[0] > 'Z' || value[1] < 'A' || value[1] > 'Z' {
		return ""
	}
	return value
}

// TMDB averages rest on very different numbers of votes: a title one person
// rated 10 is not better than one 25,000 people rated 8.2. Each average is
// blended with a neutral prior, weighted by its votes (a Bayesian average, as
// IMDb's Top 250 uses), so an average needs many votes to move far from the
// middle. Recommendations are the only reader of this rating.
const (
	tmdbRatingPrior      = 6.0
	tmdbRatingPriorVotes = 50
)

func credibleTMDBRating(average float64, votes int64) float64 {
	if votes <= 0 {
		return average
	}
	count := float64(votes)
	rating := (average*count + tmdbRatingPrior*tmdbRatingPriorVotes) / (count + tmdbRatingPriorVotes)
	return math.Round(rating*100) / 100
}

func normalizeTMDBPopularity(value float64) float64 {
	if math.IsNaN(value) || math.IsInf(value, 0) || value <= 0 {
		return 0
	}
	return clamp01(value / (value + 50))
}

var _ MetadataSourceAdapter = (*TMDBMetadataAdapter)(nil)
