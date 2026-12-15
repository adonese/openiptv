package webapp

import (
	"encoding/json"
	"errors"
	"net/http"
	"net/netip"
	"net/url"
	"strconv"
	"strings"
	"time"

	"golang.org/x/net/idna"
	"openiptv/server/iptv-catalog/internal/providernet"
)

func contentSecurityPolicy(player, subtitles bool) string {
	media, connect, upgrade := "'self' blob:", "'self'", ""
	if player {
		// Providers may delegate playlists, keys or media to HTTPS CDN origins
		// that become known only after the viewer's first request.
		media, connect, upgrade = "'self' blob: https:", "'self' https:", "; upgrade-insecure-requests"
	}
	if subtitles {
		// hls.js initializes a removable text track with an empty data:,WEBVTT
		// source before supplying the actual cues from the playlist.
		media += " data:"
	}
	return "default-src 'self'; img-src 'self' data:; media-src " + media + "; worker-src 'self' blob:; script-src 'self'; style-src 'self'; connect-src " + connect + "; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'" + upgrade
}

type browserSource struct {
	URL      string `json:"url"`
	Delivery string `json:"delivery"`
}

// Resolve on the user's Play action. The selected account and provider are
// checked again, including the episode's parent and the viewer's visibility.
func (s *Server) watchSource(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	w.Header().Set("Cross-Origin-Resource-Policy", "same-origin")
	session, ok := s.validJSONMutation(w, r)
	if !ok {
		return
	}
	source, ok := s.currentBrowserSource(w, r, session, r.PathValue("id"), r.URL.Query().Get("series"))
	if !ok {
		return
	}
	if !strings.HasPrefix(source.URL, "https://") {
		http.Error(w, "The provider stream changed. Reload the player.", http.StatusConflict)
		return
	}
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(source)
}

// A top-level media document can open an HTTP stream even when the HTTPS
// player cannot embed it. Only a deliberate navigation may leave the site.
func (s *Server) openNativeStream(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("Cross-Origin-Resource-Policy", "same-origin")
	if r.Method != http.MethodGet || strings.Contains(r.Header.Get("Sec-Purpose")+r.Header.Get("Purpose"), "prefetch") ||
		r.Header.Get("Sec-Fetch-Site") == "cross-site" ||
		(r.Header.Get("Sec-Fetch-Mode") != "" && (r.Header.Get("Sec-Fetch-Mode") != "navigate" || r.Header.Get("Sec-Fetch-Dest") != "document" || r.Header.Get("Sec-Fetch-User") != "?1")) {
		http.Error(w, "Open this stream from its player page.", http.StatusForbidden)
		return
	}
	session, err := s.currentSession(r)
	if err != nil || session == nil {
		http.Error(w, "Sign in to open this stream.", http.StatusUnauthorized)
		return
	}
	ticket, err := s.tickets.Open(r.PathValue("ticket"), session.ID)
	if err != nil || !strings.HasPrefix(ticket.MediaID, "native:") {
		http.Error(w, "The link expired. Return to the player and reload.", http.StatusNotFound)
		return
	}
	ref, err := url.Parse(ticket.URL)
	if err != nil {
		http.NotFound(w, r)
		return
	}
	s.bindCatalogSession(r, session)
	source, ok := s.currentBrowserSource(w, r, session, strings.TrimPrefix(ticket.MediaID, "native:"), ref.Query().Get("series"))
	if !ok {
		return
	}
	// http.Redirect also writes the credential-bearing destination into HTML.
	w.Header().Set("Location", source.URL)
	w.WriteHeader(http.StatusSeeOther)
}

func (s *Server) currentBrowserSource(w http.ResponseWriter, r *http.Request, session *Session, id, seriesID string) (browserSource, bool) {
	media, episode, err := s.playable(r.Context(), session, id, seriesID)
	if err != nil {
		status := upstreamResponseStatus(err)
		if errors.Is(err, errMediaUnavailable) {
			status = http.StatusNotFound
		}
		http.Error(w, "That stream is unavailable.", status)
		return browserSource{}, false
	}
	source, err := directCatalogSource(media, episode)
	if err != nil {
		http.Error(w, err.Error(), http.StatusUnprocessableEntity)
		return browserSource{}, false
	}
	return source, true
}

