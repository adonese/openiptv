package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"testing"
	"time"
)

func readNowNext(t *testing.T, service *Service, ids ...string) (*httptest.ResponseRecorder, NowNextResponse) {
	t.Helper()
	recorder := httptest.NewRecorder()
	query := url.Values{"ids": {strings.Join(ids, ",")}}
	service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media/now-next?"+query.Encode(), ""))
	var payload NowNextResponse
	if recorder.Code == http.StatusOK {
		if err := json.Unmarshal(recorder.Body.Bytes(), &payload); err != nil {
			t.Fatalf("now-next body %s: %v", recorder.Body.String(), err)
		}
	}
	return recorder, payload
}

func programTitle(program *Program) string {
	if program == nil {
		return "-"
	}
	return program.Title
}

func TestNowNextAnswersManyChannelsFromTheGuide(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	now := time.Now().UTC().Truncate(time.Minute)
	hour := now.Truncate(time.Hour)
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("news.uk", "Earlier News", now.Add(-3*time.Hour), now.Add(-time.Hour)),
		xmltvProgramme("news.uk", "Morning News", now.Add(-time.Hour), now.Add(time.Hour)),
		xmltvProgramme("news.uk", "Evening News", now.Add(time.Hour), now.Add(2*time.Hour)),
		xmltvProgramme("news.uk", "Late News", now.Add(2*time.Hour), now.Add(3*time.Hour)),
		// A placeholder block never names what is on; the match is next.
		xmltvProgramme("sport1.uk", "TimeShift "+hour.Format("15"), hour, hour.Add(time.Hour)),
		xmltvProgramme("sport1.uk", "Slavia - Arsenal", hour.Add(time.Hour), hour.Add(3*time.Hour)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	recorder, payload := readNowNext(t, fixture.service,
		fixture.noGuide.ID, fixture.catchup.ID, "1:live:missing", fixture.plain.ID, fixture.catchup.ID)
	if recorder.Code != http.StatusOK || recorder.Header().Get(epgCacheHeader) != "guide" {
		t.Fatalf("now-next = %d %q %s", recorder.Code, recorder.Header().Get(epgCacheHeader), recorder.Body.String())
	}
	if payload.GuideGeneration != 1 || payload.GeneratedAt.IsZero() {
		t.Fatalf("now-next envelope = %+v", payload)
	}
	var got []string
	for _, item := range payload.Items {
		got = append(got, item.MediaID+"="+programTitle(item.Now)+"/"+programTitle(item.Next))
	}
	// Request order, once each; channels with nothing listed are absent.
	want := []string{fixture.catchup.ID + "=-/Slavia - Arsenal", fixture.plain.ID + "=Morning News/Evening News"}
	if strings.Join(got, ",") != strings.Join(want, ",") {
		t.Fatalf("now-next items = %v, want %v", got, want)
	}
	current := payload.Items[1].Now
	if !current.NowPlaying || current.HasArchive || current.Description != "About Morning News" ||
		current.MediaID != fixture.plain.ID || current.StartAt == nil || !current.StartAt.Equal(now.Add(-time.Hour)) {
		t.Fatalf("current programme = %+v", current)
	}
	if next := payload.Items[0].Next; next.NowPlaying || next.HasArchive || next.EPGChannelID != "sport1.uk" {
		t.Fatalf("next programme = %+v", next)
	}
	if hits := fixture.upstream.epgHits.Load(); hits != 0 {
		t.Fatalf("now-next called the provider %d times", hits)
	}
}

func TestNowNextRejectsUnboundedRequestsAndNeedsAGuide(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	if recorder, _ := readNowNext(t, fixture.service, " , "); recorder.Code != http.StatusBadRequest {
		t.Fatalf("empty ids = %d %s", recorder.Code, recorder.Body.String())
	}
	tooMany := make([]string, 0, maximumNowNextIDs+1)
	for index := range maximumNowNextIDs + 1 {
		tooMany = append(tooMany, "1:live:"+strconv.Itoa(index))
	}
	if recorder, _ := readNowNext(t, fixture.service, tooMany...); recorder.Code != http.StatusBadRequest {
		t.Fatalf("%d ids = %d", len(tooMany), recorder.Code)
	}
	// No guide was imported: clients fall back to per-channel programmes.
	recorder, _ := readNowNext(t, fixture.service, fixture.plain.ID)
	if recorder.Code != http.StatusServiceUnavailable || !strings.Contains(recorder.Body.String(), `"code":"guide_unavailable"`) {
		t.Fatalf("now-next without a guide = %d %s", recorder.Code, recorder.Body.String())
	}
	unauthenticated := httptest.NewRecorder()
	fixture.service.Routes().ServeHTTP(unauthenticated, httptest.NewRequest(http.MethodGet, "/v1/media/now-next?ids="+fixture.plain.ID, nil))
	if unauthenticated.Code != http.StatusUnauthorized {
		t.Fatalf("unauthenticated now-next = %d", unauthenticated.Code)
	}
}

func listMediaIDs(t *testing.T, service *Service, path string, query url.Values) (*httptest.ResponseRecorder, ListResponse[Media]) {
	t.Helper()
	recorder := httptest.NewRecorder()
	service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, path+"?"+query.Encode(), ""))
	var payload ListResponse[Media]
	if recorder.Code == http.StatusOK && path == "/v1/media" {
		if err := json.Unmarshal(recorder.Body.Bytes(), &payload); err != nil {
			t.Fatal(err)
		}
	}
	if recorder.Code == http.StatusOK && path == "/v1/catalog" {
		var snapshot CatalogSnapshotResponse
		if err := json.Unmarshal(recorder.Body.Bytes(), &snapshot); err != nil {
			t.Fatal(err)
		}
		payload = snapshot.Media
	}
	return recorder, payload
}

