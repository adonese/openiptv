package main

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

// providerTestUpstream is an Xtream panel: player_api.php answers account
// info (no action) and per-channel EPG, xmltv.php serves the bulk guide.
type providerTestUpstream struct {
	server      *httptest.Server
	mu          sync.Mutex
	account     map[string]any
	guide       string
	guideStatus int
	listings    []map[string]any
	accountHits atomic.Int64
	guideHits   atomic.Int64
	epgHits     atomic.Int64
	otherHits   atomic.Int64
}

func newProviderTestUpstream(t *testing.T) *providerTestUpstream {
	t.Helper()
	upstream := &providerTestUpstream{guideStatus: http.StatusOK, account: providerAccountPayload("Active", 1, 0)}
	upstream.server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		upstream.mu.Lock()
		account, guide, guideStatus, listings := upstream.account, upstream.guide, upstream.guideStatus, upstream.listings
		upstream.mu.Unlock()
		switch {
		case r.URL.Path == "/xmltv.php":
			upstream.guideHits.Add(1)
			if guideStatus != http.StatusOK {
				http.Error(w, "unavailable", guideStatus)
				return
			}
			w.Header().Set("Content-Type", "application/xml")
			_, _ = w.Write([]byte(guide))
		case r.URL.Path == "/player_api.php" && r.URL.Query().Get("action") == "":
			upstream.accountHits.Add(1)
			writeJSON(w, http.StatusOK, account)
		case r.URL.Path == "/player_api.php" && strings.Contains(r.URL.Query().Get("action"), "epg") ||
			r.URL.Query().Get("action") == "get_simple_data_table":
			upstream.epgHits.Add(1)
			writeJSON(w, http.StatusOK, map[string]any{"epg_listings": listings})
		default:
			upstream.otherHits.Add(1)
			writeJSON(w, http.StatusOK, []any{})
		}
	}))
	t.Cleanup(upstream.server.Close)
	return upstream
}

func (u *providerTestUpstream) setAccount(account map[string]any) {
	u.mu.Lock()
	defer u.mu.Unlock()
	u.account = account
}

func (u *providerTestUpstream) setGuide(status int, guide string) {
	u.mu.Lock()
	defer u.mu.Unlock()
	u.guideStatus, u.guide = status, guide
}

func providerAccountPayload(status string, maxConnections, active int) map[string]any {
	return map[string]any{
		"user_info": map[string]any{
			"username": "provider-user", "password": "provider-secret", "message": "Welcome",
			"auth": 1, "status": status, "exp_date": "1813592054", "is_trial": "0",
			"active_cons": strconv.Itoa(active), "max_connections": strconv.Itoa(maxConnections),
			"allowed_output_formats": []any{"m3u8", "ts", "rtmp"},
		},
		"server_info": map[string]any{
			"url": "provider.example", "port": "80", "timezone": "Europe/Amsterdam",
			"timestamp_now": 1793883536, "time_now": "2026-11-05 13:58:56",
		},
	}
}

type providerGuideFixture struct {
	service  *Service
	upstream *providerTestUpstream
	plain    Media // has a guide, no catch-up
	catchup  Media // has a guide and a 3-day archive
	noGuide  Media // provider gave no guide id
}

