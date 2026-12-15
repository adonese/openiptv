package main

import (
	"bytes"
	"container/list"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"
)

// The TV app finds online subtitles through the catalog because it must not
// hold the OpenSubtitles API key. The catalog keeps the key and the optional
// account login (SOPS secrets) and talks to OpenSubtitles the way the Android
// app's OpenSubtitlesClient does.

const (
	openSubtitlesAPIBase           = "https://api.opensubtitles.com/api/v1"
	openSubtitlesUserAgent         = "OpenIPTV v1.0"
	maximumOpenSubtitlesJSONBytes  = 2 << 20
	maximumOpenSubtitlesRedirects  = 5
	maximumOpenSubtitlesTokenBytes = 16 << 10
	maximumSubtitleSearchResults   = 120
	maximumSubtitleSearchLanguages = 10
	maximumSubtitleSearchQuery     = 200
	maximumSubtitleSearchCacheSize = 256
)

var (
	errSubtitleSearchNotConfigured   = errors.New("subtitle search is not configured")
	errSubtitleSearchUnavailable     = errors.New("subtitle search is unavailable right now")
	errSubtitleSearchRateLimited     = errors.New("OpenSubtitles is limiting requests; try again later")
	errSubtitleSearchQuota           = errors.New("OpenSubtitles daily download limit reached; try again later")
	errSubtitleSearchDailyLimit      = errors.New("the daily subtitle download limit is reached; try again later")
	errSubtitleSearchPrepareDeferred = errors.New("few OpenSubtitles downloads remain; background preparation waits")
	errSubtitleFileNotFound          = errors.New("subtitle file not found")
	// errOpenSubtitlesUnauthorized is an upstream 401. A token is refreshed
	// once; otherwise the catalog's own key is at fault, never the viewer.
	errOpenSubtitlesUnauthorized = errors.New("OpenSubtitles rejected the catalog's credentials")
	// errSubtitleSearchLoginRejected: the configured account was refused and
	// the catalog waits before logging in again. Downloads need the login.
	errSubtitleSearchLoginRejected = errors.New("OpenSubtitles refused the catalog's account; downloads wait until the login is retried")
	// errOpenSubtitlesLoginLimited is a throttled /login (one per second, or
	// a 429): that request waits, downloads are not paused.
	errOpenSubtitlesLoginLimited = fmt.Errorf("%w (login)", errSubtitleSearchRateLimited)

	subtitleSearchLanguagePattern = regexp.MustCompile(`^[a-z]{2,3}(?:-[a-z]{2})?$`)
)

// subtitleSearchError carries how long a client should wait before retrying.
type subtitleSearchError struct {
	kind       error
	retryAfter time.Duration
	detail     string
	// resetAt is when OpenSubtitles says its download quota resets, if known.
	resetAt time.Time
	// status is the upstream HTTP status, when there was one.
	status int
}

func (e *subtitleSearchError) Error() string {
	if e.detail == "" {
		return e.kind.Error()
	}
	return e.kind.Error() + ": " + e.detail
}

func (e *subtitleSearchError) Unwrap() error { return e.kind }

func subtitleSearchFailure(kind error, retryAfter time.Duration, detail string) error {
	return &subtitleSearchError{kind: kind, retryAfter: retryAfter, detail: detail}
}

const (
	// OpenSubtitles tokens last 24 hours; a fresh login a little sooner.
	openSubtitlesTokenLifetime = 23 * time.Hour
	// OpenSubtitles allows one login per second.
	openSubtitlesLoginSpacing = time.Second
	// OpenSubtitles locks an account after ten failed logins, so a refused
	// login waits hours before the next try: 6 h, doubling, at most 48 h.
	openSubtitlesRejectedBackoff = 6 * time.Hour
	openSubtitlesRejectedMaximum = 48 * time.Hour
	// A login that failed for another reason (5xx, network, a malformed
	// answer) waits 1 minute, doubling, at most 30.
	openSubtitlesLoginFailureBackoff = time.Minute
	openSubtitlesLoginFailureMaximum = 30 * time.Minute
	openSubtitlesLoginTimeout        = 30 * time.Second
)

// loginFlight is one login that every request needing a token waits on.
type loginFlight struct {
	done    chan struct{}
	session openSubtitlesSession
	err     error
}

type openSubtitlesSession struct {
	base  string
	token string
}