func mediaNames(items []Media) string {
	names := make([]string, 0, len(items))
	for _, item := range items {
		names = append(names, item.Name)
	}
	return strings.Join(names, ",")
}

func TestLiveListingsCanKeepOnlyChannelsWithAGuide(t *testing.T) {
	// Import each generation synchronously. A scheduled refresh also starts
	// the unrelated live classifier, whose SQLite write can race the next
	// import in this back-to-back pagination test.
	fixture := newProviderGuideFixture(t)
	guide := url.Values{"type": {"live"}, "guide": {"true"}}
	if recorder, _ := listMediaIDs(t, fixture.service, "/v1/media", guide); recorder.Code != http.StatusServiceUnavailable ||
		!strings.Contains(recorder.Body.String(), `"code":"guide_unavailable"`) {
		t.Fatalf("guide filter without a guide = %d %s", recorder.Code, recorder.Body.String())
	}
	now := time.Now().UTC().Truncate(time.Minute)
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		// News lists only programmes that ended before the import.
		xmltvProgramme("news.uk", "Earlier News", now.Add(-3*time.Hour), now.Add(-time.Hour)),
		xmltvProgramme("sport1.uk", "Slavia - Arsenal", now.Add(-30*time.Minute), now.Add(90*time.Minute)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "startup"); err != nil {
		t.Fatal(err)
	}
	for _, path := range []string{"/v1/media", "/v1/catalog"} {
		recorder, page := listMediaIDs(t, fixture.service, path, guide)
		if recorder.Code != http.StatusOK || mediaNames(page.Items) != "UK: SPORT 1 HD" {
			t.Fatalf("%s guide=true = %d %q %s", path, recorder.Code, mediaNames(page.Items), recorder.Body.String())
		}
		withPrefix := url.Values{"type": {"live"}, "guide": {"true"}, "category_prefix": {"UK"}}
		if recorder, page := listMediaIDs(t, fixture.service, path, withPrefix); recorder.Code != http.StatusOK ||
			mediaNames(page.Items) != "UK: SPORT 1 HD" {
			t.Fatalf("%s guide=true&category_prefix=UK = %d %q", path, recorder.Code, mediaNames(page.Items))
		}
		if recorder, page := listMediaIDs(t, fixture.service, path, url.Values{"type": {"live"}}); recorder.Code != http.StatusOK ||
			mediaNames(page.Items) != "UK: NEWS HD,UK: SPORT 1 HD,EVENT 1" {
			t.Fatalf("%s without the filter = %d %q", path, recorder.Code, mediaNames(page.Items))
		}
	}
	for _, query := range []url.Values{
		{"guide": {"true"}}, {"type": {"movie"}, "guide": {"true"}}, {"type": {"live"}, "guide": {"maybe"}},
	} {
		if recorder, _ := listMediaIDs(t, fixture.service, "/v1/media", query); recorder.Code != http.StatusBadRequest {
			t.Fatalf("%s = %d, want 400", query.Encode(), recorder.Code)
		}
	}

	// Pages are bound to the guide generation that chose them.
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("news.uk", "Morning News", now.Add(-time.Hour), now.Add(time.Hour)),
		xmltvProgramme("sport1.uk", "Slavia - Arsenal", now.Add(-30*time.Minute), now.Add(90*time.Minute)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "startup"); err != nil {
		t.Fatal(err)
	}
	first := url.Values{"type": {"live"}, "guide": {"true"}, "limit": {"1"}}
	recorder, page := listMediaIDs(t, fixture.service, "/v1/media", first)
	if recorder.Code != http.StatusOK || mediaNames(page.Items) != "UK: NEWS HD" || page.NextCursor == "" {
		t.Fatalf("first guide page = %d %q cursor=%q", recorder.Code, mediaNames(page.Items), page.NextCursor)
	}
	if _, err := fixture.service.RefreshGuide(t.Context(), "startup"); err != nil {
		t.Fatal(err)
	}
	first.Set("cursor", page.NextCursor)
	if recorder, _ := listMediaIDs(t, fixture.service, "/v1/media", first); recorder.Code != http.StatusConflict ||
		!strings.Contains(recorder.Body.String(), "stale_cursor") {
		t.Fatalf("cursor across guide imports = %d %s", recorder.Code, recorder.Body.String())
	}
}

