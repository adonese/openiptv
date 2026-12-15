package temporalworker

import (
	"encoding/json"
	"errors"
	"strings"
	"time"
)

// Service identifiers are from Sky's UK linear service directory. The dated
// schedule gives UTC epoch seconds, durations and broadcaster-authored titles.
var skySportsServices = map[string]string{
	"4002": "Sky Sports Main Event",
	"4010": "Sky Sports Premier League",
	"1289": "Premier Sports 1",
	"1290": "Premier Sports 2",
}

func parseSkySportsGuide(payload []byte, date string, services map[string]string) ([]SportsGuideProgramme, error) {
	return parseSkyGuide(payload, date, services, true)
}

func parseSkyGuide(payload []byte, date string, services map[string]string, sports bool) ([]SportsGuideProgramme, error) {
	if len(services) == 0 {
		if !sports {
			return nil, errors.New("Sky fallback source requires explicit services")
		}
		services = skySportsServices
	}
	var day struct {
		Date     string
		Schedule []struct {
			SID    string
			Events []struct {
				Start   int64  `json:"st"`
				Seconds int64  `json:"d"`
				Title   string `json:"t"`
			}
		}
	}
	if err := json.Unmarshal(payload, &day); err != nil {
		return nil, err
	}
	if day.Date != date {
		return nil, errors.New("Sky returned a different schedule date")
	}
	var rows []SportsGuideProgramme
	seen := make(map[string]bool)
	for _, schedule := range day.Schedule {
		channel := services[schedule.SID]
		if channel == "" {
			continue
		}
		for _, event := range schedule.Events {
			title := cleanGuideText(event.Title)
			if title == "" || event.Start <= 0 || event.Seconds <= 0 || event.Seconds > 86400 {
				continue
			}
			start := time.Unix(event.Start, 0).UTC()
			row := SportsGuideProgramme{ChannelName: channel, Title: truncateUTF8(title, maximumSportsGuideTitle), StartAt: start, EndAt: start.Add(time.Duration(event.Seconds) * time.Second)}
			if sports {
				// Replays carry the same teams. Only the broadcaster's live match
				// headings on sports sources can create football fixture links.
				prefix, teams, _ := strings.Cut(title, ": ")
				switch strings.ToLower(prefix) {
				case "live ucl":
					row.Competition = "UEFA Champions League"
				case "live pl":
					row.Competition = "Premier League"
				case "live laliga", "live la liga":
					row.Competition = "LALIGA EA SPORTS"
				}
				if row.Competition != "" && strings.Contains(strings.ToLower(teams), " v ") {
					row.Live = true
					row.Title = truncateUTF8(teams, maximumSportsGuideTitle)
				}
			}
			rows = append(rows, row)
			seen[schedule.SID] = true
		}
	}
	if len(seen) != len(services) {
		return nil, errors.New("Sky returned an incomplete channel lineup")
	}
	return rows, nil
}
