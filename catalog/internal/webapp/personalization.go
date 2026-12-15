package webapp

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

func (s *Server) viewerProfiles(r *http.Request, session *Session) ([]ViewerProfile, error) {
	var response struct {
		Profiles []ViewerProfile `json:"profiles"`
	}
	err := s.api.catalog(r.Context(), http.MethodGet, "/v1/me/profiles", session.AccessToken, nil, &response)
	return response.Profiles, err
}

func (s *Server) selectProfile(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validMutation(w, r)
	if !ok {
		return
	}
	if s.config.Demo || s.config.CatalogPreview {
		http.Error(w, "Account required.", http.StatusForbidden)
		return
	}
	profiles, err := s.viewerProfiles(r, session)
	if err != nil {
		s.mutationError(w, r, "Couldn’t load your profiles.", upstreamResponseStatus(err))
		return
	}
	for _, profile := range profiles {
		if profile.ID != "" && profile.ID == r.PostFormValue("profile") {
			if s.rotateViewerSession(w, r, session, session.CatalogProviderID, profile.ID) {
				s.redirect(w, r, "/")
			}
			return
		}
	}
	s.mutationError(w, r, "That profile is unavailable.", http.StatusNotFound)
}

func (s *Server) createProfile(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validMutation(w, r)
	if !ok {
		return
	}
	if s.config.Demo || s.config.CatalogPreview {
		http.Error(w, "Account required.", http.StatusForbidden)
		return
	}
	body := map[string]any{"name": strings.TrimSpace(r.PostFormValue("name")), "is_kids": r.PostFormValue("kids") == "on"}
	var profile ViewerProfile
	if err := s.api.catalog(r.Context(), http.MethodPost, "/v1/me/profiles", session.AccessToken, body, &profile); err != nil || profile.ID == "" {
		s.mutationError(w, r, "Couldn’t add that profile. Check the name and household limit.", http.StatusUnprocessableEntity)
		return
	}
	if s.rotateViewerSession(w, r, session, session.CatalogProviderID, profile.ID) {
		s.redirect(w, r, "/")
	}
}

// Only the rendered card's catalog identifiers are accepted for passive signals.
// The signed receipt binds the card to this login, provider and household viewer.
type feedActivity struct {
	MediaID         string `json:"media_id"`
	ItemID          string `json:"item_id,omitempty"`
	CanonicalWorkID string `json:"canonical_work_id,omitempty"`
	OfferID         string `json:"offer_id,omitempty"`
	DeliveryID      string `json:"delivery_id,omitempty"`
	SnapshotID      string `json:"snapshot_id,omitempty"`
	ModelVersion    string `json:"model_version,omitempty"`
	SectionID       string `json:"section_id,omitempty"`
	RowIndex        *int   `json:"row_index,omitempty"`
	Rank            *int   `json:"rank,omitempty"`
	Open            string `json:"-"`
}

type activityReceipt struct {
	Card   feedActivity `json:"card"`
	Open   string       `json:"open,omitempty"`
	Issued int64        `json:"issued"`
}

func (s *Server) activityMAC(sessionID, value string) string {
	mac := hmac.New(sha256.New, s.config.SessionKey)
	mac.Write([]byte("web-feed-v1\x00" + sessionID + "\x00" + value))
	return base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
}

func (s *Server) stampCards(session *Session, cards []Card) {
	if session == nil || s.config.Demo || s.config.CatalogPreview {
		return
	}
	now := time.Now().UnixMilli()
	for i := range cards {
		activity := cards[i].Activity
		if activity == nil {
			continue
		}
		cards[i].ActivityToken = s.signActivity(session.ID, *activity, now)
	}
}

func (s *Server) signActivity(sessionID string, activity feedActivity, now int64) string {
	encoded, _ := json.Marshal(activityReceipt{Card: activity, Open: activity.Open, Issued: now})
	body := base64.RawURLEncoding.EncodeToString(encoded)
	return body + "." + s.activityMAC(sessionID, body)
}

type webInteraction struct {
	feedActivity
	EventID        string    `json:"event_id"`
	EventType      string    `json:"event_type"`
	EventAt        time.Time `json:"event_at"`
	InstallationID string    `json:"installation_id"`
	SessionID      string    `json:"session_id"`
	EngagedMS      int64     `json:"engaged_ms,omitempty"`
}

