package webapp

import (
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"regexp"
	"strings"
	"time"
)

// Only expose choices the browser can apply. An online subtitle, its file
// identifier and timing all stay with the client that can play it.
type browserAudioChoice struct {
	Language    string `json:"language"`
	Channels    int    `json:"channels"`
	Commentary  bool   `json:"commentary"`
	Description bool   `json:"description"`
}

type catalogCaption struct {
	Removed   bool `json:"removed"`
	Selection struct {
		Kind     string `json:"kind"`
		Embedded struct {
			Language string `json:"language"`
		} `json:"embedded"`
	} `json:"selection"`
}

var knownTrackLanguage = regexp.MustCompile(`^[a-z]{2,3}(-[a-z0-9]{1,8})*$`)

func usableTrackLanguage(tag string) bool {
	switch strings.SplitN(tag, "-", 2)[0] {
	case "und", "mul", "zxx", "mis", "qaa", "off":
		return false
	}
	return len(tag) <= 35 && knownTrackLanguage.MatchString(tag)
}

func validMediaPathID(id string) bool {
	return id != "" && id != "." && id != ".." && len(id) <= 512 && !strings.ContainsAny(id, "/\\\r\n")
}

func (s *Server) playbackPreferences(w http.ResponseWriter, r *http.Request) {
	session, ok := s.backgroundSession(w, r)
	if !ok {
		return
	}
	id := r.PathValue("id")
	if !validMediaPathID(id) || s.config.Demo || s.config.CatalogPreview {
		http.NotFound(w, r)
		return
	}
	var prefs struct {
		MediaID  string              `json:"media_id"`
		Rating   string              `json:"rating"`
		Audio    *browserAudioChoice `json:"audio"`
		Subtitle *catalogCaption     `json:"subtitle"`
		Series   *catalogCaption     `json:"series_subtitle"`
	}
	path := "/v1/me/vod-preferences/" + url.PathEscape(id)
	ratingOnly := r.URL.Query().Get("fields") == "rating"
	if ratingOnly {
		path += "?fields=rating"
	}
	if err := s.api.catalog(r.Context(), http.MethodGet, path, session.AccessToken, nil, &prefs); err != nil || prefs.MediaID != id {
		http.Error(w, "Playback preferences unavailable.", http.StatusBadGateway)
		return
	}
	out := make(map[string]any)
	switch prefs.Rating {
	case "loved_it", "liked_it", "not_my_thing", "clear_rating":
		out["rating"] = prefs.Rating
	}
	if !ratingOnly {
		if prefs.Audio != nil && usableTrackLanguage(prefs.Audio.Language) {
			out["audio"] = prefs.Audio
		}
		caption := prefs.Subtitle
		if caption == nil || caption.Removed {
			caption = prefs.Series
		}
		if caption != nil && !caption.Removed {
			switch caption.Selection.Kind {
			case "OFF":
				out["subtitle"] = "off"
			case "EMBEDDED":
				if lang := caption.Selection.Embedded.Language; usableTrackLanguage(lang) {
					out["subtitle"] = lang
				}
			}
		}
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(out)
}

func (s *Server) saveTrack(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validJSONMutation(w, r)
	if !ok {
		return
	}
	id := r.PathValue("id")
	if !validMediaPathID(id) || s.config.Demo || s.config.CatalogPreview {
		http.NotFound(w, r)
		return
	}
	var input struct {
		Kind string `json:"kind"`
		browserAudioChoice
		ChangedAt time.Time `json:"changed_at"`
	}
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, 2048))
	decoder.DisallowUnknownFields()
	if decoder.Decode(&input) != nil || decoder.Decode(new(any)) != io.EOF ||
		(input.Kind != "audio" && input.Kind != "subtitle") || input.Channels < 0 || input.Channels > 32 ||
		(!usableTrackLanguage(input.Language) && !(input.Kind == "subtitle" && input.Language == "off")) {
		http.Error(w, "Invalid track selection.", http.StatusBadRequest)
		return
	}
	event, err := randomToken(18)
	if err != nil {
		http.Error(w, "Unable to save choice.", http.StatusInternalServerError)
		return
	}
	now := time.Now().UTC()
	if input.ChangedAt.Before(now.Add(-time.Minute)) || input.ChangedAt.After(now.Add(time.Minute)) {
		input.ChangedAt = now
	}
	body := map[string]any{"event_id": event, "changed_at": input.ChangedAt}
	path := "/v1/me/vod-preferences/" + url.PathEscape(id) + "/audio"
	if input.Kind == "audio" {
		body["language"], body["channels"] = input.Language, input.Channels
		body["commentary"], body["description"] = input.Commentary, input.Description
	} else {
		path = "/v1/me/subtitle-preferences/" + url.PathEscape(id)
		body["delay_ms"] = 0
		if input.Language == "off" {
			body["selection"] = map[string]any{"kind": "OFF"}
		} else {
			body["selection"] = map[string]any{"kind": "EMBEDDED", "embedded": map[string]any{"language": input.Language}}
		}
	}
	if err := s.api.catalog(r.Context(), http.MethodPut, path, session.AccessToken, body, nil); err != nil {
		http.Error(w, "Unable to save track preference.", http.StatusBadGateway)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}
