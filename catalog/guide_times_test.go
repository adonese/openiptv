package main

import (
	"net/http"
	"strconv"
	"strings"
	"testing"
	"time"
)

func TestListingTimesAreTheProviderWallClock(t *testing.T) {
	amsterdam, _ := time.LoadLocation("Europe/Amsterdam")
	now := time.Date(2026, 11, 5, 22, 10, 0, 0, time.UTC)
	// Measured 2026-11-05: start "23:00:00" Amsterdam with start_timestamp 23:00 UTC.
	naive := time.Date(2026, 11, 5, 23, 0, 0, 0, time.UTC)
	naiveEnd := naive.Add(30 * time.Minute)
	withOffset := time.Date(2026, 11, 5, 21, 0, 0, 0, time.UTC)
	withOffsetEnd := withOffset.Add(time.Hour)
	programs := []Program{
		{Title: "ITV News at Ten", Start: "2026-11-05 23:00:00", End: "2026-11-05 23:30:00", StartAt: &naive, EndAt: &naiveEnd},
		{Title: "Zoned", Start: "2026-11-05T22:00:00+01:00", End: "2026-11-05T23:00:00+01:00", StartAt: &withOffset, EndAt: &withOffsetEnd},
		{Title: "Epochs only", StartAt: &withOffset, EndAt: &withOffsetEnd},
	}

	got := providerListingTimes(programs, amsterdam, now)

	if !got[0].StartAt.Equal(time.Date(2026, 11, 5, 22, 0, 0, 0, time.UTC)) ||
		!got[0].EndAt.Equal(time.Date(2026, 11, 5, 22, 30, 0, 0, time.UTC)) || !got[0].NowPlaying {
		t.Fatalf("wall clock listing = %v–%v now=%v", got[0].StartAt, got[0].EndAt, got[0].NowPlaying)
	}
	for _, program := range got[1:] {
		if !program.StartAt.Equal(withOffset) {
			t.Errorf("%s moved to %v", program.Title, program.StartAt)
		}
	}
	if !programs[0].StartAt.Equal(naive) {
		t.Fatal("the cached input was modified")
	}
	// Summer time is two hours ahead.
	summer := providerListingTimes([]Program{{Start: "2026-07-01 21:00:00", End: "2026-07-01 22:00:00"}}, amsterdam, now)
	if !summer[0].StartAt.Equal(time.Date(2026, 7, 1, 19, 0, 0, 0, time.UTC)) {
		t.Fatalf("summer start = %v", summer[0].StartAt)
	}
	if unknown := providerListingTimes(programs, nil, now); !unknown[0].StartAt.Equal(naive) {
		t.Fatal("without a provider timezone the epochs stay")
	}
}

func TestTimeshiftedCopiesAreRecognizedByName(t *testing.T) {
	for _, test := range []struct {
		name, guideID string
		want          time.Duration
	}{
		{"UK: ITV 1 +1 ◉", "ITV1.uk", time.Hour},
		{"UK: ITV 2+1 ◉", "ITV2.uk", time.Hour},
		{"FR: NICKELODEON+1 HEVC", "Nickelodeon.fr", time.Hour},
		{"UK: CHANNEL 4 +2", "Channel4.uk", 2 * time.Hour},
		{"FRI DISNEY CHANNEL +1 ᴴᴰ", "disneychannelplus1.fr", 0},
		{"PL: CANAL+ 1 ᴴᴰ", "canalplus1.pl", 0},
		{"PL: CANAL+ 1 ᴿᴬᵂ", "canalplus1.pl", 0},
		{"UK: ITV 1 HD ◉", "ITV1.uk", 0},
		{"UK: SKY SPORTS+", "SkySports.uk", 0},
		{"UK: BBC 1 4K", "bbc1.uk", 0},
	} {
		if got := timeshiftOf(Media{Name: test.name, EPGChannelID: test.guideID}); got != test.want {
			t.Errorf("timeshiftOf(%q, %q) = %v, want %v", test.name, test.guideID, got, test.want)
		}
	}
}

