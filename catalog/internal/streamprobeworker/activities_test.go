package streamprobeworker

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"go.temporal.io/sdk/testsuite"
	"openiptv/server/iptv-catalog/internal/probecontract"
)

type probeFunc func(context.Context, probecontract.Job) (*probecontract.ProbeResult, string)

func (f probeFunc) Probe(ctx context.Context, job probecontract.Job) (*probecontract.ProbeResult, string) {
	return f(ctx, job)
}

func TestProbeBatchOutsideWindowDoesNoIO(t *testing.T) {
	a := &Activities{
		Window:           probecontract.DailyWindow{Timezone: "Asia/Dubai", EndHour: 6},
		Now:              func() time.Time { return time.Date(2026, 10, 12, 2, 0, 0, 0, time.UTC) },
		WarmEpisodeCache: true,
		WarmMovieCache:   true,
	}
	// Nil clients deliberately prove that neither catalog nor provider is used.
	result, err := a.ProbeBatch(t.Context(), BatchInput{})
	if err != nil || result.WindowOpen {
		t.Fatalf("result=%+v err=%v", result, err)
	}
}

func TestProbeBatchWarmsBothCachesWithoutVideo(t *testing.T) {
	for _, cooling := range []bool{false, true} {
		for _, failed := range []bool{false, true} {
			t.Run(fmt.Sprintf("cooldown=%v/failed=%v", cooling, failed), func(t *testing.T) {
				var paths []string
				server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
					paths = append(paths, r.URL.Path)
					result := probecontract.WarmResponse{WindowOpen: true, Attempted: 1, Refreshed: 1}
					if r.URL.Path == "/internal/v1/stream-probes/warm-movie" {
						var request probecontract.MovieWarmRequest
						if err := json.NewDecoder(r.Body).Decode(&request); err != nil || !request.RunUntil.IsZero() {
							t.Error("automatic movie warming bypassed the nightly window")
						}
						if failed {
							result.Refreshed, result.Failed = 0, 1
						}
					} else if r.URL.Path != "/internal/v1/stream-probes/warm" {
						t.Errorf("unexpected video request %s", r.URL.Path)
					}
					_ = json.NewEncoder(w).Encode(result)
				}))
				defer server.Close()
				a := &Activities{
					Catalog:          &CatalogClient{BaseURL: server.URL, HTTPClient: server.Client()},
					Window:           probecontract.DailyWindow{Timezone: "Asia/Dubai", EndHour: 6},
					WarmEpisodeCache: true, WarmMovieCache: true,
					Now: func() time.Time { return time.Date(2026, 10, 11, 20, 0, 0, 0, time.UTC) },
				}
				// A relay cooldown still runs both metadata activities even on a video-probe turn.
				if cooling {
					a.probeBackoff.record(a.Now(), "episode-a", "http_404")
					a.probeBackoff.record(a.Now(), "episode-b", "http_404")
					a.probeBackoff.record(a.Now(), "episode-c", "http_404")
				}
				var suite testsuite.WorkflowTestSuite
				env := suite.NewTestActivityEnvironment()
				env.RegisterActivity(a.ProbeBatch)
				value, err := env.ExecuteActivity(a.ProbeBatch, BatchInput{WarmOnly: !cooling})
				if err != nil {
					t.Fatal(err)
				}
				var summary BatchSummary
				if err := value.Get(&summary); err != nil {
					t.Fatal(err)
				}
				if len(paths) != 2 || paths[0] != "/internal/v1/stream-probes/warm" || paths[1] != "/internal/v1/stream-probes/warm-movie" {
					t.Fatalf("cache sequence=%v", paths)
				}
				if failed {
					if summary.Warmed != 1 || summary.WarmFailed != 1 || summary.MovieWarmFailed != 1 {
						t.Fatalf("summary=%+v", summary)
					}
				} else if summary.Warmed != 2 || summary.MoviesWarmed != 1 || summary.WarmFailed != 0 {
					t.Fatalf("summary=%+v", summary)
				}
			})
		}
	}

}

