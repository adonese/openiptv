package webapp

import (
	"context"
	"crypto/hmac"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"html"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"sort"
	"strconv"
	"strings"
	"sync"
	"time"

	"golang.org/x/sync/singleflight"
	"openiptv/server/iptv-catalog/internal/titlesearch"
)

type Server struct {
	config             Config
	api                *APIClient
	oidc               *OIDCClient
	sessions           SessionStore
	tickets            *TicketIssuer
	streams            *StreamProxy
	images             *ImageProxy
	renderer           *Renderer
	static             http.Handler
	logger             *slog.Logger
	metrics            *metricsRegistry
	demoSession        Session
	refreshes          singleflight.Group
	hiddenMu           sync.Mutex
	hiddenEpoch        map[string]uint64
	favoriteEpoch      map[string]uint64
	progressEpoch      map[string]uint64
	retiredSessions    map[string]time.Time
	activeAccountLoads map[string]int
	accountStateExpiry map[string]time.Time
	hiddenCache        map[string]cachedHidden
	favoriteCache      map[string]cachedHidden
	progressCache      map[string]cachedProgress
	categoryCache      map[catalogCategoryKey]cachedCategories
	genericHomeCache   map[string]cachedHome
	fixtureCache       map[string]cachedFixtures
	catalogMu          sync.Mutex
	catalogLoads       singleflight.Group
	accountLoads       singleflight.Group
	closeOnce          sync.Once
	deviceLogins       deviceLoginStore
}

type cachedHidden struct {
	items     map[string]bool
	expiresAt time.Time
}

type catalogCategoryKey struct {
	scope       string
	contentType ContentType
}

type cachedHome struct {
	value     HomeResponse
	expiresAt time.Time
}

type cachedFixtures struct {
	value     FootballPage
	expiresAt time.Time
}

const maximumCatalogCacheEntries = 512

type cachedCategories struct {
	items      []Category
	generation int64
	expiresAt  time.Time
}

type cachedProgress struct {
	items     map[string]PlaybackState
	expiresAt time.Time
}

const (
	maximumFavoriteCacheSessions = 512
	maximumHiddenCacheSessions   = 128
	maximumProgressCacheSessions = 128
	maximumBoolSetCacheItems     = 2_048
	maximumProgressCacheItems    = 2_048
	maximumAccountStateSessions  = 4_096
	accountRetirementTTL         = 2 * time.Minute
)

var (
	errMediaUnavailable          = errors.New("media unavailable")
	errFavoriteProjectionChanged = errors.New("favorite projection changed")
	errHiddenProjectionChanged   = errors.New("hidden-channel projection changed")
	errProgressProjectionChanged = errors.New("progress projection changed")
	errAccountSessionRetired     = errors.New("account session retired")
)

func New(config Config, sessions SessionStore) (*Server, error) {
	if sessions == nil {
		sessions = NewMemorySessionStore()
	}
	sessions = NewCachedSessionStore(sessions, 4096, 30*time.Second)
	renderer, err := NewRenderer()
	if err != nil {
		return nil, err
	}
	static, err := StaticHandler()
	if err != nil {
		return nil, err
	}
	oidc, err := NewOIDCClient(config)
	if err != nil {
		return nil, err
	}
	tickets, err := NewTicketIssuer(config.TicketKey)
	if err != nil {
		return nil, err
	}
	csrf, _ := randomToken(24)
	viewerName, viewerEmail := "Demo Viewer", "demo@example.invalid"
	if config.CatalogPreview {
		viewerName, viewerEmail, csrf = "Live Viewer", "", ""
	}
	now := time.Now()
	metrics := new(metricsRegistry)
	imageClient := NewStreamProxy(tickets, config.AllowPrivateStreams).client
	var streams *StreamProxy
	if config.CatalogPreview {
		streams, err = newStreamProxyWithEgress(tickets, config.AllowPrivateStreams, config.StreamProxyURL)
		if err != nil {
			tickets.Close()
			return nil, err
		}
	}
	return &Server{
		config: config, api: NewAPIClient(config), oidc: oidc, sessions: sessions,
		tickets: tickets, streams: streams, images: NewImageProxy(tickets, imageClient),
		renderer: renderer, static: static, logger: slog.Default(), metrics: metrics,
		demoSession:   Session{ID: "demo-session", Subject: "demo", Name: viewerName, Email: viewerEmail, CSRF: csrf, ExpiresAt: now.Add(24 * time.Hour)},
		hiddenEpoch:   make(map[string]uint64),
		favoriteEpoch: make(map[string]uint64), progressEpoch: make(map[string]uint64), retiredSessions: make(map[string]time.Time),
		activeAccountLoads: make(map[string]int), accountStateExpiry: make(map[string]time.Time), hiddenCache: make(map[string]cachedHidden),
		favoriteCache: make(map[string]cachedHidden), progressCache: make(map[string]cachedProgress),
		categoryCache:    make(map[catalogCategoryKey]cachedCategories),
		genericHomeCache: make(map[string]cachedHome), fixtureCache: make(map[string]cachedFixtures),
	}, nil
}

func (s *Server) Close() {
	if s == nil {
		return
	}
	s.closeOnce.Do(func() {
		if s.tickets != nil {
			s.tickets.Close()
		}
		if s.sessions != nil {
			s.sessions.Close()
		}
	})
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", s.health)
	mux.HandleFunc("GET /metrics", s.metricsHandler)
	mux.Handle("GET /static/", http.StripPrefix("/static/", s.staticHandler()))
	mux.HandleFunc("GET /auth/login", s.login)
	mux.HandleFunc("GET /auth/device", s.deviceSignIn)
	mux.HandleFunc("POST /auth/device/poll", s.devicePoll)
	mux.HandleFunc("POST /auth/device/restart", s.deviceRestart)
	mux.HandleFunc("POST /auth/device/cancel", s.deviceCancel)
	mux.HandleFunc("GET /auth/device/qr", s.deviceQR)
	mux.HandleFunc("GET /auth/callback", s.callback)
	mux.HandleFunc("POST /auth/logout", s.logout)
	mux.HandleFunc("GET /", s.home)
	mux.HandleFunc("GET /live", s.browse(ContentLive, "Live", "Find a channel and see what's on."))
	mux.HandleFunc("GET /movies", s.browse(ContentMovie, "Movies", "Browse films by title, category, or rating."))
	mux.HandleFunc("GET /series", s.browse(ContentSeries, "Series", "Find a series, then jump straight to an episode."))
	mux.HandleFunc("GET /search", s.search)
	mux.HandleFunc("GET /actions/search-suggestions", s.searchSuggestions)
	mux.HandleFunc("GET /sports", s.sports)
	mux.HandleFunc("GET /guide", s.guide)
	mux.HandleFunc("GET /favorites", s.favorites)
	mux.HandleFunc("GET /hidden-channels", s.hiddenChannels)
	mux.HandleFunc("GET /recordings", s.recordings)
	mux.HandleFunc("POST /actions/tv", s.tvMutation)
	mux.HandleFunc("GET /media/{id}", s.details)
	mux.HandleFunc("GET /media/{id}/sources", s.sources)
	mux.HandleFunc("GET /watch/{id}", s.watch)
	mux.HandleFunc("GET /providers", s.providers)
	mux.HandleFunc("POST /providers", s.providerCreate)
	mux.HandleFunc("POST /providers/{id}", s.providerUpdate)
	mux.HandleFunc("POST /providers/{id}/delete", s.providerDelete)
	mux.HandleFunc("POST /providers/{id}/select", s.providerSelect)
	mux.HandleFunc("GET /settings", s.settings)
	mux.HandleFunc("POST /profiles/select", s.selectProfile)
	mux.HandleFunc("POST /profiles/create", s.createProfile)
	mux.HandleFunc("POST /actions/feed", s.feedMutation)
	mux.HandleFunc("POST /actions/rate/{id}", s.ratingMutation)
	mux.HandleFunc("GET /actions/preferences/{id}", s.playbackPreferences)
	mux.HandleFunc("POST /actions/preferences/{id}", s.saveTrack)
	mux.HandleFunc("POST /actions/favorite/{id}", s.favoriteMutation)
	mux.HandleFunc("POST /actions/hide/{id}", s.hiddenMutation)
	mux.HandleFunc("POST /actions/progress/{id}", s.progressMutation)
	mux.HandleFunc("POST /actions/watched/{id}", s.watchedMutation)
	if s.config.CatalogPreview {
		mux.HandleFunc("GET /stream/{ticket}", s.stream)
		mux.HandleFunc("HEAD /stream/{ticket}", s.stream)
	} else if !s.config.Demo {
		mux.HandleFunc("POST /watch/{id}/source", s.watchSource)
		mux.HandleFunc("GET /open/{ticket}", s.openNativeStream)
	}
	mux.HandleFunc("GET /image/{ticket}", s.image)
	mux.HandleFunc("HEAD /image/{ticket}", s.image)
	return s.observe(s.recoverer(s.security(mux)))
}

func (s *Server) staticHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "public, max-age=31536000, immutable")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		// Go's built-in MIME table has no .woff2; set it so nosniff never blocks the font.
		if strings.HasSuffix(r.URL.Path, ".woff2") {
			w.Header().Set("Content-Type", "font/woff2")
		}
		s.static.ServeHTTP(w, r)
	})
}

func (s *Server) security(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Security-Policy", contentSecurityPolicy(false, false))
		// Native POST forms need a concrete Origin header for the CSRF check.
		// strict-origin also keeps callback paths and query values out of Referer.
		w.Header().Set("Referrer-Policy", "strict-origin")
		w.Header().Set("Permissions-Policy", "camera=(), microphone=(), geolocation=(), payment=(), usb=()")
		w.Header().Set("Cross-Origin-Opener-Policy", "same-origin")
		w.Header().Set("X-Frame-Options", "DENY")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		if r.Method != http.MethodGet && r.Method != http.MethodHead && r.Method != http.MethodOptions {
			if strings.EqualFold(r.Header.Get("Sec-Fetch-Site"), "cross-site") {
				http.Error(w, "cross-site request rejected", http.StatusForbidden)
				return
			}
		}
		next.ServeHTTP(w, r)
	})
}

func (s *Server) recoverer(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		defer func() {
			if recovered := recover(); recovered != nil {
				s.logger.Error("web request panicked", "method", r.Method, "pattern", r.Pattern)
				http.Error(w, "internal error", http.StatusInternalServerError)
			}
		}()
		next.ServeHTTP(w, r)
	})
}

func (s *Server) health(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = io.WriteString(w, `{"status":"ok"}`+"\n")
}

func (s *Server) home(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path != "/" {
		s.notFound(w, r)
		return
	}
	session, _ := s.currentSession(r)
	s.bindCatalogSession(r, session)
	data := s.pageData(r, session, "home", "Home", "Everything you watch. Nothing in the way.")
	if session == nil && !s.config.Demo && !s.config.CatalogPreview {
		if isSamsungTV(r.UserAgent()) && r.URL.Query().Get("sign_in") != "manual" {
			s.redirect(w, r, "/auth/device")
			return
		}
		s.render(w, r, "home", data)
		return
	}
	var home HomeResponse
	var favorites map[string]bool
	var hidden map[string]bool
	var homeErr, favoriteErr, hiddenErr error
	allowLive := true
	if s.config.Demo {
		home = demoHome(time.Now())
		favorites = map[string]bool{"demo:movie:after-rain": true}
	} else if s.config.CatalogPreview {
		home, homeErr = s.genericHome(r.Context())
		favorites = make(map[string]bool)
	} else if session != nil {
		var generic HomeResponse
		var genericErr error
		var wait sync.WaitGroup
		wait.Add(4)
		go func() { defer wait.Done(); home, homeErr = s.api.Home(r.Context(), session.AccessToken) }()
		go func() { defer wait.Done(); favorites, favoriteErr = s.favoriteSet(r.Context(), session) }()
		go func() { defer wait.Done(); hidden, hiddenErr = s.hiddenSet(r.Context(), session) }()
		go func() { defer wait.Done(); generic, genericErr = s.genericHome(r.Context()) }()
		wait.Wait()
		if genericErr == nil && homeErr == nil {
			home.Sections = append(home.Sections, generic.Sections...)
		} else if genericErr == nil && homeFeedUnavailable(homeErr) {
			home, homeErr = generic, nil
			data.Notice = "Personalized recommendations are temporarily unavailable."
		}
	} else {
		home, homeErr = s.genericHome(r.Context())
		favorites = make(map[string]bool)
	}
	if homeErr != nil {
		markUpstreamFailure(&data, homeErr, "The catalog is taking too long. Try again in a moment.")
	}
	if favoriteErr != nil {
		favorites = make(map[string]bool)
	}
	if hiddenErr != nil {
		markUpstreamFailure(&data, hiddenErr, "Hidden-channel settings are temporarily unavailable.")
		allowLive = false
	}
	data.Generation = home.CatalogGeneration
	data.Rails = homeRails(home, favorites, hidden, allowLive, s.imageFunc(session), viewerCSRF(session))
	for i := range data.Rails {
		s.stampCards(session, data.Rails[i].Cards)
	}
	setRailReturnTo(data.Rails, requestReturnTo(r, "/"))
	s.render(w, r, "home", data)
}

func homeFeedUnavailable(err error) bool {
	var upstream *APIError
	if errors.As(err, &upstream) {
		return upstream.Status == http.StatusTooManyRequests || upstream.Status >= 500
	}
	var networkError net.Error
	return !errors.Is(err, context.Canceled) && errors.As(err, &networkError)
}

func filterAndSortFavorites(items []Media, query, sortBy string) []Media {
	needle := strings.ToLower(strings.TrimSpace(query))
	filtered := make([]Media, 0, len(items))
	for _, item := range items {
		if needle != "" && !strings.Contains(strings.ToLower(item.Title()), needle) &&
			!strings.Contains(strings.ToLower(item.Genre), needle) {
			continue
		}
		filtered = append(filtered, item)
	}
	switch sortBy {
	case "name_asc":
		sort.SliceStable(filtered, func(i, j int) bool {
			return strings.ToLower(filtered[i].Title()) < strings.ToLower(filtered[j].Title())
		})
	case "newest":
		yearOf := func(m Media) int {
			if m.Presentation.Year != nil {
				return *m.Presentation.Year
			}
			if m.Year != nil {
				return *m.Year
			}
			return 0
		}
		sort.SliceStable(filtered, func(i, j int) bool {
			if filtered[i].AddedAt != nil && filtered[j].AddedAt != nil && !filtered[i].AddedAt.Equal(*filtered[j].AddedAt) {
				return filtered[i].AddedAt.After(*filtered[j].AddedAt)
			}
			return yearOf(filtered[i]) > yearOf(filtered[j])
		})
	case "rating":
		ratingOf := func(m Media) float64 {
			if m.Rating != nil {
				return *m.Rating
			}
			return -1
		}
		sort.SliceStable(filtered, func(i, j int) bool {
			return ratingOf(filtered[i]) > ratingOf(filtered[j])
		})
	}
	return filtered
}