type openSubtitlesClient struct {
	apiKey, username, password string
	baseURL                    string
	// api never follows redirects itself: send follows same-host ones, so
	// the key and token never leave the API origin.
	api *http.Client
	// files follows redirects between OpenSubtitles download hosts only.
	files *http.Client

	now  func() time.Time
	wait func(context.Context, time.Duration) error

	// mu guards the fields below. It is never held across network I/O or a
	// wait: one login runs at a time as a flight that callers wait on, each
	// with its own context.
	mu        sync.Mutex
	session   *openSubtitlesSession
	sessionAt time.Time
	lastLogin time.Time
	flight    *loginFlight
	// rejections counts refused logins in a row; none is tried before
	// rejectedUntil. failures and retryAt do the same for logins that failed
	// otherwise. loginBlockedUntil honours a 429 from /login.
	rejections        int
	rejectedUntil     time.Time
	failures          int
	retryAt           time.Time
	loginBlockedUntil time.Time
}

var errUnsafeSubtitleLink = errors.New("unsafe subtitle download link")

func newOpenSubtitlesClient(cfg OpenSubtitlesConfig, client *http.Client) *openSubtitlesClient {
	if client == nil {
		client = &http.Client{}
	}
	api := *client
	api.Timeout = 20 * time.Second
	api.CheckRedirect = func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }
	files := *client
	files.Timeout = 30 * time.Second
	files.CheckRedirect = func(request *http.Request, via []*http.Request) error {
		if len(via) > maximumOpenSubtitlesRedirects || !allowedSubtitleFileURL(request.URL) {
			return errUnsafeSubtitleLink
		}
		return nil
	}
	return &openSubtitlesClient{
		apiKey: cfg.APIKey, username: cfg.Username, password: cfg.Password,
		baseURL: openSubtitlesAPIBase, api: &api, files: &files, now: time.Now, wait: sleepContext,
	}
}

