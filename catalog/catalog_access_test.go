package main

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func setAccountVerifierForTest(t *testing.T, service *Service, verifier catalogVerifierMap) {
	t.Helper()
	for _, claims := range verifier {
		if err := service.store.SetAccountCatalogAccess(t.Context(), claims.Subject, true); err != nil {
			t.Fatal(err)
		}
	}
	service.accountVerifier = verifier
}

func TestCatalogEntitlementGuardsEveryUserRouteAndRevocation(t *testing.T) {
	store, movie, series, episodes := newFeedFixture(t)
	service := NewService(Config{ReadToken: "legacy-reader", AdminToken: "administrator"}, store)
	service.accountVerifier = catalogVerifierMap{"owner": {Subject: "owner"}, "outsider": {Subject: "outsider"}}
	if err := store.SetAccountCatalogAccess(t.Context(), "owner", true); err != nil {
		t.Fatal(err)
	}
	handler := service.Routes()
	for _, route := range []struct{ method, path string }{
		{http.MethodGet, "/v1/status"},
		{http.MethodGet, "/v1/catalog"},
		{http.MethodGet, "/v1/categories"},
		{http.MethodGet, "/v1/genres"},
		{http.MethodGet, "/v1/media"},
		{http.MethodGet, "/v1/media/" + movie.ID},
		{http.MethodGet, "/v1/media/" + series.ID + "/episodes"},
		{http.MethodGet, "/v1/media/" + series.ID + "/versions"},
		{http.MethodGet, "/v1/media/" + series.ID + "/episodes/" + episodes[0].ID},
		{http.MethodGet, "/v1/media/" + episodes[0].ID + "/segments"},
		{http.MethodGet, "/v1/media/" + episodes[0].ID + "/tracks"},
		{http.MethodGet, "/v1/football/fixtures"},
		{http.MethodGet, "/v1/me/home"},
		{http.MethodGet, "/v1/me/recommendations"},
		{http.MethodGet, "/v1/me/continue-watching"},
		{http.MethodGet, "/v1/me/favorites"},
		{http.MethodGet, "/v1/me/progress"},
		{http.MethodGet, "/v1/me/subtitle-preferences"},
		{http.MethodGet, "/v1/me/hidden-channels"},
		{http.MethodPut, "/v1/video-observations/" + movie.ID},
		{http.MethodPut, "/v1/me/progress/" + movie.ID},
		{http.MethodPost, "/v1/me/sync"},
		{http.MethodPost, "/v1/me/interactions"},
	} {
		t.Run(route.method+route.path, func(t *testing.T) {
			response := performAccountRequest(handler, route.method, route.path, "", "outsider")
			if response.Code != http.StatusForbidden || !strings.Contains(response.Body.String(), "catalog_access_required") {
				t.Fatalf("unentitled account response=%d %s", response.Code, response.Body.String())
			}
			assertPrivateNoStore(t, response)
		})
	}
	var profiles int
	if err := store.db.QueryRow(`SELECT COUNT(*) FROM account_profiles WHERE subject_id='outsider'`).Scan(&profiles); err != nil || profiles != 0 {
		t.Fatalf("denied account created personal profile count=%d err=%v", profiles, err)
	}
	allowed := performAccountRequest(handler, http.MethodGet, "/v1/media/"+series.ID, "", "owner")
	if allowed.Code != http.StatusOK || !strings.Contains(allowed.Body.String(), series.ID) {
		t.Fatalf("entitled account response=%d %s", allowed.Code, allowed.Body.String())
	}
	assertPrivateNoStore(t, allowed)
	if err := store.SetAccountCatalogAccess(t.Context(), "owner", false); err != nil {
		t.Fatal(err)
	}
	denied := performAccountRequest(handler, http.MethodGet, "/v1/media/"+series.ID, "", "owner")
	if denied.Code != http.StatusForbidden {
		t.Fatalf("revoked account response=%d %s", denied.Code, denied.Body.String())
	}
}

func TestCatalogAccessCannotBeSharedThroughAdministration(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	service := NewService(Config{ReadToken: "reader", AdminToken: "admin"}, store)
	for _, token := range []string{"reader", "admin"} {
		for _, method := range []string{http.MethodPut, http.MethodDelete} {
			response := performAccountRequest(service.Routes(), method, "/admin/catalog-access/another-account", "", token)
			if response.Code != http.StatusNotFound {
				t.Fatalf("catalog-sharing endpoint exposed: %d %s", response.Code, response.Body.String())
			}
		}
	}
}