func stripEphemeralParams(raw string, names ...string) string {
	parsed, err := url.Parse(raw)
	if err != nil || parsed.RawQuery == "" {
		return raw
	}
	values := parsed.Query()
	for _, name := range names {
		values.Del(name)
	}
	parsed.RawQuery = values.Encode()
	return parsed.String()
}

// notFound renders an unknown address inside the normal page chrome, with a way home.
func (s *Server) notFound(w http.ResponseWriter, r *http.Request) {
	session, _ := s.currentSession(r)
	data := s.pageData(r, session, "", "Page not found", "That page does not exist.")
	data.Status = http.StatusNotFound
	s.render(w, r, "notfound", data)
}

func (s *Server) genericHome(ctx context.Context) (HomeResponse, error) {
	key := catalogCacheScope(ctx)
	s.catalogMu.Lock()
	if s.genericHomeCache[key].expiresAt.After(time.Now()) {
		cached := s.genericHomeCache[key].value
		s.catalogMu.Unlock()
		return cached, nil
	}
	s.catalogMu.Unlock()
	value, err, _ := s.catalogLoads.Do("generic-home:"+key, func() (any, error) {
		s.catalogMu.Lock()
		if s.genericHomeCache[key].expiresAt.After(time.Now()) {
			cached := s.genericHomeCache[key].value
			s.catalogMu.Unlock()
			return cached, nil
		}
		s.catalogMu.Unlock()
		types := []ContentType{ContentLive, ContentMovie, ContentSeries}
		titles := []string{"Live now", "Movies", "Series"}
		sections := make([]FeedSection, len(types))
		pages := make([]MediaPage, len(types))
		errorsByType := make([]error, len(types))
		var categories []Category
		var categoryGeneration int64
		var categoryErr error
		var wait sync.WaitGroup
		wait.Add(1)
		go func() {
			defer wait.Done()
			categories, categoryGeneration, categoryErr = s.categories(ctx, "")
		}()
		for index, contentType := range types {
			wait.Add(1)
			go func(index int, contentType ContentType) {
				defer wait.Done()
				page, err := s.api.Browse(ctx, url.Values{"type": {string(contentType)}, "limit": {"12"}, "sort": {"provider_order"}})
				pages[index] = page
				errorsByType[index] = err
			}(index, contentType)
		}
		wait.Wait()
		if categoryErr != nil {
			return HomeResponse{}, categoryErr
		}
		for _, err := range errorsByType {
			if err != nil {
				return HomeResponse{Sections: sections}, err
			}
		}
		agreedGeneration := pages[0].CatalogGeneration
		for index := 1; index < len(pages); index++ {
			if pages[index].CatalogGeneration != agreedGeneration {
				return HomeResponse{}, errors.New("catalog generation changed while building home")
			}
		}
		if categoryGeneration != agreedGeneration {
			categories, categoryGeneration, categoryErr = s.categoriesAtGeneration(ctx, "", agreedGeneration)
			if categoryErr != nil {
				return HomeResponse{}, categoryErr
			}
			if categoryGeneration != agreedGeneration {
				return HomeResponse{}, errors.New("category generation changed while building home")
			}
		}
		for index, contentType := range types {
			visible := mediaVisibleInCategories(pages[index].Items, categories)
			items := make([]FeedItem, 0, len(visible))
			for itemIndex := range visible {
				media := visible[itemIndex]
				items = append(items, FeedItem{ID: media.ID, MediaID: media.ID, Kind: media.Type, Media: &media})
			}
			sections[index] = FeedSection{ID: string(contentType), Title: titles[index], Items: items}
		}
		result := HomeResponse{Sections: sections, CatalogGeneration: agreedGeneration}
		s.catalogMu.Lock()
		pruneCatalogCache(s.genericHomeCache, key, func(entry cachedHome) time.Time { return entry.expiresAt })
		s.genericHomeCache[key] = cachedHome{value: result, expiresAt: time.Now().Add(20 * time.Second)}
		s.catalogMu.Unlock()
		return result, nil
	})
	if err != nil {
		return HomeResponse{}, err
	}
	return value.(HomeResponse), nil
}

func (s *Server) browse(contentType ContentType, title, description string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		s.browsePage(w, r, contentType, strings.ToLower(title), title, description)
	}
}

func (s *Server) search(w http.ResponseWriter, r *http.Request) {
	contentType := ContentType(strings.ToUpper(strings.TrimSpace(r.URL.Query().Get("type"))))
	if contentType != "" && contentType != ContentLive && contentType != ContentMovie && contentType != ContentSeries {
		contentType = ""
	}
	s.browsePage(w, r, contentType, "search", "Search", "One query across channels, movies and series.")
}

func (s *Server) browsePage(w http.ResponseWriter, r *http.Request, contentType ContentType, active, title, description string) {
	session, ok := s.catalogViewer(w, r, active)
	if !ok {
		return
	}
	data := s.pageData(r, session, active, title, description)
	data.TVQueued = active == "search" && r.URL.Query().Get("tv") == "queued"
	data.Query = cleanSearchText(r.URL.Query().Get("q"))
	data.Type = contentType
	switch contentType {
	case ContentLive:
		data.FindHint = "Channel name or number…"
	case ContentMovie:
		data.FindHint = "Movie title…"
	case ContentSeries:
		data.FindHint = "Series title…"
	default:
		data.FindHint = "Channel, movie, or series…"
	}
	data.Sort = allowedSort(r.URL.Query().Get("sort"))
	data.CategoryID = cleanQuery(r.URL.Query().Get("category_id"), 256)
	values := url.Values{"sort": {data.Sort}}
	if data.Query != "" {
		values.Set("q", data.Query)
	}
	if data.CategoryID != "" {
		values.Set("category_id", data.CategoryID)
	}
	if contentType != "" {
		values.Set("type", string(contentType))
	}
	if cursor := cleanQuery(r.URL.Query().Get("cursor"), 2048); cursor != "" {
		values.Set("cursor", cursor)
	}
	var page MediaPage
	var categories []Category
	var categoryGeneration int64
	var favorites map[string]bool
	var hidden map[string]bool
	var pageErr, categoryErr, hiddenErr error
	var staleRestart bool
	if s.config.Demo {
		page.Items = demoBrowse(data.Query, contentType)
		categories = demoCategories(contentType)
		favorites = map[string]bool{"demo:movie:after-rain": true}
		hidden = make(map[string]bool)
	} else {
		var wait sync.WaitGroup
		wait.Add(2)
		go func() {
			defer wait.Done()
			page, pageErr = s.api.Browse(r.Context(), values)
			if apiError := new(APIError); errors.As(pageErr, &apiError) && apiError.Status == http.StatusConflict {
				values.Del("cursor")
				values.Del("catalog_generation")
				page, pageErr = s.api.Browse(r.Context(), values)
				staleRestart = pageErr == nil
			}
		}()
		go func() {
			defer wait.Done()
			categories, categoryGeneration, categoryErr = s.categories(r.Context(), contentType)
		}()
		if active == "search" && !s.config.CatalogPreview && r.Header.Get("HX-Target") != "browse-results-shell" {
			wait.Add(1)
			go func() { defer wait.Done(); data.TV = s.tvForm(r.Context(), session, "search", "") }()
		}
		if session != nil && !s.config.CatalogPreview {
			wait.Add(2)
			go func() { defer wait.Done(); favorites, _ = s.favoriteSet(r.Context(), session) }()
			go func() { defer wait.Done(); hidden, hiddenErr = s.hiddenSet(r.Context(), session) }()
		}
		wait.Wait()
		if pageErr == nil && categoryErr == nil && categoryGeneration > 0 && page.CatalogGeneration != categoryGeneration {
			// A fresh media page is authoritative. Never force it backwards to a
			// cached category generation: that turns an otherwise useful page into
			// a 409 until the category TTL expires. Refresh the small category
			// projection once and omit it if a catalog sync races us again.
			categories, categoryGeneration, categoryErr = s.categoriesAtGeneration(r.Context(), contentType, page.CatalogGeneration)
			if categoryErr == nil && categoryGeneration != page.CatalogGeneration {
				categoryErr = errors.New("category generation changed")
				categories = nil
			}
		}
	}
	if pageErr != nil {
		markUpstreamFailure(&data, pageErr, "The catalog could not be loaded.")
	}
	if categoryErr != nil {
		markUpstreamFailure(&data, categoryErr, "Category visibility could not be loaded.")
		page.Items = nil
		page.NextCursor = ""
	}
	if hiddenErr != nil {
		markUpstreamFailure(&data, hiddenErr, "Hidden-channel settings are temporarily unavailable.")
		page.Items = nil
		page.NextCursor = ""
	}
	returnTo := requestReturnTo(r, "/")
	if staleRestart {
		data.Notice = "The catalog changed, so results restarted from the first page."
		clean := "/" + active
		if encoded := values.Encode(); encoded != "" {
			clean += "?" + encoded
		}
		returnTo = clean
		if strings.EqualFold(r.Header.Get("HX-Request"), "true") {
			w.Header().Set("HX-Replace-Url", clean)
		}
	}
	if favorites == nil {
		favorites = make(map[string]bool)
	}
	if !s.config.Demo && pageErr == nil && categoryErr == nil && hiddenErr == nil {
		// Preserve the API cursor from this one bounded page. Synchronously
		// walking more pages to replace hidden rows doubles LIVE latency and,
		// because the advanced cursor skips every appended row, can lose items.
		for index := range page.Items {
			if hidden[page.Items[index].ID] {
				page.Items[index].Hidden = true
			}
		}
	}
	page.Items = mediaVisibleInCategories(page.Items, categories)
	data.Categories = visibleCategories(categories)
	data.Cards = mediaCards(page.Items, favorites, s.imageFunc(session), viewerCSRF(session))
	if data.Query != "" && !values.Has("cursor") {
		data.Suggestions = browseSuggestions(active, data.Query, values, data.Cards)
	}
	if active == "search" && data.Query != "" {
		for i := range data.Cards {
			data.Cards[i].Activity = &feedActivity{MediaID: data.Cards[i].ID, Open: "search_selection"}
		}
		s.stampCards(session, data.Cards)
	}
	setCardReturnTo(data.Cards, returnTo)
	prioritizeBrowseArtwork(data.Cards)
	data.NextCursor = page.NextCursor
	data.Generation = page.CatalogGeneration
	if values.Has("cursor") {
		firstPage := cloneValues(values)
		firstPage.Del("cursor")
		data.BrowseFirstURL = "/" + active + "?" + firstPage.Encode()
	}
	if page.NextCursor != "" {
		nextPage := cloneValues(values)
		nextPage.Set("cursor", page.NextCursor)
		data.BrowseNextURL = "/" + active + "?" + nextPage.Encode()
	}
	s.render(w, r, "browse", data)
}
func (s *Server) sports(w http.ResponseWriter, r *http.Request) {
	session, ok := s.catalogViewer(w, r, "sports")
	if !ok {
		return
	}
	data := s.pageData(r, session, "sports", "Sport", "Live and upcoming football fixtures.")
	now := time.Now()
	var fixtures FootballPage
	var hidden map[string]bool
	var fixturesErr, hiddenErr error
	if s.config.Demo {
		fixtures = demoFixtures(now)
	} else {
		window := now.UTC().Truncate(5 * time.Minute)
		if session != nil && !s.config.CatalogPreview {
			var wait sync.WaitGroup
			wait.Add(2)
			go func() {
				defer wait.Done()
				fixtures, fixturesErr = s.fixtures(r.Context(), window.Add(-24*time.Hour), window.Add(7*24*time.Hour))
			}()
			go func() { defer wait.Done(); hidden, hiddenErr = s.hiddenSet(r.Context(), session) }()
			wait.Wait()
		} else {
			fixtures, fixturesErr = s.fixtures(r.Context(), window.Add(-24*time.Hour), window.Add(7*24*time.Hour))
		}
	}
	if fixturesErr != nil {
		markUpstreamFailure(&data, fixturesErr, "Fixtures are temporarily unavailable.")
	}
	if hiddenErr != nil {
		data.Error = "Hidden-channel settings are temporarily unavailable."
		data.Status = http.StatusServiceUnavailable
	}
	visible := make([]FootballFixture, 0, len(fixtures.Items))
	leagues := make(map[string]FixtureLeague)
	for _, fixture := range fixtures.Items {
		if !fixture.KickoffAt.Add(3 * time.Hour).After(now) {
			continue
		}
		visible = append(visible, fixture)
		id := fixtureLeagueKey(fixture)
		name := strings.TrimSpace(fixture.League)
		if name == "" {
			name = "Football"
		}
		league := leagues[id]
		if league.Name == "" || name < league.Name {
			league.ID, league.Name = id, name
		}
		league.Count++
		leagues[id] = league
	}
	for _, league := range leagues {
		data.FixtureLeagues = append(data.FixtureLeagues, league)
	}
	sort.Slice(data.FixtureLeagues, func(i, j int) bool {
		left, right := data.FixtureLeagues[i], data.FixtureLeagues[j]
		if strings.EqualFold(left.Name, right.Name) {
			return left.ID < right.ID
		}
		return strings.ToLower(left.Name) < strings.ToLower(right.Name)
	})
	data.FixtureLeague = cleanQuery(r.URL.Query().Get("league"), 512)
	if _, found := leagues[data.FixtureLeague]; !found {
		data.FixtureLeague = ""
	}
	if data.FixtureLeague != "" {
		filtered := visible[:0]
		for _, fixture := range visible {
			if fixtureLeagueKey(fixture) == data.FixtureLeague {
				filtered = append(filtered, fixture)
			}
		}
		visible = filtered
	}
	sort.SliceStable(visible, func(left, right int) bool {
		if visible[left].KickoffAt.Equal(visible[right].KickoffAt) {
			return visible[left].ID < visible[right].ID
		}
		return visible[left].KickoffAt.Before(visible[right].KickoffAt)
	})
	const pageSize = 40
	data.FixtureTotal = len(visible)
	data.FixturePage, _ = strconv.Atoi(r.URL.Query().Get("page"))
	lastPage := max(1, (len(visible)+pageSize-1)/pageSize)
	data.FixturePage = min(max(1, data.FixturePage), lastPage)
	pageHref := func(page int) string {
		values := url.Values{"page": {strconv.Itoa(page)}}
		if data.FixtureLeague != "" {
			values.Set("league", data.FixtureLeague)
		}
		return "/sports?" + values.Encode()
	}
	if data.FixturePage > 1 {
		data.FixturePrev = pageHref(data.FixturePage - 1)
	}
	if data.FixturePage < lastPage {
		data.FixtureNext = pageHref(data.FixturePage + 1)
	}
	start := (data.FixturePage - 1) * pageSize
	for _, fixture := range visible[start:min(start+pageSize, len(visible))] {
		view := FixtureView{ID: fixture.ID, League: fixture.League, Teams: fixture.HomeTeam + " vs " + fixture.AwayTeam, Kickoff: fixture.KickoffAt.Local().Format("Mon 2 Jan · 15:04")}
		if hiddenErr == nil {
			for _, channel := range fixture.Channels {
				if hidden[channel.ChannelID] {
					continue
				}
				view.Channel = channel.Name
				view.Href = "/watch/" + url.PathEscape(channel.ChannelID)
				break
			}
		}
		view.Live = now.After(fixture.KickoffAt.Add(-15*time.Minute)) && now.Before(fixture.KickoffAt.Add(3*time.Hour))
		data.Fixtures = append(data.Fixtures, view)
	}
	s.render(w, r, "sports", data)
}