func (s *Server) feedMutation(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validJSONMutation(w, r)
	if !ok {
		return
	}
	if s.config.Demo || s.config.CatalogPreview {
		http.Error(w, "Account required.", http.StatusForbidden)
		return
	}
	var batch []struct {
		Card   string `json:"card"`
		Action string `json:"action"`
		At     int64  `json:"at"`
	}
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 64<<10)).Decode(&batch); err != nil || len(batch) == 0 || len(batch) > 25 {
		http.Error(w, "Invalid feed activity.", 400)
		return
	}
	events := make([]webInteraction, 0, len(batch))
	for _, item := range batch {
		body, signature, ok := strings.Cut(item.Card, ".")
		if !ok || !hmac.Equal([]byte(signature), []byte(s.activityMAC(session.ID, body))) {
			http.Error(w, "This feed has expired.", 403)
			return
		}
		raw, err := base64.RawURLEncoding.DecodeString(body)
		var receipt activityReceipt
		if err != nil || json.Unmarshal(raw, &receipt) != nil || time.Since(time.UnixMilli(receipt.Issued)) > 24*time.Hour {
			http.Error(w, "This feed has expired.", 400)
			return
		}
		kind := receipt.Open
		var engaged int64
		sessionID := s.interactionSessionID(session.ID)
		switch {
		case item.Action == "exposure" && receipt.Card.DeliveryID != "":
			kind = "recommendation_exposure"
		case item.Action == "open" && (kind == "details_open" || kind == "search_selection"):
		case kind == "playback_start" && (item.Action == "playing" || item.Action == "qualified"):
			sessionID = "web-" + s.activityMAC(session.ID, "play."+body)
			if item.Action == "qualified" {
				kind = "qualified_play"
				engaged = 30000
			}
		default:
			http.Error(w, "Invalid feed action.", 400)
			return
		}
		// Measure a card when the viewer sees or selects it, even if the tab has been open for hours.
		at := item.At
		if at < receipt.Issued || at > time.Now().Add(5*time.Minute).UnixMilli() {
			at = receipt.Issued
		}
		eventKey := kind + "." + body
		if item.Action == "open" {
			eventKey += "." + strconv.FormatInt(at, 10)
		}
		events = append(events, webInteraction{feedActivity: receipt.Card, EventID: "web-" + s.activityMAC(session.ID, eventKey),
			EventType: kind, EventAt: time.UnixMilli(at).UTC(), InstallationID: "web", SessionID: sessionID, EngagedMS: engaged})
	}
	if err := s.api.catalog(r.Context(), http.MethodPost, "/v1/me/interactions", session.AccessToken, map[string]any{"events": events}, nil); err != nil {
		http.Error(w, "Feed activity could not be saved.", upstreamResponseStatus(err))
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) ratingMutation(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validMutation(w, r)
	if !ok {
		return
	}
	if s.config.Demo || s.config.CatalogPreview {
		http.Error(w, "Account required.", 403)
		return
	}
	rating := r.PostFormValue("rating")
	switch rating {
	case "liked_it", "loved_it", "not_my_thing", "clear_rating":
	default:
		s.mutationError(w, r, "Unknown rating.", 400)
		return
	}
	id := r.PathValue("id")
	media, err := s.getMedia(r.Context(), id)
	if err != nil || (media.Type != ContentSeries && media.Type != ContentMovie) || s.ensureEligible(r.Context(), session, media) != nil {
		s.mutationError(w, r, "This title is unavailable.", 404)
		return
	}
	body, err := mutationBody(s.interactionSessionID(session.ID))
	if err == nil {
		body["media_id"] = id
		body["event_type"] = rating
		err = s.api.catalog(r.Context(), http.MethodPost, "/v1/me/interactions", session.AccessToken, map[string]any{"events": []any{body}}, nil)
	}
	if err != nil {
		s.mutationError(w, r, "Couldn’t save your rating. Try again.", 502)
		return
	}
	destination := "/media/" + url.PathEscape(id) + "?rated=" + rating
	if media.Type == ContentSeries {
		destination = appendSeriesContext(destination, r.PostFormValue("season"), r.PostFormValue("episode_page"))
	}
	if strings.EqualFold(r.Header.Get("HX-Request"), "true") {
		w.Header().Set("HX-Replace-Url", destination)
		http.Redirect(w, r, destination, http.StatusSeeOther)
		return
	}
	s.redirect(w, r, destination)
}
