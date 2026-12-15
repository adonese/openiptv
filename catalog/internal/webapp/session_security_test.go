package webapp

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"reflect"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

type delayedSessionStore struct {
	mu        sync.Mutex
	session   Session
	exists    bool
	deleteErr error
	started   chan struct{}
	release   chan struct{}
	once      sync.Once
}

type unavailableSessionStore struct{ err error }

func (s unavailableSessionStore) Get(context.Context, string) (Session, error) {
	return Session{}, s.err
}
func (unavailableSessionStore) Create(context.Context, Session) error { return nil }
func (unavailableSessionStore) Update(context.Context, Session) error { return nil }
func (unavailableSessionStore) Delete(context.Context, string) error  { return nil }
func (unavailableSessionStore) Close()                                {}

type countingMissSessionStore struct{ gets atomic.Int32 }

func (s *countingMissSessionStore) Get(context.Context, string) (Session, error) {
	s.gets.Add(1)
	return Session{}, ErrSessionNotFound
}
func (*countingMissSessionStore) Create(context.Context, Session) error { return nil }
func (*countingMissSessionStore) Update(context.Context, Session) error { return nil }
func (*countingMissSessionStore) Delete(context.Context, string) error  { return nil }
func (*countingMissSessionStore) Close()                                {}

func (s *delayedSessionStore) Get(_ context.Context, _ string) (Session, error) {
	s.mu.Lock()
	session, exists := s.session, s.exists
	s.mu.Unlock()
	s.once.Do(func() { close(s.started) })
	<-s.release
	if !exists {
		return Session{}, ErrSessionNotFound
	}
	return session, nil
}

func (s *delayedSessionStore) Create(_ context.Context, session Session) error {
	s.mu.Lock()
	s.session, s.exists = session, true
	s.mu.Unlock()
	return nil
}

func (s *delayedSessionStore) Update(_ context.Context, session Session) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if !s.exists {
		return ErrSessionNotFound
	}
	s.session = session
	return nil
}

func (s *delayedSessionStore) Delete(_ context.Context, _ string) error {
	s.mu.Lock()
	if s.deleteErr != nil {
		err := s.deleteErr
		s.mu.Unlock()
		return err
	}
	s.exists = false
	s.mu.Unlock()
	return nil
}

func (s *delayedSessionStore) Close() {}

func TestSafeReturnToRejectsExternalAndAmbiguousDestinations(t *testing.T) {
	tests := []struct {
		name string
		url  string
		want bool
	}{
		{name: "root", url: "/", want: true},
		{name: "path and query", url: "/search?q=live+news", want: true},
		{name: "fragment", url: "/media/one#episodes", want: true},
		{name: "empty", url: "", want: false},
		{name: "absolute https", url: "https://evil.example/steal", want: false},
		{name: "scheme relative", url: "//evil.example/steal", want: false},
		{name: "backslash authority", url: `/\\evil.example/steal`, want: false},
		{name: "single backslash", url: `/evil\\steal`, want: false},
		{name: "carriage return", url: "/safe\rLocation: https://evil.example", want: false},
		{name: "line feed", url: "/safe\nLocation: https://evil.example", want: false},
		{name: "nul", url: "/safe\x00tail", want: false},
		{name: "plain relative", url: "settings", want: false},
	}
	for _, test := range tests {
		test := test
		t.Run(test.name, func(t *testing.T) {
			if got := safeReturnTo(test.url); got != test.want {
				t.Fatalf("safeReturnTo(%q) = %t, want %t", test.url, got, test.want)
			}
		})
	}
}

func TestForgedSessionCookiesAreRejectedBeforeStoreLookup(t *testing.T) {
	server := newDemoTestServer(t)
	server.config.Demo = false
	server.config.CatalogPreview = false
	store := new(countingMissSessionStore)
	server.sessions = store
	fakeSignature := strings.Repeat("A", 43)
	for index := 0; index < 1_024; index++ {
		id, err := randomToken(32)
		if err != nil {
			t.Fatal(err)
		}
		request := httptest.NewRequest(http.MethodGet, "http://web.test/", nil)
		request.AddCookie(&http.Cookie{Name: sessionCookieName, Value: id + "." + fakeSignature})
		if session, err := server.readSession(request); err != nil || session != nil {
			t.Fatalf("forged cookie %d resolved to session=%#v err=%v", index, session, err)
		}
	}
	if got := store.gets.Load(); got != 0 {
		t.Fatalf("forged cookies reached the session store %d time(s)", got)
	}
	id, err := randomToken(32)
	if err != nil {
		t.Fatal(err)
	}
	request := httptest.NewRequest(http.MethodGet, "http://web.test/", nil)
	addAuthenticatedCookie(request, server, id)
	if session, err := server.readSession(request); err != nil || session != nil {
		t.Fatalf("signed missing cookie resolved to session=%#v err=%v", session, err)
	}
	if got := store.gets.Load(); got != 1 {
		t.Fatalf("validly signed cookie reached the session store %d time(s), want 1", got)
	}
}

