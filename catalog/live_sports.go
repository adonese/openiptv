package main

import (
	"cmp"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
)

// These are shortcuts into one provider's directory. A network or a numbered
// event slot belongs here even when no guide confirms a match on it.
var sportsCollections = []liveDirectoryGenre{
	{"premier-league", "Premier League"},
	{"la-liga", "La Liga"},
	{"sky-sports", "Sky Sports"},
	{"sky-sports-plus", "Sky Sports+ events"},
	{"bein-sports", "beIN Sports"},
	{"event-only", "Event-only channels"},
}

var (
	// Dated UTC allocations are used across countries and competitions. An
	// undated "Live" or "Next" label alone is unreliable.
	datedAssignment = regexp.MustCompile(`(?i)^(?:next|live)\s*\|\s*([^|]+?)\s*\|\s*([^|]+?)\s*\|\s*(\d{4}-\d\d-\d\d)\s*\|\s*(\d\d:\d\d)\s*\(GMT\)\s*\|(?:[^|]*\|)?\s*(?:[A-Z]{2,3}:\s*)?([\w +.-]+? PPV \d+)$`)
	spanishLeague   = regexp.MustCompile(`\bla ?liga(?: tv|tv)?\b`)
	eplAssignment   = regexp.MustCompile(`(?i)^EPL\s+([0-9]{1,2}):\s*([0-2][0-9]:[0-5][0-9])\s+(.+?)\s+vs?\.?\s+(.+)$`)
	// Only permanent sports feeds and allocated slots belong in the directory.
	// Other PPV rows carry stale dates, unassigned placeholders or "NEXT" text.
	sportsSlot    = regexp.MustCompile(`(?i)^(?:(?:sky sports?|tnt sports?|b/r max sports?|solid sport)\s*\+?\s*events? \d+|(?:premier league\+|epl|vidio event) \d+(?: ppv)?|bein sports? tod \d+|epl bein english \d+ stable)$`)
	skyNetwork    = regexp.MustCompile(`^sky sports?\b`)
	leagueNetwork = regexp.MustCompile(`^(?:(?:sky sports?|super ?sport|v sports?|now sports?|nova sports?|canal\+|dazn)\s*)?(?:premier league|epl)\b`)
	sportsNumber  = regexp.MustCompile(`[0-9]+`)
)

