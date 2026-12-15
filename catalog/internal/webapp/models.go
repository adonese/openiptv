package webapp

import "time"

type ContentType string

const (
	ContentLive    ContentType = "LIVE"
	ContentMovie   ContentType = "MOVIE"
	ContentSeries  ContentType = "SERIES"
	ContentEpisode ContentType = "EPISODE"
)

type MediaPresentation struct {
	DisplayTitle   string   `json:"display_title"`
	CanonicalTitle string   `json:"canonical_title"`
	Tags           []string `json:"tags"`
	Year           *int     `json:"year"`
	Country        string   `json:"country"`
}

type Health struct {
	Status              string `json:"status"`
	ContentType         string `json:"content_type"`
	LatencyMS           *int64 `json:"latency_ms"`
	ConsecutiveFailures int    `json:"consecutive_failures"`
}

type TechnicalInfo struct {
	Width        int     `json:"width"`
	Height       int     `json:"height"`
	FrameRateFPS float64 `json:"frame_rate_fps"`
	SizeBytes    int64   `json:"size_bytes"`
	Source       string  `json:"source"`
	Scope        string  `json:"scope"`
}

// Media is the web app's deliberately narrow decode view of the additive
// catalog contract. Playback URLs and headers must never enter templates.
type Media struct {
	ID                 string            `json:"id"`
	ProviderID         int64             `json:"provider_id"`
	RemoteID           string            `json:"remote_id"`
	Type               ContentType       `json:"type"`
	CategoryRemoteID   string            `json:"category_remote_id"`
	Name               string            `json:"name"`
	StreamURL          string            `json:"stream_url"`
	LogoURL            string            `json:"logo_url"`
	BackdropURL        string            `json:"backdrop_url"`
	Plot               string            `json:"plot"`
	Cast               string            `json:"cast"`
	Director           string            `json:"director"`
	Genre              string            `json:"genre"`
	ReleaseDate        string            `json:"release_date"`
	Year               *int              `json:"year"`
	Rating             *float64          `json:"rating"`
	DurationMS         *int64            `json:"duration_ms"`
	AddedAt            *time.Time        `json:"added_at"`
	ContainerExtension string            `json:"container_extension"`
	EPGChannelID       string            `json:"epg_channel_id"`
	ChannelNumber      *int              `json:"channel_number"`
	HasCatchup         bool              `json:"has_catchup"`
	CatchupSource      string            `json:"catchup_source"`
	CatchupDays        int               `json:"catchup_days"`
	Headers            map[string]string `json:"headers"`
	Metadata           map[string]string `json:"metadata"`
	Presentation       MediaPresentation `json:"presentation"`
	ExactWork          *ExactWork        `json:"exact_work,omitempty"`
	IsVIP              bool              `json:"is_vip"`
	Hidden             bool              `json:"hidden"`
	Locked             bool              `json:"locked"`
	Active             bool              `json:"active"`
	Generation         int64             `json:"generation"`
	Health             Health            `json:"health"`
	TechnicalInfo      *TechnicalInfo    `json:"technical_info"`
	Segments           []MediaSegment    `json:"segments"`
}

// Only the catalog's verified root set can link different media IDs. In
// particular, never infer favorites from a display name, year or search key.
type ExactWork struct {
	Root struct {
		ID                string      `json:"id"`
		ProviderID        int64       `json:"provider_id"`
		MediaType         ContentType `json:"media_type"`
		RemoteID          string      `json:"remote_id"`
		Name              string      `json:"name"`
		Locked            bool        `json:"locked"`
		CurrentGeneration int64       `json:"current_generation"`
	} `json:"root"`
	RootIDs []string `json:"root_ids"`
}

func (m Media) copyIDs() []string {
	if m.ExactWork == nil || m.ID == "" || (m.Type != ContentMovie && m.Type != ContentSeries) {
		return nil
	}
	root := m.ExactWork.Root
	if root.ID != m.ID || root.ProviderID != m.ProviderID || root.MediaType != m.Type ||
		root.RemoteID != m.RemoteID || root.Name != m.Name || root.CurrentGeneration != m.Generation {
		return nil
	}
	return m.ExactWork.RootIDs
}

func (m Media) Title() string {
	if m.Presentation.DisplayTitle != "" {
		return m.Presentation.DisplayTitle
	}
	return m.Name
}

