package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const (
	tmdbAPIBaseURL            = "https://api.themoviedb.org/3"
	maximumTMDBResponseBytes  = 64 << 10
	defaultTMDBRequestTimeout = 10 * time.Second
)

var validTMDBID = regexp.MustCompile(`^[1-9][0-9]{0,9}$`)

// Production uses the equivalent PostgreSQL migration. This form lets the
// repository's SQLite behavior fixtures exercise the same cache methods.
const tmdbIMDbMappingSchemaSQL = `
CREATE TABLE IF NOT EXISTS tmdb_imdb_mappings(
	media_type TEXT NOT NULL CHECK(media_type IN ('MOVIE', 'SERIES')),
	tmdb_id TEXT NOT NULL CHECK(length(tmdb_id) BETWEEN 1 AND 10),
	imdb_id TEXT NOT NULL CHECK(length(imdb_id) BETWEEN 9 AND 14),
	resolved_at INTEGER NOT NULL,
	PRIMARY KEY(media_type, tmdb_id)
);
CREATE INDEX IF NOT EXISTS tmdb_imdb_mappings_imdb
	ON tmdb_imdb_mappings(imdb_id, media_type);
`

const tmdbIMDbMappingDownSQL = `
DROP INDEX IF EXISTS tmdb_imdb_mappings_imdb;
DROP TABLE IF EXISTS tmdb_imdb_mappings;
`

type tmdbExternalIDClient struct {
	baseURL string
	token   string
	http    *http.Client
}

type tmdbExternalIDResponse struct {
	IMDbID string `json:"imdb_id"`
}

func newTMDBExternalIDClient(token string) *tmdbExternalIDClient {
	return newTMDBExternalIDClientAt(tmdbAPIBaseURL, token)
}

func newTMDBExternalIDClientAt(baseURL, token string) *tmdbExternalIDClient {
	return &tmdbExternalIDClient{
		baseURL: strings.TrimRight(strings.TrimSpace(baseURL), "/"),
		token:   strings.TrimSpace(token),
		http: &http.Client{
			Timeout: defaultTMDBRequestTimeout,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return errors.New("TMDb redirects are not allowed")
			},
		},
	}
}

func (client *tmdbExternalIDClient) imdbID(
	ctx context.Context,
	mediaType string,
	tmdbID string,
) (string, bool, error) {
	mediaType = strings.ToUpper(strings.TrimSpace(mediaType))
	tmdbID = strings.TrimSpace(tmdbID)
	if mediaType != ContentSeries && mediaType != ContentMovie {
		return "", false, &mediaSegmentDependencyError{
			Category: "INVALID_TMDB_IDENTITY", Message: "unsupported TMDb media type", Permanent: true,
		}
	}
	if !validTMDBID.MatchString(tmdbID) {
		return "", false, &mediaSegmentDependencyError{
			Category: "INVALID_TMDB_IDENTITY", Message: "invalid TMDb id", Permanent: true,
		}
	}
	pathType := "movie"
	if mediaType == ContentSeries {
		pathType = "tv"
	}
	endpoint := client.baseURL + "/" + pathType + "/" + url.PathEscape(tmdbID) + "/external_ids"
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return "", false, err
	}
	request.Header.Set("Authorization", "Bearer "+client.token)
	request.Header.Set("Accept", "application/json")
	response, err := client.http.Do(request)
	if err != nil {
		return "", false, &mediaSegmentDependencyError{
			Category: "TMDB_UNAVAILABLE", Message: "TMDb external identity request failed",
		}
	}
	defer response.Body.Close()
	if response.StatusCode == http.StatusNotFound {
		return "", false, nil
	}
	if response.StatusCode != http.StatusOK {
		return "", false, dependencyHTTPError("TMDB", response)
	}
	body, err := readBoundedBody(response.Body, maximumTMDBResponseBytes)
	if err != nil {
		return "", false, &mediaSegmentDependencyError{
			Category: "TMDB_INVALID_RESPONSE", Message: "TMDb external identity response exceeded its limit",
		}
	}
	var decoded tmdbExternalIDResponse
	if err := json.Unmarshal(body, &decoded); err != nil {
		return "", false, &mediaSegmentDependencyError{
			Category: "TMDB_INVALID_RESPONSE", Message: "TMDb returned invalid external identity JSON",
		}
	}
	imdbID := strings.ToLower(strings.TrimSpace(decoded.IMDbID))
	if imdbID == "" {
		return "", false, nil
	}
	if !validIMDbID.MatchString(imdbID) {
		return "", false, &mediaSegmentDependencyError{
			Category: "TMDB_INVALID_RESPONSE", Message: "TMDb returned an invalid IMDb id",
		}
	}
	return imdbID, true, nil
}

