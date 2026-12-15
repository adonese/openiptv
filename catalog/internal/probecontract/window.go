package probecontract

import (
	"context"
	"errors"
	"time"
	_ "time/tzdata"
)

const MaximumMovieWarmRun = 30 * time.Minute

func (r MovieWarmRequest) Context(parent context.Context, window DailyWindow, now time.Time) (context.Context, context.CancelFunc, bool, error) {
	if r.RunUntil.IsZero() {
		ctx, cancel, open := window.Context(parent, now)
		return ctx, cancel, open, nil
	}
	remaining := r.RunUntil.Sub(now)
	if remaining > MaximumMovieWarmRun {
		return parent, func() {}, false, errors.New("manual movie warming must end within 30 minutes")
	}
	if remaining <= 0 {
		return parent, func() {}, false, nil
	}
	ctx, cancel := context.WithTimeout(parent, remaining)
	return ctx, cancel, true, nil
}

// DailyWindow is a local-time, same-day maintenance window. The end is exclusive.
type DailyWindow struct {
	Timezone  string `yaml:"timezone" json:"timezone"`
	StartHour int    `yaml:"start_hour" json:"start_hour"`
	EndHour   int    `yaml:"end_hour" json:"end_hour"`
}

func (w DailyWindow) Validate() error {
	if w.Timezone == "" || w.StartHour < 0 || w.StartHour > 23 || w.EndHour <= w.StartHour || w.EndHour > 24 {
		return errors.New("maintenance window requires a timezone and 0 <= start_hour < end_hour <= 24")
	}
	if _, err := time.LoadLocation(w.Timezone); err != nil {
		return errors.New("maintenance window timezone is invalid")
	}
	return nil
}

// Bounds returns today's end when open, or the next opening when closed.
func (w DailyWindow) Bounds(now time.Time) (open bool, boundary time.Time) {
	if w.Validate() != nil {
		return false, time.Time{}
	}
	location, _ := time.LoadLocation(w.Timezone)
	local := now.In(location)
	start := time.Date(local.Year(), local.Month(), local.Day(), w.StartHour, 0, 0, 0, location)
	end := time.Date(local.Year(), local.Month(), local.Day(), w.EndHour, 0, 0, 0, location)
	if local.Before(start) {
		return false, start
	}
	if local.Before(end) {
		return true, end
	}
	return false, start.AddDate(0, 0, 1)
}

// Context cancels active network work and ffprobe at the closing boundary.
func (w DailyWindow) Context(parent context.Context, now time.Time) (context.Context, context.CancelFunc, bool) {
	open, end := w.Bounds(now)
	if !open {
		return parent, func() {}, false
	}
	ctx, cancel := context.WithTimeout(parent, end.Sub(now))
	return ctx, cancel, true
}
