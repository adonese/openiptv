package temporalworker

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const SportsGuideKindARD = "ard"

var ardServiceIDPattern = regexp.MustCompile(`^[a-z0-9]{2,32}$`)

// parseARDGuide reads one broadcast day (roughly 05:30–05:30 Europe/Berlin,
// crossing midnight) from ARD's official public EPG grid JSON
// (programm-api.ard.de/program/api/program?day=YYYY-MM-DD). Only single-edition
// channels are accepted; channels declaring localChannelList regional opt-outs
// are rejected rather than mixing simultaneous local broadcasts. Every airing
// carries explicit RFC3339 offsets, avoiding DST ambiguity.
func parseARDGuide(payload []byte, date string, services map[string]string) ([]SportsGuideProgramme, error) {
	if len(services) == 0 {
		return nil, errors.New("ARD fallback source requires explicit services")
	}
	var grid struct {
		Links struct {
			Self struct {
				Href string `json:"href"`
			} `json:"self"`
		} `json:"links"`
		Channels []struct {
			ID                 string            `json:"id"`
			LocalChannelList   []json.RawMessage `json:"localChannelList"`
			PublicationService struct {
				Name string `json:"name"`
			} `json:"publicationService"`
			TimeSlots [][]struct {
				Type          string `json:"type"`
				Title         string `json:"title"`
				BroadcastedOn string `json:"broadcastedOn"`
				BroadcastEnd  string `json:"broadcastEnd"`
				Channel       struct {
					ID string `json:"id"`
				} `json:"channel"`
			} `json:"timeSlots"`
		} `json:"channels"`
	}
	if err := json.Unmarshal(payload, &grid); err != nil {
		return nil, err
	}
	selfURL, err := url.Parse(strings.TrimSpace(grid.Links.Self.Href))
	if err != nil {
		return nil, errors.New("ARD returned an invalid schedule self link")
	}
	if days := selfURL.Query()["day"]; len(days) != 1 || days[0] != date {
		return nil, errors.New("ARD returned a different schedule date")
	}
	var rows []SportsGuideProgramme
	seenBlocks := make(map[string]bool, len(services))
	seen := make(map[string]bool, len(services))
	indexByKey := make(map[string]int)
	for _, ch := range grid.Channels {
		channelName := services[ch.ID]
		if channelName == "" {
			continue
		}
		if seenBlocks[ch.ID] {
			return nil, fmt.Errorf("ARD returned duplicate channel %q", ch.ID)
		}
		seenBlocks[ch.ID] = true
		if len(ch.LocalChannelList) > 0 {
			return nil, fmt.Errorf("ARD channel %q carries multiple regional editions", ch.ID)
		}
		if strings.TrimSpace(ch.PublicationService.Name) == "" {
			return nil, fmt.Errorf("ARD channel %q is missing publicationService metadata", ch.ID)
		}
		for _, slot := range ch.TimeSlots {
			for _, item := range slot {
				if item.Type != "" && item.Type != "epg" {
					continue
				}
				if strings.TrimSpace(item.Channel.ID) != ch.ID {
					continue
				}
				title := cleanGuideText(item.Title)
				if title == "" {
					continue
				}
				start, startErr := time.Parse(time.RFC3339Nano, strings.TrimSpace(item.BroadcastedOn))
				end, endErr := time.Parse(time.RFC3339Nano, strings.TrimSpace(item.BroadcastEnd))
				if startErr != nil || endErr != nil || start.Unix() <= 0 || !end.After(start) || end.Sub(start) > 24*time.Hour {
					continue
				}
				row := SportsGuideProgramme{
					ChannelName: channelName,
					StartAt:     start.UTC(),
					EndAt:       end.UTC(),
					Title:       truncateUTF8(title, maximumSportsGuideTitle),
				}
				// Broadcasts spanning the 14:00 or 20:15 grid slot boundary appear in both slots.
				key := ch.ID + "\x00" + strconv.FormatInt(row.StartAt.Unix(), 10)
				if idx, duplicate := indexByKey[key]; duplicate {
					rows[idx] = row
				} else {
					if len(rows) >= maximumSportsGuideProgrammes {
						return nil, errors.New("page exceeded the programme limit")
					}
					indexByKey[key] = len(rows)
					rows = append(rows, row)
				}
				seen[ch.ID] = true
			}
		}
	}
	if len(seen) != len(services) {
		return nil, errors.New("ARD returned an incomplete channel lineup")
	}
	return rows, nil
}
