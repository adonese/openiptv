package main

import (
	"encoding/json"
	"testing"
)

func TestBilingualProviderDisplayTitles(t *testing.T) {
	for _, tc := range []struct{ name, title string }{
		{"IR - چراغ بندر (2019)", "چراغ بندر"},
		{"IR - Harbor Light (2019) (IR) چراغ بندر", "Harbor Light"},
		{"EN - Harbor Light | چراغ بندر", "Harbor Light"},
		{"IR - چراغ بندر | Harbor Light (2019)", "Harbor Light"},
		{"IR - چراغ بندر|Harbor Light", "Harbor Light"},
		{"EN - Harbor Light|چراغ بندر", "Harbor Light"},
		{"IR - چراغ بندر – Harbor Light", "Harbor Light"},
		{"AR - دبور H", "دبور H"},
		{"AR - باب الدار", "باب الدار"},
		{"TR - Gece - Nuit", "Gece - Nuit"},
		{"AR - باب الدار | DUB", "باب الدار | DUB"},
	} {
		p := ParseProviderTitle(tc.name)
		if p.DisplayTitle != tc.title || p.CanonicalTitle != parseProviderIdentityTitle(tc.name).CanonicalTitle {
			t.Errorf("%q: display %q, canonical %q", tc.name, p.DisplayTitle, p.CanonicalTitle)
		}
	}
}

func TestEnglishDisplayTitleFallback(t *testing.T) {
	for _, tc := range []struct{ factJSON, fallback, want string }{
		{`"Harbor Light"`, "چراغ بندر", "Harbor Light"},
		{`"1917"`, "في الحرب", "1917"},
		{`"چراغ بندر"`, "Harbor Light", "Harbor Light"},
		{`"京都"`, "Kiyoto", "Kiyoto"},
		{`""`, "باب الدار", "باب الدار"},
		{"", "Gece", "Gece"},
	} {
		if got := resolvedDisplayTitle(tc.factJSON, "", tc.fallback); got != tc.want {
			t.Errorf("%s, %q: got %q, want %q", tc.factJSON, tc.fallback, got, tc.want)
		}
	}
}

