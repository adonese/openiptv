package temporalworker

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
)

const (
	SportsGuideKindMediaset   = "mediaset"
	mediasetTrailingLookahead = 6 * time.Hour
)

var mediasetCallSignPattern = regexp.MustCompile(`^[A-Z0-9]{2,8}$`)

func mediasetDayURL(urlTemplate string, windowStart, windowEnd time.Time, callSign string) string {
	window := strconv.FormatInt(windowStart.UnixMilli(), 10) + "~" + strconv.FormatInt(windowEnd.UnixMilli(), 10)
	raw := strings.ReplaceAll(urlTemplate, "{date}", window)
	sep := "?"
	if strings.Contains(raw, "?") {
		sep = "&"
	}
	return raw + sep + "byCallSign=" + url.QueryEscape(callSign)
}

// fetchMediasetGuideDay reads one local calendar day for every configured
// Mediaset call sign. The public feed accepts a single byCallSign per request,
// so any missing or invalid station fails that day atomically.
func fetchMediasetGuideDay(ctx context.Context, client *http.Client, urlTemplate string, windowStart, windowEnd time.Time, services map[string]string) ([]SportsGuideProgramme, error) {
	if len(services) == 0 {
		return nil, errors.New("Mediaset fallback source requires explicit services")
	}
	callSigns := make([]string, 0, len(services))
	for callSign := range services {
		callSigns = append(callSigns, callSign)
	}
	sort.Strings(callSigns)
	var out []SportsGuideProgramme
	for _, callSign := range callSigns {
		pageURL := mediasetDayURL(urlTemplate, windowStart, windowEnd, callSign)
		payload, err := fetchSportsGuidePage(ctx, client, pageURL, "application/json")
		if err != nil {
			return nil, fmt.Errorf("call sign %s: %w", callSign, err)
		}
		rows, err := parseMediasetGuide(payload, callSign, services[callSign], windowStart, windowEnd)
		if err != nil {
			return nil, fmt.Errorf("call sign %s: %w", callSign, err)
		}
		if len(out)+len(rows) > maximumSportsGuideProgrammes {
			return nil, errors.New("page exceeded the programme limit")
		}
		out = append(out, rows...)
	}
	return out, nil
}

