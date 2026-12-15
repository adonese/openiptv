package main

import (
	"maps"
	"net/http"
	"slices"
	"strings"
)

// Match the existing Android Xtream client's default when a source does not
// override it. An account must never inherit the operator's upstream identity.
const managedDefaultUserAgent = "OpenIPTV/0.1 Android"

func managedCatalogSourceHeaders(config ManagedCatalogConfiguration) (map[string]string, error) {
	userAgent := config.Extra["user_agent"]
	if !validManagedHeaderValue(userAgent) {
		return nil, ErrManagedCatalogProviderInvalid
	}
	if strings.TrimSpace(userAgent) == "" {
		userAgent = managedDefaultUserAgent
	}
	headers := map[string]string{"User-Agent": userAgent}
	seen := make(map[string]bool)
	for key, value := range config.Extra {
		if !strings.HasPrefix(key, "header.") {
			continue
		}
		name := strings.TrimPrefix(key, "header.")
		if !validManagedHeaderName(name) || !validManagedHeaderValue(value) {
			return nil, ErrManagedCatalogProviderInvalid
		}
		name = http.CanonicalHeaderKey(name)
		if seen[name] || reservedManagedHeader(name) {
			return nil, ErrManagedCatalogProviderInvalid
		}
		seen[name] = true
		// Like the direct client, an explicit header.User-Agent overrides the
		// profile user_agent. Empty values (including UA) remain intentional.
		headers[name] = value
	}
	// Keep accepted settings usable by the web stream-ticket proxy as well as
	// direct players (internal/webapp/ticket.go uses the same aggregate limit).
	totalBytes := 0
	for name, value := range headers {
		totalBytes += len(name) + len(value)
	}
	if totalBytes > 32<<10 {
		return nil, ErrManagedCatalogProviderInvalid
	}
	return headers, nil
}

func validManagedHeaderName(name string) bool {
	if len(name) == 0 || len(name) > 80 {
		return false
	}
	for _, ch := range name {
		if (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || strings.ContainsRune("!#$%&'*+-.^_`|~", ch) {
			continue
		}
		return false
	}
	return true
}

func validManagedHeaderValue(value string) bool {
	if len(value) > 8192 {
		return false
	}
	for _, ch := range value {
		if (ch < 32 && ch != '\t') || ch == 127 {
			return false
		}
	}
	return true
}

func reservedManagedHeader(name string) bool {
	switch name {
	case "Host", "Connection", "Proxy-Connection", "Keep-Alive", "Proxy-Authenticate", "Proxy-Authorization", "Te", "Trailer", "Transfer-Encoding", "Upgrade", "Content-Length":
		return true
	}
	lower := strings.ToLower(name)
	return strings.HasPrefix(lower, "x-openiptv-") || strings.HasPrefix(lower, "sec-") || strings.HasPrefix(lower, "x-forwarded-")
}

// These copies form the response boundary: no sensitive header is attached to
// a store result that might subsequently be persisted or shared by a flight.
func (s *Service) mediaWithPlaybackHeaders(media *Media) *Media {
	if media == nil || s.upstream.sourceHeaders == nil {
		return media
	}
	copy := *media
	copy.Headers = maps.Clone(s.upstream.sourceHeaders)
	return &copy
}

func (s *Service) episodeWithPlaybackHeaders(episode *Episode) *Episode {
	if episode == nil || s.upstream.sourceHeaders == nil {
		return episode
	}
	copy := *episode
	copy.Headers = maps.Clone(s.upstream.sourceHeaders)
	return &copy
}

func (s *Service) mediaListWithPlaybackHeaders(items []Media) []Media {
	if s.upstream.sourceHeaders == nil {
		return items
	}
	items = slices.Clone(items)
	for index := range items {
		items[index] = *s.mediaWithPlaybackHeaders(&items[index])
	}
	return items
}

func (s *Service) episodesWithPlaybackHeaders(items []Episode) []Episode {
	if s.upstream.sourceHeaders == nil {
		return items
	}
	items = slices.Clone(items)
	for index := range items {
		items[index] = *s.episodeWithPlaybackHeaders(&items[index])
	}
	return items
}

func (s *Service) feedWithPlaybackHeaders(feed FeedResponse) FeedResponse {
	if s.upstream.sourceHeaders == nil {
		return feed
	}
	feed.Sections = slices.Clone(feed.Sections)
	for section := range feed.Sections {
		items := slices.Clone(feed.Sections[section].Items)
		for index := range items {
			items[index].Media = s.mediaWithPlaybackHeaders(items[index].Media)
			items[index].ParentSeries = s.mediaWithPlaybackHeaders(items[index].ParentSeries)
			items[index].Episode = s.episodeWithPlaybackHeaders(items[index].Episode)
		}
		feed.Sections[section].Items = items
	}
	return feed
}