type Category struct {
	ID          int64       `json:"id"`
	ProviderID  int64       `json:"provider_id"`
	RemoteID    string      `json:"remote_id"`
	Name        string      `json:"name"`
	DisplayName string      `json:"display_name"`
	Prefix      string      `json:"prefix"`
	Description string      `json:"description"`
	Type        ContentType `json:"type"`
	GroupID     string      `json:"group_id"`
	GroupName   string      `json:"group_name"`
	Synthetic   bool        `json:"synthetic"`
	Hidden      bool        `json:"hidden"`
	Locked      bool        `json:"locked"`
	Active      bool        `json:"active"`
}

// Label is what a viewer reads: the catalog's cleaned display name ("General" rather than
// "UK| GENERAL ᴴᴰ/ᴿᴬᵂ"), falling back to the provider's own text.
func (c Category) Label() string {
	if c.DisplayName != "" {
		return c.DisplayName
	}
	if c.Description != "" {
		return c.Description
	}
	return c.Name
}

type CategoryGroup struct {
	Label      string
	Categories []Category
}

type CatalogSnapshot struct {
	CatalogGeneration int64      `json:"catalog_generation"`
	Categories        []Category `json:"categories"`
	Media             MediaPage  `json:"media"`
}

type CategoryPage struct {
	Items             []Category `json:"items"`
	CatalogGeneration int64      `json:"catalog_generation"`
}

type MediaPage struct {
	Items             []Media `json:"items"`
	NextCursor        string  `json:"next_cursor"`
	CatalogGeneration int64   `json:"catalog_generation"`
}

type MediaSegment struct {
	Type        string `json:"type"`
	StartMS     int64  `json:"start_ms"`
	EndMS       int64  `json:"end_ms"`
	Source      string `json:"source"`
	Adjusted    bool   `json:"adjusted"`
	OffsetMS    int64  `json:"offset_ms"`
	Attribution string `json:"attribution"`
	License     string `json:"license"`
}

type Episode struct {
	ID                 string            `json:"id"`
	ProviderID         int64             `json:"provider_id"`
	SeriesID           string            `json:"series_id"`
	SeriesName         string            `json:"series_name"`
	SeasonNumber       int               `json:"season_number"`
	EpisodeNumber      int               `json:"episode_number"`
	Name               string            `json:"name"`
	StreamURL          string            `json:"stream_url"`
	ContainerExtension string            `json:"container_extension"`
	Plot               string            `json:"plot"`
	ImageURL           string            `json:"image_url"`
	DurationMS         *int64            `json:"duration_ms"`
	Rating             *float64          `json:"rating"`
	Headers            map[string]string `json:"headers"`
	Segments           []MediaSegment    `json:"segments"`
	TechnicalInfo      *TechnicalInfo    `json:"technical_info"`
}

type EpisodePage struct {
	Items []Episode `json:"items"`
}

type Program struct {
	ID          string     `json:"id"`
	MediaID     string     `json:"media_id"`
	Title       string     `json:"title"`
	Description string     `json:"description"`
	StartAt     *time.Time `json:"start_at"`
	EndAt       *time.Time `json:"end_at"`
	NowPlaying  bool       `json:"now_playing"`
	HasArchive  bool       `json:"has_archive"`
}

type ProgramPage struct {
	Items []Program `json:"items"`
}

type PlaybackState struct {
	MediaID        string      `json:"media_id"`
	MediaType      ContentType `json:"media_type"`
	ParentSeriesID string      `json:"parent_series_id"`
	PositionMS     int64       `json:"position_ms"`
	DurationMS     int64       `json:"duration_ms"`
	Completed      bool        `json:"completed"`
	Removed        bool        `json:"removed"`
	PlayedAt       time.Time   `json:"played_at"`
	EventID        string      `json:"event_id"`
	UpdatedAt      time.Time   `json:"updated_at"`
	Revision       int64       `json:"revision"`
}

