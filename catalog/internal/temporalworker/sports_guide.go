package temporalworker

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"html"
	"io"
	"net/http"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

// The sports guide fills the provider guide's gaps for major sports channels.
// Measured 2026-11-07: the provider's XMLTV has no programmes for beIN SPORTS
// MENA 3–9, XTRA, MAX or Alkass, and lists beIN SPORTS 1/2 three hours late.
// beIN publishes its own MENA schedule (beIN SPORTS 1–9, XTRA 1–9, MAX 1–6,
// English, French, 4K, News and Alkass 1–8) as one ~600 KB page per day with
// a live-broadcast flag on every programme.
const (
	SportsGuideKindBein          = "bein"
	maximumSportsGuidePageBytes  = 8 << 20
	maximumSportsGuideProgrammes = 20000
	maximumSportsGuideTitle      = 512
	maximumSportsGuideCompetitor = 256
)

type SportsGuideProgramme struct {
	ChannelName string
	StartAt     time.Time
	EndAt       time.Time
	Title       string
	Competition string
	Live        bool
}

func (s SportsGuideSourceConfig) isMovistarHDR() bool {
	return s.Kind == "movistar" && s.Channel == movistarHDRChannel && !s.Fallback
}

func (s SportsGuideSourceConfig) guideLocation() *time.Location {
	if s.location != nil {
		return s.location
	}
	return time.UTC
}

func (a *Activities) SyncSportsGuide(ctx context.Context, input SportsGuideInput) error {
	if a == nil || a.DB == nil || a.HTTPClient == nil {
		return errors.New("sports guide activity dependencies are unavailable")
	}
	name := strings.ToLower(strings.TrimSpace(input.Source))
	source, found := a.SportsGuideSources[name]
	if !found {
		return fmt.Errorf("sports guide source %q is not configured", name)
	}
	now := time.Now().UTC()
	if a.Now != nil {
		now = a.Now().UTC()
	}
	programmes, err := fetchSportsGuide(ctx, a.HTTPClient, source, now)
	if err != nil {
		return err
	}
	if len(programmes) == 0 && source.isMovistarHDR() {
		// fetchSportsGuide only accepts an empty HDR snapshot after checking
		// the whole window. Drop superseded listings within those dates.
		local := now.In(source.guideLocation())
		midnight := time.Date(local.Year(), local.Month(), local.Day(), 0, 0, 0, 0, local.Location())
		_, err = a.DB.ExecContext(ctx, `DELETE FROM sports_guide_programmes WHERE source=$1 AND end_at>$2 AND start_at<$3`,
			source.Name, midnight.AddDate(0, 0, -1).UnixMilli(), midnight.AddDate(0, 0, source.Days).UnixMilli())
		return err
	}
	return replaceSportsGuide(ctx, a.DB, source, programmes, now)
}