func TestMatchedWorkTitlesFollowTheCopyThroughLibraryReads(t *testing.T) {
	ctx := t.Context()
	for _, kind := range []string{ContentMovie, ContentSeries} {
		t.Run(kind, func(t *testing.T) {
			f := newSnapshotFixture(t)
			const raw, local, english = "IR - چراغ بندر (2019)", "چراغ بندر", "Harbor Light"
			f.publishMedia(t, []Media{{Type: kind, RemoteID: "one", Name: raw}})
			offer := f.index(t, "one", CatalogOfferingIndexInput{MediaID: stableMediaID(f.provider.ID, kind, "one"),
				ExternalIDs: []ExternalIdentity{{Source: "tmdb", ID: "789"}}, Genres: []string{"Drama"}, Popularity: 0.9})
			f.build(t, "before-title", RecommendationSnapshotRowSpec{Kind: RowDiversePopular, Limit: 10})
			snapshot := mustLoadActiveSnapshot(t, f.store, f.now)
			base := MetadataFact{WorkID: offer.WorkID, Source: "tmdb", SourceRecordID: "789", Confidence: 1, ObservedAt: f.now}
			title, aliases := base, base
			title.Field, title.ValueJSON = MetadataTitle, json.RawMessage(`"Harbor Light"`)
			aliases.Field, aliases.ValueJSON = MetadataAliases, json.RawMessage(`["فانوس","Faro"]`)
			if _, err := f.store.UpsertMetadataFacts(ctx, []MetadataFact{title, aliases}); err != nil {
				t.Fatal(err)
			}
			scope := searchTestScope(t, f.store, "autocomplete")
			for q, want := range map[string]string{"Harb": english, "فان": "فانوس", "Far": "Faro"} {
				response, err := f.store.AccountSearchSuggestions(ctx, scope, q, kind, 4)
				if err != nil || len(response.Suggestions) != 1 || response.Suggestions[0].MediaID != offer.MediaID || response.Suggestions[0].Query != want {
					t.Fatalf("alias prefix %q: %+v, %v", q, response, err)
				}
			}
			for _, q := range []string{"", local, english, "Harb", "harbor LIGHT", "فانوس", "فان", "Fa", "Faro"} {
				page, _, _, err := f.store.ListMedia(ctx, ListMediaOptions{Type: kind, Query: q})
				if err != nil || len(page) != 1 {
					t.Fatalf("query %q: %d items, %v", q, len(page), err)
				}
				m := page[0]
				if m.Presentation.DisplayTitle != english || m.Presentation.CanonicalTitle != local || m.Name != raw || m.ID != offer.MediaID {
					t.Fatalf("query %q: %#v", q, m.Presentation)
				}
				mergeVODListOverlay(&m, VODDetails{Plot: "Test plot."})
				if m.Presentation.DisplayTitle != english {
					t.Fatal("detail overlay reset work title")
				}
			}
			// Reconcile the already-published snapshot after enrichment arrives.
			sections, err := buildMaterializedRecommendationFeed(ctx, f.store.db,
				feedOptions{ProfileID: defaultProfileID, Limit: 10}, nil, snapshot)
			if err != nil {
				t.Fatal(err)
			}
			if len(sections) != 1 || len(sections[0].Items) != 1 {
				t.Fatalf("unexpected snapshot sections: %#v", sections)
			}
			card := sections[0].Items[0]
			if card.OfferID != offer.OfferID || card.MediaID != offer.MediaID ||
				card.Media.Presentation.DisplayTitle != english || card.Media.Name != raw {
				t.Fatalf("incorrect title or playback copy on hydrated snapshot: %#v", card)
			}
			seed, err := loadBrowseSeedTitles(ctx, f.store.db, []string{offer.WorkID}, false)
			if err != nil || seed[offer.WorkID] != english {
				t.Fatalf("seed %v, %v", seed, err)
			}
			if _, err := f.store.db.Exec("UPDATE recommendation_catalog_index_state SET state='REVIEW_REQUIRED' WHERE media_id=?", offer.MediaID); err != nil {
				t.Fatal(err)
			}
			if response, err := f.store.AccountSearchSuggestions(ctx, scope, "Harb", kind, 4); err != nil || len(response.Suggestions) != 0 {
				t.Fatalf("unconfirmed offering produced a suggestion: %+v, %v", response, err)
			}
			m, err := f.store.MediaByID(ctx, offer.MediaID)
			if err != nil || m.Presentation.DisplayTitle != local {
				t.Fatalf("review copy %v, %v", m, err)
			}
		})
	}
}

func TestAlternateTitleSearchRetainsScopeSortAndUniqueOffers(t *testing.T) {
	ctx := t.Context()
	f := newSnapshotFixture(t)
	f.publishMedia(t, []Media{{Type: ContentMovie, RemoteID: "one", Name: "چراغ بندر (2019)"}})
	offer := f.index(t, "one", CatalogOfferingIndexInput{ExternalIDs: []ExternalIdentity{{Source: "tmdb", ID: "789"}}})
	title := MetadataFact{WorkID: offer.WorkID, Source: "tmdb", SourceRecordID: "789", Confidence: 1, ObservedAt: f.now,
		Field: MetadataTitle, ValueJSON: json.RawMessage(`"Harbor Light"`)}
	aliases := title
	aliases.Field, aliases.ValueJSON = MetadataAliases, json.RawMessage(`["Harbor Light","Faro"]`)
	if _, err := f.store.UpsertMetadataFacts(ctx, []MetadataFact{title, aliases}); err != nil {
		t.Fatal(err)
	}
	for _, sort := range []MediaSort{MediaSortProviderOrder, MediaSortNameAsc, MediaSortNameDesc, MediaSortReleaseYear, MediaSortNewest, MediaSortRating} {
		options := ListMediaOptions{Type: ContentMovie, CategoryID: "movies", Sort: sort, Query: "Harbor Light", Limit: 1}
		items, cursor, _, err := f.store.ListMedia(ctx, options)
		if err != nil || len(items) != 1 || items[0].ID != offer.MediaID || cursor != "" {
			t.Errorf("%s: expected one matching offer and no duplicate on the next page, got %d, %q, %v", sort, len(items), cursor, err)
		}
	}
	for _, options := range []ListMediaOptions{
		{Query: "Harbor Light", CategoryID: "other"},
		{Query: "Harb", CategoryID: "other"},
		{Query: "Faro", Type: ContentSeries},
		{Query: "Harbor Light", Guide: &MediaGuideFilter{Generation: 1}},
		{Query: "Far", Genre: "unrelated"},
	} {
		if items, _, _, err := f.store.ListMedia(ctx, options); err != nil || len(items) != 0 {
			t.Errorf("alternate title outside %+v returned %d rows, %v", options, len(items), err)
		}
	}
	scope := searchTestScope(t, f.store, "scope")
	for _, field := range []string{"locked", "hidden"} {
		if _, err := f.store.db.Exec("UPDATE media SET locked=0,hidden=0"); err != nil {
			t.Fatal(err)
		}
		if _, err := f.store.db.Exec("UPDATE media SET "+field+"=1 WHERE id=?", offer.MediaID); err != nil {
			t.Fatal(err)
		}
		if results, err := f.store.AccountSearchSuggestions(ctx, scope, "Harb", ContentMovie, 4); err != nil || len(results.Suggestions) != 0 {
			t.Errorf("unexpected %s translated suggestions: %+v, %v", field, results, err)
		}
	}
}