func (d *liveDirectory) buildSportsCollections(inputs []liveKindInput, now time.Time) {
	d.sports = make(map[string][]*liveDirectoryChannel)
	type entry struct {
		ch    *liveDirectoryChannel
		rank  int
		order string
	}
	lists := map[string][]entry{}
	add := func(key string, ch *liveDirectoryChannel, rank int) {
		order := sportsNumber.ReplaceAllStringFunc(strings.ToLower(ch.Name), func(n string) string {
			return strings.Repeat("0", max(0, 5-len(n))) + n
		})
		lists[key] = append(lists[key], entry{ch, rank, order})
	}
	for _, ch := range d.discovery {
		if ch.Genre != liveGenreSports || ch.Timeshift || ch.Shopping {
			continue
		}
		name := strings.ToLower(ch.Name)
		if strings.Contains(name, "replay") || strings.Contains(name, "highlights") {
			continue
		}
		if skyNetwork.MatchString(name) {
			rank := 10
			switch {
			case strings.Contains(name, "premier league"):
				rank = 1
			case strings.Contains(name, "main event"):
				rank = 2
			case strings.Contains(name, "football"):
				rank = 3
			case strings.Contains(name, "news"):
				rank = 4
			}
			if ch.Region != "UK" {
				rank += 10
			}
			if strings.Contains(name, " · epg ") || strings.Contains(name, "(bk") {
				rank += 20
			}
			add("sky-sports", ch, rank)
			if rank <= 3 {
				add("premier-league", ch, rank)
				continue
			}
		}
		if leagueNetwork.MatchString(name) {
			add("premier-league", ch, 5)
		}
		if spanishLeague.MatchString(name) && !strings.Contains(name, "hypermotion") && !strings.Contains(name, "campeones") {
			rank := 2
			if ch.Region == "ES" {
				rank = 1
				if !sportsNumber.MatchString(name) && (strings.HasPrefix(name, "dazn") || strings.HasPrefix(name, "movistar")) {
					rank = 0
				}
			}
			add("la-liga", ch, rank)
		}
		if strings.HasPrefix(name, "bein sport") || name == "bein" {
			rank := 2
			if ch.Region == "AR" {
				rank = 1
			}
			add("bein-sports", ch, rank)
		}
	}

	// Index exact duplicates of an assigned slot together. Keep the individual
	// lookup IDs working and never combine a slot with a permanent simulcast.
	london, _ := time.LoadLocation("Europe/London")
	slots := map[string]*liveDirectoryChannel{}
	for _, in := range inputs {
		ch := d.byMedia[in.MediaID]
		if ch == nil || ch.Kind != liveKindEvent || in.Locked || in.Hidden || strings.EqualFold(in.Health, "error") {
			continue
		}
		name := ch.Name
		raw := strings.TrimSpace(in.Name)
		var kickoff time.Time
		var feed, title, competition string
		if match := eplAssignment.FindStringSubmatch(raw); match != nil {
			if ch.Region != "UK" || london == nil || in.CatalogSync == 0 {
				continue
			}
			// Undated EPL allocations use the UK calendar day of the listing
			// sync. A later guide rebuild must never roll yesterday's match on.
			day := time.UnixMilli(in.CatalogSync).In(london).Format(time.DateOnly)
			kickoff, _ = time.ParseInLocation("2006-01-02 15:04", day+" "+match[2], london)
			feed, title, competition = "EPL "+match[1], match[3]+" v "+match[4], "Premier League"
		} else if match := datedAssignment.FindStringSubmatch(raw); match != nil {
			if !guideFixtureCandidateTitle(match[1]) || !liveKindSport.MatchString(liveKindFold(in.Category+" "+match[2])) {
				continue
			}
			kickoff, _ = time.Parse("2006-01-02 15:04", match[3]+" "+match[4])
			feed, title, competition = match[5], match[1], match[2]
		} else if !sportsSlot.MatchString(name) && !(liveDirectoryEventMark.MatchString(in.Name) && liveKindSport.MatchString(liveKindFold(in.Category+" "+in.Name))) {
			continue
		}
		if feed != "" {
			if !kickoff.Add(sportsEventMatchLength).After(now) || kickoff.After(now.Add(24*time.Hour)) {
				continue
			}
			name = feed + " · " + title
		}
		stream := ch.Streams[0]
		key := liveDirectoryChannelID(ch.ProviderID, ch.Region, "sports-slot\x00"+in.Category+"\x00"+in.Name)
		slot := slots[key]
		if slot == nil {
			group := *ch
			slot = &group
			slot.ID, slot.Name, slot.Streams = key, name, nil
			slot.discoveryMediaID = stream.MediaID
			slots[key], d.byID[key] = slot, slot
			lower := strings.ToLower(name)
			rank := 5
			switch {
			case feed != "":
				slot.slotUntil = kickoff.Add(sportsEventMatchLength)
				rank = int(kickoff.Sub(now).Minutes())
				if competition == "Premier League" {
					add("premier-league", slot, 0)
				} else if spanishLeague.MatchString(strings.ToLower(competition)) {
					add("la-liga", slot, -1)
				}
			case strings.HasPrefix(lower, "epl ") || strings.HasPrefix(lower, "premier league+") || strings.HasPrefix(lower, "vidio event"):
				rank = 1
				add("premier-league", slot, 6)
			case skyNetwork.MatchString(lower):
				rank = 2
				add("sky-sports", slot, 25)
				if strings.Contains(lower, "+ event") {
					add("sky-sports-plus", slot, 0)
				}
			case strings.HasPrefix(lower, "bein"):
				rank = 3
				add("bein-sports", slot, 3)
			}
			// Interleave numbered slots across networks below dated games.
			if feed == "" {
				number, _ := strconv.Atoi(sportsNumber.FindString(lower))
				rank += 2000 + number*10
			}
			add("event-only", slot, rank)
		}
		slot.Streams = append(slot.Streams, stream)
		d.byMedia[in.MediaID] = slot
		if stream.Picture == "4K" || stream.Picture == "8K" {
			slot.HasUHD = true
		}
		if feed != "" && in.ProviderID == defaultProviderID && in.RemoteID != "" {
			d.scheduledSlots = append(d.scheduledSlots, sportsBroadcast{
				requiresFixture: true, title: title, competition: competition, text: title, startAt: kickoff, endAt: kickoff.Add(sportsEventMatchLength),
				source:   fixtureChannelEvent,
				channels: []guideLiveChannel{{fixtureLiveChannel: fixtureLiveChannel{ID: in.MediaID, RemoteID: in.RemoteID, Name: feed, LogoURL: in.LogoURL}}},
			})
		}
	}
	for name, entries := range lists {
		slices.SortFunc(entries, func(a, b entry) int {
			return cmp.Or(cmp.Compare(a.rank, b.rank), strings.Compare(a.order, b.order), strings.Compare(a.ch.ID, b.ch.ID))
		})
		for _, e := range entries {
			d.sports[name] = append(d.sports[name], e.ch)
		}
	}
}

// A dated PPV label can appear in a dozen regions. Put one confirmed
// allocation per game first, keeping other broadcasts in Channels. Leave
// undated numbered feeds available to browse between allocations.
func (d *liveDirectory) eventSlots(events []SportsEvent) []*liveDirectoryChannel {
	all := d.sports["event-only"]
	if len(events) == 0 {
		return all
	}
	var out []*liveDirectoryChannel
	seen := make(map[string]bool)
	for _, event := range events {
		for _, link := range event.Channels {
			if link.MatchSource != fixtureChannelEvent {
				continue
			}
			ch := d.byMedia[link.ChannelID]
			if ch == nil || ch.slotUntil.IsZero() || seen[ch.ID] {
				continue
			}
			out = append(out, ch)
			seen[ch.ID] = true
			break
		}
	}
	for _, ch := range all {
		if ch.slotUntil.IsZero() || ch.ProviderID != defaultProviderID {
			out = append(out, ch)
		}
	}
	return out
}