// fetchSportsGuide reads the source's pages from yesterday (programmes still
// on air and the catch-up window) through the configured number of days. A
// later day's page may be missing; today's page must parse.
func fetchSportsGuide(ctx context.Context, client *http.Client, source SportsGuideSourceConfig, now time.Time) ([]SportsGuideProgramme, error) {
	location := source.guideLocation()
	today := now.In(location)
	byKey := make(map[string]SportsGuideProgramme)
	hdr := source.isMovistarHDR()
	offAirDays := make(map[string]bool)
	var missedDay error
	var hadNamedHDRListing bool
	for offset := -1; offset < source.Days; offset++ {
		date := today.AddDate(0, 0, offset)
		day := date.Format(time.DateOnly)
		programmes, err := fetchSportsGuideDay(ctx, client, source, date)
		if err != nil {
			missedDay = err
			if offset == 0 {
				return nil, fmt.Errorf("sports guide %s %s: %w", source.Name, day, err)
			}
			continue
		}
		if hdr && len(programmes) == 0 {
			offAirDays[day] = true
		}
		for _, programme := range programmes {
			if hdr && !strings.EqualFold(programme.Title, movistarHDRChannel) {
				hadNamedHDRListing = true
			}
			if source.Fallback {
				programme.Live = false
				programme.Competition = ""
			}
			// Pages overlap around midnight; the later page wins.
			byKey[programme.ChannelName+"\x00"+strconv.FormatInt(programme.StartAt.Unix(), 10)] = programme
		}
	}
	out := make([]SportsGuideProgramme, 0, len(byKey))
	for _, programme := range byKey {
		out = append(out, programme)
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].ChannelName != out[j].ChannelName {
			return out[i].ChannelName < out[j].ChannelName
		}
		return out[i].StartAt.Before(out[j].StartAt)
	})
	if source.Kind == "movistar" || source.Kind == tv2000Kind {
		// Stitch complete daily pages. The last row sometimes repeats on the
		// following page. Never extend it across a missing day's listings.
		complete := out[:0]
		for i, p := range out {
			if p.EndAt.IsZero() && i+1 < len(out) {
				p.EndAt = out[i+1].StartAt
			}
			if duration := p.EndAt.Sub(p.StartAt); duration <= 0 || duration > 8*time.Hour {
				continue
			}
			if hdr {
				startDay := p.StartAt.In(location).Format(time.DateOnly)
				finalDay := p.EndAt.Add(-time.Nanosecond).In(location).Format(time.DateOnly)
				if strings.EqualFold(p.Title, movistarHDRChannel) || offAirDays[startDay] || offAirDays[finalDay] {
					continue
				}
			}
			complete = append(complete, p)
		}
		out = complete
	}
	if hdr {
		todayOffAir := offAirDays[today.Format(time.DateOnly)]
		if todayOffAir && missedDay != nil {
			return nil, fmt.Errorf("incomplete HDR schedule: %w", missedDay)
		}
		if len(out) == 0 && (!todayOffAir || hadNamedHDRListing) {
			return nil, errors.New("HDR listings could not be confirmed for the requested dates")
		}
	}
	return out, nil
}

func fetchSportsGuideDay(ctx context.Context, client *http.Client, source SportsGuideSourceConfig, date time.Time) ([]SportsGuideProgramme, error) {
	day, accept := date.Format(time.DateOnly), "text/html"
	switch source.Kind {
	case SportsGuideKindMediaset:
		start := time.Date(date.Year(), date.Month(), date.Day(), 0, 0, 0, 0, date.Location())
		return fetchMediasetGuideDay(ctx, client, source.URL, start, start.AddDate(0, 0, 1), source.Services)
	case "sky-uk":
		day, accept = date.Format("20060102"), "application/json"
	case tv2000Kind:
		day = date.Format("20060102")
	case SportsGuideKindARD:
		accept = "application/json"
	}
	payload, err := fetchSportsGuidePage(ctx, client, strings.ReplaceAll(source.URL, "{date}", day), accept)
	if err != nil {
		return nil, err
	}
	switch source.Kind {
	case "sky-uk":
		return parseSkyGuide(payload, day, source.Services, !source.Fallback)
	case tv2000Kind:
		return parseTV2000Guide(payload, date)
	case "movistar":
		return parseMovistarListings(payload, date, source.Channel, !source.Fallback)
	case SportsGuideKindARD:
		return parseARDGuide(payload, day, source.Services)
	default:
		return ParseBeinGuidePage(payload, date.Location())
	}
}

func fetchSportsGuidePage(ctx context.Context, client *http.Client, pageURL, accept string) ([]byte, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, pageURL, nil)
	if err != nil {
		return nil, err
	}
	request.Header.Set("Accept", accept)
	request.Header.Set("User-Agent", "OpenIPTV-Temporal-Worker/1.0")
	response, err := client.Do(request)
	if err != nil {
		return nil, err
	}
	defer response.Body.Close()
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 32<<10))
		return nil, fmt.Errorf("status %d", response.StatusCode)
	}
	payload, err := io.ReadAll(io.LimitReader(response.Body, maximumSportsGuidePageBytes+1))
	if err != nil {
		return nil, err
	}
	if len(payload) > maximumSportsGuidePageBytes {
		return nil, errors.New("page exceeds the size limit")
	}
	return payload, nil
}

