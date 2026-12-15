package temporalworker

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"time"

	"go.temporal.io/sdk/activity"
	"go.temporal.io/sdk/client"
	"go.temporal.io/sdk/temporal"
	"go.temporal.io/sdk/worker"

	"openiptv/server/iptv-catalog/internal/myanimelist"
)

// Each site has one activity slot in the external-fetch pod. The queue rate
// also limits dispatch across workers. Pace redirects and the first request
// after a pod restart, which queue dispatch alone cannot space.
type malSite struct {
	source      string
	baseURL     string
	spacing     time.Duration
	nextRequest time.Time
	pausedUntil time.Time
}

func NewMyAnimeListPageWorkers(c client.Client, queue string) []worker.Worker {
	var workers []worker.Worker
	for _, site := range []struct {
		source, baseURL, activity string
		spacing                   time.Duration
	}{
		{myanimelist.Jikan, "https://api.jikan.moe/v4", jikanPageActivity, time.Second},
		{myanimelist.HTML, "https://myanimelist.net", malHTMLPageActivity, 11 * time.Second},
	} {
		w := worker.New(c, queue+"-"+site.source, worker.Options{
			DisableWorkflowWorker: true, MaxConcurrentActivityExecutionSize: 1,
			TaskQueueActivitiesPerSecond: 1 / site.spacing.Seconds(),
		})
		s := &malSite{source: site.source, baseURL: site.baseURL, spacing: site.spacing, nextRequest: time.Now().Add(site.spacing)}
		w.RegisterActivityWithOptions(s.fetchPage, activity.RegisterOptions{Name: site.activity})
		workers = append(workers, w)
	}
	return workers
}

func (s *malSite) wait(ctx context.Context) error {
	if delay := time.Until(s.nextRequest); delay > 0 {
		timer := time.NewTimer(delay)
		defer timer.Stop()
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-timer.C:
		}
	}
	s.nextRequest = time.Now().Add(s.spacing)
	return ctx.Err()
}

func (s *malSite) fetchPage(ctx context.Context, in malPageInput) (malPage, error) {
	if in.MALID < 1 || in.MALID > 9999999999 || in.Page < 0 || in.Page > maxMALPages ||
		in.RequestTimeout < 5*time.Second || in.RequestTimeout > 2*time.Minute {
		return malPage{}, temporal.NewNonRetryableApplicationError("invalid MyAnimeList page request", "InvalidInput", nil)
	}
	if time.Now().Before(s.pausedUntil) {
		return malPage{}, s.pauseError()
	}
	url := fmt.Sprintf("%s/anime/%d", s.baseURL, in.MALID)
	accept, limit := "application/json", int64(2<<20)
	if s.source == myanimelist.HTML {
		accept, limit = "text/html", 8<<20
		if in.Page > 0 {
			url += fmt.Sprintf("/x/episode?offset=%d", (in.Page-1)*malPageSize)
		}
	} else if in.Page > 0 {
		url += fmt.Sprintf("/episodes?page=%d", in.Page)
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return malPage{}, err
	}
	req.Header.Set("User-Agent", myanimelist.UserAgent)
	req.Header.Set("Accept", accept)
	c := &http.Client{Timeout: in.RequestTimeout, CheckRedirect: func(r *http.Request, via []*http.Request) error {
		if r.URL.Scheme != req.URL.Scheme || r.URL.Host != req.URL.Host || r.URL.User != nil || len(via) > 3 {
			return errors.New("unexpected MyAnimeList redirect")
		}
		return s.wait(r.Context())
	}}
	if err := s.wait(ctx); err != nil {
		return malPage{}, err
	}
	resp, err := c.Do(req)
	if err != nil {
		return malPage{}, s.failure(ctx, "request failed", 0)
	}
	defer resp.Body.Close()
	switch resp.StatusCode {
	case http.StatusNotFound:
		return malPage{}, nil
	case http.StatusOK:
	default:
		return malPage{}, s.failure(ctx, fmt.Sprintf("HTTP %d", resp.StatusCode), malHTTPPause(resp))
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil || int64(len(body)) > limit {
		return malPage{}, s.failure(ctx, "response could not be read", 0)
	}
	p, err := parseMALPage(s.source, in.Page, body)
	if err != nil {
		return malPage{}, s.failure(ctx, err.Error(), 0)
	}
	return p, nil
}

func malHTTPPause(resp *http.Response) time.Duration {
	const maximum = 6 * time.Hour
	if resp.StatusCode == http.StatusUnauthorized || resp.StatusCode == http.StatusForbidden {
		return maximum
	}
	value := resp.Header.Get("Retry-After")
	if seconds, err := strconv.ParseInt(value, 10, 64); err == nil && seconds > 0 {
		return max(time.Minute, time.Duration(min(seconds, int64(maximum/time.Second)))*time.Second)
	}
	if until, err := http.ParseTime(value); err == nil && time.Until(until) > 0 {
		return min(max(time.Until(until), time.Minute), maximum)
	}
	return 0
}

func (s *malSite) failure(ctx context.Context, message string, pause time.Duration) error {
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if pause == 0 && activity.GetInfo(ctx).Attempt < malPageAttempts {
		return errors.New(message)
	}
	if pause == 0 {
		pause = 30 * time.Minute
	}
	s.pausedUntil = time.Now().Add(pause)
	activity.GetLogger(ctx).Warn("anime source unavailable", "source", s.source, "error", message, "pause", pause)
	return s.pauseError()
}

func (s *malSite) pauseError() error {
	return temporal.NewNonRetryableApplicationError(s.source+" is paused", myanimelist.SourcePaused, nil, s.pausedUntil)
}

func parseMALPage(source string, number int, body []byte) (malPage, error) {
	p := malPage{Found: true}
	var err error
	switch {
	case source == myanimelist.Jikan && number == 0:
		p.Titles, err = myanimelist.ParseJikanTitles(body)
	case source == myanimelist.Jikan:
		p.Episodes, p.Next, err = myanimelist.ParseJikanEpisodePage(body)
	case number == 0:
		p.Titles = myanimelist.ParseHTMLTitles(body)
		if len(p.Titles) == 0 {
			err = errors.New("MyAnimeList anime page has no titles")
		}
	default:
		p.Episodes, p.Titles = myanimelist.ParseHTMLEpisodePage(body)
		p.Next = len(p.Episodes) == malPageSize
		if len(p.Episodes) == 0 && !bytes.Contains(body, []byte("episode_list")) &&
			!bytes.Contains(body, []byte("No episode information has been added")) {
			err = errors.New("unrecognized MyAnimeList episode page")
		}
	}
	if len(p.Episodes) > malPageSize {
		return malPage{}, errors.New("unexpected MyAnimeList episode page size")
	}
	return p, err
}
