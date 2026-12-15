package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"
)

const tvBase = "/v1/me/devices/living-room"
const tvRegistration = `{"name":"Living Room","platform":"tizen","capabilities":["play","details","search"]}`
const tvSearch = `{"type":"search","query":"غداً"}`

type tvClient struct {
	t                     *testing.T
	handler               http.Handler
	token, tenant, viewer string
}

func (c tvClient) request(method, path, body, key string, want int) string {
	c.t.Helper()
	r := httptest.NewRequest(method, path, strings.NewReader(body))
	r.Header.Set("Authorization", "Bearer "+c.token)
	r.Header.Set("Content-Type", "application/json")
	if key != "" {
		r.Header.Set("Idempotency-Key", key)
	}
	if c.viewer != "" {
		r.Header.Set(viewerProfileHeader, c.viewer)
	}
	if c.tenant != "" {
		r.Header.Set(managedCatalogProviderHeader, c.tenant)
	}
	w := httptest.NewRecorder()
	c.handler.ServeHTTP(w, r)
	if w.Code != want {
		c.t.Fatalf("%s %s got %d, want %d: %s", method, path, w.Code, want, w.Body.String())
	}
	assertPrivateNoStore(c.t, w)
	return w.Body.String()
}

func TestTVCommandsIsolateManagedProvidersHouseholdsAndKids(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	root := NewService(Config{ManagedAccountURL: "https://account.example", ManagedCatalogURL: "https://catalog.example"}, store)
	root.accountVerifier = catalogVerifierMap{"alice": {Subject: "alice"}, "bob": {Subject: "bob"}}
	kids, err := store.CreateViewerProfile(t.Context(), "alice", "Child", true)
	if err != nil {
		t.Fatal(err)
	}
	m := NewManagedCatalogs(t.Context(), root)
	t.Cleanup(m.Close)
	const otherProvider = "00000000-0000-4000-8000-000000000002"
	m.fetch = func(context.Context, string, string, string) ([]ManagedCatalogProvider, error) {
		var providers []ManagedCatalogProvider
		for _, id := range []string{testManagedRouterProviderID, otherProvider} {
			providers = append(providers, ManagedCatalogProvider{ID: id, Kind: "xtream", Revision: 1, Configuration: ManagedCatalogConfiguration{Endpoint: "https://provider.example", Username: "test", Password: "test"}})
		}
		return providers, nil
	}
	m.newRuntime = func(_ context.Context, cfg Config, _ *Store, sub, id string) (*TenantRuntime, error) {
		db, _, _, _ := newFeedFixture(t)
		if err := db.SetAccountCatalogAccess(t.Context(), sub, true); err != nil {
			t.Fatal(err)
		}
		service := NewService(cfg, db)
		return &TenantRuntime{Service: service, Handler: service.Routes(), cancel: func() {}}, nil
	}
	a := tvClient{t, m.Handler(), "alice", testManagedRouterProviderID, ""}
	a.request("PUT", tvBase, tvRegistration, "", 204)
	if !strings.Contains(a.request("GET", "/v1/me/devices", "", "", 200), "Living Room") {
		t.Fatal("registered TV missing")
	}
	var receipt tvReceipt
	if err := json.Unmarshal([]byte(a.request("POST", tvBase+"/commands", tvSearch, "key-1", 202)), &receipt); err != nil {
		t.Fatal(err)
	}
	kid, other, foreign := a, a, a
	kid.viewer = kids.ID
	other.tenant = otherProvider
	foreign.token = "bob"
	for _, client := range []tvClient{kid, other, foreign} {
		if list := client.request("GET", "/v1/me/devices", "", "", 200); strings.Contains(list, "living-room") {
			t.Fatal(list)
		}
		client.request("POST", tvBase+"/commands", tvSearch, "key-2", 404)
		client.request("GET", tvBase+"/commands", "", "", 404)
		client.request("POST", tvBase+"/commands/"+receipt.ID+"/ack", "", "", 404)
	}
	a.request("POST", tvBase+"/commands", fmt.Sprintf(`{"type":"search","query":"a","viewer_profile_id":%q}`, kids.ID), "bad-assertion", 404)
	// Colliding installation IDs cannot move or cancel another viewer's mailbox.
	for _, client := range []tvClient{kid, other, foreign} {
		client.request("PUT", tvBase, tvRegistration, "", 204)
		client.request("GET", tvBase+"/commands", "", "", 204)
		client.request("POST", tvBase+"/commands", tvSearch, "key-1", 202)
	}
	if delivery := a.request("GET", tvBase+"/commands", "", "", 200); !strings.Contains(delivery, receipt.ID) {
		t.Fatal(delivery)
	}
	// Returning after a profile switch invalidates the prior activation's requests.
	next := strings.Replace(tvRegistration, "{", `{"session_id":"next",`, 1)
	a.request("PUT", tvBase, next, "", 204)
	a.request("GET", tvBase+"/commands", "", "", 204)
	a.request("POST", tvBase+"/commands/"+receipt.ID+"/ack", "", "", 404)
	kid.request("GET", tvBase+"/commands", "", "", 200)
}