func TestATimeshiftedCopyShowsItsGuideAnHourLater(t *testing.T) {
	now := time.Date(2026, 11, 5, 23, 10, 0, 0, time.UTC)
	at := func(hour, minute int) time.Time { return time.Date(2026, 11, 5, hour, minute, 0, 0, time.UTC) }
	programmes := []guideProgramme{
		{ChannelKey: "ITV1.uk", StartAt: at(22, 0), EndAt: at(22, 30), Title: "ITV News at Ten"},
		{ChannelKey: "ITV1.uk", StartAt: at(22, 30), EndAt: at(22, 45), Title: "ITV News London"},
		{ChannelKey: "ITV1.uk", StartAt: at(22, 45), EndAt: at(23, 55), Title: "The World Is Not Enough"},
	}
	plusOne := Media{ID: "1:live:283547", Name: "UK: ITV 1 +1 ◉", EPGChannelID: "ITV1.uk", Type: ContentLive}
	itv := Media{ID: "1:live:162104", Name: "UK: ITV 1 HD ◉", EPGChannelID: "ITV1.uk", Type: ContentLive}

	item, ok := nowNextFor(guideChannelSchedule{media: plusOne, programmes: programmes}, now)
	if !ok || programTitle(item.Now) != "ITV News at Ten" || programTitle(item.Next) != "ITV News London" ||
		!item.Now.StartAt.Equal(at(23, 0)) {
		t.Fatalf("+1 now/next = %s (%v) / %s", programTitle(item.Now), item.Now.StartAt, programTitle(item.Next))
	}
	item, _ = nowNextFor(guideChannelSchedule{media: itv, programmes: programmes}, now)
	if programTitle(item.Now) != "The World Is Not Enough" || item.Next != nil {
		t.Fatalf("ITV 1 now/next = %s / %s", programTitle(item.Now), programTitle(item.Next))
	}
	// The cached listing of a +1 copy is the channel's own schedule, moved at serve time.
	listed := guideProgramsForMedia(itv, programmes, now)
	shifted := epgProgramsAt(plusOne, listed, now)
	if !shifted[0].StartAt.Equal(at(23, 0)) || !listed[0].StartAt.Equal(at(22, 0)) || !shifted[0].NowPlaying {
		t.Fatalf("served +1 listing starts %v (cached %v)", shifted[0].StartAt, listed[0].StartAt)
	}
}

func TestCatchupListingsAgreeWithTheGuide(t *testing.T) {
	fixture := newProviderGuideFixture(t)
	if _, err := fixture.service.ProviderAccountStatus(t.Context(), 0); err != nil {
		t.Fatal(err)
	}
	amsterdam, _ := time.LoadLocation("Europe/Amsterdam")
	start := time.Now().UTC().Truncate(time.Hour).Add(-time.Hour)
	end := start.Add(30 * time.Minute)
	wall := func(value time.Time) string { return value.In(amsterdam).Format("2006-01-02 15:04:05") }
	// The provider's epoch is its wall clock read as UTC.
	naive := func(value time.Time) string {
		local := value.In(amsterdam)
		return strconv.FormatInt(time.Date(local.Year(), local.Month(), local.Day(), local.Hour(), local.Minute(), 0, 0, time.UTC).Unix(), 10)
	}
	// It ended within the hour, so the provider's skewed clock has not marked it archived.
	fixture.upstream.mu.Lock()
	fixture.upstream.listings = []map[string]any{{
		"title": "Match of the Day", "start": wall(start), "end": wall(end),
		"start_timestamp": naive(start), "stop_timestamp": naive(end), "has_archive": 0,
	}}
	fixture.upstream.mu.Unlock()

	recorder, programs := readEPGPrograms(t, fixture.service, fixture.catchup.ID, "?source=simple&limit=500")
	if recorder.Code != http.StatusOK || len(programs) != 1 || !programs[0].StartAt.Equal(start) || !programs[0].EndAt.Equal(end) ||
		!programs[0].HasArchive {
		t.Fatalf("catch-up listing = %d %+v, want %v", recorder.Code, programs, start)
	}
	if !strings.HasPrefix(programs[0].Start, start.In(amsterdam).Format("2006-01-02")) {
		t.Fatalf("raw start text = %q", programs[0].Start)
	}
}