func TestSessionCookieSignatureRoundTripAndTamperRejection(t *testing.T) {
	key := bytes.Repeat([]byte{0x51}, 32)
	id, err := randomToken(32)
	if err != nil {
		t.Fatal(err)
	}
	value := signedSessionCookieValue(id, key)
	request := httptest.NewRequest(http.MethodGet, "http://web.test/", nil)
	request.AddCookie(&http.Cookie{Name: sessionCookieName, Value: value})
	if got, err := cookieSessionID(request, key); err != nil || got != id {
		t.Fatalf("cookieSessionID() = %q, %v", got, err)
	}
	tampered := []byte(value)
	if tampered[len(tampered)-1] == 'A' {
		tampered[len(tampered)-1] = 'B'
	} else {
		tampered[len(tampered)-1] = 'A'
	}
	request = httptest.NewRequest(http.MethodGet, "http://web.test/", nil)
	request.AddCookie(&http.Cookie{Name: sessionCookieName, Value: string(tampered)})
	if _, err := cookieSessionID(request, key); !errors.Is(err, ErrSessionNotFound) {
		t.Fatalf("tampered cookie error = %v, want ErrSessionNotFound", err)
	}
}

func TestMissingSessionClearsAccountCachesAndEpochs(t *testing.T) {
	server := newDemoTestServer(t)
	server.config.Demo = false
	server.config.CatalogPreview = false
	id, err := randomToken(32)
	if err != nil {
		t.Fatal(err)
	}
	server.hiddenCache[id] = cachedHidden{items: map[string]bool{"live": true}, expiresAt: time.Now().Add(time.Minute)}
	server.favoriteCache[id] = cachedHidden{items: map[string]bool{"movie": true}, expiresAt: time.Now().Add(time.Minute)}
	server.progressCache[id] = cachedProgress{items: map[string]PlaybackState{"movie": {MediaID: "movie"}}, expiresAt: time.Now().Add(time.Minute)}
	server.hiddenEpoch[id] = 4
	server.favoriteEpoch[id] = 5
	server.progressEpoch[id] = 6
	request := httptest.NewRequest(http.MethodGet, "http://web.test/", nil)
	addAuthenticatedCookie(request, server, id)

	session, err := server.readSession(request)
	if err != nil || session != nil {
		t.Fatalf("readSession() = %#v, %v", session, err)
	}
	assertSessionCachesRetired(t, server, id)
}

func TestUnknownSessionCookiesDoNotCreateAccountTombstones(t *testing.T) {
	server := newDemoTestServer(t)
	server.config.Demo = false
	server.config.CatalogPreview = false
	for index := 0; index < 512; index++ {
		id, err := randomToken(32)
		if err != nil {
			t.Fatal(err)
		}
		request := httptest.NewRequest(http.MethodGet, "http://web.test/", nil)
		addAuthenticatedCookie(request, server, id)
		if session, err := server.readSession(request); err != nil || session != nil {
			t.Fatalf("unknown cookie %d resolved to session=%#v err=%v", index, session, err)
		}
	}
	server.hiddenMu.Lock()
	got := []int{len(server.retiredSessions), len(server.hiddenEpoch), len(server.favoriteEpoch), len(server.progressEpoch), len(server.accountStateExpiry), len(server.activeAccountLoads)}
	server.hiddenMu.Unlock()
	if got[0] != 0 || got[1] != 0 || got[2] != 0 || got[3] != 0 || got[4] != 0 || got[5] != 0 {
		t.Fatalf("unknown cookies grew account state: retired=%d hidden_epochs=%d favorite_epochs=%d progress_epochs=%d expiries=%d active=%d", got[0], got[1], got[2], got[3], got[4], got[5])
	}
}