func TestEnglishWorkTitleKeepsArabicOriginalSynopsis(t *testing.T) {
	for _, tc := range []struct{ name, plot string }{
		{"AR - باب الدار", "دراما عائلية"},
		{"IR - Home | ترجمة طويلة للعنوان", "English synopsis."},
	} {
		m := Media{Type: ContentMovie, Name: tc.name, Plot: "دراما عائلية"}
		populateMediaDerived(&m)
		m.Presentation.DisplayTitle = "The House"
		normalizeFeedCardMedia(&m, feedCardFacts{overview: "English synopsis."})
		if m.Plot != tc.plot {
			t.Errorf("%s: got %q want %q", tc.name, m.Plot, tc.plot)
		}
	}
}

func TestUnenrichedWorkUsesOnlyAnAcceptedVisibleEnglishEdition(t *testing.T) {
	f := newSnapshotFixture(t)
	f.publishMedia(t, []Media{
		{Type: ContentMovie, RemoteID: "local", Name: "TR - Kuzey Köprüsü (2019)"},
		{Type: ContentMovie, RemoteID: "english", Name: "EN - North Bridge (2019)"},
		{Type: ContentMovie, RemoteID: "other", Name: "EN - Another Name (2019)"},
	})
	input := CatalogOfferingIndexInput{ExternalIDs: []ExternalIdentity{{Source: "tmdb", ID: "789"}}}
	local := f.index(t, "local", input)
	english := f.index(t, "english", input)
	if english.WorkID != local.WorkID {
		t.Fatal("fixture must share an accepted work")
	}
	check := func(want string) {
		t.Helper()
		m, err := f.store.MediaByID(t.Context(), local.MediaID)
		if err != nil {
			t.Fatal(err)
		}
		if m.Presentation.DisplayTitle != want || m.ID != local.MediaID || m.Name != "TR - Kuzey Köprüsü (2019)" {
			t.Fatalf("got %q, %v; want %q on the selected copy", m.Presentation.DisplayTitle, err, want)
		}
	}
	check("North Bridge")
	fact := MetadataFact{WorkID: local.WorkID, Source: "tmdb", SourceRecordID: "789", Confidence: 1, ObservedAt: f.now,
		Field: MetadataTitle, ValueJSON: json.RawMessage(`"الشمال"`)}
	if _, err := f.store.UpsertMetadataFacts(t.Context(), []MetadataFact{fact}); err != nil {
		t.Fatal(err)
	}
	check("North Bridge")
	seed, err := loadBrowseSeedTitles(t.Context(), f.store.db, []string{local.WorkID}, false)
	if err != nil || seed[local.WorkID] != "North Bridge" {
		t.Fatalf("unexpected browse seed %v: %v", seed, err)
	}
	change := func(query string, args ...any) {
		t.Helper()
		if _, err := f.store.db.Exec(query, args...); err != nil {
			t.Fatal(err)
		}
	}
	change("UPDATE media SET locked=1 WHERE id=?", english.MediaID)
	check("Kuzey Köprüsü")
	change("UPDATE media SET locked=0 WHERE id=?", english.MediaID)
	change("UPDATE recommendation_catalog_index_state SET state='REVIEW_REQUIRED' WHERE media_id=?", english.MediaID)
	check("Kuzey Köprüsü")
	change("UPDATE recommendation_catalog_index_state SET state='INDEXED' WHERE media_id=?", english.MediaID)
	f.index(t, "other", input)
	check("Kuzey Köprüsü")
}