func newProviderGuideFixture(t *testing.T) providerGuideFixture {
	t.Helper()
	upstream := newProviderTestUpstream(t)
	store, err := openSQLiteTestStore(t.TempDir()+"/catalog.db", "")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = store.Close() })
	cfg := Config{
		ProviderName: "guide-test", UpstreamBaseURL: upstream.server.URL, ReadToken: "read-token",
		UpstreamUsername: "provider-user", UpstreamPassword: "provider-secret",
	}
	provider, err := store.EnsureProvider(t.Context(), cfg)
	if err != nil {
		t.Fatal(err)
	}
	categories := []Category{{RemoteID: "sport", Name: "UK| SPORT", Type: ContentLive, SortOrder: 1}}
	one, two, three := 1, 2, 3
	items := []Media{
		{ID: stableMediaID(provider.ID, ContentLive, "100"), RemoteID: "100", Type: ContentLive, CategoryRemoteID: "sport",
			Name: "UK: NEWS HD", StreamURL: "http://media.invalid/live/100.ts", EPGChannelID: "news.uk", ChannelNumber: &one},
		{ID: stableMediaID(provider.ID, ContentLive, "200"), RemoteID: "200", Type: ContentLive, CategoryRemoteID: "sport",
			Name: "UK: SPORT 1 HD", StreamURL: "http://media.invalid/live/200.ts", EPGChannelID: "sport1.uk",
			ChannelNumber: &two, HasCatchup: true, CatchupDays: 3},
		{ID: stableMediaID(provider.ID, ContentLive, "300"), RemoteID: "300", Type: ContentLive, CategoryRemoteID: "sport",
			Name: "EVENT 1", StreamURL: "http://media.invalid/live/300.ts", ChannelNumber: &three},
	}
	if _, err := store.ReplaceCatalog(t.Context(), provider, 1, categories, func(writer *CatalogTx) error {
		for _, item := range items {
			if err := writer.UpsertMedia(t.Context(), item); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	load := func(id string) Media {
		media, err := store.MediaByID(t.Context(), id)
		if err != nil || media == nil {
			t.Fatalf("load %s = %#v, %v", id, media, err)
		}
		return *media
	}
	service := NewService(cfg, store)
	t.Cleanup(service.Close)
	return providerGuideFixture{
		service: service, upstream: upstream,
		plain: load(items[0].ID), catchup: load(items[1].ID), noGuide: load(items[2].ID),
	}
}

func xmltvStamp(value time.Time) string {
	return value.In(time.FixedZone("CET", 3600)).Format("20060102150405 -0700")
}

func xmltvDocument(programmes ...string) string {
	return `<?xml version="1.0" encoding="UTF-8"?><tv generator-info-name="panel">` +
		`<channel id="news.uk"><display-name>News</display-name></channel>` +
		`<channel id="sport1.uk"><display-name>Sport 1</display-name></channel>` +
		strings.Join(programmes, "") + `</tv>`
}

func xmltvProgramme(channel, title string, start, end time.Time) string {
	return fmt.Sprintf(`<programme start="%s" stop="%s" channel="%s"><title>%s</title><desc>About %s</desc></programme>`,
		xmltvStamp(start), xmltvStamp(end), channel, title, title)
}

func TestParseProviderAccountKeepsOnlyNormalizedFields(t *testing.T) {
	now := time.Date(2026, 11, 5, 13, 0, 0, 0, time.UTC)
	account, err := parseProviderAccount(providerAccountPayload("Active", 1, 1), now)
	if err != nil {
		t.Fatal(err)
	}
	if !account.Authenticated || account.Status != "Active" || account.MaxConnections != 1 || account.ActiveConnections != 1 ||
		account.Timezone != "Europe/Amsterdam" || strings.Join(account.AllowedOutputFormats, ",") != "m3u8,ts,rtmp" ||
		account.ExpiresAt == nil || account.ExpiresAt.Unix() != 1813592054 || account.Trial {
		t.Fatalf("account = %#v", account)
	}
	if !account.Usable(now) || account.ConnectionAvailable() {
		t.Fatalf("usable=%t available=%t", account.Usable(now), account.ConnectionAvailable())
	}
	encoded, _ := json.Marshal(account)
	for _, secret := range []string{"provider-user", "provider-secret", "Welcome"} {
		if strings.Contains(string(encoded), secret) {
			t.Fatalf("normalized account leaks %q: %s", secret, encoded)
		}
	}
	unauthorized, err := parseProviderAccount(map[string]any{"user_info": map[string]any{"auth": 0}}, now)
	if err != nil || unauthorized.Usable(now) || unauthorized.Status != "Unauthorized" {
		t.Fatalf("unauthorized = %#v, %v", unauthorized, err)
	}
	expired := account
	past := now.Add(-time.Hour)
	expired.ExpiresAt = &past
	if expired.Usable(now) {
		t.Fatal("an expired subscription must not be usable")
	}
	if _, err := parseProviderAccount(map[string]any{"error": "x"}, now); err == nil {
		t.Fatal("a response without user_info must be rejected")
	}
}

func TestSyncStopsBeforeListingsWhenSubscriptionIsUnusable(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	fixture.upstream.setAccount(providerAccountPayload("Expired", 1, 0))
	err := fixture.service.Sync(t.Context(), "test")
	var upstreamErr *UpstreamError
	if err == nil || !asUpstreamError(err, &upstreamErr) || upstreamErr.Kind != upstreamFailureSubscription {
		t.Fatalf("sync error = %v", err)
	}
	if hits := fixture.upstream.otherHits.Load(); hits != 0 {
		t.Fatalf("sync fetched %d listings from an unusable subscription", hits)
	}
	stored, err := fixture.service.store.ProviderAccount(t.Context(), defaultProviderID)
	if err != nil || stored == nil || stored.Status != "Expired" {
		t.Fatalf("persisted account = %#v, %v", stored, err)
	}
}

func asUpstreamError(err error, target **UpstreamError) bool {
	for err != nil {
		if value, ok := err.(*UpstreamError); ok {
			*target = value
			return true
		}
		unwrapper, ok := err.(interface{ Unwrap() error })
		if !ok {
			return false
		}
		err = unwrapper.Unwrap()
	}
	return false
}

func TestStreamProbeConnectionGate(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	fixture.upstream.setAccount(providerAccountPayload("Active", 1, 1))
	if fixture.service.streamProbeConnectionFree(t.Context()) {
		t.Fatal("a probe must wait while a viewer holds the only connection")
	}
	// The connection count is re-read once the 30 s copy is old.
	current := fixture.service.providerAccount.Load()
	old := *current
	old.CheckedAt = time.Now().Add(-time.Minute)
	fixture.service.providerAccount.Store(&old)
	fixture.upstream.setAccount(providerAccountPayload("Active", 1, 0))
	if !fixture.service.streamProbeConnectionFree(t.Context()) {
		t.Fatal("a free connection must allow a probe")
	}
	restore := xtreamRetryDelay
	xtreamRetryDelay = func(int) time.Duration { return 0 }
	t.Cleanup(func() { xtreamRetryDelay = restore })
	fixture.upstream.server.Close()
	old = *fixture.service.providerAccount.Load()
	old.CheckedAt = time.Now().Add(-time.Minute)
	fixture.service.providerAccount.Store(&old)
	if fixture.service.streamProbeConnectionFree(t.Context()) {
		t.Fatal("an unknown connection count must defer the probe")
	}
}

func TestProviderAccountAlertsOncePerDay(t *testing.T) {
	service := &Service{incidents: &IncidentReporter{}}
	now := time.Now().UTC()
	soon := now.Add(3 * 24 * time.Hour)
	account := ProviderAccount{Authenticated: true, Status: "Active", ExpiresAt: &soon}
	service.alertProviderAccount(account, now)
	first := service.providerAccountAlerts["subscription_expiring"]
	service.alertProviderAccount(account, now.Add(time.Hour))
	if !service.providerAccountAlerts["subscription_expiring"].Equal(first) {
		t.Fatal("expiry warning repeated within a day")
	}
	service.alertProviderAccount(account, now.Add(25*time.Hour))
	if service.providerAccountAlerts["subscription_expiring"].Equal(first) {
		t.Fatal("expiry warning not repeated the next day")
	}
	later := now.Add(60 * 24 * time.Hour)
	healthy := ProviderAccount{Authenticated: true, Status: "Active", ExpiresAt: &later}
	quiet := &Service{incidents: &IncidentReporter{}}
	quiet.alertProviderAccount(healthy, now)
	if len(quiet.providerAccountAlerts) != 0 {
		t.Fatalf("healthy subscription alerted: %#v", quiet.providerAccountAlerts)
	}
}

func TestDecodeXMLTVNormalizesProgrammes(t *testing.T) {
	amsterdam, _ := time.LoadLocation("Europe/Amsterdam")
	document := `<?xml version="1.0" encoding="UTF-8"?><tv>
<channel id="a"><display-name>A</display-name></channel>
<programme start="20261105200000 +0100" stop="20261105220000 +0100" channel="a"><title>Slavia - Arsenal</title><desc>Live</desc></programme>
<programme start="20261105220000" stop="20261105230000" channel="a"><title>Late &amp; local</title></programme>
<programme start="bad" stop="20261105230000 +0100" channel="a"><title>Broken</title></programme>
<programme start="20261105230000 +0100" stop="20261105220000 +0100" channel="a"><title>Backwards</title></programme>
<programme start="20261105230000 +0100" stop="20261106000000 +0100" channel=""><title>No channel</title></programme>
</tv>`
	var got []guideProgramme
	channels, err := decodeXMLTV(strings.NewReader(document), amsterdam, func(programme guideProgramme) error {
		got = append(got, programme)
		return nil
	})
	if err != nil || channels != 1 || len(got) != 2 {
		t.Fatalf("channels=%d programmes=%#v err=%v", channels, got, err)
	}
	if got[0].Title != "Slavia - Arsenal" || got[0].StartAt != time.Date(2026, 11, 5, 19, 0, 0, 0, time.UTC) ||
		got[0].Description != "Live" || !guideFixtureCandidateTitle(got[0].Title) {
		t.Fatalf("first = %#v", got[0])
	}
	if got[1].Title != "Late & local" || got[1].StartAt != time.Date(2026, 11, 5, 21, 0, 0, 0, time.UTC) {
		t.Fatalf("offset-less time must use the provider zone: %#v", got[1])
	}
	if _, err := decodeXMLTV(strings.NewReader(`<tv><programme start="x"`), nil, func(guideProgramme) error { return nil }); err == nil {
		t.Fatal("a truncated document must fail the import")
	}
}

func TestRefreshGuidePublishesWholeGenerations(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	now := time.Now().UTC().Truncate(time.Minute)
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("news.uk", "Morning News", now.Add(-time.Hour), now.Add(time.Hour)),
		xmltvProgramme("news.uk", "Evening News", now.Add(time.Hour), now.Add(2*time.Hour)),
		xmltvProgramme("sport1.uk", "Slavia - Arsenal", now.Add(-30*time.Minute), now.Add(90*time.Minute)),
	))
	first, err := fixture.service.RefreshGuide(t.Context(), "test")
	if err != nil || first.Generation != 1 || first.Programmes != 3 || first.Channels != 2 || first.SourceBytes == 0 {
		t.Fatalf("first import = %#v, %v", first, err)
	}
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("news.uk", "Only News", now.Add(-time.Hour), now.Add(time.Hour)),
	))
	second, err := fixture.service.RefreshGuide(t.Context(), "test")
	if err != nil || second.Generation != 2 || second.Programmes != 1 {
		t.Fatalf("second import = %#v, %v", second, err)
	}
	var rows int
	if err := fixture.service.store.db.QueryRow(`SELECT COUNT(*) FROM epg_guide_programmes`).Scan(&rows); err != nil || rows != 1 {
		t.Fatalf("rows after replacement = %d, %v", rows, err)
	}
	// A failed or truncated download keeps the published guide.
	fixture.upstream.setGuide(http.StatusOK, `<tv><programme start="2026`)
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err == nil {
		t.Fatal("truncated guide was accepted")
	}
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument())
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err == nil {
		t.Fatal("an empty guide must not replace a published one")
	}
	fixture.upstream.setGuide(http.StatusBadGateway, "")
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err == nil {
		t.Fatal("HTTP failure was accepted")
	}
	status, err := fixture.service.store.GuideStatus(t.Context(), defaultProviderID)
	if err != nil || status == nil || status.Generation != 2 {
		t.Fatalf("published status = %#v, %v", status, err)
	}
	programmes, err := fixture.service.store.GuidePrograms(t.Context(), defaultProviderID, 2, "news.uk")
	if err != nil || len(programmes) != 1 || programmes[0].Title != "Only News" {
		t.Fatalf("published programmes = %#v, %v", programmes, err)
	}
}