func TestLogoutClearsAccountCachesAndEpochs(t *testing.T) {
	server := newDemoTestServer(t)
	id := server.demoSession.ID
	server.hiddenCache[id] = cachedHidden{items: map[string]bool{"live": true}, expiresAt: time.Now().Add(time.Minute)}
	server.favoriteCache[id] = cachedHidden{items: map[string]bool{"movie": true}, expiresAt: time.Now().Add(time.Minute)}
	server.progressCache[id] = cachedProgress{items: map[string]PlaybackState{"movie": {MediaID: "movie"}}, expiresAt: time.Now().Add(time.Minute)}
	server.hiddenEpoch[id] = 2
	server.favoriteEpoch[id] = 3
	server.progressEpoch[id] = 4
	form := url.Values{"csrf": {server.demoSession.CSRF}}
	request := httptest.NewRequest(http.MethodPost, "http://web.test/auth/logout", strings.NewReader(form.Encode()))
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusSeeOther {
		t.Fatalf("logout status = %d, body=%s", response.Code, response.Body.String())
	}
	assertSessionCachesRetired(t, server, id)
}

func TestLogoutDoesNotDependOnOIDCRefresh(t *testing.T) {
	var refreshRequests atomic.Int32
	tokenEndpoint := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		refreshRequests.Add(1)
		http.Error(w, "identity provider unavailable", http.StatusServiceUnavailable)
	}))
	t.Cleanup(tokenEndpoint.Close)
	server, session := newHiddenAccountTestServer(t, "http://catalog.invalid")
	server.oidc.config.OIDCTokenURL = tokenEndpoint.URL
	session.RefreshToken = "refresh-token-secret-marker"
	session.TokenExpiresAt = time.Now().Add(-time.Minute)
	if err := server.sessions.Update(t.Context(), session); err != nil {
		t.Fatal(err)
	}
	handle, err := server.tickets.Issue(StreamTicket{
		Subject: session.ID, URL: "https://media.example/live.m3u8", MediaID: "live",
		ExpiresAt: time.Now().Add(time.Hour),
	})
	if err != nil {
		t.Fatal(err)
	}
	server.favoriteCache[session.ID] = cachedHidden{
		items: map[string]bool{"movie": true}, expiresAt: time.Now().Add(time.Minute),
	}
	form := url.Values{"csrf": {session.CSRF}}
	request := httptest.NewRequest(http.MethodPost, "http://web.test/auth/logout", strings.NewReader(form.Encode()))
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	addAuthenticatedCookie(request, server, session.ID)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusSeeOther || response.Header().Get("Location") != "/" {
		t.Fatalf("logout response = %d, Location=%q, body=%s", response.Code, response.Header().Get("Location"), response.Body.String())
	}
	if refreshRequests.Load() != 0 {
		t.Fatalf("logout contacted the OIDC token endpoint %d time(s)", refreshRequests.Load())
	}
	if _, err := server.sessions.Get(t.Context(), session.ID); !errors.Is(err, ErrSessionNotFound) {
		t.Fatalf("logged-out session lookup error = %v", err)
	}
	if _, err := server.tickets.Open(handle, session.ID); err == nil {
		t.Fatal("logout left a stream ticket usable")
	}
	cleared := false
	for _, cookie := range response.Result().Cookies() {
		if cookie.Name == sessionCookieName && cookie.MaxAge < 0 {
			cleared = true
		}
	}
	if !cleared {
		t.Fatal("logout did not clear the session cookie")
	}
	assertSessionCachesRetired(t, server, session.ID)
}

func TestBoostedMutationRedirectsWhenSessionIsMissing(t *testing.T) {
	server := newDemoTestServer(t)
	server.config.Demo = false
	server.config.CatalogPreview = false
	id, err := randomToken(32)
	if err != nil {
		t.Fatal(err)
	}
	form := url.Values{"csrf": {"expired"}, "action": {"add"}, "return_to": {"/favorites"}}
	request := httptest.NewRequest(http.MethodPost, "http://web.test/actions/favorite/movie", strings.NewReader(form.Encode()))
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	request.Header.Set("HX-Request", "true")
	addAuthenticatedCookie(request, server, id)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusUnauthorized || response.Header().Get("HX-Redirect") != "/auth/login?return_to=%2Ffavorites" {
		t.Fatalf("missing-session response = %d, HX-Redirect=%q, body=%s", response.Code, response.Header().Get("HX-Redirect"), response.Body.String())
	}
}

