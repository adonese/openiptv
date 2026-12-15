package main

import (
	"regexp"
	"strings"
	"time"

	"golang.org/x/text/unicode/norm"
)

// Xtream per-channel listings give "start"/"end" as the provider's wall clock
// and start_timestamp/stop_timestamp as epochs. This provider's epochs are
// that wall clock read as UTC: on 2026-11-05 ITV 1 listed ITV News at Ten as
// start "2026-11-05 23:00:00" (Amsterdam, 22:00 UTC) with start_timestamp
// 23:00 UTC, while XMLTV and the broadcast say 22:00 UTC. A catch-up channel's
// /programs comes from that listing, so the player banner ran an hour late
// against the guide, and catch-up opened the hour after the programme.
var listingWallClockLayouts = []string{"2006-01-02 15:04:05", "2006-01-02T15:04:05", "2006-01-02 15:04"}

func listingWallClock(raw string, location *time.Location) (time.Time, bool) {
	raw = strings.TrimSpace(raw)
	for _, layout := range listingWallClockLayouts {
		if parsed, err := time.ParseInLocation(layout, raw, location); err == nil {
			return parsed.UTC(), true
		}
	}
	return time.Time{}, false
}

// providerListingTimes reads each listed programme's start and end as the
// provider's wall clock when its timezone is known. On a panel whose epochs
// are right both readings agree; text with its own offset keeps the epochs.
func providerListingTimes(programs []Program, location *time.Location, now time.Time) []Program {
	if location == nil {
		return programs
	}
	out := make([]Program, len(programs))
	for index, program := range programs {
		start, startOK := listingWallClock(program.Start, location)
		end, endOK := listingWallClock(program.End, location)
		if startOK && endOK && end.After(start) {
			program.StartAt, program.EndAt = &start, &end
			program.NowPlaying = !now.Before(start) && now.Before(end)
		}
		out[index] = program
	}
	return out
}

// timeshiftMarker finds the "+1"/"+2" of a timeshifted copy ("UK: ITV 1 +1 ◉",
// "ITV 2+1"), not "CANAL+ 1".
var timeshiftMarker = regexp.MustCompile(`\+([12])(?:[^\p{L}\p{N}]|$)`)

// maximumTimeshift bounds how far a timeshifted copy's schedule moves.
const maximumTimeshift = 2 * time.Hour

// timeshiftOf is how much later a timeshifted copy airs its guide. The
// provider gives such a copy the guide id of the channel it repeats
// (2026-11-05: 31 of 34 "+1" channels, e.g. "UK: ITV 1 +1" uses ITV1.uk), so
// its programmes are listed an hour early. A guide id of its own
// ("disneychannelplus1.fr") already carries the shifted schedule.
func timeshiftOf(media Media) time.Duration {
	match := timeshiftMarker.FindStringSubmatch(norm.NFKC.String(media.Name))
	if match == nil {
		return 0
	}
	key := strings.ToLower(media.EPGChannelID)
	if strings.Contains(key, "plus") || strings.Contains(key, "+") {
		return 0
	}
	return time.Duration(match[1][0]-'0') * time.Hour
}

// shiftedProgram moves a programme by shift without touching the input.
func shiftedProgram(program Program, shift time.Duration) Program {
	if shift == 0 {
		return program
	}
	if program.StartAt != nil {
		start := program.StartAt.Add(shift)
		program.StartAt = &start
	}
	if program.EndAt != nil {
		end := program.EndAt.Add(shift)
		program.EndAt = &end
	}
	return program
}