func sleepContext(ctx context.Context, d time.Duration) error {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-timer.C:
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

// loginRefused is the clear error a download gets while a configured login
// waits out a refusal or a failure; nil when it may log in.
func (c *openSubtitlesClient) loginRefused() error {
	if c.username == "" {
		return nil
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	now := c.now()
	switch {
	case now.Before(c.rejectedUntil):
		return subtitleSearchFailure(errSubtitleSearchLoginRejected, c.rejectedUntil.Sub(now), "login refused")
	case now.Before(c.retryAt):
		return subtitleSearchFailure(errSubtitleSearchUnavailable, c.retryAt.Sub(now), "login failed; retrying shortly")
	}
	return nil
}

// currentSession logs in on first use and keeps the token for its lifetime.
// Without a login, or while a configured one waits, requests carry the API
// key alone.
func (c *openSubtitlesClient) currentSession(ctx context.Context) (openSubtitlesSession, error) {
	if c.username == "" {
		return openSubtitlesSession{base: c.baseURL}, nil
	}
	c.mu.Lock()
	if c.session != nil && c.now().Sub(c.sessionAt) < openSubtitlesTokenLifetime {
		session := *c.session
		c.mu.Unlock()
		return session, nil
	}
	c.session = nil
	flight := c.loginFlightLocked()
	c.mu.Unlock()
	return awaitLogin(ctx, flight)
}

func (c *openSubtitlesClient) refreshSession(ctx context.Context, expired openSubtitlesSession) (openSubtitlesSession, error) {
	c.mu.Lock()
	// Another request may already have replaced the token this one used.
	if c.session != nil && c.session.token != expired.token {
		session := *c.session
		c.mu.Unlock()
		return session, nil
	}
	c.session = nil
	flight := c.loginFlightLocked()
	c.mu.Unlock()
	return awaitLogin(ctx, flight)
}

func (c *openSubtitlesClient) loginFlightLocked() *loginFlight {
	if c.flight == nil {
		flight := &loginFlight{done: make(chan struct{})}
		c.flight = flight
		go func() {
			session, err := c.login()
			c.mu.Lock()
			if c.flight == flight {
				c.flight = nil
			}
			c.mu.Unlock()
			flight.session, flight.err = session, err
			close(flight.done)
		}()
	}
	return c.flight
}

func awaitLogin(ctx context.Context, flight *loginFlight) (openSubtitlesSession, error) {
	select {
	case <-flight.done:
		return flight.session, flight.err
	case <-ctx.Done():
		return openSubtitlesSession{}, ctx.Err()
	}
}

// login runs one /login for every waiting request, on its own deadline. A
// failure never leads straight to another attempt: a refusal (400, 401, 403)
// waits 6 h and more, a 429 its Retry-After, anything else a minute and more.
func (c *openSubtitlesClient) login() (openSubtitlesSession, error) {
	anonymous := openSubtitlesSession{base: c.baseURL}
	c.mu.Lock()
	now := c.now()
	if now.Before(c.rejectedUntil) || now.Before(c.retryAt) {
		c.mu.Unlock()
		return anonymous, nil
	}
	if now.Before(c.loginBlockedUntil) {
		wait := c.loginBlockedUntil.Sub(now)
		c.mu.Unlock()
		return openSubtitlesSession{}, subtitleSearchFailure(errOpenSubtitlesLoginLimited, wait, "login rate limited")
	}
	var gap time.Duration
	if !c.lastLogin.IsZero() {
		gap = openSubtitlesLoginSpacing - now.Sub(c.lastLogin)
	}
	c.mu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), openSubtitlesLoginTimeout)
	defer cancel()
	if gap > 0 {
		if err := c.wait(ctx, gap); err != nil {
			return openSubtitlesSession{}, subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, "login wait")
		}
	}
	c.mu.Lock()
	c.lastLogin = c.now()
	attempt := c.lastLogin
	c.mu.Unlock()
	body, _ := json.Marshal(map[string]string{"username": c.username, "password": c.password})
	data, err := c.send(ctx, http.MethodPost, c.baseURL+"/login", body, "")
	var session openSubtitlesSession
	if err == nil {
		session, err = c.loginSession(data)
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	var failure *subtitleSearchError
	errors.As(err, &failure)
	status := 0
	if failure != nil {
		status = failure.status
	}
	switch {
	case err == nil:
		c.session, c.sessionAt = &session, attempt
		c.rejections, c.rejectedUntil, c.failures, c.retryAt = 0, time.Time{}, 0, time.Time{}
		return session, nil
	case status == http.StatusTooManyRequests:
		wait := time.Minute
		if failure.retryAfter > 0 {
			wait = failure.retryAfter
		}
		c.loginBlockedUntil = attempt.Add(wait)
		log.Printf("event=subtitle_search_login_rate_limited retry_in=%s", wait)
		return openSubtitlesSession{}, subtitleSearchFailure(errOpenSubtitlesLoginLimited, wait, "login rate limited")
	case status == http.StatusBadRequest || status == http.StatusUnauthorized || status == http.StatusForbidden:
		c.rejections++
		backoff := openSubtitlesRejectedMaximum
		if c.rejections <= 3 {
			backoff = openSubtitlesRejectedBackoff << (c.rejections - 1)
		}
		c.rejectedUntil = attempt.Add(backoff)
		log.Printf("event=subtitle_search_login_rejected status=%d attempts=%d next_attempt_in=%s detail=%q", status, c.rejections, backoff,
			"OpenSubtitles refused the configured account (it locks one after ten failures); searching with the API key alone and holding downloads until then")
		return anonymous, nil
	default:
		c.failures++
		backoff := openSubtitlesLoginFailureMaximum
		if c.failures <= 5 {
			backoff = min(openSubtitlesLoginFailureBackoff<<(c.failures-1), openSubtitlesLoginFailureMaximum)
		}
		c.retryAt = attempt.Add(backoff)
		log.Printf("event=subtitle_search_login_failed status=%d attempts=%d next_attempt_in=%s error=%q", status, c.failures, backoff, redactError(err))
		return anonymous, nil
	}
}

// loginSession reads a successful /login answer.
func (c *openSubtitlesClient) loginSession(data []byte) (openSubtitlesSession, error) {
	var response struct {
		Token   string `json:"token"`
		BaseURL string `json:"base_url"`
	}
	if json.Unmarshal(data, &response) != nil || len(response.Token) < 16 ||
		len(response.Token) > maximumOpenSubtitlesTokenBytes || strings.IndexFunc(response.Token, unicode.IsControl) >= 0 {
		return openSubtitlesSession{}, subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, "invalid login response")
	}
	session := openSubtitlesSession{base: c.baseURL, token: response.Token}
	if strings.TrimSpace(response.BaseURL) != "" {
		host, ok := openSubtitlesAPIHost(response.BaseURL)
		if !ok {
			return openSubtitlesSession{}, subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, "login named an unsafe API host")
		}
		session.base = "https://" + host + "/api/v1"
	}
	return session, nil
}

