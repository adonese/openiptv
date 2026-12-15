package webapp

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"
)

const maximumAPIResponseBytes = 16 << 20

type APIError struct {
	Status int
	Code   string
}

func (e *APIError) Error() string {
	return fmt.Sprintf("upstream API returned %d (%s)", e.Status, e.Code)
}

type APIClient struct {
	catalogBase     string
	accountBase     string
	readToken       string
	allowSharedRead bool
	http            *http.Client
}

func NewAPIClient(config Config) *APIClient {
	dialer := &net.Dialer{Timeout: 2 * time.Second, KeepAlive: 45 * time.Second}
	transport := &http.Transport{
		DialContext:       dialer.DialContext,
		ForceAttemptHTTP2: true, MaxIdleConns: 128, MaxIdleConnsPerHost: 32,
		IdleConnTimeout: 90 * time.Second, TLSHandshakeTimeout: 3 * time.Second,
		ExpectContinueTimeout: time.Second, ResponseHeaderTimeout: config.UpstreamTimeout,
	}
	httpClient := &http.Client{Transport: transport, Timeout: config.UpstreamTimeout}
	httpClient.CheckRedirect = func(_ *http.Request, _ []*http.Request) error { return http.ErrUseLastResponse }
	return &APIClient{
		catalogBase: config.CatalogURL, accountBase: config.AccountURL,
		readToken: config.CatalogReadToken, allowSharedRead: config.CatalogPreview || config.Demo,
		http: httpClient,
	}
}

func (c *APIClient) Home(ctx context.Context, accessToken string) (HomeResponse, error) {
	var response HomeResponse
	err := c.catalog(ctx, http.MethodGet, "/v1/me/home?limit=30&include_locked=false", accessToken, nil, &response)
	return response, err
}

func (c *APIClient) Browse(ctx context.Context, values url.Values) (MediaPage, error) {
	values.Set("limit", boundedLimit(values.Get("limit"), 24, 30))
	values.Set("include_locked", "false")
	var response MediaPage
	err := c.catalog(ctx, http.MethodGet, "/v1/media?"+values.Encode(), "", nil, &response)
	return response, err
}

func (c *APIClient) Catalog(ctx context.Context, values url.Values) (CatalogSnapshot, error) {
	values.Set("limit", boundedLimit(values.Get("limit"), 24, 30))
	values.Set("include_locked", "false")
	var response CatalogSnapshot
	err := c.catalog(ctx, http.MethodGet, "/v1/catalog?"+values.Encode(), "", nil, &response)
	return response, err
}

func (c *APIClient) Categories(ctx context.Context, contentType ContentType) (CategoryPage, error) {
	return c.categories(ctx, contentType, nil)
}

func (c *APIClient) CategoriesAtGeneration(ctx context.Context, contentType ContentType, generation int64) (CategoryPage, error) {
	return c.categories(ctx, contentType, &generation)
}

func (c *APIClient) categories(ctx context.Context, contentType ContentType, generation *int64) (CategoryPage, error) {
	values := url.Values{"include_locked": {"false"}}
	if contentType != "" {
		values.Set("type", string(contentType))
	}
	if generation != nil {
		values.Set("catalog_generation", strconv.FormatInt(*generation, 10))
	}
	var response CategoryPage
	err := c.catalog(ctx, http.MethodGet, "/v1/categories?"+values.Encode(), "", nil, &response)
	return response, err
}

func (c *APIClient) Media(ctx context.Context, id string) (Media, error) {
	var response Media
	err := c.catalog(ctx, http.MethodGet, "/v1/media/"+url.PathEscape(id), "", nil, &response)
	return response, err
}

func (c *APIClient) Episodes(ctx context.Context, id string) ([]Episode, error) {
	var response EpisodePage
	err := c.catalog(ctx, http.MethodGet, "/v1/media/"+url.PathEscape(id)+"/episodes", "", nil, &response)
	return response.Items, err
}

// Episode uses the bounded single-episode route. The exact generic 404 emitted
// by catalog versions predating that route triggers one compatibility read of
// the collection; explicit episode_not_found responses from new servers do not.
func (c *APIClient) Episode(ctx context.Context, seriesID, episodeID string) (Episode, error) {
	var response Episode
	err := c.catalog(ctx, http.MethodGet, "/v1/media/"+url.PathEscape(seriesID)+"/episodes/"+url.PathEscape(episodeID), "", nil, &response)
	if err == nil {
		if response.ID != episodeID || response.SeriesID != seriesID {
			return Episode{}, errors.New("episode response identity mismatch")
		}
		return response, nil
	}
	var apiError *APIError
	if !errors.As(err, &apiError) || apiError.Status != http.StatusNotFound || apiError.Code != "not_found" {
		return Episode{}, err
	}
	episodes, fallbackErr := c.Episodes(ctx, seriesID)
	if fallbackErr != nil {
		return Episode{}, fallbackErr
	}
	for _, episode := range episodes {
		if episode.ID == episodeID && episode.SeriesID == seriesID {
			return episode, nil
		}
	}
	return Episode{}, &APIError{Status: http.StatusNotFound, Code: "episode_not_found"}
}

