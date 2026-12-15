package temporalworker

import (
	"math"
	"regexp"
	"strconv"
	"strings"
)

var footballClockPattern = regexp.MustCompile(`^[0-9]{1,3}(?:[+][0-9]{1,2})?'(?:[+][0-9]{1,2}'?)?$`)

// The source's event state is authoritative; kickoff age never implies a result.
func footballMatchStatus(object map[string]any) (string, string) {
	label, _ := object["periodLabel"].(map[string]any)
	period := strings.TrimSpace(firstString(label, "value"))
	switch strings.ToLower(strings.TrimSpace(firstString(object, "status"))) {
	case "preevent":
		return "SCHEDULED", ""
	case "midevent":
		switch strings.ToUpper(period) {
		case "HT", "HALF TIME", "HALF-TIME":
			return "HALF_TIME", "HT"
		case "ET", "EXTRA TIME", "EXTRA-TIME":
			return "EXTRA_TIME", "ET"
		case "PENS", "PEN", "PENALTIES":
			return "PENALTIES", "PENS"
		}
		if footballClockPattern.MatchString(period) {
			return "LIVE", period
		}
		return "LIVE", ""
	case "postevent":
		return "FINISHED", "FT"
	case "postponed":
		return "POSTPONED", ""
	case "cancelled", "canceled":
		return "CANCELLED", ""
	case "suspended", "interrupted":
		return "SUSPENDED", ""
	case "abandoned":
		return "ABANDONED", ""
	default:
		return "UNKNOWN", ""
	}
}

func footballTeamScore(value any) *int {
	team, ok := value.(map[string]any)
	if !ok {
		return nil
	}
	var score int
	switch value := team["score"].(type) {
	case string:
		parsed, err := strconv.Atoi(strings.TrimSpace(value))
		if err != nil {
			return nil
		}
		score = parsed
	case float64:
		if math.IsNaN(value) || math.IsInf(value, 0) || value != math.Trunc(value) || value < 0 || value > 99 {
			return nil
		}
		score = int(value)
	default:
		return nil
	}
	if score < 0 || score > 99 {
		return nil
	}
	return &score
}