func TestAccountCatalogStatusOmitsOtherUsersAndOperationalAggregates(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	service := NewService(Config{}, store)
	setAccountVerifierForTest(t, service, catalogVerifierMap{"owner": {Subject: "owner"}})
	response := performAccountRequest(service.Routes(), http.MethodGet, "/v1/status", "", "owner")
	if response.Code != http.StatusOK {
		t.Fatalf("status=%d %s", response.Code, response.Body.String())
	}
	for _, forbidden := range []string{"interaction_counts", "recommendation_engagement", "workflow_counts", "last_sync_run", `"config"`} {
		if strings.Contains(response.Body.String(), forbidden) {
			t.Errorf("status leaks %s: %s", forbidden, response.Body.String())
		}
	}
}

func TestAccountMediaLookupCannotReadAnotherProvider(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	if _, err := store.db.Exec(`INSERT INTO providers(id,name,type,base_url,user_agent,generation,created_at,updated_at) VALUES(2,'Other','XTREAM','','',1,0,0)`); err != nil {
		t.Fatal(err)
	}
	if _, err := store.db.Exec(`UPDATE media SET provider_id=2 WHERE id=?`, movie.ID); err != nil {
		t.Fatal(err)
	}
	ctx := context.WithValue(t.Context(), accountScopeContextKey{}, AccountScope{Subject: "owner", ProfileID: "default", StorageProfileID: "owner-profile"})
	media, err := store.MediaByID(ctx, movie.ID)
	if err != nil || media != nil {
		t.Fatalf("cross-provider media=%+v err=%v", media, err)
	}
	if _, err := store.RecordVideoTrackObservation(ctx, movie.ID, 1920, 1080); !errors.Is(err, ErrVideoObservationMediaNotFound) {
		t.Fatalf("cross-provider observation error=%v", err)
	}
	request := httptest.NewRequest(http.MethodGet, "/v1/media/"+movie.ID, nil).WithContext(ctx)
	response := httptest.NewRecorder()
	NewService(Config{}, store).mediaDetail(response, request)
	if response.Code != http.StatusNotFound {
		t.Fatalf("cross-provider detail=%d %s", response.Code, response.Body.String())
	}
}

func TestCatalogAccessMigrationSeedsOnlyCompletedVerifiedOwner(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	if _, err := store.db.Exec(`DROP TABLE account_catalog_access`); err != nil {
		t.Fatal(err)
	}
	now := time.Now().UTC().UnixMilli()
	if _, err := store.db.Exec(`INSERT INTO account_profiles(subject_id,profile_id,storage_profile_id,created_at,updated_at) VALUES('verified-owner','default','default',?,?)`, now, now); err != nil {
		t.Fatal(err)
	}
	for _, checkpoint := range []struct{ subject, phase string }{
		{"verified-owner", "COMPLETE"}, {"incomplete-owner", "PROFILE_CLAIMED"}, {"unverified-owner", "COMPLETE"},
	} {
		if _, err := store.db.Exec(`INSERT INTO default_owner_migrations(migration_id,owner_subject,phase,source_digest,started_at,updated_at,completed_at) VALUES(?,?,?,'',?,?,?)`, checkpoint.subject, checkpoint.subject, checkpoint.phase, now, now, now); err != nil {
			t.Fatal(err)
		}
	}
	if _, err := store.db.Exec(catalogAccessTestMigration("up")); err != nil {
		t.Fatal(err)
	}
	for _, subject := range []string{"verified-owner", "incomplete-owner", "unverified-owner", "new-account"} {
		granted, err := store.AccountHasCatalogAccess(t.Context(), subject)
		if err != nil || granted != (subject == "verified-owner") {
			t.Fatalf("migration access for %q=%t err=%v", subject, granted, err)
		}
	}
	if err := store.SetAccountCatalogAccess(t.Context(), "verified-owner", false); err != nil {
		t.Fatal(err)
	}
	if _, err := store.EnsureAccountScope(t.Context(), "verified-owner"); err != nil {
		t.Fatal(err)
	}
	if granted, err := store.AccountHasCatalogAccess(t.Context(), "verified-owner"); err != nil || granted {
		t.Fatalf("account lookup restored revoked grant=%t err=%v", granted, err)
	}
}
