package webapp

import (
	"encoding/json"
	"net/http"
	"net/url"
	"strings"
	"unicode/utf8"

	"openiptv/server/iptv-catalog/internal/titlesearch"
)

// Limit typed queries by characters. A byte slice can bisect an Arabic
// character and prevent the submitted search from matching its completion.
func cleanSearchText(value string) string {
	const limit = 160
	runes := []rune(cleanQuery(value, limit*utf8.UTFMax))
	return string(runes[:min(len(runes), limit)])
}

// Only the header needs a separate lookup. The inline filters already have
// their own visible results. Never forward history, raw names or poster URLs.
func (s *Server) searchSuggestions(w http.ResponseWriter, r *http.Request) {
	session, ok := s.backgroundSession(w, r)
	if !ok {
		return
	}
	query := cleanSearchText(r.URL.Query().Get("q"))
	key := func(text string) string { return strings.ReplaceAll(titlesearch.Normalize(text), " ", "") }
	input := key(query)
	titles := make([]string, 0, 5)
	if utf8.RuneCountInString(input) >= 2 && !s.config.CatalogPreview {
		if s.config.Demo {
			var cards []Card
			for _, media := range demoBrowse(query, "") {
				if media.Active && !media.Locked && !media.Hidden {
					cards = append(cards, Card{Title: media.Title()})
				}
			}
			for _, hint := range browseSuggestions("search", query, url.Values{}, cards) {
				titles = append(titles, hint.Label)
			}
		} else {
			var page struct {
				Suggestions []struct {
					Query string `json:"query"`
				} `json:"suggestions"`
			}
			path := "/v1/me/search/suggestions?limit=6&q=" + url.QueryEscape(query)
			if err := s.api.catalog(r.Context(), http.MethodGet, path, session.AccessToken, nil, &page); err != nil {
				http.Error(w, "Suggestions unavailable.", http.StatusBadGateway)
				return
			}
			seen := map[string]bool{input: true, "": true}
			for _, row := range page.Suggestions {
				title := cleanSearchText(row.Query)
				if title != row.Query {
					continue
				}
				id := key(title)
				if !seen[id] {
					titles = append(titles, title)
					seen[id] = true
					if len(titles) == 5 {
						break
					}
				}
			}
		}
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(titles)
}
