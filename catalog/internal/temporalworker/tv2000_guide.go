package temporalworker

import (
	"errors"
	"regexp"
	"time"
)

const tv2000Kind = "tv2000"

// The active calendar link is the requested broadcast day. Pages can also
// include the first few programmes of the following day.
var tv2000ActiveDay = regexp.MustCompile(`(?is)<a\s+class=["'][^"']*\bCalendarItem--active\b[^"']*["']\s+href=["']/guida-tv/\?date=(\d{8})["']`)
var tv2000GuideTitle = regexp.MustCompile(`(?i)<title>\s*Guida TV\s*[-–]\s*Tv2000\s*</title>`)
var tv2000Slot = regexp.MustCompile(`(?is)<span class=["']ProgramList__item-text-start["']>\s*(?P<clock>\d{2}:\d{2})\s*</span>\s*<span class=["']ProgramList__item-text-name["']>(?P<title>.*?)</span>`)

func parseTV2000Guide(payload []byte, day time.Time) ([]SportsGuideProgramme, error) {
	page := string(payload)
	active := tv2000ActiveDay.FindStringSubmatch(page)
	if len(active) < 2 || active[1] != day.Format("20060102") || !tv2000GuideTitle.MatchString(page) {
		return nil, errors.New("TV2000 guide returned a different station or date")
	}
	return clockGuideRows(day, "TV 2000", page, tv2000Slot)
}
