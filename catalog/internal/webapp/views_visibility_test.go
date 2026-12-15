package webapp

import (
	"net/url"
	"testing"
)

func TestCompletionsUseVisibleDistinctTitlesAndPreserveTheRequest(t *testing.T) {
	values := url.Values{"q": {"spidr ma"}, "sort": {"rating"}, "type": {"MOVIE"}}
	cards := []Card{{Title: "Unrelated story"}, {Title: "Spider-Man 2", Locked: true}, {Title: "Spider-Man"}, {Title: "SPIDER MAN"}}
	rows := browseSuggestions("search", values.Get("q"), values, cards)
	if len(rows) != 1 || rows[0].Label != "Spider-Man" || rows[0].Href != "/search?q=Spider-Man&sort=rating&type=MOVIE" || values.Get("q") != "spidr ma" {
		t.Fatalf("suggestions %+v, values %v", rows, values)
	}
	if rows := browseSuggestions("search", "spider man", values, cards); len(rows) != 0 {
		t.Fatalf("repeated the current title: %+v", rows)
	}
}

func TestEpisodeFeedCardRequiresVisibleActiveParentAndHasNoFakeFavoriteAction(t *testing.T) {
	episode := &Episode{ID: "episode-1", SeriesID: "series-1", SeriesName: "Series", Name: "Episode"}
	visible := &Media{ID: "series-1", Type: ContentSeries, Name: "Series", Active: true}

	for _, test := range []struct {
		name   string
		parent *Media
	}{
		{name: "missing"},
		{name: "inactive", parent: &Media{ID: "series-1", Type: ContentSeries, Active: false}},
		{name: "hidden", parent: &Media{ID: "series-1", Type: ContentSeries, Active: true, Hidden: true}},
		{name: "locked", parent: &Media{ID: "series-1", Type: ContentSeries, Active: true, Locked: true}},
	} {
		t.Run(test.name, func(t *testing.T) {
			if _, ok := feedCard(FeedItem{Episode: episode, ParentSeries: test.parent}, false, func(Media) string { return "" }, "csrf"); ok {
				t.Fatal("episode with unavailable parent produced a card")
			}
		})
	}

	card, ok := feedCard(FeedItem{Episode: episode, ParentSeries: visible}, false, func(Media) string { return "" }, "csrf")
	if !ok {
		t.Fatal("episode with visible parent did not produce a card")
	}
	if card.FavoriteURL != "" {
		t.Fatalf("unsupported episode favorite action was rendered: %q", card.FavoriteURL)
	}
}
