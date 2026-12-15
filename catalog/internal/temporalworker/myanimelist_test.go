package temporalworker

import (
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"testing"
	"time"

	"github.com/stretchr/testify/mock"
	enumspb "go.temporal.io/api/enums/v1"
	"go.temporal.io/sdk/activity"
	"go.temporal.io/sdk/temporal"
	"go.temporal.io/sdk/testsuite"
	"go.temporal.io/sdk/workflow"

	"openiptv/server/iptv-catalog/internal/myanimelist"
)

func TestMyAnimeListWorkflows(t *testing.T) {
	const titles = "/jikan/anime/21"
	const j1 = titles + "/episodes?page=1"
	const j2 = titles + "/episodes?page=2"
	const h1 = "/html/anime/21/x/episode?offset=0"
	const h2 = "/html/anime/21/x/episode?offset=100"
	files := map[string]string{
		titles: "jikan-anime-21.json", j1: "jikan-21-episodes-p1.json", j2: "jikan-21-episodes-p2.json",
		h1: "mal-one-piece-episode-p1.html", h2: "mal-one-piece-episode-offset100.html",
	}
	for _, tc := range []struct {
		name, mode, fail string
		failures         int
		wantSource       string
		wantCalls        []string
	}{
		{"API success", myanimelist.Auto, "", 0, myanimelist.Jikan, []string{titles, j1, j2}},
		{"retry only page two", myanimelist.Auto, j2, 1, myanimelist.Jikan, []string{titles, j1, j2, j2}},
		{"exhaust API retries then HTML", myanimelist.Auto, j2, 3, myanimelist.HTML, []string{titles, j1, j2, j2, j2, h1, h2}},
		{"force HTML", myanimelist.HTML, "", 0, myanimelist.HTML, []string{h1, h2}},
		{"force failed API", myanimelist.Jikan, titles, 3, "", []string{titles, titles, titles}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var calls []string
			failures := tc.failures
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				key := r.URL.RequestURI()
				calls = append(calls, key)
				if r.UserAgent() != myanimelist.UserAgent {
					t.Errorf("user agent = %q", r.UserAgent())
				}
				if key == tc.fail && failures > 0 {
					failures--
					w.WriteHeader(http.StatusServiceUnavailable)
					return
				}
				data, err := os.ReadFile(filepath.Join("../../testdata/anime_filler", files[key]))
				if err != nil {
					t.Errorf("unexpected page %s: %v", key, err)
					http.NotFound(w, r)
					return
				}
				_, _ = w.Write(data)
			}))
			defer server.Close()
			var suite testsuite.WorkflowTestSuite
			env := suite.NewTestWorkflowEnvironment()
			env.RegisterWorkflowWithOptions(JikanWorkflow, workflow.RegisterOptions{Name: JikanWorkflowName})
			env.RegisterWorkflowWithOptions(MALHTMLWorkflow, workflow.RegisterOptions{Name: MALHTMLWorkflowName})
			api := &malSite{source: myanimelist.Jikan, baseURL: server.URL + "/jikan"}
			html := &malSite{source: myanimelist.HTML, baseURL: server.URL + "/html"}
			env.RegisterActivityWithOptions(api.fetchPage, activity.RegisterOptions{Name: jikanPageActivity})
			env.RegisterActivityWithOptions(html.fetchPage, activity.RegisterOptions{Name: malHTMLPageActivity})
			env.ExecuteWorkflow(MyAnimeListWorkflow, myanimelist.Input{MALID: 21, Source: tc.mode, RequestTimeout: 5 * time.Second})
			if !slices.Equal(calls, tc.wantCalls) {
				t.Errorf("request order = %v, want %v", calls, tc.wantCalls)
			}
			if tc.wantSource == "" {
				if env.GetWorkflowError() == nil {
					t.Fatal("forced failing API returned success")
				}
				return
			}
			var result myanimelist.Result
			if err := env.GetWorkflowResult(&result); err != nil {
				t.Fatal(err)
			}
			if result.Source != tc.wantSource || !reflect.DeepEqual(result.Titles, []string{"One Piece", "OP"}) ||
				!slices.Contains(result.Episodes, myanimelist.Episode{Number: 54, Kind: myanimelist.Filler, Aired: "2001-01-17"}) {
				t.Fatalf("source=%s titles=%v episodes=%v", result.Source, result.Titles, result.Episodes)
			}
			// A failed second API page must never leak page one into the HTML result.
			if result.Source == myanimelist.HTML && (len(result.Episodes) != 120 || result.Pages != 2) {
				t.Fatalf("HTML episodes=%d pages=%d", len(result.Episodes), result.Pages)
			}
		})
	}
}

func TestMyAnimeListFallsBackOnAPIWorkflowTimeout(t *testing.T) {
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestWorkflowEnvironment()
	env.RegisterWorkflowWithOptions(JikanWorkflow, workflow.RegisterOptions{Name: JikanWorkflowName})
	env.RegisterWorkflowWithOptions(MALHTMLWorkflow, workflow.RegisterOptions{Name: MALHTMLWorkflowName})
	in := myanimelist.Input{MALID: 21, Source: myanimelist.Auto, RequestTimeout: 30 * time.Second}
	want := myanimelist.Result{Source: myanimelist.HTML, Titles: []string{"One Piece"}}
	env.OnWorkflow(JikanWorkflowName, mock.Anything, in).Return(myanimelist.Result{}, temporal.NewTimeoutError(enumspb.TIMEOUT_TYPE_START_TO_CLOSE, nil)).Once()
	env.OnWorkflow(MALHTMLWorkflowName, mock.Anything, in).Return(want, nil).Once()
	env.ExecuteWorkflow(MyAnimeListWorkflow, in)
	var result myanimelist.Result
	if err := env.GetWorkflowResult(&result); err != nil || !reflect.DeepEqual(result, want) {
		t.Fatalf("timeout fallback = %#v, err=%v", result, err)
	}
	env.AssertExpectations(t)
}

func TestMyAnimeListHonorsSourcePauseAcrossFetches(t *testing.T) {
	requests := 0
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		requests++
		w.Header().Set("Retry-After", "7200")
		w.WriteHeader(http.StatusTooManyRequests)
	}))
	defer server.Close()
	var suite testsuite.WorkflowTestSuite
	env := suite.NewTestActivityEnvironment()
	site := &malSite{source: myanimelist.Jikan, baseURL: server.URL}
	env.RegisterActivityWithOptions(site.fetchPage, activity.RegisterOptions{Name: jikanPageActivity})
	for _, id := range []int64{21, 269} {
		_, err := env.ExecuteActivity(jikanPageActivity, malPageInput{MALID: id, RequestTimeout: 5 * time.Second})
		until := myanimelist.PausedUntil(err)
		if until.IsZero() || time.Until(until) < 119*time.Minute {
			t.Fatalf("MAL %d pause = %s, error = %v", id, until, err)
		}
	}
	if requests != 1 {
		t.Fatalf("paused site received %d requests", requests)
	}
}