func (c *APIClient) Programs(ctx context.Context, id string, from, to time.Time) ([]Program, error) {
	values := url.Values{"limit": {"240"}}
	if !from.IsZero() {
		values.Set("from", from.UTC().Format(time.RFC3339))
	}
	if !to.IsZero() {
		values.Set("to", to.UTC().Format(time.RFC3339))
	}
	var response ProgramPage
	err := c.catalog(ctx, http.MethodGet, "/v1/media/"+url.PathEscape(id)+"/programs?"+values.Encode(), "", nil, &response)
	return response.Items, err
}

func (c *APIClient) Fixtures(ctx context.Context, from, to time.Time) (FootballPage, error) {
	values := url.Values{"from": {from.UTC().Format(time.RFC3339)}, "to": {to.UTC().Format(time.RFC3339)}}
	var response FootballPage
	err := c.catalog(ctx, http.MethodGet, "/v1/football/fixtures?"+values.Encode(), "", nil, &response)
	return response, err
}

func (c *APIClient) Favorites(ctx context.Context, accessToken string) ([]Favorite, error) {
	var response FavoritePage
	err := c.catalog(ctx, http.MethodGet, "/v1/me/favorites?limit=500", accessToken, nil, &response)
	return response.Items, err
}

func (c *APIClient) HiddenChannels(ctx context.Context, accessToken string) ([]HiddenChannel, error) {
	items := make([]HiddenChannel, 0, 512)
	cursor := ""
	for page := 0; page < 20; page++ {
		var response HiddenChannelPage
		path := "/v1/me/hidden-channels?limit=500"
		if cursor != "" {
			path += "&cursor=" + url.QueryEscape(cursor)
		}
		if err := c.catalog(ctx, http.MethodGet, path, accessToken, nil, &response); err != nil {
			return items, err
		}
		items = append(items, response.Items...)
		if response.NextCursor == "" {
			return items, nil
		}
		if response.NextCursor == cursor {
			return items, errors.New("hidden-channel pagination cursor did not advance")
		}
		cursor = response.NextCursor
	}
	return items, errors.New("hidden-channel pagination exceeded safety limit")
}

func (c *APIClient) HiddenChannel(ctx context.Context, accessToken, mediaID string) (HiddenChannel, bool, error) {
	var state HiddenChannel
	err := c.catalog(ctx, http.MethodGet, "/v1/me/hidden-channels/"+url.PathEscape(mediaID), accessToken, nil, &state)
	var upstream *APIError
	if errors.As(err, &upstream) && upstream.Status == http.StatusNotFound {
		return HiddenChannel{}, false, nil
	}
	if err != nil {
		return HiddenChannel{}, false, err
	}
	return state, true, nil
}

func (c *APIClient) Progress(ctx context.Context, accessToken string) ([]PlaybackState, error) {
	items := make([]PlaybackState, 0, 512)
	cursor := ""
	for page := 0; page < 20; page++ {
		var response ProgressPage
		path := "/v1/me/progress?limit=500"
		if cursor != "" {
			path += "&cursor=" + url.QueryEscape(cursor)
		}
		if err := c.catalog(ctx, http.MethodGet, path, accessToken, nil, &response); err != nil {
			return items, err
		}
		items = append(items, response.Items...)
		if response.NextCursor == "" {
			return items, nil
		}
		if response.NextCursor == cursor {
			return items, errors.New("progress pagination cursor did not advance")
		}
		cursor = response.NextCursor
	}
	return items, errors.New("progress pagination exceeded safety limit")
}

func (c *APIClient) ProgressForMedia(ctx context.Context, accessToken, mediaID string) (PlaybackState, bool, error) {
	var state PlaybackState
	err := c.catalog(ctx, http.MethodGet, "/v1/me/progress/"+url.PathEscape(mediaID), accessToken, nil, &state)
	var upstream *APIError
	if errors.As(err, &upstream) && upstream.Status == http.StatusNotFound {
		return PlaybackState{}, false, nil
	}
	if err != nil {
		return PlaybackState{}, false, err
	}
	return state, true, nil
}