func directCatalogSource(media Media, episode *Episode) (browserSource, error) {
	raw, extension, headers := media.StreamURL, media.ContainerExtension, media.Headers
	delivery := deliveryMode(raw, extension)
	if episode != nil {
		raw, headers = episode.StreamURL, episode.Headers
		delivery = deliveryMode(raw, episode.ContainerExtension)
	} else if media.Type != ContentLive && media.Type != ContentMovie {
		return browserSource{}, errors.New("Choose a channel, movie or episode.")
	} else if media.Metadata["xtream:direct_source"] == "" {
		raw, delivery = browserPlaybackSource(raw, media.Type, extension)
	}
	// Native media requests use the browser's own user-agent. A catalog
	// source requiring other custom headers needs a browser-compatible URL.
	// Never hand those headers to a redirected manifest, key or CDN.
	for name, value := range headers {
		if value != "" && !strings.EqualFold(name, "User-Agent") {
			return browserSource{}, errors.New("This provider requires custom playback headers. Open this title in the TV app.")
		}
	}
	u, err := url.Parse(raw)
	if err != nil || len(raw) > maximumTicketURLBytes || !publicPlaybackHost(u.Hostname()) || u.Fragment != "" || u.User != nil || (u.Scheme != "https" && u.Scheme != "http") {
		return browserSource{}, errors.New("This title has no browser-compatible stream address.")
	}
	if port := u.Port(); port != "" {
		n, err := strconv.ParseUint(port, 10, 16)
		if err != nil || n == 0 {
			return browserSource{}, errors.New("This title has an invalid playback port.")
		}
	}
	return browserSource{URL: u.String(), Delivery: delivery}, nil
}

// No server-side DNS or provider probe. Named destinations are resolved on the
// viewer's device. Reject special-use names and require canonical public IP
// literals because browsers also accept abbreviated and numeric host forms.
func publicPlaybackHost(name string) bool {
	if ip, err := netip.ParseAddr(name); err == nil {
		return providernet.PublicAddress(ip)
	}
	ascii, err := idna.Lookup.ToASCII(name)
	if err != nil {
		return false
	}
	name = strings.TrimSuffix(strings.ToLower(ascii), ".")
	dot := strings.LastIndexByte(name, '.')
	if dot < 1 || strings.HasSuffix(name, ".home.arpa") {
		return false
	}
	tld := name[dot+1:]
	switch tld {
	case "local", "localhost", "internal", "home", "lan":
		return false
	}
	return len(tld) > 0 && tld[0] >= 'a' && tld[0] <= 'z'
}

func (s *Server) prepareBrowserPlayer(w http.ResponseWriter, session *Session, player *PlayerView, media Media, episode *Episode) error {
	source, err := directCatalogSource(media, episode)
	if err != nil {
		return err
	}
	path := "/watch/" + url.PathEscape(player.ID)
	query := ""
	if episode != nil {
		query = "?series=" + url.QueryEscape(media.ID)
	}
	if strings.HasPrefix(source.URL, "https://") {
		player.SourceEndpoint = path + "/source" + query
		w.Header().Set("Content-Security-Policy", contentSecurityPolicy(true, !player.Live))
		player.ActivityToken = s.signActivity(session.ID, feedActivity{MediaID: player.ID, Open: "playback_start"}, time.Now().UnixMilli())
		return nil
	}
	// The native handle retains only a local catalog reference. Clicking it
	// re-authorizes that reference with the current session and provider.
	expires := time.Now().Add(15 * time.Minute)
	if session.ExpiresAt.Before(expires) {
		expires = session.ExpiresAt
	}
	handle, err := s.tickets.Issue(StreamTicket{Subject: session.ID, MediaID: "native:" + player.ID, URL: s.config.PublicURL + path + query, ExpiresAt: expires})
	if err != nil {
		return errors.New("The stream could not be prepared.")
	}
	player.NativeHref = "/open/" + handle
	return nil
}