func TestBoostedMutationRetargetsStaleCSRFError(t *testing.T) {
	server := newDemoTestServer(t)
	form := url.Values{"csrf": {"stale-token"}, "action": {"add"}}
	request := httptest.NewRequest(http.MethodPost, "http://web.test/actions/favorite/demo:movie:after-rain", strings.NewReader(form.Encode()))
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	request.Header.Set("HX-Request", "true")
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusForbidden || response.Header().Get("HX-Retarget") != "#flash" ||
		response.Header().Get("HX-Reswap") != "innerHTML" ||
		!strings.Contains(response.Body.String(), "form expired") {
		t.Fatalf("stale-CSRF response = %d, target=%q, swap=%q, body=%s", response.Code,
			response.Header().Get("HX-Retarget"), response.Header().Get("HX-Reswap"), response.Body.String())
	}
}

func TestBoostedMutationDistinguishesSessionStoreFailure(t *testing.T) {
	server := newDemoTestServer(t)
	server.config.Demo = false
	server.config.CatalogPreview = false
	server.sessions = unavailableSessionStore{err: errors.New("database unavailable")}
	id, err := randomToken(32)
	if err != nil {
		t.Fatal(err)
	}
	request := httptest.NewRequest(http.MethodPost, "http://web.test/actions/favorite/movie", strings.NewReader("csrf=anything&action=add"))
	request.Header.Set("Content-Type", "application/x-www-form-urlencoded")
	request.Header.Set("HX-Request", "true")
	addAuthenticatedCookie(request, server, id)
	response := httptest.NewRecorder()
	server.Handler().ServeHTTP(response, request)
	if response.Code != http.StatusServiceUnavailable || response.Header().Get("HX-Redirect") != "" ||
		response.Header().Get("HX-Retarget") != "#flash" || response.Header().Get("HX-Reswap") != "innerHTML" ||
		!strings.HasPrefix(response.Header().Get("Content-Type"), "text/html") ||
		!strings.Contains(response.Body.String(), "Session service") {
		t.Fatalf("store-failure response = %d, type=%q, redirect=%q, body=%s", response.Code,
			response.Header().Get("Content-Type"), response.Header().Get("HX-Redirect"), response.Body.String())
	}
}

