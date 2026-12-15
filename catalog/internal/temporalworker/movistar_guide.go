package temporalworker

import (
	"encoding/json"
	"errors"
	"regexp"
	"strings"
	"time"
)

// Movistar lists its channels in Madrid time, continuing past midnight. The
// following programme gives the end of each airing. Its public page has no
// live/replay flag, so match confirmation belongs to the catalog's fixture join.
var movistarPage = regexp.MustCompile(`(?is)<script[^>]*type=["']application/ld\+json["'][^>]*>(.*?)</script>`)
var movistarRow = regexp.MustCompile(`(?is)<li class="title">(?P<title>[^<]+)</li>\s*</ul>\s*</li>\s*<li class="time">\s*(?P<clock>\d{2}:\d{2})\s*</li>`)
var movistarMatch = regexp.MustCompile(`(?i)^LALIGA EA SPORTS(?:\s*\([^)]*\))?:\s*(.+?) - (.+)$`)

const movistarHDRChannel = "M+ LALIGA HDR"

// This event channel publishes three unlinked, empty-ID cards on dates with no
// programming. Confirm the complete pattern before treating a day as empty.
var movistarOffAirCard = regexp.MustCompile(`(?is)<div id="ele-" class="container_box">\s*<div class="box">\s*<ul>\s*<li class="program">\s*<ul>\s*<li class="title">\s*M\+ LALIGA HDR\s*</li>\s*</ul>\s*</li>\s*<li class="time">\s*(\d{2}:\d{2})\s*</li>`)

func movistarHDROffAir(page string) bool {
	if strings.Count(page, `class="container_box"`) != 3 || strings.Count(page, `class="time"`) != 3 || strings.Count(page, `class="title"`) != 3 {
		return false
	}
	cards := movistarOffAirCard.FindAllStringSubmatch(page, 4)
	return len(cards) == 3 && cards[0][1] == "00:00" && cards[1][1] == "12:00" && cards[2][1] == "00:00"
}

func parseMovistarGuide(payload []byte, day time.Time, channel string) ([]SportsGuideProgramme, error) {
	return parseMovistarListings(payload, day, channel, true)
}

func parseMovistarListings(payload []byte, day time.Time, channel string, sports bool) ([]SportsGuideProgramme, error) {
	page := string(payload)
	date := day.Format("2006-01-02")
	verified := false
	var listedItems json.RawMessage
	for _, script := range movistarPage.FindAllStringSubmatch(page, -1) {
		var index struct {
			Type  string `json:"@type"`
			Name  string
			URL   string
			Items json.RawMessage `json:"itemListElement"`
		}
		if json.Unmarshal([]byte(script[1]), &index) == nil && index.Type == "ItemList" &&
			strings.EqualFold(index.Name, "Programación de "+channel) && strings.HasSuffix(index.URL, "/"+date) {
			verified = true
			listedItems = index.Items
			break
		}
	}
	if !verified {
		return nil, errors.New("programme guide returned a different channel or day")
	}
	if sports && channel == movistarHDRChannel && movistarHDROffAir(page) {
		var cards []json.RawMessage
		if json.Unmarshal(listedItems, &cards) == nil && len(cards) == 3 {
			return nil, nil
		}
	}
	rows, err := clockGuideRows(day, channel, page, movistarRow)
	if err != nil || !sports {
		return rows, err
	}
	for i, row := range rows {
		if m := movistarMatch.FindStringSubmatch(row.Title); m != nil {
			rows[i].Competition = "LALIGA EA SPORTS"
			rows[i].Title = truncateUTF8(m[1]+" vs "+m[2], maximumSportsGuideTitle)
		}
	}
	return rows, nil
}