func TestProgramsAreServedFromTheGuideWithoutProviderCalls(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	now := time.Now().UTC().Truncate(time.Minute)
	fixture.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("news.uk", "Earlier News", now.Add(-3*time.Hour), now.Add(-time.Hour)),
		xmltvProgramme("news.uk", "Morning News", now.Add(-time.Hour), now.Add(time.Hour)),
		xmltvProgramme("news.uk", "Evening News", now.Add(time.Hour), now.Add(2*time.Hour)),
		xmltvProgramme("sport1.uk", "Yesterday's Match", now.Add(-26*time.Hour), now.Add(-24*time.Hour)),
		xmltvProgramme("sport1.uk", "Slavia - Arsenal", now.Add(-30*time.Minute), now.Add(90*time.Minute)),
	))
	if _, err := fixture.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	recorder, programs := readEPGPrograms(t, fixture.service, fixture.plain.ID, "?source=simple&limit=500")
	if recorder.Header().Get(epgCacheHeader) != "guide" || strings.Join(epgTitles(programs), ",") != "Earlier News,Morning News,Evening News" {
		t.Fatalf("plain channel cache=%q programs=%v", recorder.Header().Get(epgCacheHeader), epgTitles(programs))
	}
	if !programs[1].NowPlaying || programs[0].NowPlaying || programs[0].HasArchive {
		t.Fatalf("plain channel flags = %#v", programs)
	}
	_, short := readEPGPrograms(t, fixture.service, fixture.plain.ID, "?limit=2")
	if strings.Join(epgTitles(short), ",") != "Morning News,Evening News" {
		t.Fatalf("a short limit keeps current and upcoming programmes: %v", epgTitles(short))
	}
	recorder, programs = readEPGPrograms(t, fixture.service, fixture.noGuide.ID, "?source=simple&limit=500")
	if recorder.Header().Get(epgCacheHeader) != "guide" || len(programs) != 0 {
		t.Fatalf("channel without a guide id = %q %v", recorder.Header().Get(epgCacheHeader), epgTitles(programs))
	}
	if hits := fixture.upstream.epgHits.Load(); hits != 0 {
		t.Fatalf("guide-backed reads called the provider %d times", hits)
	}
	// A catch-up channel is answered from the guide at once, with archive
	// flags inferred from its window, while its listing is fetched. The
	// programme on air is archived from its start, so it can start over.
	recorder, programs = readEPGPrograms(t, fixture.service, fixture.catchup.ID, "?source=simple&limit=500")
	if recorder.Header().Get(epgCacheHeader) != "guide" || len(programs) != 2 || !programs[0].HasArchive || !programs[1].HasArchive {
		t.Fatalf("catch-up channel = %q %#v", recorder.Header().Get(epgCacheHeader), programs)
	}
	deadline := time.Now().Add(5 * time.Second)
	for fixture.upstream.epgHits.Load() == 0 && time.Now().Before(deadline) {
		time.Sleep(10 * time.Millisecond)
	}
	if fixture.upstream.epgHits.Load() != 1 {
		t.Fatalf("catch-up listing revalidations = %d", fixture.upstream.epgHits.Load())
	}
}