// withSession runs call once, and once more with a fresh login when
// OpenSubtitles says the token expired.
func (c *openSubtitlesClient) withSession(ctx context.Context, needsLogin bool, call func(openSubtitlesSession) error) error {
	session, err := c.currentSession(ctx)
	if err != nil {
		return err
	}
	// A download with a configured login never goes out anonymously: some API
	// keys allow no anonymous downloads, and a failed login says why itself.
	if needsLogin && session.token == "" {
		if refused := c.loginRefused(); refused != nil {
			return refused
		}
	}
	err = call(session)
	if session.token == "" || !errors.Is(err, errOpenSubtitlesUnauthorized) {
		return err
	}
	// One fresh login, then a clear failure: never a loop.
	if session, err = c.refreshSession(ctx, session); err != nil {
		return err
	}
	if session.token == "" {
		if refused := c.loginRefused(); refused != nil {
			return refused
		}
	}
	return call(session)
}

func (c *openSubtitlesClient) search(ctx context.Context, query string) ([]SubtitleSearchItem, error) {
	var items []SubtitleSearchItem
	err := c.withSession(ctx, false, func(session openSubtitlesSession) error {
		data, err := c.send(ctx, http.MethodGet, session.base+"/subtitles?"+query, nil, session.token)
		if err == nil {
			items, err = parseOpenSubtitlesSearch(data)
		}
		return err
	})
	return items, err
}

// openSubtitlesDownload is a link OpenSubtitles issued. Issuing it is what
// spends a download from the account's quota, so charged is set by any
// successful answer, even one whose link is then refused.
type openSubtitlesDownload struct {
	charged       bool
	link          *url.URL
	fileName      string
	remaining     int
	remainingSeen bool
	resetAt       time.Time
}

func (c *openSubtitlesClient) requestDownload(ctx context.Context, fileID int64) (openSubtitlesDownload, error) {
	// A configured account that was refused: no anonymous download meanwhile
	// (some API keys allow none), and nothing spent.
	if refused := c.loginRefused(); refused != nil {
		return openSubtitlesDownload{}, refused
	}
	body, _ := json.Marshal(map[string]any{"file_id": fileID, "sub_format": "srt"})
	var download openSubtitlesDownload
	err := c.withSession(ctx, true, func(session openSubtitlesSession) error {
		data, err := c.send(ctx, http.MethodPost, session.base+"/download", body, session.token)
		if err != nil {
			return err
		}
		download.charged = true
		fields := decodeJSONFields(data)
		if fields == nil {
			return subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, "invalid download response")
		}
		link, err := url.Parse(strings.TrimSpace(fields.text("link")))
		if err != nil || !allowedSubtitleFileURL(link) {
			return subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, "OpenSubtitles returned an unsafe download link")
		}
		download = openSubtitlesDownload{charged: true, link: link, fileName: subtitleBaseName(fields.text("file_name")), resetAt: openSubtitlesResetTime(fields)}
		if remaining, ok := fields.integer("remaining"); ok {
			download.remaining, download.remainingSeen = int(remaining), true
		}
		return nil
	})
	return download, err
}

// fetchFile downloads a link without the API key or token.
func (c *openSubtitlesClient) fetchFile(ctx context.Context, link *url.URL) ([]byte, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, link.String(), nil)
	if err != nil {
		return nil, subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, "invalid download link")
	}
	request.Header.Set("User-Agent", openSubtitlesUserAgent)
	request.Header.Set("Accept", "application/octet-stream, application/zip, text/plain, */*")
	response, err := c.files.Do(request)
	if err != nil {
		if errors.Is(err, errUnsafeSubtitleLink) {
			return nil, subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, "the download redirected to an unsafe host")
		}
		return nil, subtitleSearchTransportFailure(err)
	}
	defer response.Body.Close()
	if !allowedSubtitleFileURL(response.Request.URL) {
		return nil, subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, "the download ended on an unsafe host")
	}
	if response.StatusCode < 200 || response.StatusCode > 299 {
		return nil, openSubtitlesStatusFailure(response, nil)
	}
	if response.ContentLength > maximumSubtitleDownloadBytes {
		return nil, errSubtitleFileTooLarge
	}
	data, err := io.ReadAll(io.LimitReader(response.Body, maximumSubtitleDownloadBytes+1))
	if err != nil {
		return nil, subtitleSearchTransportFailure(err)
	}
	if len(data) > maximumSubtitleDownloadBytes {
		return nil, errSubtitleFileTooLarge
	}
	return data, nil
}