func TestCachedSessionDeleteWinsConcurrentDatabaseLoad(t *testing.T) {
	session := Session{ID: "concurrent-session", ExpiresAt: time.Now().Add(time.Hour)}
	delegate := &delayedSessionStore{
		session: session,
		exists:  true,
		started: make(chan struct{}),
		release: make(chan struct{}),
	}
	store := NewCachedSessionStore(delegate, 16, 30*time.Second)
	getDone := make(chan error, 1)
	go func() {
		_, err := store.Get(context.Background(), session.ID)
		getDone <- err
	}()
	select {
	case <-delegate.started:
	case <-time.After(time.Second):
		t.Fatal("database session read did not start")
	}
	deleteDone := make(chan error, 1)
	go func() { deleteDone <- store.Delete(context.Background(), session.ID) }()
	close(delegate.release)
	select {
	case err := <-getDone:
		if err != nil {
			t.Fatalf("concurrent Get() error = %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("concurrent Get() did not finish")
	}
	select {
	case err := <-deleteDone:
		if err != nil {
			t.Fatalf("Delete() error = %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("Delete() did not finish")
	}
	if _, err := store.Get(context.Background(), session.ID); !errors.Is(err, ErrSessionNotFound) {
		t.Fatalf("Get() after concurrent Delete() error = %v, want ErrSessionNotFound", err)
	}
	if err := store.Update(context.Background(), session); !errors.Is(err, ErrSessionNotFound) {
		t.Fatalf("Update() resurrected a retired session: %v", err)
	}
}

func TestCachedSessionFailedDeleteRemainsRetriable(t *testing.T) {
	session := Session{ID: "retriable-session", ExpiresAt: time.Now().Add(time.Hour)}
	deleteErr := errors.New("injected database delete failure")
	delegate := &delayedSessionStore{
		session:   session,
		exists:    true,
		deleteErr: deleteErr,
		started:   make(chan struct{}),
		release:   make(chan struct{}),
	}
	close(delegate.release)
	store := NewCachedSessionStore(delegate, 16, 30*time.Second)
	if _, err := store.Get(context.Background(), session.ID); err != nil {
		t.Fatalf("prime Get() error = %v", err)
	}
	if err := store.Delete(context.Background(), session.ID); !errors.Is(err, deleteErr) {
		t.Fatalf("Delete() error = %v, want injected failure", err)
	}
	if got, err := store.Get(context.Background(), session.ID); err != nil || got.ID != session.ID {
		t.Fatalf("failed Delete() made session non-retriable: got=%#v err=%v", got, err)
	}
	store.mu.Lock()
	_, retired := store.retired[session.ID]
	store.mu.Unlock()
	if retired {
		t.Fatal("failed Delete() installed a retirement tombstone")
	}
}

func assertSessionCachesRetired(t *testing.T, server *Server, id string) {
	t.Helper()
	server.hiddenMu.Lock()
	defer server.hiddenMu.Unlock()
	if _, ok := server.hiddenCache[id]; ok {
		t.Error("hidden cache survived session cleanup")
	}
	if _, ok := server.favoriteCache[id]; ok {
		t.Error("favorite cache survived session cleanup")
	}
	if _, ok := server.progressCache[id]; ok {
		t.Error("progress cache survived session cleanup")
	}
	if server.hiddenEpoch[id] == 0 {
		t.Error("hidden epoch was reset instead of invalidating in-flight work")
	}
	if server.favoriteEpoch[id] == 0 {
		t.Error("favorite epoch was reset instead of invalidating in-flight work")
	}
	if server.progressEpoch[id] == 0 {
		t.Error("progress epoch was reset instead of invalidating in-flight work")
	}
	if expiresAt, ok := server.retiredSessions[id]; !ok || !expiresAt.After(time.Now()) {
		t.Error("session retirement tombstone is missing or expired")
	}
}

func TestExpiredAccountRetirementPrunesEpochs(t *testing.T) {
	server := newDemoTestServer(t)
	id := "expired-retirement"
	server.hiddenMu.Lock()
	server.hiddenEpoch[id] = 9
	server.favoriteEpoch[id] = 10
	server.progressEpoch[id] = 11
	server.retiredSessions[id] = time.Now().Add(-time.Second)
	server.pruneAccountStateLocked(time.Now())
	_, hiddenOK := server.hiddenEpoch[id]
	_, favoriteOK := server.favoriteEpoch[id]
	_, progressOK := server.progressEpoch[id]
	_, retiredOK := server.retiredSessions[id]
	server.hiddenMu.Unlock()
	if hiddenOK || favoriteOK || progressOK || retiredOK {
		t.Fatal("expired retirement state was not pruned")
	}
}

func TestExpiredMutationEpochsArePruned(t *testing.T) {
	server := newDemoTestServer(t)
	id := "abandoned-session"
	server.hiddenMu.Lock()
	server.hiddenEpoch[id] = 9
	server.favoriteEpoch[id] = 10
	server.progressEpoch[id] = 11
	server.accountStateExpiry[id] = time.Now().Add(-time.Second)
	server.pruneAccountStateLocked(time.Now())
	_, hiddenOK := server.hiddenEpoch[id]
	_, favoriteOK := server.favoriteEpoch[id]
	_, progressOK := server.progressEpoch[id]
	_, expiryOK := server.accountStateExpiry[id]
	server.hiddenMu.Unlock()
	if hiddenOK || favoriteOK || progressOK || expiryOK {
		t.Fatal("expired mutation epoch state was not pruned")
	}
}

func TestInactiveAccountRetirementsStayWithinCeiling(t *testing.T) {
	server := newDemoTestServer(t)
	for index := 0; index < maximumAccountStateSessions+32; index++ {
		server.clearSessionCaches(fmt.Sprintf("retired-%d", index))
	}
	server.hiddenMu.Lock()
	retired := len(server.retiredSessions)
	hiddenEpochs := len(server.hiddenEpoch)
	favoriteEpochs := len(server.favoriteEpoch)
	progressEpochs := len(server.progressEpoch)
	server.hiddenMu.Unlock()
	if retired > maximumAccountStateSessions || hiddenEpochs > maximumAccountStateSessions || favoriteEpochs > maximumAccountStateSessions || progressEpochs > maximumAccountStateSessions {
		t.Fatalf("retirement state exceeded ceiling: retired=%d hidden_epochs=%d favorite_epochs=%d progress_epochs=%d ceiling=%d", retired, hiddenEpochs, favoriteEpochs, progressEpochs, maximumAccountStateSessions)
	}
}

func TestInactiveMutationEpochStateStaysWithinCeiling(t *testing.T) {
	server := newDemoTestServer(t)
	now := time.Now()
	protected := Session{ID: "active-projection", ExpiresAt: now.Add(time.Hour)}
	server.hiddenMu.Lock()
	server.activeAccountLoads[protected.ID] = 1
	server.hiddenEpoch[protected.ID] = 1
	server.favoriteEpoch[protected.ID] = 1
	server.progressEpoch[protected.ID] = 1
	server.rememberAccountEpochExpiryLocked(&protected, now)
	for index := 0; index < maximumAccountStateSessions+64; index++ {
		session := Session{
			ID:        fmt.Sprintf("valid-mutation-%d", index),
			ExpiresAt: now.Add(2*time.Hour + time.Duration(index)*time.Second),
		}
		switch index % 3 {
		case 0:
			server.hiddenEpoch[session.ID]++
		case 1:
			server.favoriteEpoch[session.ID]++
		default:
			server.progressEpoch[session.ID]++
		}
		server.rememberAccountEpochExpiryLocked(&session, now)
	}
	tracked := server.trackedAccountStateCountLocked()
	expiries := len(server.accountStateExpiry)
	hiddenEpochs := len(server.hiddenEpoch)
	favoriteEpochs := len(server.favoriteEpoch)
	progressEpochs := len(server.progressEpoch)
	_, protectedExpiry := server.accountStateExpiry[protected.ID]
	server.hiddenMu.Unlock()
	if tracked > maximumAccountStateSessions || expiries > maximumAccountStateSessions ||
		hiddenEpochs > maximumAccountStateSessions || favoriteEpochs > maximumAccountStateSessions ||
		progressEpochs > maximumAccountStateSessions {
		t.Fatalf("mutation state exceeded ceiling: tracked=%d expiries=%d hidden=%d favorite=%d progress=%d ceiling=%d",
			tracked, expiries, hiddenEpochs, favoriteEpochs, progressEpochs, maximumAccountStateSessions)
	}
	if !protectedExpiry {
		t.Fatal("bounded-state eviction removed an active account projection")
	}
}

func TestSessionCodecRoundTripAndPurposeBinding(t *testing.T) {
	key := bytes.Repeat([]byte{0x31}, 32)
	codec, err := newOpaqueCodec(key)
	if err != nil {
		t.Fatalf("newOpaqueCodec() error = %v", err)
	}
	want := Session{
		ID: "session-id", Subject: "account-subject", Name: "Viewer", Email: "viewer@example.test",
		AccessToken: "access-token-secret-marker", RefreshToken: "refresh-token-secret-marker",
		TokenExpiresAt: time.Date(2026, time.September, 3, 13, 0, 0, 0, time.UTC),
		CSRF:           "csrf-secret-marker",
		ExpiresAt:      time.Date(2026, time.September, 3, 20, 0, 0, 0, time.UTC),
	}
	sealed, err := codec.seal(want, "session:"+want.ID)
	if err != nil {
		t.Fatalf("seal() error = %v", err)
	}
	for _, secret := range []string{want.AccessToken, want.RefreshToken, want.CSRF} {
		if strings.Contains(sealed, secret) {
			t.Errorf("sealed envelope contains plaintext secret %q", secret)
		}
	}
	var got Session
	if err := codec.open(sealed, "session:"+want.ID, &got); err != nil {
		t.Fatalf("open() error = %v", err)
	}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("round trip = %+v, want %+v", got, want)
	}

	if err := codec.open(sealed, "session:other", &Session{}); err == nil {
		t.Fatal("open() accepted an envelope under a different purpose")
	}
	otherCodec, err := newOpaqueCodec(bytes.Repeat([]byte{0x32}, 32))
	if err != nil {
		t.Fatalf("newOpaqueCodec(other key) error = %v", err)
	}
	if err := otherCodec.open(sealed, "session:"+want.ID, &Session{}); err == nil {
		t.Fatal("open() accepted an envelope under a different key")
	}

	tampered := []byte(sealed)
	index := len(tampered) / 2
	if tampered[index] == 'A' {
		tampered[index] = 'B'
	} else {
		tampered[index] = 'A'
	}
	if err := codec.open(string(tampered), "session:"+want.ID, &Session{}); err == nil {
		t.Fatal("open() accepted a tampered envelope")
	}
	if err := codec.open("not-base64%%%", "session:"+want.ID, &Session{}); err == nil {
		t.Fatal("open() accepted malformed base64")
	}
}
