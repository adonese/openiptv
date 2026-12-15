package webapp

import (
	"context"
	"errors"
	"net/http"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

type tvChoice struct {
	ID           string   `json:"installation_id"`
	Name         string   `json:"name"`
	Capabilities []string `json:"capabilities"`
}

type tvForm struct {
	Action, MediaID, Key string
	PositionMS           int64
	Devices              []tvChoice
}

var tvDeviceID = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._:~-]{0,127}$`)
var tvTitleID = regexp.MustCompile(`^1:(live|movie|series):[A-Za-z0-9._:~-]{1,256}$`)

func (s *Server) tvForm(ctx context.Context, session *Session, action, mediaID string) *tvForm {
	if session == nil || session.AccessToken == "" {
		return nil
	}
	ctx, cancel := context.WithTimeout(ctx, 1500*time.Millisecond)
	defer cancel()
	var list struct {
		Devices []tvChoice `json:"devices"`
	}
	if err := s.api.catalog(ctx, "GET", "/v1/me/devices", session.AccessToken, nil, &list); err != nil {
		return nil
	}
	choices := list.Devices[:0]
	for _, d := range list.Devices {
		if tvDeviceID.MatchString(d.ID) && slices.Contains(d.Capabilities, action) {
			choices = append(choices, d)
		}
	}
	if len(choices) == 0 {
		return nil
	}
	return &tvForm{Action: action, MediaID: mediaID, Key: uuidV4(), Devices: choices}
}

func (s *Server) tvMutation(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validMutation(w, r)
	if !ok {
		return
	}
	if s.config.CatalogPreview || s.config.Demo {
		s.mutationError(w, r, "Sign in to control a TV.", 403)
		return
	}
	device, key, action := r.PostForm.Get("device"), r.PostForm.Get("key"), r.PostForm.Get("type")
	if !tvDeviceID.MatchString(device) || !isUUIDV4(key) {
		s.mutationError(w, r, "Invalid TV request.", 400)
		return
	}
	body := map[string]any{"type": action}
	destination := "/search"
	switch action {
	case "search":
		q := r.PostForm.Get("query")
		if !utf8.ValidString(q) || utf8.RuneCountInString(q) > 160 || strings.ContainsFunc(q, unicode.IsControl) || strings.Contains(q, "://") {
			s.mutationError(w, r, "Enter a search of up to 160 characters.", 400)
			return
		}
		body["query"] = q
	case "play", "details":
		id := r.PostForm.Get("media_id")
		if !tvTitleID.MatchString(id) {
			s.mutationError(w, r, "Invalid title.", 400)
			return
		}
		if pos := r.PostForm.Get("position_ms"); pos != "" {
			ms, err := strconv.ParseInt(pos, 10, 64)
			if err != nil || ms < 0 || ms > 604800000 || action != "play" || !strings.HasPrefix(id, "1:movie:") {
				s.mutationError(w, r, "Invalid playback position.", 400)
				return
			}
			body["position_ms"] = ms
		}
		body["media_id"] = id
		destination = "/media/" + url.PathEscape(id)
	default:
		s.mutationError(w, r, "Invalid TV action.", 400)
		return
	}
	err := s.api.catalogRequest(r.Context(), "POST", "/v1/me/devices/"+url.PathEscape(device)+"/commands", session.AccessToken, body, nil, http.Header{"Idempotency-Key": {key}})
	if err != nil {
		var apiErr *APIError
		status, message := 503, "Couldn’t send to the TV. Try again."
		if errors.As(err, &apiErr) {
			switch apiErr.Status {
			case 404:
				status, message = 404, "The TV or title is unavailable."
			case 429:
				status, message = 429, "Too many TV requests. Try again in a minute."
			case 400, 409:
				status, message = apiErr.Status, "Reload the page and send a new TV request."
			}
		}
		s.mutationError(w, r, message, status)
		return
	}
	redirectTo := destination + "?tv=queued"
	if action == "play" || action == "details" {
		redirectTo = appendSeriesContext(redirectTo, r.PostForm.Get("season"), r.PostForm.Get("episode_page"))
	}
	s.redirect(w, r, redirectTo)
}