// send makes one API call with the key, following only HTTPS GET redirects
// on the same host.
func (c *openSubtitlesClient) send(ctx context.Context, method, rawURL string, body []byte, token string) ([]byte, error) {
	target, err := url.Parse(rawURL)
	if err != nil {
		return nil, subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, "invalid API URL")
	}
	origin := target.Host
	for redirects := 0; ; redirects++ {
		request, err := http.NewRequestWithContext(ctx, method, target.String(), bytes.NewReader(body))
		if err != nil {
			return nil, subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, "invalid API URL")
		}
		request.Header.Set("Api-Key", c.apiKey)
		request.Header.Set("User-Agent", openSubtitlesUserAgent)
		request.Header.Set("Accept", "application/json")
		if body != nil {
			request.Header.Set("Content-Type", "application/json")
		}
		if token != "" {
			request.Header.Set("Authorization", "Bearer "+token)
		}
		response, err := c.api.Do(request)
		if err != nil {
			return nil, subtitleSearchTransportFailure(err)
		}
		switch response.StatusCode {
		case http.StatusMovedPermanently, http.StatusFound, http.StatusSeeOther,
			http.StatusTemporaryRedirect, http.StatusPermanentRedirect:
			location := response.Header.Get("Location")
			_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 64<<10))
			response.Body.Close()
			next, err := target.Parse(location)
			if method != http.MethodGet || location == "" || err != nil || next.Scheme != "https" ||
				next.Host != origin || next.User != nil || redirects >= maximumOpenSubtitlesRedirects {
				return nil, subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, "unsafe or repeated API redirect")
			}
			target = next
			continue
		}
		data, readErr := io.ReadAll(io.LimitReader(response.Body, maximumOpenSubtitlesJSONBytes+1))
		response.Body.Close()
		if response.StatusCode < 200 || response.StatusCode > 299 {
			return nil, openSubtitlesStatusFailure(response, data)
		}
		if readErr != nil {
			return nil, subtitleSearchTransportFailure(readErr)
		}
		if len(data) > maximumOpenSubtitlesJSONBytes {
			return nil, subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, "response too large")
		}
		return data, nil
	}
}

func subtitleSearchTransportFailure(err error) error {
	// A url.Error names the URL, and a download link is a credential.
	var urlErr *url.Error
	if errors.As(err, &urlErr) {
		err = urlErr.Err
	}
	return subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, redactError(err))
}

func openSubtitlesStatusFailure(response *http.Response, body []byte) error {
	status := response.StatusCode
	detail := "HTTP " + strconv.Itoa(status)
	retryAfter := min(parseRetryAfter(response.Header.Get("Retry-After"), time.Now()), 24*time.Hour)
	switch status {
	case http.StatusUnauthorized:
		return &subtitleSearchError{kind: errOpenSubtitlesUnauthorized, retryAfter: time.Hour, detail: detail, status: status}
	case http.StatusNotFound, http.StatusGone:
		return &subtitleSearchError{kind: errSubtitleFileNotFound, detail: detail, status: status}
	case http.StatusForbidden, http.StatusNotAcceptable, http.StatusTooManyRequests:
		kind := errSubtitleSearchQuota
		if status == http.StatusTooManyRequests {
			kind = errSubtitleSearchRateLimited
		}
		failure := &subtitleSearchError{kind: kind, retryAfter: retryAfter, detail: detail, status: status,
			resetAt: openSubtitlesResetTime(decodeJSONFields(body))}
		if failure.retryAfter == 0 && time.Until(failure.resetAt) > 0 {
			failure.retryAfter = time.Until(failure.resetAt)
		}
		return failure
	}
	return &subtitleSearchError{kind: errSubtitleSearchUnavailable, retryAfter: 30 * time.Second, detail: detail, status: status}
}