func TestLastPublishedGuideServesUntilProgrammesEnd(t *testing.T) {
	f := newProviderGuideFixture(t)
	now := time.Now().UTC().Truncate(time.Minute)
	f.upstream.setGuide(http.StatusOK, xmltvDocument(
		xmltvProgramme("news.uk", "News Now", now.Add(-time.Hour), now.Add(time.Hour)),
		xmltvProgramme("news.uk", "News Next", now.Add(time.Hour), now.Add(2*time.Hour)),
		xmltvProgramme("sport1.uk", "Ended Match", now.Add(-97*time.Hour), now.Add(-96*time.Hour)),
	))
	first, err := f.service.RefreshGuide(t.Context(), "test")
	if err != nil {
		t.Fatal(err)
	}
	// Age the actual stored import and reload it as the service does on restart.
	if _, err := f.service.store.db.Exec(`UPDATE epg_guide_state SET fetched_at=?`, now.Add(-48*time.Hour).UnixMilli()); err != nil {
		t.Fatal(err)
	}
	f.service.guideStatus.Store(nil)
	f.upstream.setGuide(http.StatusOK, xmltvDocument())
	if _, err := f.service.RefreshGuide(t.Context(), "test"); err == nil {
		t.Fatal("accepted a directory without programmes")
	}
	if !f.service.guideRefreshDue(t.Context(), now) {
		t.Fatal("a rejected import must remain due for retry")
	}
	r, page := readNowNext(t, f.service, f.plain.ID, f.catchup.ID)
	if r.Code != http.StatusOK || page.GuideGeneration != first.Generation || len(page.Items) != 1 ||
		programTitle(page.Items[0].Now) != "News Now" || programTitle(page.Items[0].Next) != "News Next" {
		t.Fatalf("retained now/next = %d %s", r.Code, r.Body.String())
	}
	r, programs := readEPGPrograms(t, f.service, f.plain.ID, "?limit=2")
	if r.Header().Get(epgCacheHeader) != guideCacheHeaderValue || len(programs) != 2 || !programs[0].NowPlaying {
		t.Fatalf("retained channel listing = %s", r.Body.String())
	}
	r, channels := listMediaIDs(t, f.service, "/v1/media", url.Values{"type": {"live"}, "guide": {"true"}})
	if r.Code != http.StatusOK || len(channels.Items) != 1 || channels.Items[0].ID != f.plain.ID {
		t.Fatalf("retained guide filter = %d %s", r.Code, r.Body.String())
	}
	if r, _ := readNowNext(t, f.service, f.catchup.ID); r.Code != http.StatusServiceUnavailable {
		t.Fatalf("exhausted now/next = %d %s", r.Code, r.Body.String())
	}
	r, _ = readEPGPrograms(t, f.service, f.catchup.ID, "?limit=2")
	if r.Header().Get(epgCacheHeader) != "miss" || f.upstream.epgHits.Load() != 1 {
		t.Fatalf("exhausted schedule did not try the per-channel source: %s", r.Body.String())
	}
	// An empty listing may be cached while the provider is down. A channel
	// with a playable archive must still be able to replay its saved rows.
	if _, err := f.service.store.db.Exec(`UPDATE media SET catchup_days=7 WHERE id=?`, f.catchup.ID); err != nil {
		t.Fatal(err)
	}
	r, programs = readEPGPrograms(t, f.service, f.catchup.ID, "?limit=2")
	if r.Header().Get(epgCacheHeader) != guideCacheHeaderValue || len(programs) != 1 || !programs[0].HasArchive || programs[0].NowPlaying {
		t.Fatalf("retained archive = %s", r.Body.String())
	}
	f.upstream.setGuide(http.StatusOK, xmltvDocument(xmltvProgramme("news.uk", "Updated News", now.Add(-time.Hour), now.Add(time.Hour))))
	if _, err := f.service.RefreshGuide(t.Context(), "test"); err != nil {
		t.Fatal(err)
	}
	r, page = readNowNext(t, f.service, f.plain.ID)
	if r.Code != http.StatusOK || page.GuideGeneration != first.Generation+1 || len(page.Items) != 1 || programTitle(page.Items[0].Now) != "Updated News" {
		t.Fatalf("recovered service = %d %s", r.Code, r.Body.String())
	}
}

