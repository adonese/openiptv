package main

import (
	"context"
	"database/sql"
	"fmt"
	"testing"
	"time"
)

// Movie listings can lack genre, cast and director metadata. Use cached details
// so movies remain eligible for both rows even with a series-heavy history.
func TestSnapshotMoviesUseCachedDetailsInEpisodeHeavyHistory(t *testing.T) {
	fixture := newSnapshotFixture(t)
	added := fixture.now.Add(-30 * 24 * time.Hour)
	sitcom := snapshotMovie("series-sitcom", "Office Days", "Comedy", 2015, 8, added)
	sitcom.Type, sitcom.DurationMS = ContentSeries, nil
	otherSitcom := snapshotMovie("series-other-sitcom", "Shop Talk", "Comedy", 2018, 7.8, added)
	otherSitcom.Type, otherSitcom.DurationMS = ContentSeries, nil
	moviesByRemoteID := map[string]VODDetails{
		"movie-seed":    {Genre: "Action, Thriller", Cast: "Lead Actor, Side Actor", Director: "Shared Director"},
		"movie-chase":   {Genre: "Action", Director: "Shared Director"},
		"movie-heist":   {Genre: "Thriller, Action", Cast: "Lead Actor"},
		"movie-western": {Genre: "Western"},
	}
	media := []Media{sitcom, otherSitcom}
	for remoteID := range moviesByRemoteID {
		movie := snapshotMovie(remoteID, "Film "+remoteID, "", 0, 7.5, added)
		movie.Year = nil
		media = append(media, movie)
	}
	fixture.publishMedia(t, media)
	offers := make(map[string]CatalogOfferingRecord)
	for _, item := range media {
		input := CatalogOfferingIndexInput{Popularity: 0.5}
		if item.Type == ContentSeries {
			input.Genres = []string{item.Genre}
		}
		offers[item.RemoteID] = fixture.index(t, item.RemoteID, input)
	}
	insert := func(event InteractionEvent) {
		t.Helper()
		normalized, err := normalizeInteraction(event, defaultProfileID, fixture.now)
		if err != nil {
			t.Fatal(err)
		}
		if err := withSQLTransaction(context.Background(), fixture.store.db, func(tx *sql.Tx) error {
			_, err := insertInteraction(context.Background(), tx, normalized, fixture.now)
			return err
		}); err != nil {
			t.Fatal(err)
		}
	}
	position, duration := int64(1_500_000), int64(1_600_000)
	for episode := range 60 {
		offer := offers["series-sitcom"]
		insert(InteractionEvent{
			EventID: fmt.Sprintf("episode-%02d", episode), InstallationID: "installation-1",
			SessionID: fmt.Sprintf("episode-session-%02d", episode), CanonicalWorkID: offer.WorkID,
			OfferID: offer.OfferID, MediaID: offer.MediaID, EventType: InteractionCompletion,
			EventAt: fixture.now.Add(-time.Duration(episode+1) * time.Hour), PositionMS: &position, DurationMS: &duration,
		})
	}
	seed := offers["movie-seed"]
	moviePosition, movieDuration := int64(6_500_000), int64(7_000_000)
	insert(InteractionEvent{
		EventID: "movie-complete", InstallationID: "installation-1", SessionID: "movie-session",
		CanonicalWorkID: seed.WorkID, OfferID: seed.OfferID, MediaID: seed.MediaID,
		EventType: InteractionCompletion, EventAt: fixture.now.Add(-2 * 24 * time.Hour),
		PositionMS: &moviePosition, DurationMS: &movieDuration,
	})
	rows := []RecommendationSnapshotRowSpec{
		{Kind: RowBecauseYouWatched, Title: "Because You Watched", Limit: 10},
		{Kind: RowYourGenres, Title: "Your Genres", Limit: 10},
	}
	moviesIn := func(snapshot MaterializedRecommendationSnapshot) map[RecommendationRowKind][]MaterializedRecommendationItem {
		result := make(map[RecommendationRowKind][]MaterializedRecommendationItem)
		for _, row := range snapshot.Rows {
			for _, item := range row.Items {
				if item.Discovery != nil && item.Discovery.MediaType == ContentMovie {
					result[row.Kind] = append(result[row.Kind], item)
				}
			}
		}
		return result
	}
	if before := moviesIn(fixture.build(t, "listing-only", rows...)); len(before) != 0 {
		t.Fatalf("listing-only movies were personalized without content features: %#v", before)
	}

	for remoteID, details := range moviesByRemoteID {
		stored, err := fixture.store.MediaByID(t.Context(), offers[remoteID].MediaID)
		if err != nil || stored == nil {
			t.Fatalf("load %s: %v", remoteID, err)
		}
		if _, err := fixture.store.PutVODDetails(t.Context(), *stored, details, fixture.now, time.Hour, 24*time.Hour); err != nil {
			t.Fatal(err)
		}
	}
	// Each row is built alone so that one cannot claim the other's movies.
	for _, row := range rows {
		snapshot := fixture.build(t, "with-details-"+string(row.Kind), row)
		movies := moviesIn(snapshot)[row.Kind]
		seeds := make(map[string]string)
		for _, item := range movies {
			seeds[item.OfferID] = item.ReasonParams["seed_work_id"]
		}
		for _, remoteID := range []string{"movie-chase", "movie-heist"} {
			seedWorkID, found := seeds[offers[remoteID].OfferID]
			if !found || (row.Kind == RowBecauseYouWatched && seedWorkID != seed.WorkID) {
				t.Fatalf("%s: %s is missing or not explained by the action movie: %#v", row.Kind, remoteID, movies)
			}
		}
		if _, found := seeds[offers["movie-western"].OfferID]; found {
			t.Fatalf("%s: an unrelated movie was personalized: %#v", row.Kind, movies)
		}
		related := false
		for _, item := range snapshot.Rows[0].Items {
			related = related || item.OfferID == offers["series-other-sitcom"].OfferID
		}
		if !related {
			t.Fatalf("%s: the related series lost its slot: %#v", row.Kind, snapshot.Rows)
		}
	}
}
