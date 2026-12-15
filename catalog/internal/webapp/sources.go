package webapp

import (
	"fmt"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"strings"

	"golang.org/x/text/language"
)

// Labels describe a copy, never an upstream URL, account or provider name.
var sourceTag = regexp.MustCompile(`^[A-Z0-9]{2,8}$`)

type sourceTrack struct {
	Language string `json:"language"`
}

type sourceVideo struct {
	Width         int           `json:"width"`
	Height        int           `json:"height"`
	AudioTracks   []sourceTrack `json:"audio_tracks"`
	CaptionTracks []sourceTrack `json:"subtitle_tracks"`
}

// Decode track lists only in the chooser, never on every card in a grid.
type sourceOffer struct {
	Media
	Video *sourceVideo `json:"video_metadata,omitempty"`
}

func sourceLanguages(tracks []sourceTrack) string {
	var codes []string
	for _, track := range tracks {
		raw := strings.ToLower(strings.TrimSpace(track.Language))
		if !usableTrackLanguage(raw) {
			continue
		}
		tag, err := language.Parse(raw)
		if err != nil {
			continue
		}
		base, _, _ := tag.Raw()
		code := strings.ToUpper(base.String())
		if code == "UND" || slices.Contains(codes, code) {
			continue
		}
		if len(codes) == 3 {
			return strings.Join(codes, "/") + " + more"
		}
		codes = append(codes, code)
	}
	return strings.Join(codes, "/")
}

func sourceLabel(media sourceOffer, n int) string {
	parts := []string{fmt.Sprintf("Source %d", n)}
	var width, height int
	if size := media.TechnicalInfo; size != nil {
		width, height = size.Width, size.Height
	}
	// On a series, track observations describe one sampled episode only.
	video := media.Video
	if media.Type != ContentMovie {
		video = nil
	}
	if video != nil && video.Width > 0 && video.Height > 0 {
		width, height = video.Width, video.Height
	}
	measured := width > 0 && height > 0
	if measured {
		parts = append(parts, fmt.Sprintf("%d×%d", width, height))
	}
	if video != nil {
		if audio := sourceLanguages(video.AudioTracks); audio != "" {
			parts = append(parts, "Audio "+audio)
		}
		if captions := sourceLanguages(video.CaptionTracks); captions != "" {
			parts = append(parts, "Subtitles "+captions)
		}
	}
	for _, tag := range media.Presentation.Tags {
		kind, value, _ := strings.Cut(tag, ":")
		if !sourceTag.MatchString(value) || len(parts) >= 5 {
			continue
		}
		switch kind {
		case "LANGUAGE":
			if video == nil || video.AudioTracks == nil {
				parts = append(parts, value)
			}
		case "QUALITY":
			if !measured || value == "HDR" {
				parts = append(parts, value)
			}
		case "SUBTITLE":
			if video == nil || video.CaptionTracks == nil {
				parts = append(parts, "Subtitled")
			}
		case "SOURCE":
			if value == "DUB" {
				parts = append(parts, "Dubbed")
			}
		}
	}
	switch format := strings.ToUpper(media.ContainerExtension); format {
	case "MP4", "MKV", "MOV", "AVI", "WEBM", "M4V", "TS", "HLS":
		parts = append(parts, format)
	}
	if duration := metaDuration(media.DurationMS); duration != "" && media.Type == ContentMovie {
		parts = append(parts, duration)
	}
	return strings.Join(parts, " · ")
}

type sourcePage struct {
	ExactWork *ExactWork    `json:"exact_work"`
	Items     []sourceOffer `json:"items"`
}

// /versions filters the category and lock flags in the same read as the
// matching evidence. Validate the returned identity before exposing links.
func (page sourcePage) choices(id string) []NavItem {
	if page.ExactWork == nil {
		return nil
	}
	anchor := page.ExactWork.Root
	if anchor.ID != id || anchor.Locked || (anchor.MediaType != ContentMovie && anchor.MediaType != ContentSeries) {
		return nil
	}
	allowed := make(map[string]bool, len(page.ExactWork.RootIDs))
	for _, copyID := range page.ExactWork.RootIDs {
		allowed[copyID] = true
	}
	if !allowed[id] {
		return nil
	}
	delete(allowed, id)
	var choices []NavItem
	for _, item := range page.Items {
		if !allowed[item.ID] || !validMediaPathID(item.ID) || item.Type != anchor.MediaType ||
			item.Generation != anchor.CurrentGeneration || item.ProviderID != anchor.ProviderID ||
			!item.Active || item.Hidden || item.Locked {
			continue
		}
		delete(allowed, item.ID)
		choices = append(choices, NavItem{Label: sourceLabel(item, len(choices)+1), Href: "/media/" + url.PathEscape(item.ID)})
	}
	return choices
}

func (s *Server) sources(w http.ResponseWriter, r *http.Request) {
	session, ok := s.catalogViewer(w, r, "")
	if !ok {
		return
	}
	id := r.PathValue("id")
	if !validMediaPathID(id) {
		http.NotFound(w, r)
		return
	}
	data := s.pageData(r, session, "", "Other sources", "Choose another source for this title.")
	data.Media = &MediaView{SectionHref: "/media/" + url.PathEscape(id)}
	if s.config.Demo {
		if other := demoOtherSource(id); other != "" {
			media, _ := s.getMedia(r.Context(), other)
			data.Sources = []NavItem{{Label: sourceLabel(sourceOffer{Media: media}, 1), Href: "/media/" + url.PathEscape(other)}}
		}
	} else {
		var page sourcePage
		path := "/v1/media/" + url.PathEscape(id) + "/versions?include_locked=false&fields=sources"
		if err := s.api.catalog(r.Context(), http.MethodGet, path, "", nil, &page); err != nil {
			markUpstreamFailure(&data, err, "Other sources could not be loaded.")
		} else {
			data.Sources = page.choices(id)
		}
	}
	s.render(w, r, "sources", data)
}