func TestBuildCatchupPlaybackUsesProviderTimezone(t *testing.T) {
	amsterdam, _ := time.LoadLocation("Europe/Amsterdam")
	client := &XtreamClient{baseURL: "http://provider.example", username: "user name", password: "p/ss"}
	media := Media{ID: "1:live:200", RemoteID: "200", Type: ContentLive, HasCatchup: true, CatchupDays: 3}
	now := time.Date(2026, 11, 5, 21, 0, 0, 0, time.UTC)
	start := time.Date(2026, 11, 5, 19, 0, 30, 0, time.UTC)
	playback, err := client.buildCatchupPlayback(media, amsterdam, start, start.Add(105*time.Minute+10*time.Second), now)
	if err != nil {
		t.Fatal(err)
	}
	want := "http://provider.example/timeshift/user%20name/p%2Fss/106/2026-11-05:20-00/200.ts"
	if playback.StreamURL != want || playback.DurationMinutes != 106 || playback.Live {
		t.Fatalf("playback = %#v\nwant URL %s", playback, want)
	}
	// Summer time shifts the local stamp by two hours.
	summer := time.Date(2026, 7, 1, 19, 0, 0, 0, time.UTC)
	playback, err = client.buildCatchupPlayback(media, amsterdam, summer, summer.Add(time.Hour), summer.Add(30*time.Minute))
	if err != nil || !strings.Contains(playback.StreamURL, "/60/2026-07-01:21-00/") || !playback.Live {
		t.Fatalf("summer playback = %#v, %v", playback, err)
	}
	for name, test := range map[string]struct {
		media      Media
		start, end time.Time
	}{
		"older than the archive": {media, now.Add(-73 * time.Hour), now.Add(-72 * time.Hour)},
		"in the future":          {media, now.Add(time.Hour), now.Add(2 * time.Hour)},
		"no archive":             {Media{Type: ContentLive, RemoteID: "1"}, now.Add(-time.Hour), now},
		"not live":               {Media{Type: ContentMovie, HasCatchup: true, CatchupDays: 3}, now.Add(-time.Hour), now},
	} {
		if _, err := client.buildCatchupPlayback(test.media, amsterdam, test.start, test.end, now); err != errCatchupWindow {
			t.Errorf("%s: err = %v", name, err)
		}
	}
	if _, err := client.buildCatchupPlayback(media, amsterdam, now.Add(-time.Hour), now.Add(-2*time.Hour), now); err == nil {
		t.Error("a backwards window must be rejected")
	}
	long, err := client.buildCatchupPlayback(media, amsterdam, now.Add(-20*time.Hour), now, now)
	if err != nil || long.DurationMinutes != int(catchupMaximumDuration/time.Minute) {
		t.Errorf("long window = %#v, %v", long, err)
	}
}