type FeedItem struct {
	ID               string         `json:"id"`
	MediaID          string         `json:"media_id"`
	ProviderID       int64          `json:"provider_id"`
	Kind             ContentType    `json:"kind"`
	ContinuationType string         `json:"continuation_type"`
	Reason           string         `json:"reason"`
	Media            *Media         `json:"media"`
	Episode          *Episode       `json:"episode"`
	ParentSeries     *Media         `json:"parent_series"`
	Progress         *PlaybackState `json:"progress"`
	CanonicalWorkID  string         `json:"canonical_work_id"`
	OfferID          string         `json:"offer_id"`
	AllowedActions   []string       `json:"allowed_actions"`
	DeliveryID       string         `json:"delivery_id"`
	SnapshotID       string         `json:"snapshot_id"`
	AlgorithmVersion string         `json:"algorithm_version"`
	RowIndex         *int           `json:"row_index"`
	Rank             *int           `json:"rank"`
	ReasonCode       string         `json:"reason_code"`
}

type FeedSection struct {
	ID         string     `json:"id"`
	Title      string     `json:"title"`
	Items      []FeedItem `json:"items"`
	NextCursor string     `json:"next_cursor"`
}

type HomeResponse struct {
	SnapshotID        string        `json:"snapshot_id"`
	CatalogGeneration int64         `json:"catalog_generation"`
	GeneratedAt       time.Time     `json:"generated_at"`
	ExpiresAt         time.Time     `json:"expires_at"`
	Stale             bool          `json:"stale"`
	Sections          []FeedSection `json:"sections"`
}

type Favorite struct {
	MediaID  string    `json:"media_id"`
	EventAt  time.Time `json:"event_at"`
	Revision int64     `json:"revision"`
	Media    *Media    `json:"media"`
}

type FavoritePage struct {
	Items []Favorite `json:"items"`
}

type HiddenChannel struct {
	MediaID   string    `json:"media_id"`
	Hidden    bool      `json:"hidden"`
	ChangedAt time.Time `json:"changed_at"`
}

type HiddenChannelPage struct {
	Items      []HiddenChannel `json:"items"`
	NextCursor string          `json:"next_cursor"`
}

type ProgressPage struct {
	Items      []PlaybackState `json:"items"`
	NextCursor string          `json:"next_cursor"`
}

type FootballChannel struct {
	ChannelID string `json:"channel_id"`
	Name      string `json:"name"`
	LogoURL   string `json:"logo_url"`
}

type FootballFixture struct {
	ID        string            `json:"id"`
	LeagueID  string            `json:"league_id"`
	League    string            `json:"league"`
	KickoffAt time.Time         `json:"kickoff_at"`
	HomeTeam  string            `json:"home_team"`
	AwayTeam  string            `json:"away_team"`
	Channels  []FootballChannel `json:"channels"`
}

type FootballPage struct {
	Items       []FootballFixture `json:"items"`
	GeneratedAt time.Time         `json:"generated_at"`
}

type Account struct {
	Subject string `json:"subject"`
	Email   string `json:"email"`
	Name    string `json:"name"`
}

type ProviderSecret struct {
	Endpoint string            `json:"endpoint"`
	Username string            `json:"username"`
	Password string            `json:"password"`
	Extra    map[string]string `json:"extra,omitempty"`
}

type Provider struct {
	ID          string         `json:"id"`
	DisplayName string         `json:"display_name"`
	Kind        string         `json:"kind"`
	Secret      ProviderSecret `json:"configuration"`
	Revision    int64          `json:"revision"`
	UpdatedAt   time.Time      `json:"updated_at"`
}

type BootstrapResponse struct {
	SyncVersion      int        `json:"sync_version"`
	Account          Account    `json:"account"`
	Providers        []Provider `json:"providers"`
	ProviderSetupURL string     `json:"provider_setup_url"`
}

type Card struct {
	ID                string
	Title             string
	Monogram          string
	Subtitle          string
	PreviewMetadata   string
	PreviewPlot       string
	Kind              ContentType
	Href              string
	DetailsHref       string
	Image             string
	ImageEager        bool
	ImageHighPriority bool
	Tone              int
	Progress          int
	Favorite          bool
	Locked            bool
	VIP               bool
	Health            string
	Reason            string
	FavoriteURL       string
	FavoriteCopies    string
	Activity          *feedActivity
	ActivityToken     string
	FavoriteContext   string
	HideURL           string
	ReturnTo          string
	CSRF              string
}

type Rail struct {
	ID         string
	Title      string
	Href       string
	Cards      []Card
	NextCursor string
}

