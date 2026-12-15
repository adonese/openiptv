package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

const testManagedProviderID = "01d29dfb-4aec-4c23-821a-b3a18a6b045c"

func testManagedProvider() ManagedCatalogProvider {
	return ManagedCatalogProvider{
		ID: testManagedProviderID, Kind: "xtream", Revision: 1, DisplayName: "My source",
		Configuration: ManagedCatalogConfiguration{Endpoint: "https://provider.example", Username: "viewer", Password: "private-password"},
	}
}

func TestFetchManagedCatalogProvidersBindsVerifiedSubject(t *testing.T) {
	provider := testManagedProvider()
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/accounts/v1/bootstrap" || r.Header.Get("Authorization") != "Bearer current-token" {
			t.Error("bootstrap request did not retain configured base path and current authorization")
		}
		_ = json.NewEncoder(w).Encode(map[string]any{
			"sync_version": 1, "account": map[string]string{"subject": "alice", "email": "ignored@example.test"},
			"providers": []ManagedCatalogProvider{provider},
		})
	}))
	defer server.Close()
	providers, err := FetchManagedCatalogProviders(t.Context(), server.URL+"/accounts/", "current-token", "alice")
	if err != nil || len(providers) != 1 || providers[0].ID != provider.ID || providers[0].Configuration.Password != provider.Configuration.Password {
		t.Fatalf("fetch did not preserve the account's source: count=%d err=%v", len(providers), err)
	}
	if _, err := FetchManagedCatalogProviders(t.Context(), server.URL+"/accounts", "current-token", "bob"); !errors.Is(err, ErrManagedCatalogSourceIdentity) {
		t.Fatalf("cross-account bootstrap accepted: %v", err)
	}
}

func TestFetchManagedCatalogProvidersRejectsRedirectsAndUntrustedResponses(t *testing.T) {
	for _, test := range []struct {
		name   string
		status int
		body   string
		want   error
	}{
		{"unauthorized", http.StatusUnauthorized, `private provider details`, ErrManagedCatalogSourceUnauthorized},
		{"forbidden", http.StatusForbidden, `private provider details`, ErrManagedCatalogSourceUnauthorized},
		{"server failure", http.StatusInternalServerError, `private provider details`, ErrManagedCatalogSourceUnavailable},
		{"invalid json", http.StatusOK, `private provider details`, ErrManagedCatalogSourceInvalid},
		{"unsupported version", http.StatusOK, `{"sync_version":2,"account":{"subject":"alice"}}`, ErrManagedCatalogSourceInvalid},
		{"missing subject", http.StatusOK, `{"sync_version":1,"account":{"sub":"alice"}}`, ErrManagedCatalogSourceIdentity},
		{"unsafe provider id", http.StatusOK, `{"sync_version":1,"account":{"subject":"alice"},"providers":[{"id":"../other","kind":"xtream","revision":1}]}`, ErrManagedCatalogSourceInvalid},
		{"duplicate providers", http.StatusOK, `{"sync_version":1,"account":{"subject":"alice"},"providers":[{"id":"` + testManagedProviderID + `","kind":"xtream","revision":1},{"id":"` + testManagedProviderID + `","kind":"xtream","revision":2}]}`, ErrManagedCatalogSourceInvalid},
		{"oversized", http.StatusOK, strings.Repeat(" ", managedCatalogSourceMaxBytes+1), ErrManagedCatalogSourceInvalid},
	} {
		t.Run(test.name, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
				w.WriteHeader(test.status)
				_, _ = w.Write([]byte(test.body))
			}))
			defer server.Close()
			if _, err := FetchManagedCatalogProviders(t.Context(), server.URL, "current-token", "alice"); !errors.Is(err, test.want) {
				t.Fatalf("error=%v want=%v", err, test.want)
			}
		})
	}
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		t.Error("account authorization was forwarded to a redirect target")
	}))
	defer target.Close()
	redirect := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, target.URL, http.StatusFound)
	}))
	defer redirect.Close()
	if _, err := FetchManagedCatalogProviders(t.Context(), redirect.URL, "current-token", "alice"); !errors.Is(err, ErrManagedCatalogSourceUnavailable) {
		t.Fatalf("redirect error=%v", err)
	}
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	if _, err := FetchManagedCatalogProviders(ctx, redirect.URL, "current-token", "alice"); !errors.Is(err, ErrManagedCatalogSourceUnavailable) {
		t.Fatalf("canceled request error=%v", err)
	}
}

func TestSelectManagedCatalogProviderNeverFallsBackAcrossProviders(t *testing.T) {
	first := testManagedProvider()
	second := first
	second.ID = "b67a5bcd-0e74-46b2-af11-7ec8bbd214d9"
	otherKind := first
	otherKind.ID = "690e47d8-b516-4940-b1a5-ef5aa00804d0"
	otherKind.Kind = "catalog_server"
	selected, err := SelectManagedCatalogProvider([]ManagedCatalogProvider{first, otherKind}, "")
	if err != nil || selected.ID != first.ID {
		t.Fatalf("single Xtream source was not selected: %v", err)
	}
	if _, err := SelectManagedCatalogProvider([]ManagedCatalogProvider{first, second}, ""); !errors.Is(err, ErrManagedCatalogProviderRequired) {
		t.Fatalf("ambiguous account selection error=%v", err)
	}
	selected, err = SelectManagedCatalogProvider([]ManagedCatalogProvider{first, second}, second.ID)
	if err != nil || selected.ID != second.ID {
		t.Fatalf("explicit owned selection failed: %v", err)
	}
	if _, err := SelectManagedCatalogProvider([]ManagedCatalogProvider{first}, second.ID); !errors.Is(err, ErrManagedCatalogProviderNotFound) {
		t.Fatalf("unknown provider fell back: %v", err)
	}
	if _, err := SelectManagedCatalogProvider([]ManagedCatalogProvider{first, otherKind}, otherKind.ID); !errors.Is(err, ErrManagedCatalogProviderUnsupported) {
		t.Fatalf("unsupported explicit provider fell back: %v", err)
	}
	first.Configuration.Password = ""
	if _, err := SelectManagedCatalogProvider([]ManagedCatalogProvider{first}, ""); !errors.Is(err, ErrManagedCatalogProviderInvalid) {
		t.Fatalf("incomplete source configuration accepted: %v", err)
	}
}