func openSubtitlesResetTime(fields jsonFields) time.Time {
	at, err := time.Parse(time.RFC3339, strings.TrimSpace(fields.text("reset_time_utc")))
	if err != nil {
		return time.Time{}
	}
	return at.UTC()
}

// openSubtitlesAPIHost accepts a login's base_url only on opensubtitles.com.
func openSubtitlesAPIHost(raw string) (string, bool) {
	raw = strings.TrimSpace(raw)
	if !strings.Contains(raw, "://") {
		raw = "https://" + raw
	}
	parsed, err := url.Parse(raw)
	if err != nil || parsed.Scheme != "https" || parsed.User != nil {
		return "", false
	}
	host := strings.TrimSuffix(strings.ToLower(parsed.Hostname()), ".")
	return host, host == "opensubtitles.com" || strings.HasSuffix(host, ".opensubtitles.com")
}

func allowedSubtitleFileURL(link *url.URL) bool {
	if link == nil || link.Scheme != "https" || link.User != nil {
		return false
	}
	host := strings.TrimSuffix(strings.ToLower(link.Hostname()), ".")
	for _, domain := range []string{"opensubtitles.com", "opensubtitles.org", "osdb.link"} {
		if host == domain || strings.HasSuffix(host, "."+domain) {
			return true
		}
	}
	return false
}

// Episodes use the parent series IDs and their own season and episode numbers.
func openSubtitlesSearchParameters(identity SubtitleSearchIdentity, languages []string) url.Values {
	values := url.Values{}
	imdbID := strings.TrimLeft(strings.TrimPrefix(identity.IMDbID, "tt"), "0")
	if identity.IMDbID != "" && imdbID == "" {
		imdbID = "0"
	}
	if imdbID == "" && identity.TMDBID <= 0 {
		title := []rune(strings.TrimSpace(identity.Title))
		values.Set("query", strings.TrimSpace(string(title[:min(len(title), maximumSubtitleSearchQuery)])))
	}
	values.Set("type", identity.Type)
	// The stored year belongs to the series. OpenSubtitles filters by episode air year.
	if identity.Type == subtitleSearchTypeMovie && identity.Year > 0 {
		values.Set("year", strconv.Itoa(identity.Year))
	}
	imdbParameter, tmdbParameter := "imdb_id", "tmdb_id"
	if identity.Type == subtitleSearchTypeEpisode {
		imdbParameter, tmdbParameter = "parent_imdb_id", "parent_tmdb_id"
		if identity.Season != nil {
			values.Set("season_number", strconv.Itoa(*identity.Season))
		}
		if identity.Episode != nil {
			values.Set("episode_number", strconv.Itoa(*identity.Episode))
		}
	}
	if imdbID != "" {
		values.Set(imdbParameter, imdbID)
	}
	if identity.TMDBID > 0 {
		values.Set(tmdbParameter, strconv.FormatInt(identity.TMDBID, 10))
	}
	if joined := normalizedSubtitleSearchLanguages(languages); joined != "" {
		values.Set("languages", joined)
	}
	return values
}

func normalizedSubtitleSearchLanguages(languages []string) string {
	seen := make(map[string]bool, len(languages))
	kept := make([]string, 0, maximumSubtitleSearchLanguages)
	for _, language := range languages {
		tag := normalizeSubtitleLanguage(language)
		if !subtitleSearchLanguagePattern.MatchString(tag) || seen[tag] {
			continue
		}
		seen[tag] = true
		if kept = append(kept, tag); len(kept) == maximumSubtitleSearchLanguages {
			break
		}
	}
	return strings.Join(kept, ",")
}

// SubtitleSearchItem is one OpenSubtitles file. Unknown numbers and strings
// are omitted; flags are always present. Results are not ranked here.
type SubtitleSearchItem struct {
	ID                string   `json:"id"`
	SubtitleID        string   `json:"subtitle_id"`
	FileID            int64    `json:"file_id"`
	FileName          string   `json:"file_name,omitempty"`
	Language          string   `json:"language"`
	Release           string   `json:"release,omitempty"`
	FeatureTitle      string   `json:"feature_title,omitempty"`
	ParentTitle       string   `json:"parent_title,omitempty"`
	FeatureYear       *int     `json:"feature_year,omitempty"`
	Season            *int     `json:"season,omitempty"`
	Episode           *int     `json:"episode,omitempty"`
	FeatureType       string   `json:"feature_type"`
	IMDbID            string   `json:"imdb_id,omitempty"`
	TMDBID            *int64   `json:"tmdb_id,omitempty"`
	Downloads         int64    `json:"downloads"`
	Rating            *float64 `json:"rating,omitempty"`
	ForeignPartsOnly  bool     `json:"foreign_parts_only,omitempty"`
	HearingImpaired   bool     `json:"hearing_impaired"`
	Trusted           bool     `json:"trusted"`
	MachineTranslated bool     `json:"machine_translated"`
	AITranslated      bool     `json:"ai_translated"`
	HashMatch         bool     `json:"hash_match"`
	FPS               *float64 `json:"fps,omitempty"`
}