func TestProbeBatchWarmsThenProbesOneAndPersistsCompletion(t *testing.T) {
	var phase atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer test-token" {
			t.Error("missing token")
		}
		switch r.URL.Path {
		case "/internal/v1/stream-probes/warm":
			if !phase.CompareAndSwap(0, 1) {
				t.Error("warming was not first")
			}
			_ = json.NewEncoder(w).Encode(probecontract.WarmResponse{WindowOpen: true, Attempted: 1, Refreshed: 1})
		case "/internal/v1/stream-probes/claim":
			if !phase.CompareAndSwap(1, 2) {
				t.Error("claim did not follow warming")
			}
			var claim probecontract.ClaimRequest
			_ = json.NewDecoder(r.Body).Decode(&claim)
			if claim.Limit != 1 {
				t.Errorf("claim limit=%d", claim.Limit)
			}
			_ = json.NewEncoder(w).Encode(probecontract.ClaimResponse{Jobs: []probecontract.Job{{EpisodeID: "one", LeaseToken: "lease"}}})
		case "/internal/v1/stream-probes/complete":
			if !phase.CompareAndSwap(3, 4) {
				t.Error("completion did not follow probe")
			}
			var completion probecontract.CompletionRequest
			_ = json.NewDecoder(r.Body).Decode(&completion)
			if completion.EpisodeID != "one" || completion.LeaseToken != "lease" || completion.Result.Width != 1920 {
				t.Errorf("completion=%+v", completion)
			}
			_ = json.NewEncoder(w).Encode(probecontract.CompletionResponse{Accepted: true})
		default:
			t.Errorf("unexpected path %s", r.URL.Path)
			w.WriteHeader(404)
		}
	}))
	defer server.Close()
	a := &Activities{
		Catalog:          &CatalogClient{BaseURL: server.URL, Token: "test-token", HTTPClient: server.Client()},
		Window:           probecontract.DailyWindow{Timezone: "Asia/Dubai", EndHour: 6},
		Now:              func() time.Time { return time.Date(2026, 10, 11, 20, 0, 0, 0, time.UTC) },
		WarmEpisodeCache: true, WorkerID: "test", LeaseDuration: 5 * time.Minute,
		Runner: probeFunc(func(context.Context, probecontract.Job) (*probecontract.ProbeResult, string) {
			if !phase.CompareAndSwap(2, 3) {
				t.Error("probe did not follow claim")
			}
			return &probecontract.ProbeResult{Width: 1920, Height: 1080}, ""
		}),
	}
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestActivityEnvironment()
	env.RegisterActivity(a.ProbeBatch)
	value, err := env.ExecuteActivity(a.ProbeBatch, BatchInput{})
	if err != nil {
		t.Fatal(err)
	}
	var result BatchSummary
	if err := value.Get(&result); err != nil {
		t.Fatal(err)
	}
	if phase.Load() != 4 || result.Warmed != 1 || result.Succeeded != 1 {
		t.Fatalf("phase=%d summary=%+v", phase.Load(), result)
	}
}

func TestProbeBatchCancelsActiveProbeAtSixAndLeavesLease(t *testing.T) {
	var requests atomic.Int32
	var canceled atomic.Bool
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests.Add(1)
		if r.URL.Path != "/internal/v1/stream-probes/claim" {
			t.Errorf("unexpected request after cutoff: %s", r.URL.Path)
		}
		_ = json.NewEncoder(w).Encode(probecontract.ClaimResponse{Jobs: []probecontract.Job{{EpisodeID: "one", LeaseToken: "lease"}}})
	}))
	defer server.Close()
	a := &Activities{
		Catalog: &CatalogClient{BaseURL: server.URL, HTTPClient: server.Client()},
		Window:  probecontract.DailyWindow{Timezone: "Asia/Dubai", EndHour: 6},
		Now:     func() time.Time { return time.Date(2026, 10, 12, 2, 0, 0, 0, time.UTC).Add(-100 * time.Millisecond) },
		Runner: probeFunc(func(ctx context.Context, _ probecontract.Job) (*probecontract.ProbeResult, string) {
			<-ctx.Done()
			canceled.Store(true)
			return nil, "timeout"
		}),
	}
	_, err := a.ProbeBatch(t.Context(), BatchInput{})
	if err == nil || !canceled.Load() || requests.Load() != 1 {
		t.Fatalf("err=%v canceled=%t requests=%d", err, canceled.Load(), requests.Load())
	}
}

func TestProbeBatchWarmOnlyDoesNotClaimVideo(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/internal/v1/stream-probes/warm" {
			t.Errorf("unexpected path %s", r.URL.Path)
		}
		_ = json.NewEncoder(w).Encode(probecontract.WarmResponse{WindowOpen: true, Attempted: 1, Refreshed: 1})
	}))
	defer server.Close()
	a := &Activities{Catalog: &CatalogClient{BaseURL: server.URL, HTTPClient: server.Client()},
		Window: probecontract.DailyWindow{Timezone: "Asia/Dubai", EndHour: 6}, WarmEpisodeCache: true,
		Now: func() time.Time { return time.Date(2026, 10, 11, 20, 0, 0, 0, time.UTC) },
	}
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestActivityEnvironment()
	env.RegisterActivity(a.ProbeBatch)
	if _, err := env.ExecuteActivity(a.ProbeBatch, BatchInput{WarmOnly: true}); err != nil {
		t.Fatal(err)
	}
}

func TestRelay404BackoffRecovers(t *testing.T) {
	now := time.Now()
	var b relayProbeBackoff
	for _, id := range []string{"a", "a", "b"} {
		b.record(now, id, "http_404")
	}
	if b.waiting(now) {
		t.Fatal("retries of one episode counted twice")
	}
	b.record(now, "c", "http_404")
	if !b.waiting(now) || b.waiting(now.Add(relayProbeRetryInterval)) {
		t.Fatal("recovery probe interval")
	}
	b.record(now.Add(relayProbeRetryInterval), "d", "http_404")
	if !b.waiting(now.Add(relayProbeRetryInterval + time.Minute)) {
		t.Fatal("failed recovery did not back off")
	}
	b.record(now.Add(2*relayProbeRetryInterval), "e", "")
	if b.waiting(now.Add(2*relayProbeRetryInterval)) || len(b.missing) != 0 {
		t.Fatal("success did not reset streak")
	}
}
