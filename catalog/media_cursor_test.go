package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"slices"
	"sync"
	"testing"
)

func TestMediaCursorRoundTripAndValidation(t *testing.T) {
	binding := mediaCursorOrderingBinding(ListMediaOptions{
		Type: ContentSeries, Query: "Lost", IncludeLocked: true,
	}, MediaSortProviderOrder)
	encoded := encodeMediaCursor(428, 175500, binding)
	if encoded == "175500" {
		t.Fatal("new cursor unexpectedly exposed the legacy numeric offset")
	}
	parsed, err := parseMediaCursor(encoded)
	if err != nil {
		t.Fatal(err)
	}
	if parsed.offset != 175500 || parsed.generation == nil || *parsed.generation != 428 ||
		parsed.orderingBinding != binding || parsed.version != 2 {
		t.Fatalf("parsed cursor = %#v, want generation 428 offset 175500", parsed)
	}
	legacyOpaque, err := parseMediaCursor(testLegacyMediaCursor(428, 17))
	if err != nil || legacyOpaque.offset != 17 || legacyOpaque.generation == nil ||
		*legacyOpaque.generation != 428 || legacyOpaque.version != 1 || legacyOpaque.orderingBinding != "" {
		t.Fatalf("legacy opaque cursor = %#v, %v", legacyOpaque, err)
	}

	legacy, err := parseMediaCursor("73")
	if err != nil {
		t.Fatal(err)
	}
	if legacy.offset != 73 || legacy.generation != nil || legacy.version != 1 {
		t.Fatalf("legacy cursor = %#v, want unbound offset 73", legacy)
	}
	legacyInvalid, err := parseMediaCursor("old-client-garbage")
	if err != nil || legacyInvalid.offset != 0 || legacyInvalid.generation != nil {
		t.Fatalf("invalid legacy cursor = %#v, %v; want first page compatibility", legacyInvalid, err)
	}

	invalid := []string{
		mediaCursorPrefix,
		mediaCursorPrefix + "not_base64!",
		mediaCursorPrefix + "NDI4",
		mediaCursorPrefix + "LTU6MTA",
		mediaCursorPrefix + "NDI4Oi0x",
		mediaCursorPrefix + "NDI4OjIxNDc0ODM2NDg",
		mediaCursorPrefix + base64.RawURLEncoding.EncodeToString([]byte("428:10:not-a-binding")),
		"mc3.future-version",
	}
	for _, cursor := range invalid {
		if _, err := parseMediaCursor(cursor); err == nil {
			t.Errorf("parseMediaCursor(%q) succeeded, want an error", cursor)
		}
	}
}

func testLegacyMediaCursor(generation int64, offset int) string {
	payload := fmt.Sprintf("%d:%d", generation, offset)
	return legacyMediaCursorPrefix + base64.RawURLEncoding.EncodeToString([]byte(payload))
}

