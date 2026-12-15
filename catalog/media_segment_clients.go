package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"
)

const maximumAnalyzerResponseBytes = 2 << 20

type mediaSegmentDependencyError struct {
	Category   string
	Message    string
	RetryAfter time.Duration
	Permanent  bool
}

func (err *mediaSegmentDependencyError) Error() string {
	if err == nil {
		return ""
	}
	return err.Message
}

type analyzerSeasonRequest struct {
	RequestID        string                   `json:"request_id"`
	AlgorithmVersion string                   `json:"algorithm_version"`
	SeriesID         string                   `json:"series_id"`
	SeriesTitle      string                   `json:"series_title"`
	IMDbID           string                   `json:"imdb_id,omitempty"`
	SeasonNumber     int                      `json:"season_number"`
	Episodes         []analyzerEpisodeRequest `json:"episodes"`
}

type analyzerEpisodeRequest struct {
	MediaID       string            `json:"media_id"`
	EpisodeNumber int               `json:"episode_number"`
	StreamURL     string            `json:"stream_url"`
	DurationMS    int64             `json:"duration_ms,omitempty"`
	Headers       map[string]string `json:"headers,omitempty"`
}

type analyzerSeasonResponse struct {
	AlgorithmVersion string                  `json:"algorithm_version"`
	Results          []analyzerEpisodeResult `json:"results"`
}

type analyzerEpisodeResult struct {
	MediaID  string                    `json:"media_id"`
	Segments []analyzerSegmentResponse `json:"segments"`
}

type analyzerSegmentResponse struct {
	Type       string   `json:"type"`
	StartMS    int64    `json:"start_ms"`
	EndMS      int64    `json:"end_ms"`
	Confidence *float64 `json:"confidence,omitempty"`
}

type mediaSegmentAnalyzerClient struct {
	baseURL          string
	token            string
	algorithmVersion string
	http             *http.Client
}

func newMediaSegmentAnalyzerClient(cfg MediaSegmentAnalyzerConfig) *mediaSegmentAnalyzerClient {
	return &mediaSegmentAnalyzerClient{
		baseURL: strings.TrimRight(strings.TrimSpace(cfg.BaseURL), "/"),
		token:   cfg.Token, algorithmVersion: cfg.AlgorithmVersion,
		http: &http.Client{
			Timeout: cfg.RequestTimeout,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return errors.New("media segment analyzer redirects are not allowed")
			},
		},
	}
}