func (s *Store) IMDbIDForTMDB(ctx context.Context, mediaType, tmdbID string) (string, error) {
	mediaType = strings.ToUpper(strings.TrimSpace(mediaType))
	tmdbID = strings.TrimSpace(tmdbID)
	if (mediaType != ContentSeries && mediaType != ContentMovie) || !validTMDBID.MatchString(tmdbID) {
		return "", nil
	}
	var imdbID string
	err := s.db.QueryRowContext(ctx, `
		SELECT imdb_id FROM tmdb_imdb_mappings
		WHERE media_type=? AND tmdb_id=?
	`, mediaType, tmdbID).Scan(&imdbID)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	if err != nil {
		return "", err
	}
	return imdbID, nil
}

func (s *Store) StoreTMDBIMDbMapping(
	ctx context.Context,
	mediaType string,
	tmdbID string,
	imdbID string,
	now time.Time,
) error {
	mediaType = strings.ToUpper(strings.TrimSpace(mediaType))
	tmdbID = strings.TrimSpace(tmdbID)
	imdbID = strings.ToLower(strings.TrimSpace(imdbID))
	if (mediaType != ContentSeries && mediaType != ContentMovie) ||
		!validTMDBID.MatchString(tmdbID) || !validIMDbID.MatchString(imdbID) {
		return fmt.Errorf("invalid TMDb to IMDb mapping")
	}
	_, err := s.db.ExecContext(ctx, `
		INSERT INTO tmdb_imdb_mappings(media_type, tmdb_id, imdb_id, resolved_at)
		VALUES(?, ?, ?, ?)
		ON CONFLICT(media_type, tmdb_id) DO UPDATE SET
			imdb_id=excluded.imdb_id,
			resolved_at=excluded.resolved_at
	`, mediaType, tmdbID, imdbID, now.UTC().UnixMilli())
	return err
}

// Walk the (series_id, available, ...) episode index a page at a time.
// Limit before joining media so even a page of deleted series advances.
const cachedEpisodeSeriesPageSize = 32

func (s *Store) cachedEpisodeSeriesPage(ctx context.Context, after string) (ids []string, next string, err error) {
	rows, err := s.db.QueryContext(ctx, `
		SELECT c.series_id, COALESCE(m.type,'') FROM (
			SELECT DISTINCT series_id FROM episodes WHERE available=1 AND series_id>?
			ORDER BY series_id LIMIT `+strconv.Itoa(cachedEpisodeSeriesPageSize)+`
		) c LEFT JOIN media m ON m.id=c.series_id ORDER BY c.series_id`, after)
	if err != nil {
		return nil, "", err
	}
	defer rows.Close()
	var last string
	n := 0
	for rows.Next() {
		var typ string
		if err := rows.Scan(&last, &typ); err != nil {
			return nil, "", err
		}
		n++
		if typ == ContentSeries {
			ids = append(ids, last)
		}
	}
	if n == cachedEpisodeSeriesPageSize {
		next = last
	}
	return ids, next, rows.Err()
}
