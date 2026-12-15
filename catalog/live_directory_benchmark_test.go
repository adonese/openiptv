package main

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"
)

// Exercise the production directory handlers and JSON encoding over local HTTP.
// The catalog, stream identifiers and addresses are synthetic. No media is opened.
func BenchmarkTVLiveDirectory(b *testing.B) {
	ctx := context.Background()
	dir := b.TempDir()
	store, err := openSQLiteTestStore(filepath.Join(dir, "catalog.db"), filepath.Join(dir, "archive.db"))
	if err != nil {
		b.Fatal(err)
	}
	b.Cleanup(func() { _ = store.Close() })
	cfg := Config{ProviderName: "fixture", UpstreamBaseURL: "https://fixture.invalid", ReadToken: "fixture"}
	provider, err := store.EnsureProvider(ctx, cfg)
	if err != nil {
		b.Fatal(err)
	}
	var cats []Category
	for i, region := range []string{"UK", "US", "FR", "CA", "IT", "DE", "ES", "AR", "NL", "SE", "PL", "PT"} {
		cats = append(cats, Category{Type: ContentLive, RemoteID: region, Name: region + "| SPORTS", SortOrder: i + 1})
	}
	_, err = store.ReplaceCatalog(ctx, provider, 1, cats, func(w *CatalogTx) error {
		for r, cat := range cats {
			for n := range 1536 {
				for c, quality := range []string{"FHD", "HD", "SD"} {
					id := strconv.Itoa((r*1536+n)*3 + c + 1)
					m := Media{ID: "1:live:" + id, RemoteID: id, Type: ContentLive, CategoryRemoteID: cat.RemoteID,
						EPGChannelID: fmt.Sprintf("fixture.%s.%d", cat.RemoteID, n),
						Name:         fmt.Sprintf("%s: Fixture Sport %04d %s", cat.RemoteID, n, quality),
						StreamURL:    "https://fixture.invalid/live/" + id + ".ts", LogoURL: "https://fixture.invalid/logos/" + id + ".png"}
					if err := w.UpsertMedia(ctx, m); err != nil {
						return err
					}
				}
			}
		}
		return nil
	})
	if err != nil {
		b.Fatal(err)
	}
	// Give all 1,536 UK groups two airings, including the 16 in the batch request.
	now := time.Now().UTC()
	guide, err := store.beginGuideImport(ctx, provider.ID, now)
	if err != nil {
		b.Fatal(err)
	}
	var batch []string
	for n := range 1536 {
		for i, title := range []string{"Fixture sports report", "Next fixture bulletin"} {
			start := now.Add(time.Duration(i)*time.Hour - 20*time.Minute)
			if err := guide.add(ctx, guideProgramme{ChannelKey: fmt.Sprintf("fixture.UK.%d", n), StartAt: start, EndAt: start.Add(time.Hour), Title: title}); err != nil {
				b.Fatal(err)
			}
		}
		if n < 16 {
			batch = append(batch, fmt.Sprintf("1:live:%d", n*3+1))
		}
	}
	if _, err = guide.publish(ctx, 1); err != nil {
		b.Fatal(err)
	}
	service := NewService(cfg, store)
	b.Cleanup(service.Close)
	if err := service.RefreshLiveKinds(ctx, "bench"); err != nil {
		b.Fatal(err)
	}
	server := httptest.NewServer(service.Routes())
	b.Cleanup(server.Close)
	for _, sample := range []struct{ name, path string }{
		{"index", "/v1/live/directory?include_locked=false"},
		{"mosaic16", "/v1/live/channels?region=UK&limit=16&include_locked=false"},
		{"nowNext16", "/v1/media/now-next?ids=" + strings.Join(batch, ",")},
		{"guide60", "/v1/live/channels?region=UK&genre=sports&limit=60&include_locked=false"},
	} {
		b.Run(sample.name, func(b *testing.B) {
			var times []float64
			var bytes int64
			for range b.N {
				req, err := http.NewRequest(http.MethodGet, server.URL+sample.path, nil)
				if err != nil {
					b.Fatal(err)
				}
				req.Header.Set("Authorization", "Bearer fixture")
				req.Header.Set("Accept-Encoding", "identity")
				start := time.Now()
				res, err := server.Client().Do(req)
				if err != nil {
					b.Fatal(err)
				}
				bytes, err = io.Copy(io.Discard, res.Body)
				res.Body.Close()
				if res.StatusCode != http.StatusOK || err != nil {
					b.Fatalf("HTTP %d, read error %v", res.StatusCode, err)
				}
				times = append(times, float64(time.Since(start).Microseconds())/1000)
			}
			slices.Sort(times)
			b.ReportMetric(float64(bytes), "body-B")
			b.ReportMetric(times[(len(times)-1)/2], "p50-ms")
			b.ReportMetric(times[(95*len(times)+99)/100-1], "p95-ms")
		})
	}
}
