package myanimelist

import (
	"encoding/json"
	"errors"
	"html"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
)

func SortedEpisodes(byNumber map[int]Episode, conflicted map[int]bool) []Episode {
	episodes := make([]Episode, 0, len(byNumber))
	for number, episode := range byNumber {
		if !conflicted[number] {
			episodes = append(episodes, episode)
		}
	}
	sort.Slice(episodes, func(i, j int) bool { return episodes[i].Number < episodes[j].Number })
	return episodes
}

type jikanEpisodePage struct {
	Pagination struct {
		HasNextPage bool `json:"has_next_page"`
	} `json:"pagination"`
	Data []struct {
		MALID  int    `json:"mal_id"`
		Aired  string `json:"aired"`
		Filler bool   `json:"filler"`
		Recap  bool   `json:"recap"`
	} `json:"data"`
}

func ParseJikanEpisodePage(body []byte) ([]Episode, bool, error) {
	var page jikanEpisodePage
	if err := json.Unmarshal(body, &page); err != nil || page.Data == nil {
		return nil, false, errors.New("jikan returned invalid episode JSON")
	}
	episodes := make([]Episode, 0, len(page.Data))
	for _, item := range page.Data {
		if item.MALID < 1 || item.MALID > MaximumEpisodeNumber {
			continue
		}
		episode := Episode{Number: item.MALID, Kind: myAnimeListKind(item.Filler, item.Recap)}
		if len(item.Aired) >= 10 {
			if _, err := time.Parse("2006-01-02", item.Aired[:10]); err == nil {
				episode.Aired = item.Aired[:10]
			}
		}
		episodes = append(episodes, episode)
	}
	return episodes, page.Pagination.HasNextPage, nil
}

func ParseJikanTitles(body []byte) ([]string, error) {
	var response struct {
		Data struct {
			Title        string   `json:"title"`
			TitleEnglish string   `json:"title_english"`
			Synonyms     []string `json:"title_synonyms"`
			Titles       []struct {
				Type  string `json:"type"`
				Title string `json:"title"`
			} `json:"titles"`
		} `json:"data"`
	}
	if err := json.Unmarshal(body, &response); err != nil {
		return nil, errors.New("jikan returned invalid anime JSON")
	}
	titles := []string{response.Data.Title, response.Data.TitleEnglish}
	titles = append(titles, response.Data.Synonyms...)
	for _, title := range response.Data.Titles {
		switch title.Type {
		case "Default", "English", "Synonym":
			titles = append(titles, title.Title)
		}
	}
	titles = cleanAnimeTitles(titles)
	if len(titles) == 0 {
		return nil, errors.New("jikan anime titles missing")
	}
	return titles, nil
}

func myAnimeListKind(filler, recap bool) string {
	switch {
	case recap:
		return Recap
	case filler:
		return Filler
	default:
		return Canon
	}
}

var (
	myAnimeListRow      = regexp.MustCompile(`(?s)<tr class="episode-list-data">(.*?)</tr>`)
	myAnimeListNumber   = regexp.MustCompile(`<td class="episode-number[^"]*"[^>]*>\s*([0-9]{1,6})\s*</td>`)
	myAnimeListTag      = regexp.MustCompile(`icon-episode-type-bg">\s*(Filler|Recap)\s*<`)
	myAnimeListAired    = regexp.MustCompile(`<td class="episode-aired[^"]*">\s*([^<]*?)\s*</td>`)
	myAnimeListHeading  = regexp.MustCompile(`(?s)<h1 class="title-name[^"]*">(.*?)</h1>`)
	myAnimeListAltTitle = regexp.MustCompile(`<span class="dark_text">(English|Synonyms):</span>\s*([^<]+)<`)
	htmlTag             = regexp.MustCompile(`<[^>]*>`)
)

// ParseHTMLEpisodePage reads one /anime/{id}/x/episode?offset=N page.
// The page also carries the show's titles in its header and sidebar.
func ParseHTMLEpisodePage(body []byte) ([]Episode, []string) {
	page := string(body)
	var episodes []Episode
	for _, row := range myAnimeListRow.FindAllStringSubmatch(page, -1) {
		numberMatch := myAnimeListNumber.FindStringSubmatch(row[1])
		if numberMatch == nil {
			continue
		}
		number, err := strconv.Atoi(numberMatch[1])
		if err != nil || number < 1 || number > MaximumEpisodeNumber {
			continue
		}
		filler, recap := false, false
		for _, tag := range myAnimeListTag.FindAllStringSubmatch(row[1], -1) {
			filler = filler || tag[1] == "Filler"
			recap = recap || tag[1] == "Recap"
		}
		episode := Episode{Number: number, Kind: myAnimeListKind(filler, recap)}
		if aired := myAnimeListAired.FindStringSubmatch(row[1]); aired != nil {
			if parsed, err := time.Parse("Jan 2, 2006", strings.TrimSpace(aired[1])); err == nil {
				episode.Aired = parsed.Format("2006-01-02")
			}
		}
		episodes = append(episodes, episode)
	}
	return episodes, ParseHTMLTitles(body)
}

func ParseHTMLTitles(body []byte) []string {
	page := string(body)
	var titles []string
	if heading := myAnimeListHeading.FindStringSubmatch(page); heading != nil {
		titles = append(titles, html.UnescapeString(htmlTag.ReplaceAllString(heading[1], "")))
	}
	for _, match := range myAnimeListAltTitle.FindAllStringSubmatch(page, -1) {
		value := html.UnescapeString(match[2])
		if match[1] == "Synonyms" {
			titles = append(titles, strings.Split(value, ",")...)
		} else {
			titles = append(titles, value)
		}
	}
	return cleanAnimeTitles(titles)
}

func cleanAnimeTitles(values []string) []string {
	seen := make(map[string]struct{}, len(values))
	titles := make([]string, 0, len(values))
	for _, value := range values {
		value = strings.TrimSpace(value)
		if len(value) > 256 {
			value = strings.ToValidUTF8(value[:256], "")
		}
		if value == "" {
			continue
		}
		if _, duplicate := seen[value]; duplicate {
			continue
		}
		seen[value] = struct{}{}
		titles = append(titles, value)
		if len(titles) == 32 {
			break
		}
	}
	return titles
}

// MergeEpisodes combines pages; a number seen twice with different kinds
// is dropped.
func MergeEpisodes(pages ...[]Episode) []Episode {
	byNumber := make(map[int]Episode)
	conflicted := make(map[int]bool)
	for _, page := range pages {
		for _, episode := range page {
			if existing, found := byNumber[episode.Number]; found && existing.Kind != episode.Kind {
				conflicted[episode.Number] = true
			}
			byNumber[episode.Number] = episode
		}
	}
	return SortedEpisodes(byNumber, conflicted)
}