func fixtureLeagueKey(fixture FootballFixture) string {
	if id := strings.TrimSpace(fixture.LeagueID); id != "" {
		return "id:" + id
	}
	return "name:" + strings.ToLower(strings.TrimSpace(fixture.League))
}

func (s *Server) fixtures(ctx context.Context, from, to time.Time) (FootballPage, error) {
	key := catalogCacheScope(ctx) + ":" + from.UTC().Format(time.RFC3339Nano) + ":" + to.UTC().Format(time.RFC3339Nano)
	now := time.Now()
	s.catalogMu.Lock()
	if s.fixtureCache[key].expiresAt.After(now) {
		cached := cloneFootballPage(s.fixtureCache[key].value)
		s.catalogMu.Unlock()
		return cached, nil
	}
	s.catalogMu.Unlock()
	value, err, _ := s.catalogLoads.Do("fixtures:"+key, func() (any, error) {
		now := time.Now()
		s.catalogMu.Lock()
		if s.fixtureCache[key].expiresAt.After(now) {
			cached := cloneFootballPage(s.fixtureCache[key].value)
			s.catalogMu.Unlock()
			return cached, nil
		}
		s.catalogMu.Unlock()
		page, err := s.api.Fixtures(ctx, from, to)
		if err != nil {
			return FootballPage{}, err
		}
		s.catalogMu.Lock()
		pruneCatalogCache(s.fixtureCache, key, func(entry cachedFixtures) time.Time { return entry.expiresAt })
		s.fixtureCache[key] = cachedFixtures{value: cloneFootballPage(page), expiresAt: now.Add(30 * time.Second)}
		s.catalogMu.Unlock()
		return page, nil
	})
	if err != nil {
		return FootballPage{}, err
	}
	return cloneFootballPage(value.(FootballPage)), nil
}

func cloneFootballPage(page FootballPage) FootballPage {
	page.Items = append([]FootballFixture(nil), page.Items...)
	return page
}

func guideURL(query, cursor, channel string) string {
	values := url.Values{}
	if query != "" {
		values.Set("q", query)
	}
	if cursor != "" {
		values.Set("cursor", cursor)
	}
	if channel != "" {
		values.Set("channel", channel)
	}
	if len(values) == 0 {
		return "/guide"
	}
	return "/guide?" + values.Encode()
}

func parseStrictInt(raw string, minimum int) (string, bool) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return "", false
	}
	value, err := strconv.Atoi(trimmed)
	if err != nil || value < minimum || strconv.Itoa(value) != trimmed {
		return "", false
	}
	return trimmed, true
}

func appendSeriesContext(destination, rawSeason, rawPage string) string {
	var extra []string
	if season, ok := parseStrictInt(rawSeason, 0); ok {
		extra = append(extra, "season="+season)
	}
	if page, ok := parseStrictInt(rawPage, 2); ok {
		extra = append(extra, "episode_page="+page)
	}
	if len(extra) == 0 {
		return destination
	}
	sep := "?"
	if strings.Contains(destination, "?") {
		sep = "&"
	}
	return destination + sep + strings.Join(extra, "&")
}

func (s *Server) guide(w http.ResponseWriter, r *http.Request) {
	session, ok := s.catalogViewer(w, r, "guide")
	if !ok {
		return
	}
	data := s.pageData(r, session, "guide", "Guide", "A focused schedule for the selected channel.")
	data.GuideQuery = cleanSearchText(r.URL.Query().Get("q"))
	cursor := cleanQuery(r.URL.Query().Get("cursor"), 2048)
	selected := cleanQuery(r.URL.Query().Get("channel"), 512)
	var channels []Media
	seenOnPage := make(map[string]bool)
	var nextCursor string
	var staleRestart bool
	if s.config.Demo {
		channels = demoBrowse(data.GuideQuery, ContentLive)
		for _, channel := range channels {
			seenOnPage[channel.ID] = true
		}
	} else {
		values := url.Values{"type": {string(ContentLive)}, "sort": {"provider_order"}, "limit": {"30"}}
		if data.GuideQuery != "" {
			values.Set("q", data.GuideQuery)
		}
		if cursor != "" {
			values.Set("cursor", cursor)
		}
		page, pageErr := s.api.Browse(r.Context(), cloneValues(values))
		if apiError := new(APIError); errors.As(pageErr, &apiError) && apiError.Status == http.StatusConflict && cursor != "" {
			cursor = ""
			values.Del("cursor")
			page, pageErr = s.api.Browse(r.Context(), cloneValues(values))
			staleRestart = pageErr == nil
		}
		if pageErr != nil {
			markUpstreamFailure(&data, pageErr, "Live channels are temporarily unavailable.")
			selected = ""
		} else {
			for _, channel := range page.Items {
				seenOnPage[channel.ID] = true
			}
			nextCursor = page.NextCursor
			if hasCategorizedMedia(page.Items) {
				categories, generation, categoryErr := s.categoriesAtGeneration(r.Context(), ContentLive, page.CatalogGeneration)
				if categoryErr != nil || generation != page.CatalogGeneration {
					if categoryErr == nil {
						categoryErr = errors.New("category generation changed")
					}
					markUpstreamFailure(&data, categoryErr, "Channel visibility could not be loaded.")
					selected = ""
					nextCursor = ""
				} else {
					channels = mediaVisibleInCategories(page.Items, categories)
				}
			} else {
				channels = page.Items
			}
		}
	}
	var hidden map[string]bool
	if session != nil && !s.config.Demo && !s.config.CatalogPreview {
		var hiddenErr error
		hidden, hiddenErr = s.hiddenSet(r.Context(), session)
		if hiddenErr != nil {
			markUpstreamFailure(&data, hiddenErr, "Channel visibility could not be loaded.")
			channels = nil
			selected = ""
			nextCursor = ""
		}
	}
	for _, channel := range channels {
		if channel.Active && !channel.Locked && !channel.Hidden && !hidden[channel.ID] {
			data.Cards = append(data.Cards, Card{ID: channel.ID, Title: channel.Title()})
		}
	}
	allowed := make(map[string]bool, len(data.Cards))
	for _, channel := range data.Cards {
		allowed[channel.ID] = true
	}
	if data.Error == "" {
		if staleRestart {
			data.Notice = "The catalog changed, so channels restarted from the first page."
		}
		data.GuideCursor = cursor
		if cursor != "" {
			data.BrowseFirstURL = guideURL(data.GuideQuery, "", "")
		}
		if nextCursor != "" {
			data.BrowseNextURL = guideURL(data.GuideQuery, nextCursor, "")
		}
		if selected == "" && len(data.Cards) > 0 {
			selected = data.Cards[0].ID
		} else if selected != "" && !allowed[selected] {
			if seenOnPage[selected] || hidden[selected] {
				data.Status = http.StatusNotFound
				data.Error = "That channel is unavailable."
				selected = ""
			} else if direct, err := s.getMedia(r.Context(), selected); err != nil {
				if upstreamResponseStatus(err) == http.StatusNotFound {
					data.Status = http.StatusNotFound
					data.Error = "That channel is unavailable."
				} else {
					markUpstreamFailure(&data, err, "Channel visibility could not be loaded.")
				}
				selected = ""
			} else if direct.Type != ContentLive {
				data.Status = http.StatusNotFound
				data.Error = "That channel is unavailable."
				selected = ""
			} else if eligErr := s.ensureEligible(r.Context(), session, direct); eligErr != nil {
				if errors.Is(eligErr, errMediaUnavailable) {
					data.Status = http.StatusNotFound
					data.Error = "That channel is unavailable."
				} else {
					markUpstreamFailure(&data, eligErr, "Channel visibility could not be loaded.")
				}
				selected = ""
			} else {
				data.Cards = append([]Card{{ID: direct.ID, Title: direct.Title()}}, data.Cards...)
			}
		}
		if strings.EqualFold(r.Header.Get("HX-Request"), "true") {
			if staleRestart {
				w.Header().Set("HX-Replace-Url", guideURL(data.GuideQuery, "", selected))
			} else if r.Header.Get("HX-Trigger") == "guide-search" {
				w.Header().Set("HX-Replace-Url", guideURL(data.GuideQuery, "", ""))
			}
		}
	}
	data.SelectedChannel = selected
	if selected != "" {
		escaped := url.PathEscape(selected)
		data.SelectedChannelWatch = "/watch/" + escaped
		data.SelectedChannelDetails = "/media/" + escaped
		var programs []Program
		if s.config.Demo {
			programs = demoPrograms(selected, time.Now())
		} else {
			var programsErr error
			programs, programsErr = s.api.Programs(r.Context(), selected, time.Now().Add(-12*time.Hour), time.Now().Add(12*time.Hour))
			if programsErr != nil && data.Error == "" {
				markUpstreamFailure(&data, programsErr, "The schedule is temporarily unavailable.")
			}
		}
		data.Programs = programViews(programs, time.Local)
	}
	s.render(w, r, "guide", data)
}

func (s *Server) favorites(w http.ResponseWriter, r *http.Request) {
	session, ok := s.requireSession(w, r, "favorites")
	if !ok {
		return
	}
	data := s.pageData(r, session, "favorites", "Favorites", "Your saved channels, movies and series.")
	data.Query = cleanSearchText(r.URL.Query().Get("q"))
	data.Sort = allowedSort(r.URL.Query().Get("sort"))
	data.FindHint = "Filter favorites…"
	if s.config.CatalogPreview {
		data.Notice = "Favorites are unavailable in this preview. Account changes are disabled."
	}
	var favorites []Favorite
	var hidden map[string]bool
	var favoritesErr, hiddenErr error
	if s.config.Demo {
		items := demoMedia()[:5]
		for index := range items {
			media := items[index]
			favorites = append(favorites, Favorite{MediaID: media.ID, Media: &media})
		}
	} else if !s.config.CatalogPreview {
		var wait sync.WaitGroup
		wait.Add(2)
		go func() { defer wait.Done(); favorites, favoritesErr = s.api.Favorites(r.Context(), session.AccessToken) }()
		go func() { defer wait.Done(); hidden, hiddenErr = s.hiddenSet(r.Context(), session) }()
		wait.Wait()
	}
	if favoritesErr != nil {
		markUpstreamFailure(&data, favoritesErr, "Favorites are temporarily unavailable.")
	}
	if hiddenErr != nil {
		data.Error = "Hidden-channel settings are temporarily unavailable."
		data.Status = http.StatusServiceUnavailable
		favorites = nil
	}
	allItems := make([]Media, 0, len(favorites))
	items := make([]Media, 0, len(favorites))
	set := make(map[string]bool, len(favorites))
	for _, favorite := range favorites {
		set[favorite.MediaID] = true
		if favorite.Media != nil {
			allItems = append(allItems, *favorite.Media)
		}
		if favorite.Media != nil && !hidden[favorite.MediaID] && !hidden[favorite.Media.ID] {
			items = append(items, *favorite.Media)
		}
	}
	if !s.config.Demo && !s.config.CatalogPreview && favoritesErr == nil && hiddenErr == nil && len(allItems) > 0 {
		generation, consistent := commonMediaGeneration(allItems)
		if !consistent {
			markUpstreamFailure(&data, errors.New("favorite media generations differ"), "Favorite visibility could not be loaded.")
			items = nil
		} else if hasCategorizedMedia(allItems) {
			categories, categoryGeneration, categoryErr := s.categoriesForMediaGeneration(r.Context(), "", generation)
			if categoryErr != nil || (generation > 0 && categoryGeneration != generation) {
				if categoryErr == nil {
					categoryErr = errors.New("category generation changed")
				}
				markUpstreamFailure(&data, categoryErr, "Favorite visibility could not be loaded.")
				items = nil
			} else {
				items = mediaVisibleInCategories(items, categories)
			}
		}
	}
	items = filterAndSortFavorites(items, data.Query, data.Sort)
	data.Cards = mediaCards(items, set, s.imageFunc(session), session.CSRF)
	setCardReturnTo(data.Cards, requestReturnTo(r, "/favorites"))
	for index := range data.Cards {
		data.Cards[index].FavoriteContext = "favorites"
	}
	s.render(w, r, "browse", data)
}

func (s *Server) recordings(w http.ResponseWriter, r *http.Request) {
	session, _ := s.currentSession(r)
	s.render(w, r, "recordings", s.pageData(r, session, "recordings", "Recordings", "Server-owned recording jobs."))
}