func TestMediaListHandlerRejectsStaleBoundCursorAfterCatalogPublish(t *testing.T) {
	store := newMediaSortFixture(t)
	service := NewService(Config{ReadToken: "read-token"}, store)
	first := performMediaRequest(t, service, url.Values{
		"sort":  {"name_asc"},
		"limit": {"1"},
	})
	if first.Code != http.StatusOK {
		t.Fatalf("first response = %d %s", first.Code, first.Body.String())
	}
	var firstPage ListResponse[Media]
	if err := json.NewDecoder(first.Body).Decode(&firstPage); err != nil {
		t.Fatal(err)
	}
	if firstPage.NextCursor == "" {
		t.Fatal("first page did not return a cursor")
	}

	provider, err := store.Provider(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if _, err := store.ReplaceCatalog(context.Background(), *provider, 2, nil, func(writer *CatalogTx) error {
		for _, remoteID := range []string{"new-a", "new-b", "new-c"} {
			if err := writer.UpsertMedia(context.Background(), Media{
				ID:        stableMediaID(provider.ID, ContentLive, remoteID),
				RemoteID:  remoteID,
				Type:      ContentLive,
				Name:      remoteID,
				StreamURL: "http://example.invalid/" + remoteID + ".ts",
			}); err != nil {
				return err
			}
		}
		return nil
	}); err != nil {
		t.Fatal(err)
	}

	stale := performMediaRequest(t, service, url.Values{
		"sort":   {"name_asc"},
		"limit":  {"1"},
		"cursor": {firstPage.NextCursor},
	})
	if stale.Code != http.StatusConflict {
		t.Fatalf("stale cursor response = %d %s", stale.Code, stale.Body.String())
	}
	var body struct {
		Error             string `json:"error"`
		Code              string `json:"code"`
		CatalogGeneration int64  `json:"catalog_generation"`
	}
	if err := json.NewDecoder(stale.Body).Decode(&body); err != nil {
		t.Fatal(err)
	}
	if body.Error != "catalog changed; refresh the first page" || body.Code != "stale_cursor" || body.CatalogGeneration != 2 {
		t.Fatalf("stale response = %#v", body)
	}

	legacy := performMediaRequest(t, service, url.Values{
		"sort":   {"name_asc"},
		"limit":  {"1"},
		"cursor": {"1"},
	})
	if legacy.Code != http.StatusOK {
		t.Fatalf("legacy cursor response after publish = %d %s", legacy.Code, legacy.Body.String())
	}
	var legacyPage ListResponse[Media]
	if err := json.NewDecoder(legacy.Body).Decode(&legacyPage); err != nil {
		t.Fatal(err)
	}
	parsed, err := parseMediaCursor(legacyPage.NextCursor)
	if err != nil {
		t.Fatal(err)
	}
	if parsed.generation == nil || *parsed.generation != 2 {
		t.Fatalf("legacy request emitted cursor %#v, want active generation 2", parsed)
	}
}

func TestMediaListHandlerRejectsMalformedOpaqueCursor(t *testing.T) {
	service := NewService(Config{ReadToken: "read-token"}, newMediaSortFixture(t))
	response := performMediaRequest(t, service, url.Values{"cursor": {mediaCursorPrefix + "bad!"}})
	if response.Code != http.StatusBadRequest || response.Body.String() != "{\"error\":\"invalid media cursor\",\"code\":\"invalid_request\"}\n" {
		t.Fatalf("response = %d %s", response.Code, response.Body.String())
	}
}

func TestListMediaReadTransactionKeepsOneSnapshotAcrossPublish(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	seedAtomicCatalog(t, store, provider)

	generation := int64(1)
	snapshotRead := make(chan struct{})
	releaseRead := make(chan struct{})
	var signalOnce sync.Once
	store.afterMediaGenerationRead = func() {
		signalOnce.Do(func() { close(snapshotRead) })
		<-releaseRead
	}
	type result struct {
		items      []Media
		generation int64
		err        error
	}
	listed := make(chan result, 1)
	go func() {
		items, _, snapshotGeneration, err := store.ListMedia(context.Background(), ListMediaOptions{
			Type:             ContentLive,
			Limit:            10,
			CursorGeneration: &generation,
			IncludeLocked:    true,
		})
		listed <- result{items: items, generation: snapshotGeneration, err: err}
	}()
	<-snapshotRead

	if _, err := store.ReplaceCatalog(context.Background(), provider, 2,
		[]Category{{RemoteID: "news", Name: "News", Type: ContentLive}},
		func(writer *CatalogTx) error {
			return writer.UpsertMedia(context.Background(), liveMedia("new", "New", ""))
		}); err != nil {
		close(releaseRead)
		t.Fatal(err)
	}
	close(releaseRead)
	page := <-listed
	if page.err != nil {
		t.Fatal(page.err)
	}
	if page.generation != 1 {
		t.Fatalf("snapshot generation = %d, want 1", page.generation)
	}
	ids := make([]string, len(page.items))
	for index := range page.items {
		ids[index] = page.items[index].RemoteID
	}
	slices.Sort(ids)
	if !slices.Equal(ids, []string{"keep", "remove"}) {
		t.Fatalf("snapshot page ids = %v, want old generation", ids)
	}

	_, _, _, err := store.ListMedia(context.Background(), ListMediaOptions{
		Type:             ContentLive,
		Limit:            10,
		CursorGeneration: &generation,
		IncludeLocked:    true,
	})
	var stale *StaleMediaCursorError
	if !errors.As(err, &stale) || stale.ActiveGeneration != 2 {
		t.Fatalf("post-publish ListMedia error = %#v, want stale generation 2", err)
	}
}

func TestListCategoriesReadTransactionKeepsOneSnapshotAcrossPublish(t *testing.T) {
	store, provider := newAtomicCatalogFixture(t)
	seedAtomicCatalog(t, store, provider)

	snapshotRead := make(chan struct{})
	releaseRead := make(chan struct{})
	var signalOnce sync.Once
	store.afterCategoryGenerationRead = func() {
		signalOnce.Do(func() { close(snapshotRead) })
		<-releaseRead
	}
	type result struct {
		categories []Category
		generation int64
		err        error
	}
	listed := make(chan result, 1)
	go func() {
		categories, generation, err := store.ListCategories(context.Background(), ContentLive, true, false)
		listed <- result{categories: categories, generation: generation, err: err}
	}()
	<-snapshotRead

	if _, err := store.ReplaceCatalog(context.Background(), provider, 2,
		[]Category{{RemoteID: "sports", Name: "Sports", Type: ContentLive}},
		func(writer *CatalogTx) error {
			return writer.UpsertMedia(context.Background(), liveMedia("new", "New", "sports"))
		}); err != nil {
		close(releaseRead)
		t.Fatal(err)
	}
	close(releaseRead)
	page := <-listed
	if page.err != nil {
		t.Fatal(page.err)
	}
	if page.generation != 1 {
		t.Fatalf("snapshot generation = %d, want 1", page.generation)
	}
	if len(page.categories) != 1 || page.categories[0].RemoteID != "news" {
		t.Fatalf("snapshot categories = %#v, want old news category", page.categories)
	}

	categories, generation, err := store.ListCategories(context.Background(), ContentLive, true, false)
	if err != nil {
		t.Fatal(err)
	}
	if generation != 2 || len(categories) != 1 || categories[0].RemoteID != "sports" {
		t.Fatalf("post-publish categories = %#v generation=%d, want sports at generation 2", categories, generation)
	}
}