// parseOpenSubtitlesSearch reads one item per file like the Android app's
// parseSearchResponse, up to maximumSubtitleSearchResults.
func parseOpenSubtitlesSearch(data []byte) ([]SubtitleSearchItem, error) {
	var root struct {
		Data []json.RawMessage `json:"data"`
	}
	if err := json.Unmarshal(data, &root); err != nil {
		return nil, subtitleSearchFailure(errSubtitleSearchUnavailable, 30*time.Second, "invalid search response")
	}
	items := make([]SubtitleSearchItem, 0, min(len(root.Data), maximumSubtitleSearchResults))
	for _, raw := range root.Data {
		entry := decodeJSONFields(raw)
		attributes := entry.object("attributes")
		if attributes == nil {
			continue
		}
		feature := attributes.object("feature_details")
		subtitleID := entry.text("id")
		if subtitleID == "" {
			subtitleID = attributes.text("subtitle_id")
		}
		if !subtitleProviderIDPattern.MatchString(subtitleID) {
			continue // A selection could not be saved for it.
		}
		for _, file := range attributes.objects("files") {
			if len(items) == maximumSubtitleSearchResults {
				return items, nil
			}
			fileID, ok := file.integer("file_id")
			if !ok || fileID <= 0 {
				continue
			}
			downloads, _ := attributes.integer("download_count", "new_download_count")
			item := SubtitleSearchItem{
				ID: subtitleID + ":" + strconv.FormatInt(fileID, 10), SubtitleID: subtitleID, FileID: fileID,
				FileName: file.text("file_name"), Language: strings.ToLower(attributes.text("language")),
				Release: attributes.text("release"), FeatureTitle: feature.text("title", "movie_name"),
				ParentTitle: feature.text("parent_title"), FeatureType: openSubtitlesFeatureType(feature.text("feature_type")),
				IMDbID: openSubtitlesIMDbID(feature.text("imdb_id")), Downloads: max(downloads, 0),
				ForeignPartsOnly: attributes.boolean("foreign_parts_only"),
				HearingImpaired:  attributes.boolean("hearing_impaired"), Trusted: attributes.boolean("from_trusted"),
				MachineTranslated: attributes.boolean("machine_translated"), AITranslated: attributes.boolean("ai_translated"),
				HashMatch: attributes.boolean("moviehash_match"),
			}
			if year, ok := feature.integer("year"); ok && year > 0 {
				item.FeatureYear = intPointer(int(year))
			}
			if season, ok := feature.integer("season_number"); ok && season >= 0 {
				item.Season = intPointer(int(season))
			}
			if episode, ok := feature.integer("episode_number"); ok && episode >= 0 {
				item.Episode = intPointer(int(episode))
			}
			if tmdbID, ok := feature.integer("tmdb_id"); ok && tmdbID > 0 {
				item.TMDBID = &tmdbID
			}
			if rating, ok := attributes.number("ratings", "rating"); ok {
				item.Rating = &rating
			}
			if fps, ok := attributes.number("fps"); ok {
				item.FPS = &fps
			}
			items = append(items, item)
		}
	}
	return items, nil
}

func openSubtitlesFeatureType(value string) string {
	switch strings.ToLower(strings.TrimSpace(value)) {
	case "movie":
		return subtitleSearchTypeMovie
	case "episode", "tv episode":
		return subtitleSearchTypeEpisode
	}
	return ""
}