func (client *mediaSegmentAnalyzerClient) analyzeSeason(
	ctx context.Context,
	requestBody analyzerSeasonRequest,
) (map[string][]MediaSegment, error) {
	requestBody.AlgorithmVersion = client.algorithmVersion
	if len(requestBody.Episodes) < 2 || len(requestBody.Episodes) > 256 {
		return nil, &mediaSegmentDependencyError{Category: "INVALID_ANALYSIS_INPUT", Message: "analyzer requires between 2 and 256 episodes", Permanent: true}
	}
	durations := make(map[string]int64, len(requestBody.Episodes))
	for _, episode := range requestBody.Episodes {
		if episode.MediaID == "" || episode.EpisodeNumber <= 0 || strings.TrimSpace(episode.StreamURL) == "" {
			return nil, &mediaSegmentDependencyError{Category: "INVALID_ANALYSIS_INPUT", Message: "analyzer episode identity and stream are required", Permanent: true}
		}
		if _, duplicate := durations[episode.MediaID]; duplicate {
			return nil, &mediaSegmentDependencyError{Category: "INVALID_ANALYSIS_INPUT", Message: "duplicate analyzer media id", Permanent: true}
		}
		durations[episode.MediaID] = episode.DurationMS
	}
	encoded, err := json.Marshal(requestBody)
	if err != nil {
		return nil, err
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, client.baseURL+"/v1/analyze/season", bytes.NewReader(encoded))
	if err != nil {
		return nil, err
	}
	request.Header.Set("Authorization", "Bearer "+client.token)
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("Accept", "application/json")
	response, err := client.http.Do(request)
	if err != nil {
		return nil, &mediaSegmentDependencyError{Category: "ANALYZER_UNAVAILABLE", Message: "media segment analyzer request failed"}
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return nil, dependencyHTTPError("ANALYZER", response)
	}
	body, err := readBoundedBody(response.Body, maximumAnalyzerResponseBytes)
	if err != nil {
		return nil, &mediaSegmentDependencyError{Category: "ANALYZER_INVALID_RESPONSE", Message: err.Error()}
	}
	var decoded analyzerSeasonResponse
	if err := json.Unmarshal(body, &decoded); err != nil {
		return nil, &mediaSegmentDependencyError{Category: "ANALYZER_INVALID_RESPONSE", Message: "media segment analyzer returned invalid JSON"}
	}
	if decoded.AlgorithmVersion != client.algorithmVersion {
		return nil, &mediaSegmentDependencyError{Category: "ANALYZER_VERSION_MISMATCH", Message: "media segment analyzer version mismatch", Permanent: true}
	}
	results := make(map[string][]MediaSegment, len(decoded.Results))
	for _, result := range decoded.Results {
		duration, expected := durations[result.MediaID]
		if !expected {
			return nil, &mediaSegmentDependencyError{Category: "ANALYZER_INVALID_RESPONSE", Message: "media segment analyzer returned an unknown media id"}
		}
		if _, duplicate := results[result.MediaID]; duplicate {
			return nil, &mediaSegmentDependencyError{Category: "ANALYZER_INVALID_RESPONSE", Message: "media segment analyzer returned a duplicate media id"}
		}
		segments := make([]MediaSegment, 0, len(result.Segments))
		for _, raw := range result.Segments {
			segments = append(segments, MediaSegment{
				Type: raw.Type, StartMS: raw.StartMS, EndMS: raw.EndMS,
				SourceDurationMS: duration, Match: "local", Confidence: raw.Confidence,
				AlgorithmVersion: client.algorithmVersion,
			})
		}
		if _, err := normalizeMediaSegments(MediaSegmentSourceIntroSkipper, segments, time.Now()); err != nil {
			return nil, &mediaSegmentDependencyError{Category: "ANALYZER_INVALID_RESPONSE", Message: "media segment analyzer returned invalid segment data"}
		}
		results[result.MediaID] = segments
	}
	if len(results) != len(durations) {
		return nil, &mediaSegmentDependencyError{Category: "ANALYZER_INVALID_RESPONSE", Message: "media segment analyzer omitted an episode"}
	}
	return results, nil
}

func dependencyHTTPError(prefix string, response *http.Response) error {
	status := response.StatusCode
	retryAfter := parseRetryAfter(response.Header.Get("Retry-After"), time.Now().UTC())
	category := fmt.Sprintf("%s_HTTP_%d", prefix, status)
	permanent := status >= 400 && status < 500 && status != http.StatusTooManyRequests && status != http.StatusRequestTimeout
	return &mediaSegmentDependencyError{
		Category: category, Message: fmt.Sprintf("%s dependency returned HTTP %d", strings.ToLower(prefix), status),
		RetryAfter: retryAfter, Permanent: permanent,
	}
}

func parseRetryAfter(raw string, now time.Time) time.Duration {
	raw = strings.TrimSpace(raw)
	if seconds, err := strconv.Atoi(raw); err == nil && seconds > 0 {
		return time.Duration(seconds) * time.Second
	}
	if retryAt, err := http.ParseTime(raw); err == nil && retryAt.After(now) {
		return retryAt.Sub(now)
	}
	return 0
}

func readBoundedBody(reader io.Reader, maximum int64) ([]byte, error) {
	body, err := io.ReadAll(io.LimitReader(reader, maximum+1))
	if err != nil {
		return nil, err
	}
	if int64(len(body)) > maximum {
		return nil, errors.New("dependency response exceeds size limit")
	}
	return body, nil
}
