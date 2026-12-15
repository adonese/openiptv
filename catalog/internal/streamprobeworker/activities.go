package streamprobeworker

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"

	"go.temporal.io/sdk/activity"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

type CatalogClient struct {
	BaseURL    string
	Token      string
	HTTPClient *http.Client
}

type ProbeRunner interface {
	Probe(context.Context, probecontract.Job) (*probecontract.ProbeResult, string)
}

type Activities struct {
	Catalog          *CatalogClient
	Runner           ProbeRunner
	WorkerID         string
	BatchSize        int
	Concurrency      int
	LeaseDuration    time.Duration
	Window           probecontract.DailyWindow
	WarmEpisodeCache bool
	WarmMovieCache   bool
	Now              func() time.Time
	probeBackoff     relayProbeBackoff
}

// This worker has a single catalog/egress route and one activity slot. Repeated
// 404s across distinct episodes say little about each episode's availability.
type relayProbeBackoff struct {
	mu      sync.Mutex
	missing map[string]bool
	retryAt time.Time
}

const relayProbeRetryInterval = 30 * time.Minute
const relayMissingEpisodeThreshold = 3

func (b *relayProbeBackoff) waiting(now time.Time) bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return now.Before(b.retryAt)
}

func (b *relayProbeBackoff) record(now time.Time, episode, code string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if code != "http_404" {
		b.missing, b.retryAt = nil, time.Time{}
		return
	}
	if b.missing == nil {
		b.missing = make(map[string]bool)
	}
	if len(b.missing) < relayMissingEpisodeThreshold {
		b.missing[episode] = true
	}
	if len(b.missing) >= relayMissingEpisodeThreshold {
		b.retryAt = now.Add(relayProbeRetryInterval)
	}
}

type BatchInput struct{ WarmOnly bool }

type BatchSummary struct {
	Claimed         int  `json:"claimed"`
	Succeeded       int  `json:"succeeded"`
	Failed          int  `json:"failed"`
	Warmed          int  `json:"warmed"`
	WarmFailed      int  `json:"warm_failed"`
	WindowOpen      bool `json:"window_open"`
	MoviesWarmed    int  `json:"movies_warmed,omitempty"`
	MovieWarmFailed int  `json:"movie_warm_failed,omitempty"`
}

func (c *CatalogClient) Claim(ctx context.Context, request probecontract.ClaimRequest) ([]probecontract.Job, error) {
	var response probecontract.ClaimResponse
	if err := c.post(ctx, "/internal/v1/stream-probes/claim", request, &response); err != nil {
		return nil, err
	}
	return response.Jobs, nil
}

func (c *CatalogClient) Complete(ctx context.Context, request probecontract.CompletionRequest) error {
	var response probecontract.CompletionResponse
	if err := c.post(ctx, "/internal/v1/stream-probes/complete", request, &response); err != nil {
		return err
	}
	if !response.Accepted {
		return errors.New("catalog rejected stream probe completion")
	}
	return nil
}

func (c *CatalogClient) post(ctx context.Context, path string, input, output any) error {
	payload, err := json.Marshal(input)
	if err != nil {
		return err
	}
	request, err := http.NewRequestWithContext(
		ctx, http.MethodPost, strings.TrimRight(c.BaseURL, "/")+path, bytes.NewReader(payload),
	)
	if err != nil {
		return err
	}
	request.Header.Set("Authorization", "Bearer "+c.Token)
	request.Header.Set("Content-Type", "application/json")
	response, err := c.HTTPClient.Do(request)
	if err != nil {
		return fmt.Errorf("catalog stream probe request failed: %w", err)
	}
	defer response.Body.Close()
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 4096))
		return fmt.Errorf("catalog stream probe request returned HTTP %d", response.StatusCode)
	}
	decoder := json.NewDecoder(io.LimitReader(response.Body, 1<<20))
	if err := decoder.Decode(output); err != nil {
		return fmt.Errorf("decode catalog stream probe response: %w", err)
	}
	return nil
}

func (c *CatalogClient) Warm(ctx context.Context) (probecontract.WarmResponse, error) {
	var result probecontract.WarmResponse
	err := c.post(ctx, "/internal/v1/stream-probes/warm", struct{}{}, &result)
	return result, err
}

func (c *CatalogClient) WarmMovie(ctx context.Context, request probecontract.MovieWarmRequest) (probecontract.WarmResponse, error) {
	var result probecontract.WarmResponse
	err := c.post(ctx, "/internal/v1/stream-probes/warm-movie", request, &result)
	return result, err
}

func (a *Activities) ProbeBatch(ctx context.Context, input BatchInput) (BatchSummary, error) {
	now := time.Now()
	if a.Now != nil {
		now = a.Now()
	}
	ctx, cancel, open := a.Window.Context(ctx, now)
	defer cancel()
	summary := BatchSummary{WindowOpen: open}
	if !open {
		return summary, nil
	}
	warmAttempts := 0
	if a.WarmEpisodeCache {
		warm, err := a.Catalog.Warm(ctx)
		if err != nil {
			return summary, err
		}
		if !warm.WindowOpen {
			summary.WindowOpen = false
			return summary, nil
		}
		summary.Warmed, summary.WarmFailed = warm.Refreshed, warm.Failed
		warmAttempts += warm.Attempted
		activity.RecordHeartbeat(ctx, summary.Warmed)
	}
	if a.WarmMovieCache {
		warm, err := a.Catalog.WarmMovie(ctx, probecontract.MovieWarmRequest{})
		if err != nil {
			return summary, err
		}
		if !warm.WindowOpen {
			summary.WindowOpen = false
			return summary, nil
		}
		// Keep the existing aggregate fields for workflow replay compatibility.
		summary.Warmed += warm.Refreshed
		summary.WarmFailed += warm.Failed
		summary.MoviesWarmed, summary.MovieWarmFailed = warm.Refreshed, warm.Failed
		warmAttempts += warm.Attempted
		activity.RecordHeartbeat(ctx, summary.Warmed)
	}
	if (input.WarmOnly && warmAttempts > 0) || a.probeBackoff.waiting(now) {
		return summary, nil
	}
	if err := ctx.Err(); err != nil {
		return summary, err
	}
	jobs, err := a.Catalog.Claim(ctx, probecontract.ClaimRequest{
		WorkerID: a.WorkerID, Limit: 1, LeaseSeconds: int(a.LeaseDuration / time.Second),
	})
	if err != nil {
		return summary, err
	}
	summary.Claimed = len(jobs)
	var completionErrors []error
	for _, job := range jobs {
		if err := ctx.Err(); err != nil {
			return summary, err
		}
		result, errorCode := a.Runner.Probe(ctx, job)
		// Cancellation at 06:00 leaves the lease to expire and resume next night,
		// rather than recording a permanent provider failure.
		if err := ctx.Err(); err != nil {
			return summary, err
		}
		err := a.Catalog.Complete(ctx, probecontract.CompletionRequest{
			EpisodeID: job.EpisodeID, LeaseToken: job.LeaseToken, Result: result, ErrorCode: errorCode,
		})
		if err != nil {
			completionErrors = append(completionErrors, err)
			continue
		}
		a.probeBackoff.record(now, job.EpisodeID, errorCode)
		if result != nil {
			summary.Succeeded++
		} else {
			summary.Failed++
		}
		activity.RecordHeartbeat(ctx, summary.Succeeded+summary.Failed)
	}
	return summary, errors.Join(completionErrors...)
}