// openSubtitlesIMDbID writes OpenSubtitles' numeric IMDb id the way the
// identity carries it, "tt" and at least seven digits.
func openSubtitlesIMDbID(value string) string {
	digits := strings.TrimPrefix(strings.ToLower(strings.TrimSpace(value)), "tt")
	number, err := strconv.ParseInt(digits, 10, 64)
	if err != nil || number <= 0 {
		return ""
	}
	if id := fmt.Sprintf("tt%07d", number); validIMDbID.MatchString(id) {
		return id
	}
	return ""
}

func intPointer(value int) *int { return &value }

// jsonFields reads OpenSubtitles objects leniently, as the Android app's
// JSONObject helpers do: numbers may arrive as strings and strings as numbers.
type jsonFields map[string]json.RawMessage

func decodeJSONFields(raw []byte) jsonFields {
	var fields jsonFields
	if json.Unmarshal(raw, &fields) != nil {
		return nil
	}
	return fields
}

func (f jsonFields) object(key string) jsonFields { return decodeJSONFields(f[key]) }

func (f jsonFields) objects(key string) []jsonFields {
	var raws []json.RawMessage
	if json.Unmarshal(f[key], &raws) != nil {
		return nil
	}
	out := make([]jsonFields, 0, len(raws))
	for _, raw := range raws {
		if fields := decodeJSONFields(raw); fields != nil {
			out = append(out, fields)
		}
	}
	return out
}

// text is the first key holding a non-blank string or a number.
func (f jsonFields) text(keys ...string) string {
	for _, key := range keys {
		raw, ok := f[key]
		if !ok {
			continue
		}
		var value string
		if json.Unmarshal(raw, &value) == nil {
			if value = strings.TrimSpace(value); value != "" && value != "null" {
				return value
			}
			continue
		}
		var number json.Number
		if json.Unmarshal(raw, &number) == nil {
			return number.String()
		}
	}
	return ""
}

// number is the first key holding a number or a numeric string.
func (f jsonFields) number(keys ...string) (float64, bool) {
	for _, key := range keys {
		raw, ok := f[key]
		if !ok || string(raw) == "null" {
			continue
		}
		var number json.Number
		if json.Unmarshal(raw, &number) != nil {
			var value string
			if json.Unmarshal(raw, &value) != nil {
				continue
			}
			number = json.Number(strings.TrimSpace(value))
		}
		if value, err := number.Float64(); err == nil {
			return value, true
		}
	}
	return 0, false
}

func (f jsonFields) integer(keys ...string) (int64, bool) {
	for _, key := range keys {
		if value, ok := f.number(key); ok {
			return int64(value), true
		}
	}
	return 0, false
}

func (f jsonFields) boolean(key string) bool {
	var value any
	if json.Unmarshal(f[key], &value) != nil {
		return false
	}
	switch typed := value.(type) {
	case bool:
		return typed
	case string:
		return strings.EqualFold(strings.TrimSpace(typed), "true")
	}
	return false
}

// subtitleSearchCache keeps recent OpenSubtitles answers by their exact query.
type subtitleSearchCache struct {
	mu      sync.Mutex
	ttl     time.Duration
	order   list.List // most recently used first
	entries map[string]*list.Element
}

type subtitleSearchCacheEntry struct {
	key       string
	items     []SubtitleSearchItem
	expiresAt time.Time
}

func newSubtitleSearchCache(ttl time.Duration) *subtitleSearchCache {
	return &subtitleSearchCache{ttl: ttl, entries: make(map[string]*list.Element)}
}

func (c *subtitleSearchCache) get(key string, now time.Time) ([]SubtitleSearchItem, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	element, ok := c.entries[key]
	if !ok {
		return nil, false
	}
	entry := element.Value.(*subtitleSearchCacheEntry)
	if !now.Before(entry.expiresAt) {
		c.order.Remove(element)
		delete(c.entries, key)
		return nil, false
	}
	c.order.MoveToFront(element)
	return entry.items, true
}

func (c *subtitleSearchCache) put(key string, items []SubtitleSearchItem, now time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if element, ok := c.entries[key]; ok {
		c.order.Remove(element)
		delete(c.entries, key)
	}
	for c.order.Len() >= maximumSubtitleSearchCacheSize {
		oldest := c.order.Back()
		c.order.Remove(oldest)
		delete(c.entries, oldest.Value.(*subtitleSearchCacheEntry).key)
	}
	c.entries[key] = c.order.PushFront(&subtitleSearchCacheEntry{key: key, items: items, expiresAt: now.Add(c.ttl)})
}