var (
	beinChannelBlock = regexp.MustCompile(`id=['"]?channels_(\d+)['"]?>`)
	beinItem         = regexp.MustCompile(`(?s)<li\s+live='(\d)'(.*?)</li>`)
	beinCategory     = regexp.MustCompile(`\bcategory='([^']*)'`)
	beinTitle        = regexp.MustCompile(`(?s)<p class=['"]?title['"]?>(.*?)</p>`)
	beinFormat       = regexp.MustCompile(`(?s)<p class=['"]?format['"]?>(.*?)</p>`)
	beinWindow       = regexp.MustCompile(`class='progress'\s+data-start='([^']+)'\s+data-end='([^']+)'`)
	beinLogo         = regexp.MustCompile(`src='([^']+)'`)
	beinLink         = regexp.MustCompile(`href='([^']+)'`)
	whitespaceRun    = regexp.MustCompile(`\s+`)
	beinSlugNumbered = regexp.MustCompile(`(?i)^beinsports?(\d+)(en|fr)?$`)
	beinSlugFamily   = regexp.MustCompile(`(?i)^beinsports(xtra|max)(\d+)$`)
	beinAlkassLogo   = regexp.MustCompile(`(?i)alkass_?(\d+)`)
)

// ParseBeinGuidePage reads one day of bein.com's EPG fragment. Times are in
// the page's timezone (Asia/Qatar for the MENA guide).
func ParseBeinGuidePage(payload []byte, location *time.Location) ([]SportsGuideProgramme, error) {
	page := string(payload)
	markers := beinChannelBlock.FindAllStringIndex(page, -1)
	var out []SportsGuideProgramme
	for index, marker := range markers {
		end := len(page)
		if index+1 < len(markers) {
			end = markers[index+1][0]
		}
		block := page[marker[1]:end]
		header := block
		if cut := strings.Index(block, "<ul"); cut >= 0 {
			header = block[:cut]
		}
		var logo, link string
		if match := beinLogo.FindStringSubmatch(header); match != nil {
			logo = match[1]
		}
		if match := beinLink.FindStringSubmatch(header); match != nil {
			link = match[1]
		}
		channel, ok := beinChannelName(link, logo)
		if !ok {
			continue
		}
		for _, item := range beinItem.FindAllStringSubmatch(block, -1) {
			programme, ok := parseBeinItem(channel, item[1] == "1", item[2], location)
			if ok {
				out = append(out, programme)
			}
		}
	}
	if len(out) == 0 {
		return nil, errors.New("page contained no parseable programmes")
	}
	if len(out) > maximumSportsGuideProgrammes {
		return nil, errors.New("page exceeded the programme limit")
	}
	return out, nil
}

func parseBeinItem(channel string, live bool, item string, location *time.Location) (SportsGuideProgramme, bool) {
	title := beinText(beinTitle, item)
	window := beinWindow.FindStringSubmatch(item)
	if title == "" || window == nil {
		return SportsGuideProgramme{}, false
	}
	startAt, startErr := time.ParseInLocation("2006-01-02 15:04:05", window[1], location)
	endAt, endErr := time.ParseInLocation("2006-01-02 15:04:05", window[2], location)
	if startErr != nil || endErr != nil || !endAt.After(startAt) || endAt.Sub(startAt) > 24*time.Hour {
		return SportsGuideProgramme{}, false
	}
	competition := ""
	if match := beinCategory.FindStringSubmatch(item); match != nil {
		competition = cleanGuideText(match[1])
	}
	if competition == "" {
		competition = beinText(beinFormat, item)
	}
	return SportsGuideProgramme{
		ChannelName: channel, StartAt: startAt.UTC(), EndAt: endAt.UTC(),
		Title:       truncateUTF8(title, maximumSportsGuideTitle),
		Competition: truncateUTF8(competition, maximumSportsGuideCompetitor),
		Live:        live,
	}, true
}