func mutationBody(interactionSessionID string) (map[string]any, error) {
	eventID, err := randomToken(18)
	if err != nil {
		return nil, err
	}
	return map[string]any{
		"event_id": "web-" + eventID, "installation_id": "web", "session_id": interactionSessionID,
		"event_at": time.Now().UTC(),
	}, nil
}

func (c *APIClient) SetFavorite(ctx context.Context, accessToken, mediaID, interactionSessionID string, remove bool) error {
	body, err := mutationBody(interactionSessionID)
	if err != nil {
		return err
	}
	method := http.MethodPut
	if remove {
		method = http.MethodDelete
	}
	return c.catalog(ctx, method, "/v1/me/favorites/"+url.PathEscape(mediaID), accessToken, body, nil)
}

func (c *APIClient) SetHidden(ctx context.Context, accessToken, mediaID string, remove bool) error {
	eventID, err := randomToken(18)
	if err != nil {
		return err
	}
	body := map[string]any{"event_id": eventID, "changed_at": time.Now().UTC()}
	method := http.MethodPut
	if remove {
		method = http.MethodDelete
	}
	return c.catalog(ctx, method, "/v1/me/hidden-channels/"+url.PathEscape(mediaID), accessToken, body, nil)
}

func (c *APIClient) PutProgress(ctx context.Context, accessToken, mediaID string, position, duration int64, completed bool) error {
	eventID, err := randomToken(18)
	if err != nil {
		return err
	}
	body := map[string]any{
		"position_ms": position, "duration_ms": duration, "completed": completed,
		"played_at": time.Now().UTC(), "event_id": eventID,
	}
	return c.catalog(ctx, http.MethodPut, "/v1/me/progress/"+url.PathEscape(mediaID), accessToken, body, nil)
}

func (c *APIClient) Bootstrap(ctx context.Context, accessToken string) (BootstrapResponse, error) {
	var response BootstrapResponse
	err := c.account(ctx, http.MethodGet, "/v1/bootstrap", accessToken, nil, &response, nil, nil)
	return response, err
}

func (c *APIClient) Provider(ctx context.Context, accessToken, id string) (Provider, string, error) {
	var response Provider
	responseHeaders := make(http.Header)
	err := c.account(ctx, http.MethodGet, "/v1/providers/"+url.PathEscape(id), accessToken, nil, &response, nil, responseHeaders)
	return response, responseHeaders.Get("ETag"), err
}

func (c *APIClient) CreateProvider(ctx context.Context, accessToken, idempotencyKey string, provider Provider) error {
	headers := http.Header{"Idempotency-Key": {idempotencyKey}}
	body := map[string]any{"display_name": provider.DisplayName, "kind": provider.Kind, "configuration": provider.Secret}
	return c.account(ctx, http.MethodPost, "/v1/providers", accessToken, body, nil, headers, nil)
}

func (c *APIClient) UpdateProvider(ctx context.Context, accessToken string, provider Provider, etag string) error {
	headers := http.Header{"If-Match": {etag}}
	body := map[string]any{"display_name": provider.DisplayName, "kind": provider.Kind, "configuration": provider.Secret}
	return c.account(ctx, http.MethodPut, "/v1/providers/"+url.PathEscape(provider.ID), accessToken, body, nil, headers, nil)
}

func (c *APIClient) DeleteProvider(ctx context.Context, accessToken, id, etag string) error {
	return c.account(ctx, http.MethodDelete, "/v1/providers/"+url.PathEscape(id), accessToken, nil, nil, http.Header{"If-Match": {etag}}, nil)
}

// catalogSessionContextKey carries the authenticated viewer through every
// catalog read, including nested detail/episode/guide requests. A shared read
// credential is only used by callers without an account context (local preview).
type catalogSessionContextKey struct{}

type catalogSession struct {
	id         string
	token      string
	providerID string
	profileID  string
}

func withCatalogSession(ctx context.Context, session *Session) context.Context {
	return context.WithValue(ctx, catalogSessionContextKey{}, catalogSession{id: session.ID, token: session.AccessToken, providerID: session.CatalogProviderID, profileID: session.ViewerProfileID})
}

func catalogCacheScope(ctx context.Context) string {
	viewer, ok := ctx.Value(catalogSessionContextKey{}).(catalogSession)
	if !ok {
		return "preview"
	}
	// Token rotation also starts a new cache lifetime. Never retain bearer
	// credentials or raw account identifiers in cache/singleflight keys.
	digest := sha256.Sum256([]byte(viewer.id + "\x00" + viewer.token + "\x00" + viewer.providerID + "\x00" + viewer.profileID))
	return hex.EncodeToString(digest[:])
}

