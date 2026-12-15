package temporalworker

import (
	"errors"
	"regexp"
	"time"
)

// These broadcaster pages give local start times in programme order. The
// following start closes each slot, including slots across civil midnight.
func clockGuideRows(day time.Time, channel, page string, slot *regexp.Regexp) ([]SportsGuideProgramme, error) {
	var rows []SportsGuideProgramme
	var previous time.Time
	loc := day.Location()
	clockIndex, titleIndex := slot.SubexpIndex("clock"), slot.SubexpIndex("title")
	for _, row := range slot.FindAllStringSubmatch(page, -1) {
		clock := row[clockIndex]
		if !previous.IsZero() && previous.Hour() >= 18 && clock < "08:00" {
			day = day.AddDate(0, 0, 1)
		}
		start, err := time.ParseInLocation("2006-01-02 15:04", day.Format("2006-01-02")+" "+clock, loc)
		if err != nil {
			return nil, err
		}
		if start.Format("15:04") != clock {
			return nil, errors.New("programme time falls inside the spring clock change")
		}
		// On an autumn clock change, use the first occurrence still in order.
		if earlier := start.Add(-time.Hour); earlier.Format("15:04") == clock && earlier.After(previous) {
			start = earlier
		}
		if !previous.IsZero() && !start.After(previous) {
			// At the autumn clock change the same local hour occurs twice.
			repeated := start.Add(time.Hour)
			if repeated.Format("15:04") == clock && repeated.After(previous) {
				start = repeated
			} else {
				return nil, errors.New("programme times out of order")
			}
		}
		if n := len(rows); n > 0 {
			rows[n-1].EndAt = start.UTC()
		}
		title := cleanGuideText(row[titleIndex])
		if title == "" {
			return nil, errors.New("programme guide contains an empty title")
		}
		programme := SportsGuideProgramme{ChannelName: channel, StartAt: start.UTC(), Title: truncateUTF8(title, maximumSportsGuideTitle)}
		rows = append(rows, programme)
		previous = start
	}
	if len(rows) < 2 {
		return nil, errors.New("programme guide has no complete airing")
	}
	return rows, nil
}