func beinText(pattern *regexp.Regexp, item string) string {
	match := pattern.FindStringSubmatch(item)
	if match == nil {
		return ""
	}
	return cleanGuideText(match[1])
}

var htmlTag = regexp.MustCompile(`<[^>]*>`)

func cleanGuideText(value string) string {
	value = html.UnescapeString(htmlTag.ReplaceAllString(value, " "))
	return strings.TrimSpace(whitespaceRun.ReplaceAllString(value, " "))
}

// beinChannelName names a channel from its beIN Connect link
// (beinconnect.app/beINSPORTS1EN) or, without one, its logo file.
func beinChannelName(link, logo string) (string, bool) {
	slug := link
	if index := strings.LastIndex(slug, "/"); index >= 0 {
		slug = slug[index+1:]
	}
	slug = strings.TrimSpace(slug)
	if match := beinSlugNumbered.FindStringSubmatch(slug); match != nil {
		name := "beIN SPORTS " + match[1]
		switch strings.ToLower(match[2]) {
		case "en":
			name += " English"
		case "fr":
			name += " French"
		}
		return name, true
	}
	if match := beinSlugFamily.FindStringSubmatch(slug); match != nil {
		return "beIN SPORTS " + strings.ToUpper(match[1]) + " " + match[2], true
	}
	switch strings.ToLower(slug) {
	case "beinsportsnews":
		return "beIN SPORTS News", true
	case "beinsports":
		// The free-to-air channel; a bare "beIN SPORTS" would also name the
		// provider's generic and section rows.
		return "beIN SPORTS FTA", true
	}
	file := strings.ToLower(logo[strings.LastIndex(logo, "/")+1:])
	if match := beinAlkassLogo.FindStringSubmatch(file); match != nil {
		return "Alkass " + match[1], true
	}
	if strings.HasPrefix(file, "4k_") {
		return "beIN SPORTS 4K", true
	}
	return "", false
}

func truncateUTF8(value string, limit int) string {
	if len(value) <= limit {
		return value
	}
	value = value[:limit]
	for !utf8.ValidString(value) {
		value = value[:len(value)-1]
	}
	return value
}

// replaceSportsGuide swaps one source's snapshot. An empty refresh keeps the
// previous snapshot and fails, so Temporal retries.
func replaceSportsGuide(ctx context.Context, db *sql.DB, source SportsGuideSourceConfig, programmes []SportsGuideProgramme, observedAt time.Time) error {
	if len(programmes) == 0 {
		return errors.New("sports guide source returned no programmes")
	}
	if len(programmes) > maximumSportsGuideProgrammes {
		return errors.New("sports guide source exceeded the programme limit")
	}
	regions := strings.Join(source.Regions, ",")
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if _, err := tx.ExecContext(ctx, `DELETE FROM sports_guide_programmes WHERE source=$1`, source.Name); err != nil {
		return err
	}
	for _, programme := range programmes {
		if _, err := tx.ExecContext(ctx, `
			INSERT INTO sports_guide_programmes(
				source, channel_name, regions, start_at, end_at, title, competition, live, fallback, observed_at
			) VALUES($1, $2, $3, $4, $5, $6, $7, $8, $9, $10)
			ON CONFLICT(source, channel_name, start_at) DO NOTHING
		`, source.Name, programme.ChannelName, regions, programme.StartAt.UnixMilli(), programme.EndAt.UnixMilli(),
			programme.Title, programme.Competition, programme.Live, source.Fallback, observedAt.UnixMilli()); err != nil {
			return err
		}
	}
	return tx.Commit()
}