func (c *APIClient) catalog(ctx context.Context, method, path, accessToken string, body, destination any) error {
	return c.catalogRequest(ctx, method, path, accessToken, body, destination, make(http.Header))
}

func (c *APIClient) catalogRequest(ctx context.Context, method, path, accessToken string, body, destination any, headers http.Header) error {
	token := ""
	if c.allowSharedRead {
		token = c.readToken
	}
	if viewer, ok := ctx.Value(catalogSessionContextKey{}).(catalogSession); ok {
		token = viewer.token
		if token == "" {
			return &APIError{Status: http.StatusUnauthorized, Code: "account_token_required"}
		}
	}
	if strings.HasPrefix(path, "/v1/me/") {
		token = accessToken
		if token == "" {
			return &APIError{Status: http.StatusUnauthorized, Code: "account_token_required"}
		}
	}
	if token == "" && !c.allowSharedRead {
		return &APIError{Status: http.StatusUnauthorized, Code: "account_token_required"}
	}
	if viewer, ok := ctx.Value(catalogSessionContextKey{}).(catalogSession); ok && path != "/v1/me/profiles" && !strings.HasPrefix(path, "/v1/me/profiles/") {
		if viewer.providerID != "" {
			headers.Set("X-OpenIPTV-Provider-ID", viewer.providerID)
		}
		if viewer.profileID != "" {
			headers.Set("X-OpenIPTV-Profile-ID", viewer.profileID)
		}
	}
	return c.do(ctx, "catalog", c.catalogBase, method, path, token, body, destination, headers, nil)
}

func (c *APIClient) account(ctx context.Context, method, path, token string, body, destination any, headers, responseHeaders http.Header) error {
	return c.do(ctx, "account", c.accountBase, method, path, token, body, destination, headers, responseHeaders)
}

func (c *APIClient) do(ctx context.Context, service, base, method, path, token string, body, destination any, headers, responseHeaders http.Header) (err error) {
	started := time.Now()
	defer func() { observeUpstream(ctx, service, started, err) }()
	var reader io.Reader
	if body != nil {
		encoded, err := json.Marshal(body)
		if err != nil {
			return err
		}
		reader = bytes.NewReader(encoded)
	}
	request, err := http.NewRequestWithContext(ctx, method, base+path, reader)
	if err != nil {
		return err
	}
	request.Header.Set("Accept", "application/json")
	request.Header.Set("Accept-Encoding", "identity")
	request.Header.Set("User-Agent", "OpenIPTV-Web/0.1")
	if body != nil {
		request.Header.Set("Content-Type", "application/json")
	}
	if token != "" {
		request.Header.Set("Authorization", "Bearer "+token)
	}
	for name, values := range headers {
		for _, value := range values {
			request.Header.Add(name, value)
		}
	}
	response, err := c.http.Do(request)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if responseHeaders != nil {
		for name, values := range response.Header {
			for _, value := range values {
				responseHeaders.Add(name, value)
			}
		}
	}
	if response.StatusCode < 200 || response.StatusCode >= 300 {
		data, _ := io.ReadAll(io.LimitReader(response.Body, 64<<10))
		return &APIError{Status: response.StatusCode, Code: problemCode(data)}
	}
	if destination == nil || response.StatusCode == http.StatusNoContent {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 4<<10))
		return nil
	}
	limited := &io.LimitedReader{R: response.Body, N: maximumAPIResponseBytes + 1}
	decoder := json.NewDecoder(limited)
	if err := decoder.Decode(destination); err != nil {
		return fmt.Errorf("decode upstream API response: %w", err)
	}
	if limited.N <= 0 {
		return errors.New("upstream API response is too large")
	}
	return nil
}

func problemCode(data []byte) string {
	var value struct {
		Code string `json:"code"`
	}
	_ = json.Unmarshal(data, &value)
	return value.Code
}

func boundedLimit(raw string, fallback, maximum int) string {
	value, err := strconv.Atoi(raw)
	if err != nil || value < 1 {
		value = fallback
	}
	if value > maximum {
		value = maximum
	}
	return strconv.Itoa(value)
}

func uuidV4() string {
	raw := make([]byte, 16)
	if _, err := rand.Read(raw); err != nil {
		panic(err)
	}
	raw[6] = (raw[6] & 0x0f) | 0x40
	raw[8] = (raw[8] & 0x3f) | 0x80
	hexValue := hex.EncodeToString(raw)
	return hexValue[:8] + "-" + hexValue[8:12] + "-" + hexValue[12:16] + "-" + hexValue[16:20] + "-" + hexValue[20:]
}
