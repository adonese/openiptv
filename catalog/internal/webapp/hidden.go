package webapp

import (
	"context"
	"errors"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	hiddenManagementPageSize   = 24
	hiddenMetadataConcurrency  = 4
	hiddenMetadataTimeout      = 2 * time.Second
	maximumHiddenCursorLength  = 2048
	maximumHiddenChannelIDSize = 512
)

// hiddenChannels is deliberately a management-only projection. It never
// creates artwork/stream tickets or exposes playback, plot or provider data.
func (s *Server) hiddenChannels(w http.ResponseWriter, r *http.Request) {
	session, ok := s.requireSession(w, r, "settings")
	if !ok {
		return
	}
	data := s.pageData(r, session, "settings", "Hidden channels", "Restore channels hidden from your account.")
	if s.config.Demo || s.config.CatalogPreview {
		data.Notice = "Hidden-channel management is unavailable in this preview. Account changes are disabled."
		s.render(w, r, "hidden", data)
		return
	}
	cursor, err := hiddenManagementCursor(r)
	if err != nil {
		data.Status = http.StatusBadRequest
		data.Error = "This hidden-channel page link is invalid. Return to the first page."
		s.render(w, r, "hidden", data)
		return
	}
	page, err := s.api.hiddenManagementPage(r.Context(), session.AccessToken, cursor)
	if err != nil {
		var upstream *APIError
		if errors.As(err, &upstream) && upstream.Status == http.StatusBadRequest {
			data.Status = http.StatusBadRequest
			data.Error = "This hidden-channel page link is invalid. Return to the first page."
		} else {
			markUpstreamFailure(&data, err, "Hidden channels could not be loaded. Try again in a moment.")
		}
		s.render(w, r, "hidden", data)
		return
	}
	data.Cards = s.hiddenManagementRows(r.Context(), page.Items, session.CSRF)
	setCardReturnTo(data.Cards, requestReturnTo(r, "/hidden-channels"))
	if cursor != "" {
		data.BrowseFirstURL = "/hidden-channels"
	}
	if page.NextCursor != "" && page.NextCursor != cursor {
		data.NextCursor = "/hidden-channels?" + url.Values{"cursor": {page.NextCursor}}.Encode()
	}
	s.render(w, r, "hidden", data)
}

// The existing HiddenChannels client method is a full sync projection used
// by browse filters. Management needs only one native account-bound page;
// tombstones are filtered locally without serial refill requests.
func (c *APIClient) hiddenManagementPage(ctx context.Context, accessToken, cursor string) (HiddenChannelPage, error) {
	values := url.Values{"limit": {strconv.Itoa(hiddenManagementPageSize)}}
	if cursor != "" {
		values.Set("cursor", cursor)
	}
	var page HiddenChannelPage
	if err := c.catalog(ctx, http.MethodGet, "/v1/me/hidden-channels?"+values.Encode(), accessToken, nil, &page); err != nil {
		return HiddenChannelPage{}, err
	}
	if len(page.Items) > hiddenManagementPageSize || len(page.NextCursor) > maximumHiddenCursorLength {
		return HiddenChannelPage{}, errors.New("hidden-channel page exceeded its bound")
	}
	return page, nil
}

func (s *Server) hiddenManagementRows(ctx context.Context, states []HiddenChannel, csrf string) []Card {
	ctx, cancel := context.WithTimeout(ctx, hiddenMetadataTimeout)
	defer cancel()
	ids := make([]string, 0, min(len(states), hiddenManagementPageSize))
	seen := make(map[string]struct{}, hiddenManagementPageSize)
	for _, state := range states {
		if len(ids) == hiddenManagementPageSize {
			break
		}
		if !state.Hidden || !validHiddenManagementID(state.MediaID) {
			continue
		}
		if _, duplicate := seen[state.MediaID]; duplicate {
			continue
		}
		seen[state.MediaID] = struct{}{}
		ids = append(ids, state.MediaID)
	}
	rows := make([]Card, len(ids))
	jobs := make(chan int)
	var wait sync.WaitGroup
	for range min(hiddenMetadataConcurrency, len(ids)) {
		wait.Add(1)
		go func() {
			defer wait.Done()
			for index := range jobs {
				id := ids[index]
				row := Card{
					ID: id, Title: "Unavailable channel", Kind: ContentLive,
					Subtitle: "Restoring removes only your hidden-channel setting.",
					HideURL:  "/actions/hide/" + url.PathEscape(id), CSRF: csrf,
				}
				media, err := s.api.Media(ctx, id)
				if err == nil && media.ID == id && media.Type == ContentLive {
					if title := hiddenManagementTitle(media.Title()); title != "" {
						row.Title = title
					}
				}
				rows[index] = row
			}
		}()
	}
	for index := range ids {
		jobs <- index
	}
	close(jobs)
	wait.Wait()
	return rows
}

func hiddenManagementCursor(r *http.Request) (string, error) {
	values := r.URL.Query()["cursor"]
	if len(values) > 1 {
		return "", errors.New("cursor must be specified once")
	}
	if len(values) == 0 {
		return "", nil
	}
	cursor := values[0]
	if len(cursor) > maximumHiddenCursorLength || strings.IndexFunc(cursor, unicode.IsControl) >= 0 {
		return "", errors.New("invalid cursor")
	}
	return cursor, nil
}

func validHiddenManagementID(id string) bool {
	return id != "" && len(id) <= maximumHiddenChannelIDSize && utf8.ValidString(id) &&
		strings.TrimSpace(id) == id && !strings.Contains(id, "/") && strings.IndexFunc(id, unicode.IsControl) < 0
}

func hiddenManagementTitle(title string) string {
	characters := make([]rune, 0, 181)
	for _, character := range strings.TrimSpace(title) {
		if unicode.IsControl(character) {
			continue
		}
		characters = append(characters, character)
		if len(characters) > 180 {
			break
		}
	}
	if len(characters) > 180 {
		return string(characters[:179]) + "…"
	}
	return strings.TrimSpace(string(characters))
}