func TestCatchupEndpoint(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	request := func(media Media, start, end time.Time) *httptest.ResponseRecorder {
		query := url.Values{"start": {start.Format(time.RFC3339)}, "end": {strconv.FormatInt(end.UnixMilli(), 10)}}
		recorder := httptest.NewRecorder()
		fixture.service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet,
			"/v1/media/"+media.ID+"/catchup?"+query.Encode(), ""))
		return recorder
	}
	now := time.Now().UTC().Truncate(time.Minute)
	fixture.upstream.setAccount(map[string]any{"user_info": map[string]any{"auth": 1, "status": "Active"}})
	if recorder := request(fixture.catchup, now.Add(-2*time.Hour), now.Add(-time.Hour)); recorder.Code != http.StatusServiceUnavailable ||
		!strings.Contains(recorder.Body.String(), "catchup_timezone_unknown") {
		t.Fatalf("unknown timezone = %d %s", recorder.Code, recorder.Body.String())
	}
	fixture.upstream.setAccount(providerAccountPayload("Active", 1, 0))
	fixture.service.providerAccount.Store(nil)
	if _, err := fixture.service.store.db.Exec(`DELETE FROM provider_account_status`); err != nil {
		t.Fatal(err)
	}
	recorder := request(fixture.catchup, now.Add(-2*time.Hour), now.Add(-time.Hour))
	var playback CatchupPlayback
	if recorder.Code != http.StatusOK || json.Unmarshal(recorder.Body.Bytes(), &playback) != nil ||
		!strings.HasPrefix(playback.StreamURL, fixture.upstream.server.URL+"/timeshift/provider-user/provider-secret/60/") ||
		!strings.HasSuffix(playback.StreamURL, "/200.ts") || playback.MediaID != fixture.catchup.ID {
		t.Fatalf("catch-up = %d %s", recorder.Code, recorder.Body.String())
	}
	if recorder.Header().Get("Cache-Control") != "private, no-store" {
		t.Fatalf("catch-up URLs carry credentials and must not be cached: %q", recorder.Header().Get("Cache-Control"))
	}
	if recorder := request(fixture.plain, now.Add(-2*time.Hour), now.Add(-time.Hour)); recorder.Code != http.StatusConflict {
		t.Fatalf("channel without archive = %d %s", recorder.Code, recorder.Body.String())
	}
	if recorder := request(fixture.catchup, now.Add(-5*24*time.Hour), now.Add(-5*24*time.Hour+time.Hour)); recorder.Code != http.StatusConflict {
		t.Fatalf("outside the archive = %d", recorder.Code)
	}
}

func TestStatusReportsSubscriptionGuideAndFeatures(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	if _, err := fixture.service.ProviderAccountStatus(context.Background(), 0); err != nil {
		t.Fatal(err)
	}
	recorder := httptest.NewRecorder()
	fixture.service.Routes().ServeHTTP(recorder, authenticatedRequest(http.MethodGet, "/v1/status", ""))
	var status map[string]any
	if recorder.Code != http.StatusOK || json.Unmarshal(recorder.Body.Bytes(), &status) != nil {
		t.Fatalf("status = %d %s", recorder.Code, recorder.Body.String())
	}
	account, _ := status["provider_account"].(map[string]any)
	if account["timezone"] != "Europe/Amsterdam" || account["max_connections"].(float64) != 1 {
		t.Fatalf("provider_account = %#v", status["provider_account"])
	}
	if features := fmt.Sprint(status["features"]); !strings.Contains(features, "catchup") {
		t.Fatalf("features = %s", features)
	}
	if strings.Contains(recorder.Body.String(), "provider-secret") {
		t.Fatal("status leaks the provider password")
	}
}