func TestTVCommandDeliveryExpiryAndLimits(t *testing.T) {
	store, movie, series, episodes := newFeedFixture(t)
	s := NewService(Config{}, store)
	setAccountVerifierForTest(t, s, catalogVerifierMap{"tv": {Subject: "house"}})
	c := tvClient{t, s.Routes(), "tv", "", ""}
	path := tvBase + "/commands"
	c.request("PUT", tvBase, tvRegistration, "", 204)
	play := fmt.Sprintf(`{"type":"play","media_id":%q,"position_ms":12000}`, episodes[0].ID)
	first := c.request("POST", path, play, "once", 202)
	if second := c.request("POST", path, play, "once", 200); second != first {
		t.Fatalf("replay %s vs %s", second, first)
	}
	c.request("POST", path, tvSearch, "once", 409)
	body := c.request("GET", path, "", "", 200)
	var got tvDelivery
	if err := json.Unmarshal([]byte(body), &got); err != nil || got.MediaID != episodes[0].ID || got.Parent != series.ID || got.PositionMS == nil || *got.PositionMS != 12000 || got.Viewer != "default" || got.ID == "" || strings.Contains(body, "://") {
		t.Fatalf("delivery %s: %v", body, err)
	}
	if ttl := time.Until(got.ExpiresAt); ttl < 55*time.Second || ttl > tvCommandTTL {
		t.Fatalf("TTL %s", ttl)
	}
	if c.request("GET", path, "", "", 200) != body {
		t.Fatal("unacknowledged command changed")
	}
	for range 2 {
		c.request("POST", path+"/"+got.ID+"/ack", "", "", 204)
	}
	c.request("GET", path, "", "", 204)
	c.request("POST", path, fmt.Sprintf(`{"type":"details","media_id":%q}`, movie.ID), "details", 202)
	if _, err := store.db.Exec("UPDATE tv_commands SET expires_at=?", time.Now().Add(-time.Millisecond).UnixMilli()); err != nil {
		t.Fatal(err)
	}
	start := time.Now()
	c.request("GET", path+"?wait=1", "", "", 204)
	if time.Since(start) < time.Second || time.Since(start) > 3*time.Second {
		t.Fatal("poll timeout", time.Since(start))
	}
	for _, wait := range []string{"26", "-1", "1&wait=2", "bad"} {
		c.request("GET", path+"?wait="+wait, "", "", 400)
	}
	for _, invalid := range []string{`{"type":"play","media_id":"https://private.invalid"}`, `{"type":"search","query":"a","password":"b"}`, `{"type":"search","media_id":"1:live:1","query":"a"}`, `{"type":"play","media_id":"1:live:1","position_ms":20}`} {
		c.request("POST", path, invalid, "new", 400)
	}
	c.request("POST", path, tvSearch, "", 400)
	c.request("POST", path, `{"query":"`+strings.Repeat("a", 2200)+`"}`, "large", 413)
	c.request("POST", path, `{"type":"play","media_id":"1:movie:unknown"}`, "missing", 404)
	moviePlay := fmt.Sprintf(`{"type":"play","media_id":%q}`, movie.ID)
	beforeLock := c.request("POST", path, moviePlay, "before-lock", 202)
	if _, err := store.db.Exec("UPDATE categories SET locked=1 WHERE type=?", ContentMovie); err != nil {
		t.Fatal(err)
	}
	c.request("POST", path, moviePlay, "locked", 404)
	c.request("GET", path, "", "", 204)
	if replay := c.request("POST", path, moviePlay, "before-lock", 200); replay != beforeLock {
		t.Fatal("receipt changed after title became unavailable")
	}
	if _, err := store.db.Exec("UPDATE tv_devices SET last_seen_at=?", time.Now().Add(-tvActiveFor).UnixMilli()); err != nil {
		t.Fatal(err)
	}
	if list := c.request("GET", "/v1/me/devices", "", "", 200); strings.Contains(list, "Living Room") {
		t.Fatal(list)
	}
	c.request("POST", path, tvSearch, "offline", 404)
	c.request("GET", path, "", "", 404)
	old := time.Now().Add(25 * time.Hour)
	for _, prune := range []func(context.Context, time.Time) (int64, error){store.pruneTVCommands, store.pruneTVDevices, store.pruneTVLimits} {
		if n, err := prune(t.Context(), old); err != nil || n == 0 {
			t.Fatalf("retention count %d: %v", n, err)
		}
	}
}

func TestTVCommandConcurrentRetriesAndHouseholdQuota(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	s := NewService(Config{}, store)
	setAccountVerifierForTest(t, s, catalogVerifierMap{"tv": {Subject: "house"}})
	c := tvClient{t, s.Routes(), "tv", "", ""}
	c.request("PUT", tvBase, tvRegistration, "", 204)
	b := tvBinding{"house", "", "default", "living-room"}
	now := time.Now().UTC()
	// Put all submissions in one fixed minute, even on a minute boundary.
	var tasks sync.WaitGroup
	results := make(chan string, 8)
	for range cap(results) {
		tasks.Go(func() {
			receipt, _, err := store.enqueueTVCommand(t.Context(), b, "search", tvSearch, "", "retry", now)
			if err != nil {
				t.Errorf("concurrent send: %v", err)
				return
			}
			results <- receipt.ID
		})
	}
	tasks.Wait()
	close(results)
	var first string
	for id := range results {
		if first != "" && first != id {
			t.Fatal("concurrent sends produced two IDs")
		}
		first = id
	}
	for i := 1; i < 30; i++ {
		if _, _, err := store.enqueueTVCommand(t.Context(), b, "search", tvSearch, "", fmt.Sprint(i), now); err != nil {
			t.Fatal(err)
		}
	}
	if _, _, err := store.enqueueTVCommand(t.Context(), b, "search", tvSearch, "", "limited", now); !errors.Is(err, errTVLimit) {
		t.Fatalf("limit: %v", err)
	}
	if _, status, err := store.enqueueTVCommand(t.Context(), b, "search", tvSearch, "", "retry", now); err != nil || status != 200 {
		t.Fatalf("replay at quota: %d %v", status, err)
	}
	c.request("POST", tvBase+"/commands", tvSearch, "over-quota", 429)
	if _, _, err := store.enqueueTVCommand(t.Context(), b, "search", tvSearch, "", "limited", now.Add(time.Minute)); err != nil {
		t.Fatal(err)
	}
}