func (s *Server) details(w http.ResponseWriter, r *http.Request) {
	session, ok := s.catalogViewer(w, r, "")
	if !ok {
		return
	}
	id := r.PathValue("id")
	data := s.pageData(r, session, "", "Details", "Title details and episodes.")
	data.TVQueued = r.URL.Query().Get("tv") == "queued"
	media, err := s.getMedia(r.Context(), id)
	if err != nil {
		markUpstreamFailure(&data, err, "That title is unavailable.")
		s.render(w, r, "details", data)
		return
	}
	if err := s.ensureEligible(r.Context(), session, media); err != nil {
		data.Status = http.StatusNotFound
		s.render(w, r, "details", data)
		return
	}
	view := mediaView(media, s.imageFunc(session)(media))
	if (len(media.copyIDs()) > 1 && !media.ExactWork.Root.Locked) || (s.config.Demo && demoOtherSource(media.ID) != "") {
		view.SourcesHref = "/media/" + url.PathEscape(media.ID) + "/sources"
	}
	view.ReturnTo = stripEphemeralParams(requestReturnTo(r, "/media/"+url.PathEscape(media.ID)), "rated", "tv")
	switch media.Type {
	case ContentLive:
		view.SectionHref, view.SectionLabel = "/live", "Live TV"
	case ContentMovie:
		view.SectionHref, view.SectionLabel = "/movies", "Movies"
	case ContentSeries:
		view.SectionHref, view.SectionLabel = "/series", "Series"
	}
	var episodeProgress map[string]PlaybackState
	if session != nil && session.CSRF != "" {
		var favorites map[string]bool
		var progress PlaybackState
		var progressFound bool
		var wait sync.WaitGroup
		if !s.config.CatalogPreview && !s.config.Demo {
			action := "play"
			if media.Type == ContentSeries {
				action = "details"
			}
			wait.Add(1)
			go func() { defer wait.Done(); data.TV = s.tvForm(r.Context(), session, action, media.ID) }()
		}
		wait.Add(2)
		go func() { defer wait.Done(); favorites, _ = s.favoriteSet(r.Context(), session) }()
		go func() {
			defer wait.Done()
			if media.Type == ContentSeries {
				if !s.config.Demo && !s.config.CatalogPreview {
					if states, progressErr := s.progressSet(r.Context(), session); progressErr == nil {
						episodeProgress = states
						progress, progressFound = states[media.ID]
					}
				}
				return
			}
			progress, progressFound, _ = s.progressForMedia(r.Context(), session, media.ID)
		}()
		wait.Wait()
		view.CSRF = session.CSRF
		if !s.config.Demo && !s.config.CatalogPreview && (media.Type == ContentMovie || media.Type == ContentSeries) {
			view.RatingURL = "/actions/rate/" + url.PathEscape(media.ID)
		}
		view.Favorite = favorites[media.ID]
		view.FavoriteURL = "/actions/favorite/" + url.PathEscape(media.ID)
		if media.Type == ContentLive {
			view.HideURL = "/actions/hide/" + url.PathEscape(media.ID)
		}
		if progressFound && !progress.Completed && !progress.Removed && progress.PositionMS > 0 {
			view.HasResume = true
			if data.TV != nil && media.Type == ContentMovie && progress.PositionMS <= 604800000 {
				data.TV.PositionMS = progress.PositionMS
			}
			view.StartHref = view.WatchHref + "?start=1"
		}
		if media.Type == ContentMovie && media.DurationMS != nil && *media.DurationMS > 0 {
			view.WatchedURL = "/actions/watched/" + url.PathEscape(media.ID)
		}
	}
	switch rated := r.URL.Query().Get("rated"); rated {
	case "loved_it", "liked_it", "not_my_thing":
		view.Rated = rated
		data.Notice = "Rating saved."
	case "clear_rating":
		data.Notice = "Rating cleared."
	case "1":
		data.Notice = "Rating saved."
	}
	if r.URL.Query().Has("rated") && strings.EqualFold(r.Header.Get("HX-Request"), "true") {
		w.Header().Set("HX-Replace-Url", requestReturnTo(r, "/media/"+url.PathEscape(media.ID)))
	}
	data.Title = view.Title
	data.Media = &view
	if media.Type == ContentSeries {
		var episodes []Episode
		var episodesErr error
		if !s.config.Demo {
			episodes, episodesErr = s.api.Episodes(r.Context(), media.ID)
		} else {
			episodes = demoEpisodes(media)
		}
		if episodesErr != nil {
			markUpstreamFailure(&data, episodesErr, "Episodes could not be loaded. Try again in a moment.")
			episodes = nil
		}
		rawSeason := r.URL.Query().Get("season")
		_, data.HasSeasonParam = parseStrictInt(rawSeason, 0)
		data.Episodes, data.Seasons, data.SelectedSeason, data.SelectedEpisodePage, data.EpisodePrev, data.EpisodeNext = episodePageViewsWithProgress(
			episodes, media.ID, rawSeason, r.URL.Query().Get("episode_page"), episodeProgress, s.imageFunc(session),
		)
	}
	s.render(w, r, "details", data)
}

func (s *Server) watch(w http.ResponseWriter, r *http.Request) {
	session, ok := s.requireSession(w, r, "")
	if !ok {
		return
	}
	direct := !s.config.Demo && !s.config.CatalogPreview
	if direct && strings.EqualFold(r.Header.Get("HX-Request"), "true") {
		// A fragment cannot install the media policy for a new document.
		s.redirect(w, r, r.URL.RequestURI())
		return
	}
	id := r.PathValue("id")
	data := s.pageData(r, session, "", "Player", "OpenIPTV player.")
	media, episode, err := s.playable(r.Context(), session, id, r.URL.Query().Get("series"))
	if err != nil {
		markUpstreamFailure(&data, err, "That stream is unavailable.")
		s.render(w, r, "player", data)
		return
	}
	title, streamURL, headers, kind, poster := media.Title(), media.StreamURL, media.Headers, media.Type, s.imageFunc(session)(media)
	duration := int64(0)
	segments := media.Segments
	if episode != nil {
		title, streamURL, headers, kind = episode.Name, episode.StreamURL, episode.Headers, ContentEpisode
		poster = s.imageFunc(session)(Media{ID: episode.ID, LogoURL: episode.ImageURL, StreamURL: episode.StreamURL, Headers: episode.Headers})
		segments = episode.Segments
		if episode.DurationMS != nil {
			duration = *episode.DurationMS
		}
	} else if media.DurationMS != nil {
		duration = *media.DurationMS
	}
	delivery := deliveryMode(streamURL, media.ContainerExtension)
	if episode != nil {
		delivery = deliveryMode(streamURL, episode.ContainerExtension)
	} else if s.config.CatalogPreview && media.Metadata["xtream:direct_source"] == "" {
		streamURL, delivery = browserPlaybackSource(streamURL, media.Type, media.ContainerExtension)
	}
	detailsHref := "/media/" + url.PathEscape(media.ID)
	rawSeason := r.URL.Query().Get("season")
	_, hasSeason := parseStrictInt(rawSeason, 0)
	if episode != nil && hasSeason {
		detailsHref = appendSeriesContext(detailsHref, rawSeason, r.URL.Query().Get("episode_page"))
	}
	player := &PlayerView{ID: id, Title: title, Kind: kind, Poster: poster, DetailsHref: detailsHref, CSRF: session.CSRF, DurationMS: duration, Live: kind == ContentLive, Segments: segments, Delivery: delivery}
	if !s.config.Demo && !s.config.CatalogPreview && (kind == ContentMovie || kind == ContentEpisode) {
		player.PreferencesURL = "/actions/preferences/" + url.PathEscape(id)
	}
	if !direct && !player.Live {
		w.Header().Set("Content-Security-Policy", contentSecurityPolicy(false, true))
	}
	if episode != nil {
		var siblings []Episode
		if s.config.Demo {
			siblings = demoEpisodes(media)
		} else {
			listCtx, cancel := context.WithTimeout(r.Context(), 1500*time.Millisecond)
			siblings, _ = s.api.Episodes(listCtx, media.ID)
			cancel()
		}
		prev, prevPage, next, nextPage := episodeNeighbors(siblings, episode.ID, media.ProviderID, !s.config.Demo)
		if prev != nil {
			player.PrevEpisodeHref = episodeWatchHref(media.ID, prev.ID, prev.SeasonNumber, hasSeason || prev.SeasonNumber > 0, prevPage)
			player.PrevEpisodeLabel = episodeNavLabel(*prev)
		}
		if next != nil {
			player.NextEpisodeHref = episodeWatchHref(media.ID, next.ID, next.SeasonNumber, hasSeason || next.SeasonNumber > 0, nextPage)
			player.NextEpisodeLabel = episodeNavLabel(*next)
		}
	}
	data.Title, data.Player = title, player
	if streamURL != "" && !s.config.Demo {
		if direct {
			if err := s.prepareBrowserPlayer(w, session, player, media, episode); err != nil {
				data.Player, data.Error = nil, err.Error()
			}
		} else {
			// The local preview uses a shared operator catalog. Only opaque handles
			// are safe to return to its synthetic session.
			handle, issueErr := s.tickets.Issue(StreamTicket{Subject: session.ID, URL: streamURL, Headers: headers, MediaID: id, ExpiresAt: capTicketExpiry(session.ExpiresAt)})
			if issueErr != nil {
				data.Player, data.Error = nil, "The stream could not be prepared."
			} else {
				player.Source = "/stream/" + handle
			}
		}
		if data.Player != nil && player.NativeHref == "" && kind != ContentLive && r.URL.Query().Get("start") != "1" {
			player.PositionMS = s.resumePosition(r.Context(), session, id)
		}
	}
	s.render(w, r, "player", data)
}

func (s *Server) providers(w http.ResponseWriter, r *http.Request) {
	session, ok := s.requireSession(w, r, "settings")
	if !ok {
		return
	}
	data := s.pageData(r, session, "settings", "Providers", "Manage content providers.")
	data.IdempotencyKey = uuidV4()
	if retryKey := r.URL.Query().Get("idempotency_key"); isUUIDV4(retryKey) {
		data.IdempotencyKey = retryKey
	}
	if s.config.Demo {
		data.Providers = []ProviderView{{ID: "demo-provider", DisplayName: "Demo catalog", Kind: "catalog_server", Endpoint: "https://catalog.example", Revision: 1, Updated: "today"}}
	} else if s.config.CatalogPreview {
		data.Providers = []ProviderView{{ID: "live-catalog", DisplayName: "Catalog preview", Kind: "catalog_server", Endpoint: s.config.CatalogURL, Revision: 1, Updated: "live"}}
		data.Notice = "Account changes are disabled in the live catalog preview."
	} else {
		bootstrap, err := s.api.Bootstrap(r.Context(), session.AccessToken)
		if err != nil {
			markUpstreamFailure(&data, err, "Providers could not be loaded.")
		} else {
			data.Providers = providerViews(bootstrap.Providers)
		}
	}
	if notice := cleanQuery(r.URL.Query().Get("notice"), 160); notice != "" {
		data.Notice = notice
	}
	s.render(w, r, "providers", data)
}

func (s *Server) providerSelect(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validMutation(w, r)
	if !ok {
		return
	}
	if s.config.Demo || s.config.CatalogPreview {
		s.redirect(w, r, "/providers")
		return
	}
	provider, _, err := s.api.Provider(r.Context(), session.AccessToken, r.PathValue("id"))
	if err != nil {
		s.mutationError(w, r, "Provider is unavailable.", upstreamResponseStatus(err))
		return
	}
	if provider.Kind != "xtream" && provider.Kind != "catalog_server" {
		s.mutationError(w, r, "Managed catalogs currently support Xtream providers.", http.StatusUnprocessableEntity)
		return
	}
	if !s.rotateProviderSession(w, r, session, provider.ID) {
		return
	}
	s.redirect(w, r, "/")
}

// Provider edits can change the automatically selected source too. Rotating
// retires all old cache loads and tickets before any new source is rendered.
func (s *Server) rotateProviderSession(w http.ResponseWriter, r *http.Request, session *Session, providerID string) bool {
	return s.rotateViewerSession(w, r, session, providerID, session.ViewerProfileID)
}

func (s *Server) rotateViewerSession(w http.ResponseWriter, r *http.Request, session *Session, providerID, profileID string) bool {
	next := *session
	next.ViewerProfileID = profileID
	var err error
	next.ID, err = randomToken(32)
	if err != nil {
		s.mutationError(w, r, "Your selection could not be saved.", http.StatusServiceUnavailable)
		return false
	}
	next.CSRF, err = randomToken(24)
	if err != nil {
		s.mutationError(w, r, "Your selection could not be saved.", http.StatusServiceUnavailable)
		return false
	}
	next.CatalogProviderID = providerID
	if err := s.sessions.Create(r.Context(), next); err != nil {
		s.mutationError(w, r, "Your selection could not be saved.", http.StatusServiceUnavailable)
		return false
	}
	if err := s.sessions.Delete(r.Context(), session.ID); err != nil {
		_ = s.sessions.Delete(r.Context(), next.ID)
		s.mutationError(w, r, "Your selection could not be saved.", http.StatusServiceUnavailable)
		return false
	}
	s.tickets.RevokeSubject(session.ID)
	s.clearSessionCaches(session.ID)
	setSessionCookie(w, next.ID, next.ExpiresAt, s.config.CookieSecure, s.config.SessionKey)
	return true
}

func (s *Server) providerCreate(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validMutation(w, r)
	if !ok {
		return
	}
	if s.config.Demo || s.config.CatalogPreview {
		s.redirect(w, r, "/providers?notice=Preview+mode+does+not+save+providers")
		return
	}
	provider := providerFromForm(r)
	key := r.FormValue("idempotency_key")
	if !isUUIDV4(key) {
		s.mutationError(w, r, "Invalid provider form.", http.StatusBadRequest)
		return
	}
	if err := s.api.CreateProvider(r.Context(), session.AccessToken, key, provider); err != nil {
		query := url.Values{
			"notice":          {"Provider outcome is uncertain; retry the same values"},
			"idempotency_key": {key},
		}
		s.redirect(w, r, "/providers?"+query.Encode())
		return
	}
	if !s.rotateProviderSession(w, r, session, session.CatalogProviderID) {
		return
	}
	s.redirect(w, r, "/providers?notice=Provider+connected")
}

func (s *Server) providerUpdate(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validMutation(w, r)
	if !ok {
		return
	}
	if s.config.Demo || s.config.CatalogPreview {
		s.redirect(w, r, "/providers?notice=Preview+mode+does+not+save+providers")
		return
	}
	current, etag, err := s.api.Provider(r.Context(), session.AccessToken, r.PathValue("id"))
	if err != nil {
		s.redirect(w, r, "/providers?notice=Provider+could+not+be+loaded")
		return
	}
	// Blank secret inputs mean “keep current”; no existing credential is ever
	// rendered into the form or returned to browser code.
	if value := strings.TrimSpace(r.FormValue("display_name")); value != "" {
		current.DisplayName = value
	}
	if value := strings.TrimSpace(r.FormValue("endpoint")); value != "" {
		current.Secret.Endpoint = value
	}
	if value := r.FormValue("username"); value != "" {
		current.Secret.Username = value
	}
	if value := r.FormValue("password"); value != "" {
		current.Secret.Password = value
	}
	if err := s.api.UpdateProvider(r.Context(), session.AccessToken, current, etag); err != nil {
		s.redirect(w, r, "/providers?notice=Provider+changed+elsewhere%3B+reload+and+retry")
		return
	}
	if !s.rotateProviderSession(w, r, session, session.CatalogProviderID) {
		return
	}
	s.redirect(w, r, "/providers?notice=Provider+updated")
}

