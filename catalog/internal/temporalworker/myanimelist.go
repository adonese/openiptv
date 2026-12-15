package temporalworker

import (
	"errors"
	"fmt"
	"time"

	"go.temporal.io/sdk/temporal"
	"go.temporal.io/sdk/workflow"

	"openiptv/server/iptv-catalog/internal/myanimelist"
)

const (
	JikanWorkflowName   = "openiptv.myanimelist.jikan.v1"
	MALHTMLWorkflowName = "openiptv.myanimelist.html.v1"
	jikanPageActivity   = "openiptv.myanimelist.jikan-page.v1"
	malHTMLPageActivity = "openiptv.myanimelist.html-page.v1"
	malPageSize         = 100
	maxMALPages         = 50
	malPageAttempts     = 3
)

type malPageInput struct {
	MALID int64
	// Page zero requests titles. Episode pages start at one on both sources.
	Page           int
	RequestTimeout time.Duration
}

type malPage struct {
	Found    bool
	Titles   []string
	Episodes []myanimelist.Episode
	Next     bool
}

func MyAnimeListWorkflow(ctx workflow.Context, in myanimelist.Input) (myanimelist.Result, error) {
	if in.MALID < 1 || in.MALID > 9999999999 || in.RequestTimeout < 5*time.Second || in.RequestTimeout > 2*time.Minute {
		return myanimelist.Result{}, errors.New("invalid MyAnimeList request")
	}
	fetch := func(name string, timeout time.Duration) (myanimelist.Result, error) {
		childCtx := workflow.WithChildOptions(ctx, workflow.ChildWorkflowOptions{WorkflowRunTimeout: timeout})
		var result myanimelist.Result
		err := workflow.ExecuteChildWorkflow(childCtx, name, in).Get(ctx, &result)
		return result, err
	}
	switch in.Source {
	case myanimelist.HTML:
		return fetch(MALHTMLWorkflowName, 30*time.Minute)
	case myanimelist.Auto, myanimelist.Jikan:
		result, err := fetch(JikanWorkflowName, 15*time.Minute)
		if err == nil || in.Source == myanimelist.Jikan || ctx.Err() != nil || temporal.IsCanceledError(err) {
			return result, err
		}
		workflow.GetLogger(ctx).Info("MyAnimeList falling back to HTML", "mal_id", in.MALID, "error", err)
		html, htmlErr := fetch(MALHTMLWorkflowName, 30*time.Minute)
		// Both sites can be paused for different lengths of time.
		if htmlErr != nil {
			apiUntil, htmlUntil := myanimelist.PausedUntil(err), myanimelist.PausedUntil(htmlErr)
			if !apiUntil.IsZero() && apiUntil.Before(htmlUntil) {
				return myanimelist.Result{}, err
			}
		}
		return html, htmlErr
	default:
		return myanimelist.Result{}, errors.New("invalid MyAnimeList source")
	}
}

func JikanWorkflow(ctx workflow.Context, in myanimelist.Input) (myanimelist.Result, error) {
	return fetchMALPages(ctx, in, myanimelist.Jikan, jikanPageActivity)
}

func MALHTMLWorkflow(ctx workflow.Context, in myanimelist.Input) (myanimelist.Result, error) {
	return fetchMALPages(ctx, in, myanimelist.HTML, malHTMLPageActivity)
}

func fetchMALPages(ctx workflow.Context, in myanimelist.Input, source, activityName string) (myanimelist.Result, error) {
	ctx = workflow.WithActivityOptions(ctx, workflow.ActivityOptions{
		TaskQueue:              workflow.GetInfo(ctx).TaskQueueName + "-" + source,
		StartToCloseTimeout:    in.RequestTimeout + 30*time.Second,
		ScheduleToCloseTimeout: malPageAttempts*(in.RequestTimeout+30*time.Second) + time.Minute,
		RetryPolicy:            &temporal.RetryPolicy{InitialInterval: 2 * time.Second, BackoffCoefficient: 2, MaximumAttempts: malPageAttempts},
	})
	result := myanimelist.Result{Source: source}
	page := func(n int) (malPage, error) {
		var value malPage
		err := workflow.ExecuteActivity(ctx, activityName, malPageInput{in.MALID, n, in.RequestTimeout}).Get(ctx, &value)
		result.Pages++
		return value, err
	}
	if source == myanimelist.Jikan {
		titles, err := page(0)
		if err != nil || !titles.Found {
			return result, err
		}
		result.Titles = titles.Titles
	}

	var pages [][]myanimelist.Episode
	for n := 1; n <= maxMALPages; n++ {
		p, err := page(n)
		if err != nil {
			return myanimelist.Result{}, err
		}
		if !p.Found {
			if source == myanimelist.Jikan && n > 1 {
				return myanimelist.Result{}, fmt.Errorf("Jikan advertised missing episode page %d", n)
			}
			break
		}
		if source == myanimelist.HTML && n == 1 {
			result.Titles = p.Titles
			if len(result.Titles) == 0 {
				titles, err := page(0)
				if err != nil {
					return myanimelist.Result{}, err
				}
				if !titles.Found {
					return myanimelist.Result{}, errors.New("MyAnimeList anime page missing for listed episodes")
				}
				result.Titles = titles.Titles
			}
		}
		pages = append(pages, p.Episodes)
		if !p.Next {
			break
		}
		if n == maxMALPages {
			return myanimelist.Result{}, errors.New("MyAnimeList episode page limit exceeded")
		}
	}
	result.Episodes = myanimelist.MergeEpisodes(pages...)
	return result, nil
}