// NavItem is one primary section. Tab items stay in the phone's bottom bar; the rest
// move behind its More button. Icon names a glyph in templates/components/icons.html.
type NavItem struct {
	Label  string
	Href   string
	Active bool
	Icon   string
	Tab    bool
}

type ViewerProfile struct {
	ID     string `json:"id"`
	Name   string `json:"name"`
	IsKids bool   `json:"is_kids"`
}

type Viewer struct {
	Name     string
	Email    string
	Initials string
	CSRF     string
	Demo     bool
}

type PageData struct {
	SamsungTV    bool
	TV           *tvForm
	TVQueued     bool
	Device       *DeviceSignInView
	Status       int
	Title        string
	Description  string
	Canonical    string
	Active       string
	Nav          []NavItem
	Viewer       Viewer
	Demo         bool
	PreviewLabel string
	Error        string
	Notice       string

	Query                  string
	GuideQuery             string
	GuideCursor            string
	SelectedChannel        string
	SelectedChannelWatch   string
	SelectedChannelDetails string
	FindHint               string
	Suggestions            []NavItem

	Type           ContentType
	Sort           string
	CategoryID     string
	Categories     []Category
	Generation     int64
	IdempotencyKey string
	NextCursor     string
	BrowseFirstURL string
	BrowseNextURL  string
	Rails          []Rail
	Cards          []Card
	Media          *MediaView
	Sources        []NavItem

	Episodes            []EpisodeView
	Seasons             []int
	SelectedSeason      int
	HasSeasonParam      bool
	SelectedEpisodePage int
	EpisodePrev         string
	EpisodeNext         string

	Programs       []ProgramView
	Fixtures       []FixtureView
	FixtureLeagues []FixtureLeague
	FixtureLeague  string
	FixturePage    int
	FixtureTotal   int
	FixturePrev    string
	FixtureNext    string
	Profiles       []ViewerProfile
	ActiveProfile  string
	Providers      []ProviderView
	Player         *PlayerView
	OGImage        string
	Now            time.Time
}

type MediaView struct {
	ID          string
	Title       string
	Kind        ContentType
	Eyebrow     string
	Plot        string
	Rating      string // "7.4"; drawn as a gold star before Meta
	Meta        []string
	Quality     string // "4K" badge when the measured picture is UHD
	Monogram    string
	Tone        int
	Rated       string // initial feedback while the current viewer's rating loads
	Image       string
	WatchHref   string
	SourcesHref string
	StartHref   string
	HasResume   bool
	Favorite    bool
	FavoriteURL string
	CanHide     bool
	HideURL     string

	ReturnTo     string
	SectionHref  string
	SectionLabel string
	RatingURL    string
	WatchedURL   string
	CSRF         string
	Health       string
	Technical    string
}

// StateView fills the shared empty/error state component (templates/components/state.html).
type StateView struct {
	Icon, Title, Body, Href, Action string
	SecondHref, SecondAction        string
}

type EpisodeView struct {
	ID       string
	Number   int
	Title    string
	Meta     string
	Plot     string
	Image    string
	Href     string
	Progress int
}

type ProgramView struct {
	Title       string
	Time        string
	Description string
	State       string
}

type FixtureView struct {
	ID      string
	League  string
	Teams   string
	Kickoff string
	Live    bool
	Href    string
	Channel string
}

type FixtureLeague struct {
	ID    string
	Name  string
	Count int
}

type ProviderView struct {
	ID          string
	DisplayName string
	Kind        string
	Endpoint    string
	Revision    int64
	Updated     string
}

// KindLabel names the provider type as the Add form does, never as a raw enum.
func (p ProviderView) KindLabel() string { return providerKindLabel(p.Kind) }

type PlayerView struct {
	PreferencesURL string
	ActivityToken  string
	ID             string
	Title          string
	Kind           ContentType
	Source         string
	SourceEndpoint string
	NativeHref     string

	Poster           string
	DetailsHref      string
	PrevEpisodeHref  string
	PrevEpisodeLabel string
	NextEpisodeHref  string
	NextEpisodeLabel string
	CSRF             string

	PositionMS int64
	DurationMS int64
	Live       bool
	Delivery   string
	Segments   []MediaSegment
}
