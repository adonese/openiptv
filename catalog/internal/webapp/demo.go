package webapp

import "time"

// One movie in the demo library has a second source on its Details page.
const demoRain = "demo:movie:after-rain"
const demoRainHD = "demo:movie:after-rain-hd"

func demoOtherSource(id string) string {
	switch id {
	case demoRain:
		return demoRainHD
	case demoRainHD:
		return demoRain
	}
	return ""
}

func demoHome(now time.Time) HomeResponse {
	items := demoMedia()
	progress := []int64{2_160_000, 914_000, 3_520_000, 488_000}
	continuation := make([]FeedItem, 0, 4)
	for i := 0; i < 4; i++ {
		media := items[i]
		continuation = append(continuation, FeedItem{
			ID: "demo-continuation-" + media.ID, MediaID: media.ID, Kind: media.Type,
			Media: &media, Reason: "Continue watching",
			Progress: &PlaybackState{MediaID: media.ID, MediaType: media.Type, PositionMS: progress[i], DurationMS: 5_400_000},
		})
	}
	live := make([]FeedItem, 0, 4)
	for i := 8; i < 12; i++ {
		media := items[i]
		live = append(live, FeedItem{ID: "demo-live-" + media.ID, MediaID: media.ID, Kind: media.Type, Media: &media, Reason: "Live now"})
	}
	newItems := make([]FeedItem, 0, 6)
	for i := 2; i < 8; i++ {
		media := items[i]
		newItems = append(newItems, FeedItem{ID: "demo-new-" + media.ID, MediaID: media.ID, Kind: media.Type, Media: &media, Reason: "New for you"})
	}
	return HomeResponse{
		SnapshotID: "demo", CatalogGeneration: 1, GeneratedAt: now, ExpiresAt: now.Add(5 * time.Minute),
		Sections: []FeedSection{
			{ID: "PERSONALIZED", Title: "For you", Items: newItems},
			{ID: "CONTINUATION", Title: "Continue watching", Items: continuation},
			{ID: "LIVE", Title: "Live now", Items: live},
		},
	}
}

func demoMedia() []Media {
	return []Media{
		{ID: "demo:movie:last-horizon", Type: ContentMovie, Name: "The Last Horizon", Presentation: MediaPresentation{DisplayTitle: "The Last Horizon", Year: intPtr(2026)}, Genre: "Science fiction", DurationMS: int64Ptr(5_400_000), Active: true, Health: Health{Status: "ok"}},
		{ID: "demo:series:northern-lights", Type: ContentSeries, Name: "Northern Lights", Presentation: MediaPresentation{DisplayTitle: "Northern Lights", Year: intPtr(2025)}, Genre: "Drama", Active: true, Health: Health{Status: "ok"}},
		{ID: "demo:movie:city-stories", Type: ContentMovie, Name: "City Stories", Presentation: MediaPresentation{DisplayTitle: "City Stories", Year: intPtr(2026)}, Genre: "Drama", DurationMS: int64Ptr(6_120_000), Active: true, Health: Health{Status: "ok"}},
		{ID: "demo:series:deep-water", Type: ContentSeries, Name: "Deep Water", Presentation: MediaPresentation{DisplayTitle: "Deep Water", Year: intPtr(2024)}, Genre: "Thriller", Active: true, Health: Health{Status: "warning"}},
		{ID: "demo:movie:after-rain", Type: ContentMovie, Name: "After the Rain", Presentation: MediaPresentation{DisplayTitle: "After the Rain", Year: intPtr(2026)}, Genre: "Mystery", Rating: floatPtr(8.2), Active: true, Health: Health{Status: "ok"}},
		{ID: "demo:series:small-hours", Type: ContentSeries, Name: "The Small Hours", Presentation: MediaPresentation{DisplayTitle: "The Small Hours", Year: intPtr(2025)}, Genre: "Crime", Rating: floatPtr(7.8), Active: true, Health: Health{Status: "ok"}},
		{ID: "demo:movie:atlas", Type: ContentMovie, Name: "Atlas", Presentation: MediaPresentation{DisplayTitle: "Atlas", Year: intPtr(2026)}, Genre: "Adventure", Rating: floatPtr(7.6), Active: true, Health: Health{Status: "ok"}},
		{ID: "demo:series:signal", Type: ContentSeries, Name: "Signal", Presentation: MediaPresentation{DisplayTitle: "Signal", Year: intPtr(2026)}, Genre: "Science fiction", Rating: floatPtr(8.4), Active: true, Health: Health{Status: "ok"}},
		{ID: "demo:live:world-news", Type: ContentLive, Name: "World News", Presentation: MediaPresentation{DisplayTitle: "World News"}, ChannelNumber: intPtr(1), Active: true, Health: Health{Status: "ok"}},
		{ID: "demo:live:stadium-one", Type: ContentLive, Name: "Stadium One", Presentation: MediaPresentation{DisplayTitle: "Stadium One"}, ChannelNumber: intPtr(12), Active: true, IsVIP: true, Health: Health{Status: "ok"}},
		{ID: "demo:live:documentary", Type: ContentLive, Name: "Documentary", Presentation: MediaPresentation{DisplayTitle: "Documentary"}, ChannelNumber: intPtr(24), Active: true, Health: Health{Status: "ok"}},
		{ID: "demo:live:cinema", Type: ContentLive, Name: "Cinema", Presentation: MediaPresentation{DisplayTitle: "Cinema"}, ChannelNumber: intPtr(31), Active: true, Health: Health{Status: "ok"}},
	}
}

func intPtr(v int) *int           { return &v }
func int64Ptr(v int64) *int64     { return &v }
func floatPtr(v float64) *float64 { return &v }
