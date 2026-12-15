package webapp

import (
	"sort"
	"strings"
)

// PlayerSegmentView contains only display text and bounded seek positions, never
// source URLs or executable markup. Markers stay out of non-player pages.
type PlayerSegmentView struct {
	Label       string
	StartMS     int64
	EndMS       int64
	Attribution string
	License     string
}

func playerSegments(segments []MediaSegment, durationMS int64) []PlayerSegmentView {
	const maximumEndMS = int64(24 * 60 * 60 * 1000)
	labels := map[string]string{
		"INTRO": "Skip intro", "RECAP": "Skip recap", "OUTRO": "Skip outro",
		"CREDITS": "Skip credits", "PREVIEW": "Skip preview", "COMMERCIAL": "Skip ad",
	}
	result := make([]PlayerSegmentView, 0, min(len(segments), len(labels)))
	seen := make(map[string]bool, len(labels))
	for _, segment := range segments[:min(len(segments), 32)] {
		kind := strings.ToUpper(strings.TrimSpace(segment.Type))
		label := labels[kind]
		if label == "" || seen[kind] || segment.StartMS < 0 || segment.EndMS <= segment.StartMS || segment.EndMS > maximumEndMS {
			continue
		}
		endMS := segment.EndMS
		if durationMS > 0 && endMS > durationMS {
			endMS = durationMS
		}
		if endMS <= segment.StartMS {
			continue
		}
		seen[kind] = true
		result = append(result, PlayerSegmentView{
			Label: label, StartMS: segment.StartMS, EndMS: endMS,
			Attribution: cleanQuery(segment.Attribution, 256),
			License:     cleanQuery(segment.License, 128),
		})
	}
	sort.SliceStable(result, func(i, j int) bool { return result[i].StartMS < result[j].StartMS })
	return result
}