func TestMediaListLogsServerErrorsAndIgnoresAbandonedRequests(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	previousWriter, previousFlags := log.Writer(), log.Flags()
	t.Cleanup(func() {
		log.SetOutput(previousWriter)
		log.SetFlags(previousFlags)
	})
	var output bytes.Buffer
	log.SetOutput(&output)
	log.SetFlags(0)

	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	recorder := httptest.NewRecorder()
	fixture.service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/media?type=LIVE&q=ne", "").WithContext(ctx))
	if recorder.Code >= http.StatusInternalServerError || strings.Contains(output.String(), "event=http_error") {
		t.Fatalf("abandoned search = %d, log %q", recorder.Code, output.String())
	}

	failed := httptest.NewRecorder()
	failed.Header().Set(requestIDHeader, "request-1")
	writeError(failed, http.StatusInternalServerError, errors.New("boom"))
	if failed.Code != http.StatusInternalServerError ||
		!strings.Contains(output.String(), `event=http_error status=500 request_id=request-1 error="boom"`) {
		t.Fatalf("server error = %d, log %q", failed.Code, output.String())
	}
}

func TestNowNextShortListingsCannotCrowdOutCurrentProgram(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	now := time.Now().UTC().Truncate(time.Minute)
	var listings []string
	for offset := -120; offset <= 10; offset += 5 {
		start := now.Add(time.Duration(offset) * time.Minute)
		listings = append(listings, xmltvProgramme("news.uk", "Bulletin "+strconv.Itoa(offset), start, start.Add(5*time.Minute)))
	}
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(listings...))
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	r, p := readNowNext(t, fixture.service, fixture.plain.ID)
	if r.Code != http.StatusOK || len(p.Items) != 1 || programTitle(p.Items[0].Now) != "Bulletin 0" || programTitle(p.Items[0].Next) != "Bulletin 5" {
		t.Fatalf("now/next: %s", r.Body.String())
	}
}
