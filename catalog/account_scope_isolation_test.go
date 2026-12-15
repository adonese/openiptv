package main

import (
	"strings"
	"testing"
	"time"
)

func TestAccountStoresRejectMixedProfileOwnership(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	alice, err := store.EnsureAccountScope(t.Context(), "scope-alice")
	if err != nil {
		t.Fatal(err)
	}
	bob, err := store.EnsureAccountScope(t.Context(), "scope-bob")
	if err != nil {
		t.Fatal(err)
	}
	mixed := alice
	mixed.StorageProfileID = bob.StorageProfileID
	now := time.Now().UTC().Add(-time.Minute)
	favorite := FavoriteMutationRequest{EventID: "same-event", InstallationID: "install", SessionID: "session", EventAt: now}
	checks := map[string]func() error{
		"favorites read": func() error { _, err := store.AccountFavorites(t.Context(), mixed, 10); return err },
		"favorite add":   func() error { _, err := store.PutAccountFavorite(t.Context(), mixed, movie.ID, favorite); return err },
		"favorite remove": func() error {
			_, err := store.DeleteAccountFavorite(t.Context(), mixed, movie.ID, favorite)
			return err
		},
		"interactions": func() error {
			_, err := store.AccountRecordInteractionBatch(t.Context(), mixed, InteractionBatchRequest{})
			return err
		},
		"feed":          func() error { _, err := store.AccountFeed(t.Context(), mixed, feedOptions{}); return err },
		"progress read": func() error { _, err := store.AccountPlaybackState(t.Context(), mixed, movie.ID); return err },
		"progress list": func() error { _, err := store.AccountPlaybackStates(t.Context(), mixed, 10); return err },
		"progress add": func() error {
			_, _, err := store.AccountPutProgress(t.Context(), mixed, movie.ID, ProgressMutationRequest{})
			return err
		},
		"progress remove": func() error {
			_, _, err := store.AccountRemoveProgress(t.Context(), mixed, movie.ID, RemoveProgressRequest{})
			return err
		},
		"subtitle read": func() error { _, err := store.AccountSubtitlePreference(t.Context(), mixed, movie.ID); return err },
		"subtitle list": func() error { _, err := store.AccountSubtitlePreferences(t.Context(), mixed, 10); return err },
		"subtitle add": func() error {
			_, _, err := store.PutAccountSubtitlePreference(t.Context(), mixed, movie.ID, SubtitlePreferencePutRequest{})
			return err
		},
		"subtitle remove": func() error {
			_, _, err := store.RemoveAccountSubtitlePreference(t.Context(), mixed, movie.ID, SubtitlePreferenceDeleteRequest{})
			return err
		},
		"hidden read": func() error { _, err := store.AccountHiddenChannel(t.Context(), mixed, movie.ID); return err },
		"hidden list": func() error { _, err := store.AccountHiddenChannels(t.Context(), mixed, 10); return err },
		"hidden add": func() error {
			_, _, err := store.PutAccountHiddenChannel(t.Context(), mixed, movie.ID, HiddenChannelMutationRequest{})
			return err
		},
		"hidden remove": func() error {
			_, _, err := store.RemoveAccountHiddenChannel(t.Context(), mixed, movie.ID, HiddenChannelMutationRequest{})
			return err
		},
		"sync ledger": func() error {
			_, err := store.claimAccountSyncEvent(t.Context(), mixed, "event", "progress", "hash")
			return err
		},
	}
	for name, check := range checks {
		t.Run(name, func(t *testing.T) {
			if err := check(); err == nil || !strings.Contains(err.Error(), "ownership") {
				t.Fatalf("mixed scope was not rejected before data access: %v", err)
			}
		})
	}
}

func TestAccountInteractionBatchDoesNotRetainPreviousAccount(t *testing.T) {
	store, movie, _, _ := newFeedFixture(t)
	request := InteractionBatchRequest{Events: []InteractionEvent{{
		EventID: "same-device-event", InstallationID: "same-install", SessionID: "same-session",
		MediaID: movie.ID, EventType: InteractionFavorite, EventAt: time.Now().UTC().Add(-time.Minute),
	}}}
	for _, subject := range []string{"batch-alice", "batch-bob"} {
		scope, err := store.EnsureAccountScope(t.Context(), subject)
		if err != nil {
			t.Fatal(err)
		}
		result, err := store.AccountRecordInteractionBatch(t.Context(), scope, request)
		if err != nil || len(result.Results) != 1 || !result.Results[0].StateApplied {
			t.Fatalf("account %s result=%+v err=%v", subject, result, err)
		}
		if request.ProfileID != "" || request.Events[0].ProfileID != "" {
			t.Fatal("account interaction contaminated the caller's retry batch")
		}
	}
}

func TestAccountPaginationStoresRejectForeignCursors(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	alice, err := store.EnsureAccountScope(t.Context(), "cursor-alice")
	if err != nil {
		t.Fatal(err)
	}
	bob, err := store.EnsureAccountScope(t.Context(), "cursor-bob")
	if err != nil {
		t.Fatal(err)
	}
	progress := accountProgressCursor{EventID: "event", MediaID: "movie", Scope: accountProgressCursorScope(alice)}
	if _, _, err := store.AccountPlaybackStatesPage(t.Context(), bob, 10, progress); err == nil {
		t.Fatal("progress store accepted another account's pagination cursor")
	}
	hidden := accountHiddenChannelCursor{EventID: "event", MediaID: "live", Scope: accountHiddenChannelCursorScope(alice)}
	if _, _, err := store.AccountHiddenChannelsPage(t.Context(), bob, 10, hidden); err == nil {
		t.Fatal("hidden channels store accepted another account's pagination cursor")
	}
}
