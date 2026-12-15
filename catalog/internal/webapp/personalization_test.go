package webapp

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"regexp"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestViewerSwitchScopesHomeFeedRatingsAndStaleTabs(t *testing.T) {
	const film = "1:movie:42"
	var mu sync.Mutex
	var events []webInteraction
	upstream := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Authorization") != "Bearer account-access-secret" {
			t.Error("unexpected account authorization")
		}
		w.Header().Set("Content-Type", "application/json")
		movie := Media{ID: film, Type: ContentMovie, Name: "Profile film", Active: true}
		if r.URL.Path == "/v1/me/profiles" {
			if r.Header.Get("X-OpenIPTV-Profile-ID") != "" || r.Header.Get("X-OpenIPTV-Provider-ID") != "" {
				t.Error("profile registry received a selector")
			}
			io.WriteString(w, `{"profiles":[{"id":"default","name":"Main"},{"id":"viewer-ada","name":"Ada"}]}`)
			return
		}
		if r.Header.Get("X-OpenIPTV-Profile-ID") != "viewer-ada" || r.Header.Get("X-OpenIPTV-Provider-ID") != "household-source" {
			t.Errorf("unscoped %s", r.URL.Path)
		}
		switch r.URL.Path {
		case "/v1/me/interactions":
			var batch struct {
				Events []webInteraction `json:"events"`
			}
			if err := json.NewDecoder(r.Body).Decode(&batch); err != nil {
				t.Error(err)
			}
			mu.Lock()
			events = append(events, batch.Events...)
			mu.Unlock()
			io.WriteString(w, `{"results":[]}`)
		case "/v1/me/home":
			rank := 2
			json.NewEncoder(w).Encode(HomeResponse{Sections: []FeedSection{{ID: "for_you", Title: "For you", Items: []FeedItem{{ID: "item42", Kind: ContentMovie, MediaID: film, Media: &movie, OfferID: "offer42", DeliveryID: "delivery42", SnapshotID: "snap42", AlgorithmVersion: "v2", Rank: &rank}}}}})
		case "/v1/media/" + film:
			json.NewEncoder(w).Encode(movie)
		case "/v1/categories", "/v1/media", "/v1/me/favorites", "/v1/me/hidden-channels":
			io.WriteString(w, `{"items":[]}`)
		default:
			http.NotFound(w, r)
		}
	}))
	defer upstream.Close()
	s, old := newHiddenAccountTestServer(t, upstream.URL)
	old.CatalogProviderID = "household-source"
	if err := s.sessions.Update(t.Context(), old); err != nil {
		t.Fatal(err)
	}
	render := hiddenPageRequest(s, &old, "/settings", false)
	if render.Code != 200 || !strings.Contains(render.Body.String(), `value="viewer-ada"`) {
		t.Fatal("settings did not offer owned viewers")
	}
	post := func(session Session, path string, form url.Values) *httptest.ResponseRecorder {
		req := httptest.NewRequest("POST", "http://web.test"+path, strings.NewReader(form.Encode()))
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		addAuthenticatedCookie(req, s, session.ID)
		res := httptest.NewRecorder()
		s.Handler().ServeHTTP(res, req)
		return res
	}
	if res := post(old, "/profiles/select", url.Values{"csrf": {old.CSRF}, "profile": {"unowned"}}); res.Code != 404 {
		t.Fatal("accepted an unknown profile", res.Code)
	}
	res := post(old, "/profiles/select", url.Values{"csrf": {old.CSRF}, "profile": {"viewer-ada"}})
	if res.Code != 303 {
		t.Fatal(res.Code, res.Body.String())
	}
	req := httptest.NewRequest("GET", "http://web.test/", nil)
	for _, cookie := range res.Result().Cookies() {
		req.AddCookie(cookie)
	}
	id, err := cookieSessionID(req, s.config.SessionKey)
	if err != nil {
		t.Fatal(err)
	}
	viewer, err := s.sessions.Get(t.Context(), id)
	if err != nil || viewer.ViewerProfileID != "viewer-ada" || viewer.CSRF == old.CSRF {
		t.Fatal("viewer did not rotate")
	}
	if _, err := s.sessions.Get(t.Context(), old.ID); !errors.Is(err, ErrSessionNotFound) {
		t.Fatal("old session survived")
	}
	home := hiddenPageRequest(s, &viewer, "/", false)
	token := regexp.MustCompile(`data-activity="([^"]+)"`).FindStringSubmatch(home.Body.String())
	if home.Code != 200 || len(token) != 2 {
		t.Fatal("rendered home did not include a feed receipt")
	}
	send := func(csrf, receipt, action string) int {
		data, _ := json.Marshal([]any{map[string]any{"card": receipt, "action": action, "at": time.Now().UnixMilli()}})
		r := httptest.NewRequest("POST", "http://web.test/actions/feed", strings.NewReader(string(data)))
		addAuthenticatedCookie(r, s, viewer.ID)
		r.Header.Set("Content-Type", "application/json")
		r.Header.Set("X-CSRF-Token", csrf)
		w := httptest.NewRecorder()
		s.Handler().ServeHTTP(w, r)
		return w.Code
	}
	if send(old.CSRF, token[1], "open") != 403 || send(viewer.CSRF, token[1]+"a", "open") != 403 {
		t.Fatal("accepted stale or altered activity")
	}
	for _, action := range []string{"exposure", "open"} {
		if code := send(viewer.CSRF, token[1], action); code != 204 {
			t.Fatal("activity", code)
		}
	}
	if res := post(viewer, "/actions/rate/"+film, url.Values{"csrf": {viewer.CSRF}, "rating": {"liked_it"}}); res.Code != 303 {
		t.Fatal("rating", res.Code)
	}
	mu.Lock()
	defer mu.Unlock()
	if len(events) != 3 || events[0].EventType != "recommendation_exposure" || events[1].EventType != "details_open" || events[2].EventType != "liked_it" {
		t.Fatal("missing or misclassified viewer activity", events)
	}
	for i, e := range events {
		if e.MediaID != film || e.EventID == "" || e.SessionID == viewer.ID || e.InstallationID != "web" {
			t.Fatal("bad attribution", i)
		}
		if i < 2 && (e.DeliveryID != "delivery42" || e.OfferID != "offer42" || e.Rank == nil || *e.Rank != 2) {
			t.Fatal("lost delivery context", i)
		}
	}
}