func (s *Server) providerDelete(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validMutation(w, r)
	if !ok {
		return
	}
	if s.config.Demo || s.config.CatalogPreview {
		s.redirect(w, r, "/providers?notice=Preview+mode+does+not+remove+providers")
		return
	}
	if !s.config.Demo && !s.config.CatalogPreview {
		revision, err := strconv.ParseInt(r.FormValue("revision"), 10, 64)
		if err != nil || revision < 1 {
			s.mutationError(w, r, "Invalid provider revision.", http.StatusBadRequest)
			return
		}
		if err := s.api.DeleteProvider(r.Context(), session.AccessToken, r.PathValue("id"), fmt.Sprintf(`"%d"`, revision)); err != nil {
			s.redirect(w, r, "/providers?notice=Provider+could+not+be+removed")
			return
		}
	}
	selected := session.CatalogProviderID
	if selected == r.PathValue("id") {
		selected = ""
	}
	if !s.rotateProviderSession(w, r, session, selected) {
		return
	}
	s.redirect(w, r, "/providers?notice=Provider+removed")
}

func (s *Server) settings(w http.ResponseWriter, r *http.Request) {
	session, _ := s.currentSession(r)
	data := s.pageData(r, session, "settings", "Settings", "OpenIPTV settings.")
	if session != nil && !s.config.Demo && !s.config.CatalogPreview {
		var err error
		data.Profiles, err = s.viewerProfiles(r, session)
		if err != nil {
			markUpstreamFailure(&data, err, "Couldn’t load your profiles. Reload to try again.")
		}
		data.ActiveProfile = session.ViewerProfileID
		if data.ActiveProfile == "" {
			data.ActiveProfile = "default"
		}
	}
	s.render(w, r, "settings", data)
}

