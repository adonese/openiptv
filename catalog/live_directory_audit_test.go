package main

import (
	"encoding/json"
	"flag"
	"io"
	"os"
	"regexp"
	"slices"
	"strings"
	"testing"
	"time"

	"golang.org/x/text/unicode/norm"
)

// Export testdata/live_directory_audit.sql with psql -XqAt into a private directory,
// then go test -run '^TestLiveDirectoryAudit$' -args -live-audit-in ... -live-audit-out ...
var liveAuditIn = flag.String("live-audit-in", "", "offline directory audit input JSONL")
var liveAuditOut = flag.String("live-audit-out", "", "private directory audit output JSONL")

type liveAuditRow struct {
	liveKindInput
	Kind string
}

type liveAuditMember struct {
	ID, Name, Category, Kind, Guide, AssignedGuide, Key string
	Number                                              int
	Rules                                               []string
}
type liveAuditGroup struct {
	ID, Key, Region, Name, GuideID string
	ProviderID                     int64
	LookupOnly                     bool
	Members                        []liveAuditMember
	Flags                          []string
	LookupAliases                  []string `json:",omitempty"`
}

var liveAuditMarkers = map[string]*regexp.Regexp{
	"numbered":       regexp.MustCompile(`\b\d{1,3}\b`),
	"timeshift":      regexp.MustCompile(`\+\s*\d{1,2}\b|\btimeshift\b`),
	"language/audio": regexp.MustCompile(`(?i)\b(en|eng|english|ar|arabic|fr|french|es|spanish|multi|audio)\b`),
	"brand variant":  regexp.MustCompile(`(?i)\b(extra|max|plus|drama|kids)\b|\+`),
	"event/PPV":      regexp.MustCompile(`(?i)\b(ppv|event)\b`),
}

func TestLiveDirectoryAudit(t *testing.T) {
	if *liveAuditIn == "" && *liveAuditOut == "" {
		t.Skip("offline audit")
	}
	f, err := os.Open(*liveAuditIn)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	dec := json.NewDecoder(f)
	var inputs []liveKindInput
	decisions := map[string]liveKindDecision{}
	sources := map[string]liveAuditRow{}
	for {
		var row liveAuditRow
		err = dec.Decode(&row)
		if err == io.EOF {
			break
		}
		if err != nil {
			t.Fatal(err)
		}
		inputs = append(inputs, row.liveKindInput)
		decisions[row.MediaID] = liveKindDecision{Kind: row.Kind}
		sources[row.MediaID] = row
	}
	start := time.Now()
	dir := buildLiveDirectory(inputs, decisions, nil, start)
	t.Logf("build %v, input %d, lookup streams %d, tiles %d", time.Since(start), len(inputs), len(dir.byMedia), len(dir.channels))
	out, err := os.OpenFile(*liveAuditOut, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		t.Fatal(err)
	}
	enc := json.NewEncoder(out)
	channels := slices.Clone(dir.channels)
	aliases := map[string][]string{}
	for id, ch := range dir.byID {
		if id != ch.ID {
			aliases[ch.ID] = append(aliases[ch.ID], id)
			continue
		}
		if ch.Kind == liveKindEvent {
			channels = append(channels, ch)
		}
	}
	slices.SortFunc(channels, func(a, b *liveDirectoryChannel) int { return strings.Compare(a.ID, b.ID) })
	for _, ch := range channels {
		group := liveAuditGroup{ID: ch.ID, ProviderID: ch.ProviderID, Key: ch.Key, Region: ch.Region, Name: ch.Name, GuideID: ch.GuideStreamID, LookupOnly: ch.Kind == liveKindEvent}
		group.LookupAliases = aliases[ch.ID]
		slices.Sort(group.LookupAliases)
		flags, guides, countries := map[string]bool{}, map[string]bool{}, map[string]bool{}
		numbers, markets, kinds := map[string]bool{}, map[string]bool{}, map[string]bool{}
		for _, s := range ch.Streams {
			source := sources[s.MediaID]
			name := source.Name
			m := liveAuditMember{ID: s.MediaID, Name: name, Category: s.Category, Number: s.ChannelNumber,
				Kind: s.Kind, Guide: s.GuideKey, AssignedGuide: source.GuideKey, Key: s.Key, Rules: []string{"key"}}
			if liveDirectoryRegion(s.Category) != ch.Region {
				m.Rules = append(m.Rules, "quality-collection")
				flags["quality-collection"] = true
			}
			if s.Key != ch.Key {
				rule := "regional-edition"
				if s.Key == ch.Key+" channel" {
					rule = "optional-channel-suffix"
				}
				m.Rules = append(m.Rules, rule)
				flags[rule] = true
			}
			if s.GuideKey != "" {
				guides[s.GuideKey] = true
			}
			if m.AssignedGuide != "" && m.Guide == "" {
				flags["contradictory guide edition"] = true
			}
			if before := liveDirectoryKey(name); before != s.Key && before != "" {
				m.Rules = append(m.Rules, "edition spelling or guide")
			}
			// Compare feed numbers (not assigned lineup positions), after removing
			// transport labels. Presence flags below also select useful controls.
			numbers[strings.Join(liveAuditMarkers["numbered"].FindAllString(liveDirectoryCleanName(name), -1), " ")] = true
			if market := liveDirectoryMarket(liveDirectoryRegion(s.Category), name, s.Category); market != "" {
				markets[market] = true
			}
			kinds[s.Kind] = true
			n := norm.NFKC.String(name)
			tag, _, ok := strings.Cut(n, ":")
			if _, known := liveDirectoryRegionNames[strings.ToUpper(strings.TrimSpace(tag))]; known && ok {
				if _, quality := liveDirectoryFloatingRegions[strings.ToUpper(strings.TrimSpace(tag))]; !quality {
					countries[strings.ToUpper(strings.TrimSpace(tag))] = true
				}
			}
			bare := liveDirectorySourceTag.ReplaceAllString(n, "")
			for label, re := range liveAuditMarkers {
				if re.MatchString(bare) {
					flags[label] = true
				}
			}
			if s.Event {
				flags["event/PPV"] = true
			}
			group.Members = append(group.Members, m)
		}
		if len(numbers) > 1 {
			flags["different feed numbers"] = true
		}
		if len(markets) > 1 {
			flags["different markets or audio"] = true
		}
		if len(kinds) > 1 {
			flags["mixed kinds"] = true
		}
		if len(guides) > 1 {
			flags["different guides"] = true
		}
		if len(countries) > 1 {
			flags["different countries"] = true
		}
		if len(group.Members) >= 10 {
			flags["large (10+)"] = true
		}
		for flag := range flags {
			group.Flags = append(group.Flags, flag)
		}
		slices.Sort(group.Flags)
		if err := enc.Encode(group); err != nil {
			t.Fatal(err)
		}
	}
	if err := out.Close(); err != nil {
		t.Fatal(err)
	}
}