// parseMediasetGuide reads one single-edition domestic Italian TV station from
// Mediaset's public allListingFeedEpg v2.0 JSON response for [windowStart, windowEnd).
// Every airing carries explicit UTC epoch millisecond startTime and endTime
// bounds, preserved as published without interpolating across upstream gaps.
// Because the feed does not echo byListingTime back in a self link, it rejects
// listings outside [windowStart, windowEnd + 6h) (the API returns a short
// post-midnight lookahead) and requires starts in both halves of the day.
func parseMediasetGuide(payload []byte, callSign, channelName string, windowStart, windowEnd time.Time) ([]SportsGuideProgramme, error) {
	channelName = strings.TrimSpace(channelName)
	if !mediasetCallSignPattern.MatchString(callSign) || channelName == "" || !windowEnd.After(windowStart) {
		return nil, errors.New("invalid Mediaset schedule request parameters")
	}
	var feed struct {
		Service  string          `json:"service"`
		IsOK     bool            `json:"isOk"`
		Error    json.RawMessage `json:"error"`
		Response struct {
			EntryCount int `json:"entryCount"`
			Entries    []struct {
				ID       string `json:"id"`
				GUID     string `json:"guid"`
				Stations map[string]struct {
					ID          string            `json:"id"`
					GUID        string            `json:"guid"`
					CallSign    string            `json:"callSign"`
					Title       string            `json:"title"`
					ChannelType string            `json:"mediasetstation$channelType"`
					ChannelPool []json.RawMessage `json:"mediasetstation$channelPool"`
					EventBased  bool              `json:"mediasetstation$eventBased"`
					PageURL     string            `json:"mediasetstation$pageUrl"`
				} `json:"stations"`
				Listings []struct {
					StartTime      int64  `json:"startTime"`
					EndTime        int64  `json:"endTime"`
					EPGTitle       string `json:"mediasetlisting$epgTitle"`
					EPGChannelPool string `json:"mediasetlisting$epgChannelPool"`
					Program        struct {
						Title      string `json:"title"`
						BrandTitle string `json:"mediasetprogram$brandTitle"`
					} `json:"program"`
				} `json:"listings"`
			} `json:"entries"`
		} `json:"response"`
	}
	if err := json.Unmarshal(payload, &feed); err != nil {
		return nil, err
	}
	rawErr := bytes.TrimSpace(feed.Error)
	if !feed.IsOK || (len(rawErr) > 0 && string(rawErr) != "null") || feed.Service != "allListingFeedEpg" {
		return nil, errors.New("Mediaset returned an unsuccessful schedule response")
	}
	if feed.Response.EntryCount != 1 || len(feed.Response.Entries) != 1 {
		return nil, errors.New("Mediaset returned an unexpected station entry count")
	}
	entry := feed.Response.Entries[0]
	if strings.TrimSpace(entry.ID) == "" || strings.TrimSpace(entry.GUID) != callSign || len(entry.Stations) != 1 {
		return nil, errors.New("Mediaset returned a different or incomplete station entry")
	}
	for stationKey, station := range entry.Stations {
		stationID := strings.TrimSpace(station.ID)
		if stationID == "" || stationKey != stationID || station.CallSign != callSign || station.GUID != callSign+"_STATION" {
			return nil, errors.New("Mediaset station identifier mismatch")
		}
		if strings.TrimSpace(station.Title) == "" {
			return nil, errors.New("Mediaset station is missing title metadata")
		}
		if station.ChannelType != "TV" || station.EventBased {
			return nil, errors.New("Mediaset station is not a continuous linear TV channel")
		}
		if len(station.ChannelPool) > 0 {
			return nil, errors.New("Mediaset station carries multiple pooled editions")
		}
		if strings.Contains(strings.ToLower(station.PageURL), "mediaset-international") {
			return nil, errors.New("Mediaset station is an international edition")
		}
	}
	midpoint := windowStart.Add(windowEnd.Sub(windowStart) / 2)
	trailingLimit := windowEnd.Add(mediasetTrailingLookahead)
	var rows []SportsGuideProgramme
	indexByStart := make(map[int64]int, len(entry.Listings))
	var hasFirstHalf, hasSecondHalf bool
	for _, item := range entry.Listings {
		if strings.TrimSpace(item.EPGChannelPool) != "" {
			continue
		}
		if item.StartTime <= 0 || item.EndTime <= item.StartTime {
			continue
		}
		start := time.UnixMilli(item.StartTime).UTC()
		end := time.UnixMilli(item.EndTime).UTC()
		if end.Sub(start) > 24*time.Hour {
			continue
		}
		title := cleanGuideText(item.EPGTitle)
		if title == "" {
			title = cleanGuideText(item.Program.BrandTitle)
		}
		if title == "" {
			title = cleanGuideText(item.Program.Title)
		}
		if title == "" {
			continue
		}
		if !end.After(windowStart) || !start.Before(trailingLimit) {
			return nil, errors.New("Mediaset returned listings outside the requested schedule date")
		}
		if !start.Before(windowStart) && start.Before(midpoint) {
			hasFirstHalf = true
		}
		if !start.Before(midpoint) && start.Before(windowEnd) {
			hasSecondHalf = true
		}
		row := SportsGuideProgramme{
			ChannelName: channelName,
			StartAt:     start,
			EndAt:       end,
			Title:       truncateUTF8(title, maximumSportsGuideTitle),
		}
		key := row.StartAt.Unix()
		if idx, duplicate := indexByStart[key]; duplicate {
			rows[idx] = row
			continue
		}
		if len(rows) >= maximumSportsGuideProgrammes {
			return nil, errors.New("page exceeded the programme limit")
		}
		indexByStart[key] = len(rows)
		rows = append(rows, row)
	}
	if len(rows) == 0 || !hasFirstHalf || !hasSecondHalf {
		return nil, errors.New("Mediaset returned an incomplete schedule day")
	}
	return rows, nil
}