func (s *Server) favoriteMutation(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validMutation(w, r)
	if !ok {
		return
	}
	id := r.PathValue("id")
	seriesID := cleanQuery(r.FormValue("series"), 512)
	var boundEpisode *Episode
	media, mediaErr := s.getMedia(r.Context(), id)
	if mediaErr != nil {
		if seriesID == "" {
			s.mutationError(w, r, "This title is unavailable.", http.StatusNotFound)
			return
		}
		_, episode, err := s.playable(r.Context(), session, id, seriesID)
		if err != nil || episode == nil {
			s.mutationError(w, r, "This title is unavailable.", http.StatusNotFound)
			return
		}
		// Episodes are exposed through their parent series, while the account
		// favorites endpoint currently accepts catalog media rows. Do not claim
		// a mutation that the account service cannot persist.
		if strings.EqualFold(r.Header.Get("HX-Request"), "true") {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		s.redirect(w, r, safeFormReturnTo(r, "/favorites"))
		return
	}
	if media.Type == ContentEpisode {
		if seriesID == "" {
			s.mutationError(w, r, "This title is unavailable.", http.StatusNotFound)
			return
		}
		_, episode, err := s.playable(r.Context(), session, id, seriesID)
		if err != nil || episode == nil {
			s.mutationError(w, r, "This title is unavailable.", http.StatusNotFound)
			return
		}
		boundEpisode = episode
	}
	if err := s.ensureEligible(r.Context(), session, media); err != nil {
		s.mutationError(w, r, "This title is unavailable.", http.StatusNotFound)
		return
	}
	action := r.FormValue("action")
	if action != "add" && action != "remove" {
		s.mutationError(w, r, "Invalid favorite action.", http.StatusBadRequest)
		return
	}
	remove := action == "remove"
	if !s.config.Demo && !s.config.CatalogPreview {
		if err := s.api.SetFavorite(
			r.Context(), session.AccessToken, id, s.interactionSessionID(session.ID), remove,
		); err != nil {
			s.mutationError(w, r, "Favorite could not be saved. Try again.", http.StatusBadGateway)
			return
		}
	}
	s.hiddenMu.Lock()
	now := time.Now()
	s.pruneAccountStateLocked(now)
	if !s.retiredSessionLocked(session.ID, now) {
		s.favoriteEpoch[session.ID]++
		s.rememberAccountEpochExpiryLocked(session, now)
	}
	delete(s.favoriteCache, session.ID)
	s.hiddenMu.Unlock()
	if r.FormValue("context") == "details" {
		s.redirect(w, r, safeFormReturnTo(r, "/media/"+url.PathEscape(id)))
		return
	}
	if r.FormValue("context") == "favorites" && remove && strings.EqualFold(r.Header.Get("HX-Request"), "true") {
		w.WriteHeader(http.StatusOK)
		return
	}
	if strings.EqualFold(r.Header.Get("HX-Request"), "true") {
		card := mediaCard(media, !remove, s.cachedProgressForMedia(session.ID, id), s.imageFunc(session)(media), session.CSRF)
		if copies := media.copyIDs(); len(copies) > 1 {
			// Send the confirmed IDs only on the changed control. Search pages
			// do not repeat a work's membership in every rendered card.
			payload, _ := json.Marshal(copies)
			card.FavoriteCopies = string(payload)
		}
		card.ReturnTo = safeFormReturnTo(r, "/favorites")
		if boundEpisode != nil {
			query := "?series=" + url.QueryEscape(boundEpisode.SeriesID)
			card.Href += query
			card.DetailsHref = "/media/" + url.PathEscape(boundEpisode.SeriesID)
			card.FavoriteURL += query
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_ = s.renderer.pages["browse"].ExecuteTemplate(w, "card", card)
		return
	}
	s.redirect(w, r, safeFormReturnTo(r, "/favorites"))
}

func (s *Server) hiddenMutation(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validMutation(w, r)
	if !ok {
		return
	}
	id := r.PathValue("id")
	action := r.FormValue("action")
	if action != "add" && action != "remove" {
		s.mutationError(w, r, "Invalid channel visibility action.", http.StatusBadRequest)
		return
	}
	remove := action == "remove"
	if !remove {
		media, err := s.getMedia(r.Context(), id)
		if err != nil || media.Type != ContentLive || s.ensureEligible(r.Context(), session, media) != nil {
			s.mutationError(w, r, "This channel is unavailable.", http.StatusNotFound)
			return
		}
	}
	if !s.config.Demo && !s.config.CatalogPreview {
		if err := s.api.SetHidden(r.Context(), session.AccessToken, id, remove); err != nil {
			s.mutationError(w, r, "Channel visibility could not be saved. Try again.", http.StatusBadGateway)
			return
		}
	}
	s.hiddenMu.Lock()
	now := time.Now()
	s.pruneAccountStateLocked(now)
	if !s.retiredSessionLocked(session.ID, now) {
		s.hiddenEpoch[session.ID]++
		s.rememberAccountEpochExpiryLocked(session, now)
	}
	delete(s.hiddenCache, session.ID)
	s.hiddenMu.Unlock()
	if r.FormValue("context") == "details" {
		if !remove {
			s.redirect(w, r, "/live")
			return
		}
		s.redirect(w, r, safeFormReturnTo(r, "/live"))
		return
	}
	if strings.EqualFold(r.Header.Get("HX-Request"), "true") {
		w.WriteHeader(http.StatusOK)
		return
	}
	fallback := "/live"
	if remove {
		fallback = "/hidden-channels"
	}
	s.redirect(w, r, safeFormReturnTo(r, fallback))
}

func (s *Server) progressMutation(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validJSONMutation(w, r)
	if !ok {
		return
	}
	var input struct {
		PositionMS int64 `json:"position_ms"`
		DurationMS int64 `json:"duration_ms"`
		Completed  bool  `json:"completed"`
	}
	r.Body = http.MaxBytesReader(w, r.Body, 4<<10)
	decoder := json.NewDecoder(r.Body)
	decoder.DisallowUnknownFields()
	if decoder.Decode(&input) != nil || input.PositionMS < 0 || input.DurationMS <= 0 || input.PositionMS > input.DurationMS+30_000 {
		s.mutationError(w, r, "Invalid playback progress.", http.StatusBadRequest)
		return
	}
	if !s.config.Demo && !s.config.CatalogPreview {
		if err := s.api.PutProgress(r.Context(), session.AccessToken, r.PathValue("id"), input.PositionMS, input.DurationMS, input.Completed); err != nil {
			s.mutationError(w, r, "Playback progress could not be saved.", http.StatusBadGateway)
			return
		}
	}
	s.hiddenMu.Lock()
	now := time.Now()
	s.pruneAccountStateLocked(now)
	if !s.retiredSessionLocked(session.ID, now) {
		s.progressEpoch[session.ID]++
		s.rememberAccountEpochExpiryLocked(session, now)
	}
	delete(s.progressCache, session.ID)
	s.hiddenMu.Unlock()
	w.WriteHeader(http.StatusNoContent)
}

func (s *Server) watchedMutation(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validMutation(w, r)
	if !ok {
		return
	}
	id := r.PathValue("id")
	media, err := s.getMedia(r.Context(), id)
	if err != nil || media.Type != ContentMovie || media.DurationMS == nil || *media.DurationMS <= 0 || s.ensureEligible(r.Context(), session, media) != nil {
		s.mutationError(w, r, "This title is unavailable.", http.StatusNotFound)
		return
	}
	if !s.config.Demo && !s.config.CatalogPreview {
		if err := s.api.PutProgress(r.Context(), session.AccessToken, id, *media.DurationMS, *media.DurationMS, true); err != nil {
			s.mutationError(w, r, "Watched state could not be saved. Try again.", http.StatusBadGateway)
			return
		}
	}
	s.hiddenMu.Lock()
	now := time.Now()
	s.pruneAccountStateLocked(now)
	if !s.retiredSessionLocked(session.ID, now) {
		s.progressEpoch[session.ID]++
		s.rememberAccountEpochExpiryLocked(session, now)
	}
	delete(s.progressCache, session.ID)
	s.hiddenMu.Unlock()
	s.redirect(w, r, safeFormReturnTo(r, "/media/"+url.PathEscape(id)))
}

func (s *Server) stream(w http.ResponseWriter, r *http.Request) {
	session, err := s.readSession(r)
	if err != nil || session == nil {
		http.Error(w, "sign in required", http.StatusUnauthorized)
		return
	}
	s.streams.ServeHTTP(w, r, session.ID)
}

func (s *Server) image(w http.ResponseWriter, r *http.Request) {
	session, _ := s.readSession(r)
	s.images.ServeHTTP(w, r, subject(session))
}

func (s *Server) login(w http.ResponseWriter, r *http.Request) {
	if s.config.Demo || s.config.CatalogPreview {
		s.redirect(w, r, "/")
		return
	}
	if isSamsungTV(r.UserAgent()) && r.URL.Query().Get("method") != "browser" {
		s.redirect(w, r, "/auth/device?return_to="+url.QueryEscape(r.URL.Query().Get("return_to")))
		return
	}
	destination, err := s.oidc.Start(w, r.URL.Query().Get("return_to"))
	if err != nil {
		http.Error(w, "login could not start", http.StatusBadGateway)
		return
	}
	// Boosted sign-in links arrive as XHR. A normal cross-origin 303 would be
	// followed by fetch and fail CORS instead of navigating the browser.
	s.redirect(w, r, destination)
}

func (s *Server) callback(w http.ResponseWriter, r *http.Request) {
	if s.config.Demo || s.config.CatalogPreview {
		http.Redirect(w, r, "/", http.StatusSeeOther)
		return
	}
	session, returnTo, err := s.oidc.Callback(r.Context(), r)
	clearLoginCookie(w, s.config.CookieSecure)
	if err != nil || s.sessions.Create(r.Context(), session) != nil {
		http.Error(w, "login could not be completed", http.StatusUnauthorized)
		return
	}
	setSessionCookie(w, session.ID, session.ExpiresAt, s.config.CookieSecure, s.config.SessionKey)
	http.Redirect(w, r, returnTo, http.StatusSeeOther)
}

func (s *Server) logout(w http.ResponseWriter, r *http.Request) {
	session, ok := s.validLocalMutation(w, r)
	if !ok {
		return
	}
	if !s.config.Demo && !s.config.CatalogPreview {
		if err := s.sessions.Delete(r.Context(), session.ID); err != nil {
			s.mutationError(w, r, "Session could not be closed. Try again.", http.StatusServiceUnavailable)
			return
		}
	}
	s.tickets.RevokeSubject(session.ID)
	s.clearSessionCaches(session.ID)
	clearSessionCookie(w, s.config.CookieSecure)
	s.redirect(w, r, "/")
}

func (s *Server) currentSession(r *http.Request) (*Session, error) {
	session, err := s.readSession(r)
	if err != nil || session == nil || s.config.Demo || s.config.CatalogPreview || !session.TokenExpiresAt.Before(time.Now().Add(45*time.Second)) {
		return session, err
	}
	value, err, _ := s.refreshes.Do(session.ID, func() (any, error) {
		latest, err := s.sessions.Get(r.Context(), session.ID)
		if err != nil {
			return nil, err
		}
		if !latest.TokenExpiresAt.Before(time.Now().Add(45 * time.Second)) {
			return &latest, nil
		}
		refreshed, err := s.oidc.Refresh(r.Context(), latest)
		if err != nil {
			return nil, err
		}
		if err := s.sessions.Update(r.Context(), refreshed); err != nil {
			return nil, err
		}
		return &refreshed, nil
	})
	if errors.Is(err, ErrSessionNotFound) {
		s.clearMissingSessionCaches(session.ID)
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return value.(*Session), nil
}

func (s *Server) readSession(r *http.Request) (*Session, error) {
	if s.config.Demo || s.config.CatalogPreview {
		copy := s.demoSession
		return &copy, nil
	}
	id, err := cookieSessionID(r, s.config.SessionKey)
	if err != nil {
		return nil, nil
	}
	session, err := s.sessions.Get(r.Context(), id)
	if errors.Is(err, ErrSessionNotFound) {
		s.clearMissingSessionCaches(id)
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	return &session, nil
}

// clearSessionCaches removes every account-derived entry owned by a session.
// Session IDs are unguessable and never reused, so an expired or logged-out
// session cannot legitimately consume these projections again.
func (s *Server) clearSessionCaches(id string) {
	if id == "" {
		return
	}
	now := time.Now()
	s.hiddenMu.Lock()
	s.pruneAccountStateLocked(now)
	s.retireSessionCachesLocked(id, now)
	s.hiddenMu.Unlock()
}

// Missing cookies are attacker-controlled. Retire only an ID that already has
// account state in this process; otherwise forged unique IDs could grow the
// tombstone and epoch maps without authentication.
func (s *Server) clearMissingSessionCaches(id string) {
	if id == "" {
		return
	}
	now := time.Now()
	s.hiddenMu.Lock()
	s.pruneAccountStateLocked(now)
	_, hiddenCached := s.hiddenCache[id]
	_, favoriteCached := s.favoriteCache[id]
	_, progressCached := s.progressCache[id]
	_, hiddenEpoch := s.hiddenEpoch[id]
	_, favoriteEpoch := s.favoriteEpoch[id]
	_, progressEpoch := s.progressEpoch[id]
	_, retired := s.retiredSessions[id]
	active := s.activeAccountLoads[id] > 0
	if hiddenCached || favoriteCached || progressCached || hiddenEpoch || favoriteEpoch || progressEpoch || retired || active {
		s.retireSessionCachesLocked(id, now)
	}
	s.hiddenMu.Unlock()
}

func (s *Server) retireSessionCachesLocked(id string, now time.Time) {
	retired := s.retiredSessionLocked(id, now)
	delete(s.hiddenCache, id)
	delete(s.favoriteCache, id)
	delete(s.progressCache, id)
	// Preserve a changed generation until every bounded upstream request that
	// began before logout has completed. Deleting the key would reset it to zero
	// and let an older singleflight closure repopulate the cache.
	if !retired {
		if _, alreadyTracked := s.accountStateExpiry[id]; !alreadyTracked &&
			s.trackedAccountStateCountLocked() >= maximumAccountStateSessions {
			s.evictOldestAccountStateLocked()
		}
		s.hiddenEpoch[id]++
		s.favoriteEpoch[id]++
		s.progressEpoch[id]++
		s.retiredSessions[id] = now.Add(accountRetirementTTL)
		delete(s.accountStateExpiry, id)
	}
}

func (s *Server) retiredSessionLocked(id string, now time.Time) bool {
	expiresAt, ok := s.retiredSessions[id]
	if ok && !expiresAt.After(now) && s.activeAccountLoads[id] == 0 {
		delete(s.retiredSessions, id)
		delete(s.hiddenEpoch, id)
		delete(s.favoriteEpoch, id)
		delete(s.progressEpoch, id)
		delete(s.accountStateExpiry, id)
		ok = false
	}
	return ok
}

func (s *Server) pruneAccountStateLocked(now time.Time) {
	for id, expiresAt := range s.retiredSessions {
		if !expiresAt.After(now) && s.activeAccountLoads[id] == 0 {
			delete(s.retiredSessions, id)
			delete(s.hiddenEpoch, id)
			delete(s.favoriteEpoch, id)
			delete(s.progressEpoch, id)
			delete(s.accountStateExpiry, id)
			delete(s.hiddenCache, id)
			delete(s.favoriteCache, id)
			delete(s.progressCache, id)
		}
	}
	for id, expiresAt := range s.accountStateExpiry {
		if !expiresAt.After(now) && s.activeAccountLoads[id] == 0 {
			delete(s.accountStateExpiry, id)
			delete(s.hiddenEpoch, id)
			delete(s.favoriteEpoch, id)
			delete(s.progressEpoch, id)
			delete(s.hiddenCache, id)
			delete(s.favoriteCache, id)
			delete(s.progressCache, id)
		}
	}
}

func (s *Server) trackedAccountStateCountLocked() int {
	count := len(s.retiredSessions)
	for id := range s.accountStateExpiry {
		if _, retired := s.retiredSessions[id]; !retired {
			count++
		}
	}
	return count
}

func (s *Server) evictOldestAccountStateLocked() bool {
	var oldestID string
	var oldestExpiry time.Time
	for id, expiresAt := range s.retiredSessions {
		if s.activeAccountLoads[id] > 0 {
			continue
		}
		if oldestID == "" || expiresAt.Before(oldestExpiry) {
			oldestID, oldestExpiry = id, expiresAt
		}
	}
	for id, expiresAt := range s.accountStateExpiry {
		if s.activeAccountLoads[id] > 0 {
			continue
		}
		if oldestID == "" || expiresAt.Before(oldestExpiry) {
			oldestID, oldestExpiry = id, expiresAt
		}
	}
	if oldestID == "" {
		return false
	}
	delete(s.retiredSessions, oldestID)
	delete(s.hiddenEpoch, oldestID)
	delete(s.favoriteEpoch, oldestID)
	delete(s.progressEpoch, oldestID)
	delete(s.accountStateExpiry, oldestID)
	delete(s.hiddenCache, oldestID)
	delete(s.favoriteCache, oldestID)
	delete(s.progressCache, oldestID)
	return true
}

func (s *Server) beginAccountLoad(session *Session) error {
	now := time.Now()
	s.hiddenMu.Lock()
	defer s.hiddenMu.Unlock()
	s.pruneAccountStateLocked(now)
	if s.retiredSessionLocked(session.ID, now) {
		return errAccountSessionRetired
	}
	s.activeAccountLoads[session.ID]++
	return nil
}

func (s *Server) endAccountLoad(id string) {
	s.hiddenMu.Lock()
	if s.activeAccountLoads[id] <= 1 {
		delete(s.activeAccountLoads, id)
	} else {
		s.activeAccountLoads[id]--
	}
	now := time.Now()
	s.pruneAccountStateLocked(now)
	// A short-lived overflow is allowed only while every candidate is protecting
	// active authenticated work. Once a load finishes, return all mutation and
	// retirement generations to their shared fixed ceiling.
	for s.trackedAccountStateCountLocked() > maximumAccountStateSessions {
		if !s.evictOldestAccountStateLocked() {
			break
		}
	}
	s.hiddenMu.Unlock()
}

func (s *Server) rememberAccountEpochExpiryLocked(session *Session, now time.Time) {
	expiresAt := session.ExpiresAt
	if !expiresAt.After(now) {
		expiresAt = now.Add(accountRetirementTTL)
	}
	if current := s.accountStateExpiry[session.ID]; expiresAt.After(current) {
		s.accountStateExpiry[session.ID] = expiresAt
	}
	for s.trackedAccountStateCountLocked() > maximumAccountStateSessions {
		if !s.evictOldestAccountStateLocked() {
			break
		}
	}
}

// Bind before any handler starts parallel loads; all downstream helpers then
// inherit the same viewer without mutating the process-wide API client.
func (s *Server) bindCatalogSession(r *http.Request, session *Session) {
	if session != nil && !s.config.Demo && !s.config.CatalogPreview {
		*r = *r.WithContext(withCatalogSession(r.Context(), session))
	}
}

// Expired background reads should never return a successful HTML login page.
func (s *Server) backgroundSession(w http.ResponseWriter, r *http.Request) (*Session, bool) {
	w.Header().Set("Cache-Control", "private, no-store")
	session, err := s.currentSession(r)
	if err != nil {
		http.Error(w, "Session service unavailable.", http.StatusServiceUnavailable)
		return nil, false
	}
	if session == nil {
		http.Error(w, "Sign in required.", http.StatusUnauthorized)
		return nil, false
	}
	s.bindCatalogSession(r, session)
	return session, true
}

func (s *Server) requireSession(w http.ResponseWriter, r *http.Request, active string) (*Session, bool) {
	session, err := s.currentSession(r)
	if err != nil {
		http.Error(w, "session store unavailable", http.StatusServiceUnavailable)
		return nil, false
	}
	if session != nil {
		s.bindCatalogSession(r, session)
		return session, true
	}
	if strings.EqualFold(r.Header.Get("HX-Request"), "true") {
		w.Header().Set("HX-Redirect", "/auth/login?return_to="+url.QueryEscape(r.URL.RequestURI()))
		w.WriteHeader(http.StatusUnauthorized)
		return nil, false
	}
	data := s.pageData(r, nil, active, "Sign in", "Sign in to access account features.")
	data.Canonical = r.URL.RequestURI()
	s.render(w, r, "signin", data)
	return nil, false
}

func (s *Server) catalogViewer(w http.ResponseWriter, r *http.Request, active string) (*Session, bool) {
	if s.config.Demo || s.config.CatalogPreview {
		session, err := s.currentSession(r)
		if err != nil || session == nil {
			http.Error(w, "preview session unavailable", http.StatusServiceUnavailable)
			return nil, false
		}
		return session, true
	}
	return s.requireSession(w, r, active)
}

func (s *Server) validMutation(w http.ResponseWriter, r *http.Request) (*Session, bool) {
	r.Body = http.MaxBytesReader(w, r.Body, 64<<10)
	if err := r.ParseForm(); err != nil {
		s.mutationError(w, r, "Invalid form.", http.StatusBadRequest)
		return nil, false
	}
	return s.validateCSRF(w, r, r.FormValue("csrf"), true)
}

// Logout relies only on the still-valid local session envelope. Requiring an
// access-token refresh here would let an identity-provider outage prevent
// durable deletion, ticket revocation, cache retirement, and cookie clearing.
func (s *Server) validLocalMutation(w http.ResponseWriter, r *http.Request) (*Session, bool) {
	r.Body = http.MaxBytesReader(w, r.Body, 64<<10)
	if err := r.ParseForm(); err != nil {
		s.mutationError(w, r, "Invalid form.", http.StatusBadRequest)
		return nil, false
	}
	return s.validateCSRF(w, r, r.FormValue("csrf"), false)
}

func (s *Server) validJSONMutation(w http.ResponseWriter, r *http.Request) (*Session, bool) {
	return s.validateCSRF(w, r, r.Header.Get("X-CSRF-Token"), true)
}

func (s *Server) validateCSRF(w http.ResponseWriter, r *http.Request, token string, refresh bool) (*Session, bool) {
	var session *Session
	var err error
	if refresh {
		session, err = s.currentSession(r)
	} else {
		session, err = s.readSession(r)
	}
	if err != nil {
		s.mutationError(w, r, "Session service is temporarily unavailable.", http.StatusServiceUnavailable)
		return nil, false
	}
	if session == nil {
		if strings.EqualFold(r.Header.Get("HX-Request"), "true") {
			returnTo := "/"
			if candidate := r.FormValue("return_to"); safeReturnTo(candidate) {
				returnTo = candidate
			}
			w.Header().Set("HX-Redirect", "/auth/login?return_to="+url.QueryEscape(returnTo))
			w.WriteHeader(http.StatusUnauthorized)
		} else {
			http.Error(w, "sign in required", http.StatusUnauthorized)
		}
		return nil, false
	}
	if session.CSRF == "" || len(token) != len(session.CSRF) || subtle.ConstantTimeCompare([]byte(token), []byte(session.CSRF)) != 1 {
		s.mutationError(w, r, "Your form expired. Reload and try again.", http.StatusForbidden)
		return nil, false
	}
	if origin := r.Header.Get("Origin"); origin != "" && !samePublicOrigin(origin, s.config.PublicURL) {
		s.mutationError(w, r, "This request origin is not allowed.", http.StatusForbidden)
		return nil, false
	}
	s.bindCatalogSession(r, session)
	return session, true
}

// Boosted forms frequently target a card. Retarget safe, server-authored error
// HTML to the persistent live region so a failure remains visible without
// replacing content with raw upstream text or an invalid card fragment.
func (s *Server) mutationError(w http.ResponseWriter, r *http.Request, message string, status int) {
	if !strings.EqualFold(r.Header.Get("HX-Request"), "true") {
		http.Error(w, message, status)
		return
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.Header().Set("HX-Retarget", "#flash")
	w.Header().Set("HX-Reswap", "innerHTML")
	w.Header().Set("HX-Reselect", ".notice")
	w.WriteHeader(status)
	_, _ = fmt.Fprintf(w, `<p class="notice error" role="alert">%s</p>`, html.EscapeString(message))
}

// The catalog persists interaction session IDs as analytics data. A
// domain-separated keyed derivation preserves per-login grouping without ever
// exporting the authentication cookie bearer to the catalog database.
func (s *Server) interactionSessionID(authenticationSessionID string) string {
	mac := hmac.New(sha256.New, s.config.SessionKey)
	_, _ = mac.Write([]byte("openiptv-web:interaction-session:v1\x00"))
	_, _ = mac.Write([]byte(authenticationSessionID))
	return "web-" + base64.RawURLEncoding.EncodeToString(mac.Sum(nil))
}

func (s *Server) render(w http.ResponseWriter, r *http.Request, page string, data PageData) {
	if err := s.renderer.Render(w, r, page, data); err != nil {
		s.logger.Error("render web page", "page", page, "error", err)
		http.Error(w, "page could not be rendered", http.StatusInternalServerError)
	}
}

func markUpstreamFailure(data *PageData, err error, message string) {
	data.Error = message
	var upstream *APIError
	if errors.As(err, &upstream) {
		switch upstream.Code {
		case "catalog_access_required", "account_provider_not_found":
			data.Error = "Connect your own provider in Settings to open your catalog."
		case "account_provider_required":
			data.Error = "Choose a provider in Settings to open its catalog."
		case "account_provider_unsupported":
			data.Error = "This provider cannot be opened here. Managed catalogs currently support Xtream providers."
		case "catalog_sync_pending":
			data.Error = "Your provider's catalog is syncing. Please try again shortly."
		}
	}
	data.Status = upstreamResponseStatus(err)
}

func upstreamResponseStatus(err error) int {
	if errors.Is(err, errMediaUnavailable) {
		return http.StatusNotFound
	}
	var upstream *APIError
	if errors.As(err, &upstream) {
		switch upstream.Status {
		case http.StatusNotFound, http.StatusForbidden, http.StatusConflict, http.StatusUnprocessableEntity:
			return upstream.Status
		case http.StatusTooManyRequests, http.StatusServiceUnavailable:
			return http.StatusServiceUnavailable
		default:
			return http.StatusBadGateway
		}
	}
	if errors.Is(err, context.DeadlineExceeded) {
		return http.StatusServiceUnavailable
	}
	return http.StatusBadGateway
}

func (s *Server) pageData(r *http.Request, session *Session, active, title, description string) PageData {
	data := PageData{Title: title, Description: description, Canonical: r.URL.RequestURI(), Active: active, Demo: s.config.Demo, Now: time.Now(), OGImage: s.config.PublicURL + s.renderer.Asset("og.png")}
	if s.config.Demo {
		data.PreviewLabel = "Synthetic preview data · no external services"
	} else if s.config.CatalogPreview {
		data.PreviewLabel = "Live catalog data · account changes disabled in preview"
	}
	for _, item := range []NavItem{
		{Label: "Home", Href: "/", Icon: "home", Tab: true}, {Label: "Live", Href: "/live", Icon: "live", Tab: true},
		{Label: "Movies", Href: "/movies", Icon: "movies", Tab: true}, {Label: "Series", Href: "/series", Icon: "series", Tab: true},
		{Label: "Sport", Href: "/sports", Icon: "sports"}, {Label: "Guide", Href: "/guide", Icon: "guide"}, {Label: "Favorites", Href: "/favorites", Icon: "favorites"},
	} {
		item.Active = item.Icon == active // section keys and icon names are the same words
		data.Nav = append(data.Nav, item)
	}
	if session != nil {
		data.Viewer = Viewer{Name: session.Name, Email: session.Email, Initials: initials(session.Name), CSRF: session.CSRF, Demo: s.config.Demo}
	}
	return data
}

func (s *Server) imageFunc(session *Session) func(Media) string {
	sub := subject(session)
	expires := time.Now().UTC().Truncate(time.Hour).Add(2 * time.Hour)
	if session != nil {
		expires = session.ExpiresAt
	}
	return func(media Media) string {
		raw := media.BackdropURL
		if raw == "" {
			raw = media.LogoURL
		}
		if raw == "" {
			return ""
		}
		var headers map[string]string
		if sameRawOrigin(raw, media.StreamURL) {
			headers = media.Headers
		}
		handle, err := s.tickets.Issue(StreamTicket{Subject: sub, URL: raw, Headers: headers, MediaID: "image:" + media.ID, ExpiresAt: capTicketExpiry(expires)})
		if err != nil {
			return ""
		}
		return "/image/" + handle
	}
}

func (s *Server) favoriteSet(ctx context.Context, session *Session) (map[string]bool, error) {
	if err := s.beginAccountLoad(session); err != nil {
		return map[string]bool{}, err
	}
	defer s.endAccountLoad(session.ID)
	if cached, ok := s.cachedBoolSet(s.favoriteCache, session.ID); ok {
		return cached, nil
	}
	for range 3 {
		s.hiddenMu.Lock()
		if s.retiredSessionLocked(session.ID, time.Now()) {
			s.hiddenMu.Unlock()
			return map[string]bool{}, errAccountSessionRetired
		}
		epoch := s.favoriteEpoch[session.ID]
		s.hiddenMu.Unlock()
		key := "favorites:" + session.ID + ":" + strconv.FormatUint(epoch, 10)
		value, err, _ := s.accountLoads.Do(key, func() (any, error) {
			if cached, ok := s.cachedBoolSet(s.favoriteCache, session.ID); ok {
				return cached, nil
			}
			items, err := s.api.Favorites(ctx, session.AccessToken)
			if err != nil {
				return nil, err
			}
			set := make(map[string]bool, len(items))
			for _, item := range items {
				set[item.MediaID] = true
				if item.Media != nil && item.Media.ID == item.MediaID {
					for _, id := range item.Media.copyIDs() {
						set[id] = true
					}
				}
			}
			s.hiddenMu.Lock()
			defer s.hiddenMu.Unlock()
			if s.retiredSessionLocked(session.ID, time.Now()) {
				return nil, errAccountSessionRetired
			}
			if s.favoriteEpoch[session.ID] != epoch {
				return nil, errFavoriteProjectionChanged
			}
			if len(set) <= maximumBoolSetCacheItems {
				pruneBoolCache(s.favoriteCache, time.Now(), maximumFavoriteCacheSessions)
				s.favoriteCache[session.ID] = cachedHidden{items: cloneBoolMap(set), expiresAt: time.Now().Add(10 * time.Second)}
			}
			return set, nil
		})
		if errors.Is(err, errFavoriteProjectionChanged) {
			continue
		}
		if err != nil {
			return map[string]bool{}, err
		}
		return cloneBoolMap(value.(map[string]bool)), nil
	}
	return map[string]bool{}, errFavoriteProjectionChanged
}

func (s *Server) categories(ctx context.Context, contentType ContentType) ([]Category, int64, error) {
	cacheKey := catalogCategoryKey{scope: catalogCacheScope(ctx), contentType: contentType}
	s.catalogMu.Lock()
	if cached, ok := s.categoryCache[cacheKey]; ok && cached.expiresAt.After(time.Now()) {
		items := append([]Category(nil), cached.items...)
		s.catalogMu.Unlock()
		return items, cached.generation, nil
	}
	s.catalogMu.Unlock()
	key := "categories:" + cacheKey.scope + ":" + string(contentType)
	value, err, _ := s.catalogLoads.Do(key, func() (any, error) {
		page, err := s.api.Categories(ctx, contentType)
		if err != nil {
			return nil, err
		}
		s.catalogMu.Lock()
		if current, ok := s.categoryCache[cacheKey]; !ok || current.generation <= page.CatalogGeneration {
			pruneCatalogCache(s.categoryCache, cacheKey, func(entry cachedCategories) time.Time { return entry.expiresAt })
			s.categoryCache[cacheKey] = cachedCategories{items: append([]Category(nil), page.Items...), generation: page.CatalogGeneration, expiresAt: time.Now().Add(time.Minute)}
		}
		s.catalogMu.Unlock()
		return page, nil
	})
	if err != nil {
		return nil, 0, err
	}
	page := value.(CategoryPage)
	return page.Items, page.CatalogGeneration, nil
}

func (s *Server) categoriesAtGeneration(ctx context.Context, contentType ContentType, generation int64) ([]Category, int64, error) {
	cacheKey := catalogCategoryKey{scope: catalogCacheScope(ctx), contentType: contentType}
	now := time.Now()
	s.catalogMu.Lock()
	if cached, ok := s.categoryCache[cacheKey]; ok && cached.expiresAt.After(now) && cached.generation == generation {
		items := append([]Category(nil), cached.items...)
		s.catalogMu.Unlock()
		return items, generation, nil
	}
	s.catalogMu.Unlock()
	key := "categories:" + cacheKey.scope + ":" + string(contentType) + ":" + strconv.FormatInt(generation, 10)
	value, err, _ := s.catalogLoads.Do(key, func() (any, error) {
		page, err := s.api.CategoriesAtGeneration(ctx, contentType, generation)
		if err != nil {
			return nil, err
		}
		if page.CatalogGeneration != generation {
			return nil, errors.New("category generation changed")
		}
		s.catalogMu.Lock()
		if current, ok := s.categoryCache[cacheKey]; !ok || current.generation <= page.CatalogGeneration {
			pruneCatalogCache(s.categoryCache, cacheKey, func(entry cachedCategories) time.Time { return entry.expiresAt })
			s.categoryCache[cacheKey] = cachedCategories{items: append([]Category(nil), page.Items...), generation: page.CatalogGeneration, expiresAt: time.Now().Add(time.Minute)}
		}
		s.catalogMu.Unlock()
		return page, nil
	})
	if err != nil {
		return nil, 0, err
	}
	page := value.(CategoryPage)
	return page.Items, page.CatalogGeneration, nil
}

func (s *Server) categoriesForMediaGeneration(ctx context.Context, contentType ContentType, generation int64) ([]Category, int64, error) {
	if generation < 0 {
		return nil, 0, errors.New("invalid media generation")
	}
	if generation > 0 {
		return s.categoriesAtGeneration(ctx, contentType, generation)
	}
	page, err := s.api.Categories(ctx, contentType)
	if err != nil {
		return nil, 0, err
	}
	return page.Items, page.CatalogGeneration, nil
}

func (s *Server) hiddenSet(ctx context.Context, session *Session) (map[string]bool, error) {
	if err := s.beginAccountLoad(session); err != nil {
		return map[string]bool{}, err
	}
	defer s.endAccountLoad(session.ID)
	if cached, ok := s.cachedBoolSet(s.hiddenCache, session.ID); ok {
		return cached, nil
	}
	for range 3 {
		s.hiddenMu.Lock()
		if s.retiredSessionLocked(session.ID, time.Now()) {
			s.hiddenMu.Unlock()
			return map[string]bool{}, errAccountSessionRetired
		}
		epoch := s.hiddenEpoch[session.ID]
		s.hiddenMu.Unlock()
		key := "hidden:" + session.ID + ":" + strconv.FormatUint(epoch, 10)
		value, err, _ := s.accountLoads.Do(key, func() (any, error) {
			if cached, ok := s.cachedBoolSet(s.hiddenCache, session.ID); ok {
				return cached, nil
			}
			items, err := s.api.HiddenChannels(ctx, session.AccessToken)
			if err != nil {
				return nil, err
			}
			set := make(map[string]bool, len(items))
			for _, item := range items {
				set[item.MediaID] = item.Hidden
			}
			s.hiddenMu.Lock()
			defer s.hiddenMu.Unlock()
			if s.retiredSessionLocked(session.ID, time.Now()) {
				return nil, errAccountSessionRetired
			}
			if s.hiddenEpoch[session.ID] != epoch {
				return nil, errHiddenProjectionChanged
			}
			if len(set) <= maximumBoolSetCacheItems {
				pruneBoolCache(s.hiddenCache, time.Now(), maximumHiddenCacheSessions)
				s.hiddenCache[session.ID] = cachedHidden{items: cloneBoolMap(set), expiresAt: time.Now().Add(10 * time.Second)}
			}
			return set, nil
		})
		if errors.Is(err, errHiddenProjectionChanged) {
			continue
		}
		if err != nil {
			return map[string]bool{}, err
		}
		return cloneBoolMap(value.(map[string]bool)), nil
	}
	return map[string]bool{}, errHiddenProjectionChanged
}

func (s *Server) progressSet(ctx context.Context, session *Session) (map[string]PlaybackState, error) {
	if err := s.beginAccountLoad(session); err != nil {
		return map[string]PlaybackState{}, err
	}
	defer s.endAccountLoad(session.ID)
	for range 3 {
		now := time.Now()
		s.hiddenMu.Lock()
		if s.retiredSessionLocked(session.ID, now) {
			s.hiddenMu.Unlock()
			return map[string]PlaybackState{}, errAccountSessionRetired
		}
		if cached, ok := s.progressCache[session.ID]; ok && cached.expiresAt.After(now) {
			copy := cloneProgressMap(cached.items)
			s.hiddenMu.Unlock()
			return copy, nil
		}
		delete(s.progressCache, session.ID)
		epoch := s.progressEpoch[session.ID]
		s.hiddenMu.Unlock()
		key := "progress:" + session.ID + ":" + strconv.FormatUint(epoch, 10)
		value, err, _ := s.accountLoads.Do(key, func() (any, error) {
			now := time.Now()
			s.hiddenMu.Lock()
			if s.retiredSessionLocked(session.ID, now) {
				s.hiddenMu.Unlock()
				return nil, errAccountSessionRetired
			}
			if s.progressEpoch[session.ID] != epoch {
				s.hiddenMu.Unlock()
				return nil, errProgressProjectionChanged
			}
			if cached, ok := s.progressCache[session.ID]; ok && cached.expiresAt.After(now) {
				copy := cloneProgressMap(cached.items)
				s.hiddenMu.Unlock()
				return copy, nil
			}
			s.hiddenMu.Unlock()
			items, err := s.api.Progress(ctx, session.AccessToken)
			if err != nil {
				return nil, err
			}
			set := make(map[string]PlaybackState, len(items))
			for _, item := range items {
				set[item.MediaID] = item
			}
			s.hiddenMu.Lock()
			defer s.hiddenMu.Unlock()
			if s.retiredSessionLocked(session.ID, time.Now()) {
				return nil, errAccountSessionRetired
			}
			if s.progressEpoch[session.ID] != epoch {
				return nil, errProgressProjectionChanged
			}
			if len(set) <= maximumProgressCacheItems {
				pruneProgressCache(s.progressCache, time.Now(), maximumProgressCacheSessions)
				s.progressCache[session.ID] = cachedProgress{items: cloneProgressMap(set), expiresAt: time.Now().Add(30 * time.Second)}
			}
			return set, nil
		})
		if errors.Is(err, errProgressProjectionChanged) {
			continue
		}
		if err != nil {
			return map[string]PlaybackState{}, err
		}
		return cloneProgressMap(value.(map[string]PlaybackState)), nil
	}
	return map[string]PlaybackState{}, errProgressProjectionChanged
}

func (s *Server) cachedProgressForMedia(sessionID, mediaID string) *PlaybackState {
	s.hiddenMu.Lock()
	defer s.hiddenMu.Unlock()
	cached, ok := s.progressCache[sessionID]
	if !ok || !cached.expiresAt.After(time.Now()) {
		return nil
	}
	state, ok := cached.items[mediaID]
	if !ok {
		return nil
	}
	return &state
}

func (s *Server) cachedBoolSet(cache map[string]cachedHidden, id string) (map[string]bool, bool) {
	s.hiddenMu.Lock()
	defer s.hiddenMu.Unlock()
	cached, ok := cache[id]
	if !ok || !cached.expiresAt.After(time.Now()) {
		delete(cache, id)
		return nil, false
	}
	return cloneBoolMap(cached.items), true
}

func (s *Server) getMedia(ctx context.Context, id string) (Media, error) {
	if s.config.Demo {
		for _, media := range demoMedia() {
			if id == demoRainHD && media.ID == demoRain {
				media.ID = id
				media.TechnicalInfo = &TechnicalInfo{Width: 1920, Height: 1080}
				return media, nil
			}
			if media.ID == id {
				return media, nil
			}
		}
		return Media{}, errMediaUnavailable
	}
	return s.api.Media(ctx, id)
}

func (s *Server) playable(ctx context.Context, session *Session, id, seriesID string) (Media, *Episode, error) {
	if seriesID != "" {
		series, seriesErr := s.getMedia(ctx, seriesID)
		if seriesErr != nil {
			return Media{}, nil, seriesErr
		}
		if s.ensureEligible(ctx, session, series) != nil || series.Type != ContentSeries {
			return Media{}, nil, errMediaUnavailable
		}
		if s.config.Demo {
			for _, episode := range demoEpisodes(series) {
				if episode.ID == id {
					return series, &episode, nil
				}
			}
			return Media{}, nil, errMediaUnavailable
		}
		episode, err := s.api.Episode(ctx, seriesID, id)
		if err != nil {
			return Media{}, nil, err
		}
		if episode.ProviderID != series.ProviderID {
			return Media{}, nil, errMediaUnavailable
		}
		return series, &episode, nil
	}
	media, err := s.getMedia(ctx, id)
	if err == nil {
		err = s.ensureEligible(ctx, session, media)
	}
	return media, nil, err
}

func (s *Server) ensureEligible(ctx context.Context, session *Session, media Media) error {
	if !media.Active || media.Locked || media.Hidden {
		return errMediaUnavailable
	}
	if !s.config.Demo && media.CategoryRemoteID != "" {
		categories, generation, err := s.categoriesForMediaGeneration(ctx, media.Type, media.Generation)
		if err != nil {
			return err
		}
		if (media.Generation > 0 && generation != media.Generation) || !mediaCategoryVisible(media, categories) {
			return errMediaUnavailable
		}
	}
	if media.Type == ContentLive && session != nil && !s.config.Demo && !s.config.CatalogPreview {
		state, found, err := s.api.HiddenChannel(ctx, session.AccessToken, media.ID)
		if err != nil {
			return err
		}
		if found && state.Hidden {
			return errMediaUnavailable
		}
	}
	return nil
}

func (s *Server) resumePosition(ctx context.Context, session *Session, id string) int64 {
	if s.config.Demo {
		return 914_000
	}
	if s.config.CatalogPreview {
		return 0
	}
	state, found, err := s.progressForMedia(ctx, session, id)
	if err != nil {
		return 0
	}
	if found && !state.Completed && !state.Removed {
		if state.PositionMS > 10_000 {
			return state.PositionMS - 10_000
		}
		return state.PositionMS
	}
	return 0
}

func (s *Server) progressForMedia(ctx context.Context, session *Session, id string) (PlaybackState, bool, error) {
	state, found, err := s.api.ProgressForMedia(ctx, session.AccessToken, id)
	if apiError := new(APIError); errors.As(err, &apiError) && apiError.Status == http.StatusMethodNotAllowed {
		states, legacyErr := s.progressSet(ctx, session)
		if legacyErr != nil {
			return PlaybackState{}, false, legacyErr
		}
		state, found = states[id]
		err = nil
	}
	return state, found, err
}

func mediaView(media Media, image string) MediaView {
	title := media.Title()
	view := MediaView{ID: media.ID, Title: title, Kind: media.Type, Plot: strings.TrimSpace(media.Plot), Image: image, WatchHref: "/watch/" + url.PathEscape(media.ID), Health: media.Health.Status, CanHide: media.Type == ContentLive,
		Monogram: titleMonogram(title), Tone: stableTone(media.ID)}
	if media.Type == ContentSeries {
		view.WatchHref = "#episodes"
	}
	// The eyebrow says what the title is in a viewer's words, never internal health.
	view.Eyebrow = kindLabel(media.Type)
	if media.Type == ContentLive && media.ChannelNumber != nil {
		view.Eyebrow += fmt.Sprintf(" · Channel %d", *media.ChannelNumber)
	}
	// One metadata line in the TV's order: ★ rating · year · running time · genres.
	if media.Rating != nil && *media.Rating > 0 {
		view.Rating = fmt.Sprintf("%.1f", *media.Rating)
	}
	year := media.Year
	if year == nil {
		year = media.Presentation.Year
	}
	if year != nil && *year > 0 {
		view.Meta = append(view.Meta, strconv.Itoa(*year))
	}
	if duration := metaDuration(media.DurationMS); duration != "" && media.Type != ContentLive {
		view.Meta = append(view.Meta, duration)
	}
	if genres := metaGenres(media.Genre, 2); genres != "" {
		view.Meta = append(view.Meta, genres)
	}
	if media.TechnicalInfo != nil {
		parts := make([]string, 0, 2)
		if media.TechnicalInfo.Width > 0 && media.TechnicalInfo.Height > 0 {
			parts = append(parts, fmt.Sprintf("%d×%d", media.TechnicalInfo.Width, media.TechnicalInfo.Height))
			if media.TechnicalInfo.Height >= 2000 {
				view.Quality = "4K"
			}
		}
		if media.TechnicalInfo.FrameRateFPS > 0 {
			parts = append(parts, fmt.Sprintf("%.2f fps", media.TechnicalInfo.FrameRateFPS))
		}
		view.Technical = strings.Join(parts, " · ")
	}
	return view
}

func visibleCategories(categories []Category) []Category {
	result := make([]Category, 0, len(categories))
	for _, category := range categories {
		if category.Active && !category.Hidden && !category.Locked {
			result = append(result, category)
		}
	}
	sort.SliceStable(result, func(i, j int) bool { return result[i].Label() < result[j].Label() })
	return result
}

func mediaVisibleInCategories(items []Media, categories []Category) []Media {
	visible := make([]Media, 0, len(items))
	for _, media := range items {
		if mediaCategoryVisible(media, categories) {
			visible = append(visible, media)
		}
	}
	return visible
}

func hasCategorizedMedia(items []Media) bool {
	for _, media := range items {
		if media.CategoryRemoteID != "" {
			return true
		}
	}
	return false
}

func commonMediaGeneration(items []Media) (int64, bool) {
	if len(items) == 0 {
		return 0, true
	}
	generation := items[0].Generation
	for _, media := range items[1:] {
		if media.Generation != generation {
			return 0, false
		}
	}
	return generation, true
}

func mediaCategoryVisible(media Media, categories []Category) bool {
	if media.CategoryRemoteID == "" {
		return true
	}
	for _, category := range categories {
		if category.ProviderID == media.ProviderID && category.Type == media.Type && category.RemoteID == media.CategoryRemoteID {
			return category.Active && !category.Hidden && !category.Locked
		}
	}
	return false
}

func demoBrowse(query string, contentType ContentType) []Media {
	query = strings.ToLower(strings.TrimSpace(query))
	needle := titlesearch.New(query)
	items := make([]Media, 0, 12)
	for _, media := range demoMedia() {
		if contentType != "" && media.Type != contentType {
			continue
		}
		if query != "" && !strings.Contains(strings.ToLower(media.Title()+" "+media.Genre), query) && needle.Score(media.Title()) == 0 {
			continue
		}
		items = append(items, media)
	}
	return items
}

func demoCategories(contentType ContentType) []Category {
	return []Category{{RemoteID: "featured", Description: "Featured", Type: contentType, Active: true}, {RemoteID: "recent", Description: "Recently added", Type: contentType, Active: true}}
}

func demoFixtures(now time.Time) FootballPage {
	media := demoBrowse("", ContentLive)
	return FootballPage{Items: []FootballFixture{
		{ID: "fixture-1", League: "Premier League", KickoffAt: now.Add(35 * time.Minute), HomeTeam: "North City", AwayTeam: "Union", Channels: []FootballChannel{{ChannelID: media[1].ID, Name: media[1].Name}}},
		{ID: "fixture-2", League: "Champions League", KickoffAt: now.Add(4 * time.Hour), HomeTeam: "Athletic", AwayTeam: "Olympique", Channels: []FootballChannel{{ChannelID: media[1].ID, Name: media[1].Name}}},
	}}
}

func demoPrograms(mediaID string, now time.Time) []Program {
	start := now.Truncate(30 * time.Minute)
	items := make([]Program, 0, 7)
	for index, title := range []string{"Morning Brief", "The Exchange", "World Report", "Inside Sport", "Documentary Hour", "Evening News", "Late Edition"} {
		from := start.Add(time.Duration(index-2) * time.Hour)
		to := from.Add(time.Hour)
		items = append(items, Program{ID: fmt.Sprint(index), MediaID: mediaID, Title: title, Description: "Live programming", StartAt: &from, EndAt: &to, NowPlaying: now.After(from) && now.Before(to)})
	}
	return items
}

func demoEpisodes(series Media) []Episode {
	items := make([]Episode, 0, 8)
	for index := 1; index <= 8; index++ {
		items = append(items, Episode{ID: fmt.Sprintf("%s:e%d", series.ID, index), SeriesID: series.ID, SeriesName: series.Title(), SeasonNumber: 1, EpisodeNumber: index, Name: fmt.Sprintf("Episode %d", index), Plot: "A new chapter in the story.", DurationMS: int64Ptr(2_700_000)})
	}
	return items
}

func viewerCSRF(session *Session) string {
	if session == nil {
		return ""
	}
	return session.CSRF
}

func subject(session *Session) string {
	if session == nil {
		return "anonymous"
	}
	return session.ID
}

func initials(name string) string {
	fields := strings.Fields(name)
	if len(fields) == 0 {
		return "TV"
	}
	value := []rune(fields[0])[:1]
	if len(fields) > 1 {
		value = append(value, []rune(fields[len(fields)-1])[:1]...)
	}
	return strings.ToUpper(string(value))
}

func allowedSort(value string) string {
	switch value {
	case "provider_order", "newest", "rating", "name_asc", "name_desc":
		return value
	default:
		return "provider_order"
	}
}

func cleanQuery(value string, maximum int) string {
	value = strings.TrimSpace(value)
	if len(value) > maximum {
		value = value[:maximum]
	}
	return strings.Map(func(r rune) rune {
		if r < 0x20 || r == 0x7f {
			return -1
		}
		return r
	}, value)
}

func providerFromForm(r *http.Request) Provider {
	return Provider{DisplayName: strings.TrimSpace(r.FormValue("display_name")), Kind: strings.ToLower(strings.TrimSpace(r.FormValue("kind"))), Secret: ProviderSecret{Endpoint: strings.TrimSpace(r.FormValue("endpoint")), Username: r.FormValue("username"), Password: r.FormValue("password")}}
}

func cloneValues(source url.Values) url.Values {
	cloned := make(url.Values, len(source))
	for key, values := range source {
		cloned[key] = append([]string(nil), values...)
	}
	return cloned
}

func requestReturnTo(r *http.Request, fallback string) string {
	if destination := r.URL.RequestURI(); safeReturnTo(destination) {
		return destination
	}
	return fallback
}

func setCardReturnTo(cards []Card, destination string) {
	for index := range cards {
		cards[index].ReturnTo = destination
	}
}

func setRailReturnTo(rails []Rail, destination string) {
	for index := range rails {
		setCardReturnTo(rails[index].Cards, destination)
	}
}

func safeFormReturnTo(r *http.Request, fallback string) string {
	if destination := r.FormValue("return_to"); safeReturnTo(destination) {
		return destination
	}
	return fallback
}

func samePublicOrigin(left, right string) bool {
	a, errA := url.Parse(left)
	b, errB := url.Parse(right)
	return errA == nil && errB == nil && strings.EqualFold(a.Scheme, b.Scheme) && strings.EqualFold(a.Host, b.Host)
}

func sameRawOrigin(left, right string) bool {
	a, errA := url.Parse(left)
	b, errB := url.Parse(right)
	return errA == nil && errB == nil && a.Host != "" && b.Host != "" && sameOrigin(a, b)
}

func (s *Server) redirect(w http.ResponseWriter, r *http.Request, destination string) {
	if strings.EqualFold(r.Header.Get("HX-Request"), "true") {
		w.Header().Set("HX-Redirect", destination)
		w.WriteHeader(http.StatusNoContent)
		return
	}
	http.Redirect(w, r, destination, http.StatusSeeOther)
}

func isUUIDV4(value string) bool {
	if len(value) != 36 || value[8] != '-' || value[13] != '-' || value[18] != '-' || value[23] != '-' || value[14] != '4' {
		return false
	}
	for index, character := range value {
		if index == 8 || index == 13 || index == 18 || index == 23 {
			continue
		}
		if !strings.ContainsRune("0123456789abcdefABCDEF", character) {
			return false
		}
	}
	return strings.ContainsRune("89abAB", rune(value[19]))
}

func cloneBoolMap(source map[string]bool) map[string]bool {
	copy := make(map[string]bool, len(source))
	for key, value := range source {
		copy[key] = value
	}
	return copy
}

func cloneProgressMap(source map[string]PlaybackState) map[string]PlaybackState {
	copy := make(map[string]PlaybackState, len(source))
	for key, value := range source {
		copy[key] = value
	}
	return copy
}

func pruneBoolCache(cache map[string]cachedHidden, now time.Time, maximum int) {
	if len(cache) < maximum {
		return
	}
	for key, value := range cache {
		if !value.expiresAt.After(now) {
			delete(cache, key)
		}
	}
	for len(cache) >= maximum {
		for key := range cache {
			delete(cache, key)
			break
		}
	}
}

func pruneProgressCache(cache map[string]cachedProgress, now time.Time, maximum int) {
	if len(cache) < maximum {
		return
	}
	for key, value := range cache {
		if !value.expiresAt.After(now) {
			delete(cache, key)
		}
	}
	for len(cache) >= maximum {
		for key := range cache {
			delete(cache, key)
			break
		}
	}
}

func capTicketExpiry(sessionExpiry time.Time) time.Time {
	maximum := time.Now().Add(8 * time.Hour)
	if sessionExpiry.Before(maximum) {
		return sessionExpiry
	}
	return maximum
}

func deliveryMode(rawURL, extension string) string {
	parsed, err := url.Parse(rawURL)
	if err != nil || parsed == nil {
		return "direct"
	}
	extension = strings.TrimPrefix(strings.ToLower(strings.TrimSpace(extension)), ".")
	if strings.HasSuffix(strings.ToLower(parsed.Path), ".m3u8") || extension == "m3u8" {
		return "hls"
	}
	// Some providers use an opaque endpoint without a container suffix. Try
	// native playback first, then HLS if the browser rejects that response.
	lastSegment := parsed.Path[strings.LastIndex(parsed.Path, "/")+1:]
	if extension == "" && !strings.Contains(lastSegment, ".") {
		return "auto"
	}
	return "direct"
}

func browserPlaybackSource(rawURL string, kind ContentType, extension string) (string, string) {
	delivery := deliveryMode(rawURL, extension)
	if kind != ContentLive || delivery == "hls" || !strings.EqualFold(strings.TrimSpace(extension), "ts") {
		return rawURL, delivery
	}
	parsed, err := url.Parse(rawURL)
	if err != nil || !strings.HasSuffix(strings.ToLower(parsed.Path), ".ts") {
		return rawURL, delivery
	}
	path := parsed.EscapedPath()
	parts := strings.Split(path, "/")
	if len(parts) < 5 || parts[len(parts)-4] != "live" || !strings.HasSuffix(strings.ToLower(path), ".ts") || parsed.RawQuery != "" {
		return rawURL, delivery
	}
	parsed.RawPath = path[:len(path)-3] + ".m3u8"
	parsed.Path = parsed.Path[:len(parsed.Path)-3] + ".m3u8"
	return parsed.String(), "hls"
}

// Called with catalogMu held. Viewer-scoped caches must remain bounded even
// when many short-lived sessions (or token rotations) reach this process.
func pruneCatalogCache[K comparable, V any](cache map[K]V, incoming K, expires func(V) time.Time) {
	if _, exists := cache[incoming]; exists || len(cache) < maximumCatalogCacheEntries {
		return
	}
	now := time.Now()
	for key, entry := range cache {
		if !expires(entry).After(now) {
			delete(cache, key)
		}
	}
	for key := range cache {
		if len(cache) < maximumCatalogCacheEntries {
			break
		}
		delete(cache, key)
	}
}
