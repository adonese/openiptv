package main

import (
	"context"
	"slices"
	"strconv"
	"testing"
	"time"
)

func TestMyListShowsOneEntryPerWorkAndRemovingItRemovesEveryCopy(t *testing.T) {
	plus, arabic := blackBirdCopies()
	other := versionMedia("slow-horses", "EN - Slow Horses (2022)", 2022, map[string]string{"tmdb_id": "95480"})
	store := newVersionFixture(t, []Media{plus, arabic, other})
	scope := versionScope(t, store, "owner")
	base := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	request := func(event string, minutes int) FavoriteMutationRequest {
		return FavoriteMutationRequest{EventID: event, InstallationID: "tv", SessionID: "session",
			EventAt: base.Add(time.Duration(minutes) * time.Minute)}
	}
	save := func(id, event string, minutes int) {
		t.Helper()
		if _, err := store.PutAccountFavorite(t.Context(), scope, id, request(event, minutes)); err != nil {
			t.Fatal(err)
		}
	}
	listed := func(limit int) []string {
		t.Helper()
		favorites, err := store.AccountFavorites(t.Context(), scope, limit)
		if err != nil {
			t.Fatal(err)
		}
		ids := make([]string, 0, len(favorites))
		for _, favorite := range favorites {
			if favorite.Media == nil || favorite.Media.ID != favorite.MediaID {
				t.Fatalf("favorite without its media: %+v", favorite)
			}
			if favorite.MediaID == arabic.ID && (favorite.Media.ExactWork == nil || !slices.Contains(favorite.Media.ExactWork.RootIDs, plus.ID)) {
				t.Fatalf("saved work did not identify its other edition: %+v", favorite.Media.ExactWork)
			}
			ids = append(ids, favorite.MediaID)
		}
		return ids
	}
	remove := func(id, event string, minutes int) bool {
		t.Helper()
		response, err := store.DeleteAccountFavorite(t.Context(), scope, id, request(event, minutes))
		if err != nil {
			t.Fatal(err)
		}
		return response.Applied
	}

	save(plus.ID, "save-plus", 0)
	save(other.ID, "save-slow-horses", 1)
	save(arabic.ID, "save-arabic", 2)
	if got, want := listed(100), []string{arabic.ID, other.ID}; !slices.Equal(got, want) {
		t.Fatalf("My list = %q, want the newest Black Bird copy once: %q", got, want)
	}
	if got, want := listed(1), []string{arabic.ID}; !slices.Equal(got, want) {
		t.Fatalf("limited My list = %q, want %q", got, want)
	}

	// Removing the listed copy removes the older one too, so it cannot reappear.
	if !remove(arabic.ID, "remove-black-bird", 3) {
		t.Fatal("removal was not applied")
	}
	if got, want := listed(100), []string{other.ID}; !slices.Equal(got, want) {
		t.Fatalf("My list after removal = %q, want %q", got, want)
	}
	if remove(arabic.ID, "remove-black-bird", 3) {
		t.Fatal("a retried removal applied again")
	}
	var active int
	if err := store.db.QueryRowContext(context.Background(), `SELECT COUNT(*) FROM recommendation_feedback
		WHERE profile_id=? AND feedback_type='FAVORITE' AND active=1 AND subject_id IN (?, ?)`,
		scope.StorageProfileID, plus.ID, arabic.ID).Scan(&active); err != nil || active != 0 {
		t.Fatalf("active Black Bird favorites = %d, %v", active, err)
	}

	// Removing through a copy that My list does not show works the same way.
	save(plus.ID, "save-plus-again", 4)
	save(arabic.ID, "save-arabic-again", 5)
	if !remove(plus.ID, "remove-through-older-copy", 6) {
		t.Fatal("removal through the older copy was not applied")
	}
	if got, want := listed(100), []string{other.ID}; !slices.Equal(got, want) {
		t.Fatalf("My list after removing through the older copy = %q, want %q", got, want)
	}
}

// A saved copy that leaves the provider must not take its work out of My list while
// another saved copy of the same show is still in the catalog. The departed copy may
// still be listed, without media; clients skip it (TV profile-feed.js favorites()).
func TestMyListKeepsAWorkWhenItsNewestSavedCopyLeavesTheCatalog(t *testing.T) {
	plus, arabic := blackBirdCopies()
	other := versionMedia("slow-horses", "EN - Slow Horses (2022)", 2022, map[string]string{"tmdb_id": "95480"})
	store := newVersionFixture(t, []Media{plus, arabic, other})
	scope := versionScope(t, store, "owner")
	base := time.Now().UTC().Add(-time.Hour).Truncate(time.Millisecond)
	for index, id := range []string{plus.ID, other.ID, arabic.ID} {
		if _, err := store.PutAccountFavorite(t.Context(), scope, id, FavoriteMutationRequest{
			EventID: "save-" + strconv.Itoa(index), InstallationID: "firestick", SessionID: "session",
			EventAt: base.Add(time.Duration(index) * time.Minute),
		}); err != nil {
			t.Fatal(err)
		}
	}
	// The provider drops the Arabic copy, the most recently saved one.
	publishVersionFixture(t, store, 1, []Media{plus, other})
	favorites, err := store.AccountFavorites(t.Context(), scope, 100)
	if err != nil {
		t.Fatal(err)
	}
	playable := make([]string, 0, len(favorites))
	for _, favorite := range favorites {
		if favorite.Media == nil {
			if favorite.MediaID != arabic.ID {
				t.Fatalf("My list returned %s without its media", favorite.MediaID)
			}
			continue
		}
		playable = append(playable, favorite.MediaID)
	}
	if want := []string{other.ID, plus.ID}; !slices.Equal(playable, want) {
		t.Fatalf("playable My list = %q, want Slow Horses and the remaining Black Bird copy: %q", playable, want)
	}
}
