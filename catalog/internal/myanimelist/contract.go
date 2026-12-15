package myanimelist

import (
	"errors"
	"time"

	"go.temporal.io/sdk/temporal"
)

const (
	Auto                 = "auto"
	Jikan                = "jikan"
	HTML                 = "myanimelist_html"
	Canon                = "CANON"
	Filler               = "FILLER"
	Recap                = "RECAP"
	MaximumEpisodeNumber = 100000
	UserAgent            = "OpenIPTV-Catalog/1.0"

	FetchWorkflow = "openiptv.myanimelist.v1"
	SourcePaused  = "MyAnimeListSourcePaused"
)

type Input struct {
	MALID          int64         `json:"mal_id"`
	Source         string        `json:"source"`
	RequestTimeout time.Duration `json:"request_timeout"`
}

type Episode struct {
	Number int    `json:"number"`
	Kind   string `json:"kind"`
	Aired  string `json:"aired"`
}

type Result struct {
	Source   string    `json:"source"`
	Titles   []string  `json:"titles,omitempty"`
	Episodes []Episode `json:"episodes,omitempty"`
	Pages    int       `json:"pages"`
}

func PausedUntil(err error) time.Time {
	var paused *temporal.ApplicationError
	var until time.Time
	if errors.As(err, &paused) && paused.Type() == SourcePaused && paused.Details(&until) == nil {
		return until
	}
	return time.Time{}
}
