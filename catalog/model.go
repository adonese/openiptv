package main

import (
	"crypto/sha1"
	"encoding/hex"
	"encoding/json"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
)

const (
	ContentLive   = "LIVE"
	ContentMovie  = "MOVIE"
	ContentSeries = "SERIES"
)

var (
	credentialUserinfo = regexp.MustCompile(`(?i)(https?://)[^/@\s]+@`)
	credentialPath     = regexp.MustCompile(`(?i)/(live|movie|series|timeshift)/([^/?#\s]+)/([^/?#\s]+)`)
	credentialQuery    = regexp.MustCompile(`(?i)(username|user|password|pass|access_token|accessToken|api_key|apikey|token|auth|key|mac)=([^&\s]+)`)
)

type Provider struct {
	ID            int64      `json:"id"`
	Name          string     `json:"name"`
	Type          string     `json:"type"`
	BaseURL       string     `json:"base_url"`
	Generation    int64      `json:"generation"`
	LastSyncAt    *time.Time `json:"last_sync_at,omitempty"`
	LastSyncError string     `json:"last_sync_error,omitempty"`
	CreatedAt     time.Time  `json:"created_at"`
	UpdatedAt     time.Time  `json:"updated_at"`
}

type Category struct {
	ID             int64     `json:"id"`
	ProviderID     int64     `json:"provider_id"`
	RemoteID       string    `json:"remote_id"`
	Name           string    `json:"name"`
	DisplayName    string    `json:"display_name,omitempty"`
	Prefix         string    `json:"prefix"`
	Description    string    `json:"description"`
	Type           string    `json:"type"`
	SortOrder      int       `json:"sort_order"`
	GroupID        string    `json:"group_id,omitempty"`
	GroupName      string    `json:"group_name,omitempty"`
	GroupSortOrder *int      `json:"group_sort_order,omitempty"`
	Synthetic      bool      `json:"synthetic,omitempty"`
	Hidden         bool      `json:"hidden"`
	Locked         bool      `json:"locked"`
	Active         bool      `json:"active"`
	UpdatedAt      time.Time `json:"updated_at"`
}

type FootballFixture struct {
	ID              string                   `json:"id"`
	Source          string                   `json:"source"`
	SourceEventID   string                   `json:"-"`
	Status          string                   `json:"status"`
	HomeScore       *int                     `json:"home_score"`
	AwayScore       *int                     `json:"away_score"`
	MatchClock      string                   `json:"match_clock,omitempty"`
	StatusUpdatedAt *time.Time               `json:"status_updated_at,omitempty"`
	LeagueID        string                   `json:"league_id"`
	League          string                   `json:"league"`
	KickoffAt       time.Time                `json:"kickoff_at"`
	HomeTeam        string                   `json:"home_team"`
	AwayTeam        string                   `json:"away_team"`
	Broadcaster     string                   `json:"broadcaster"`
	ChannelID       string                   `json:"channel_id,omitempty"`
	ChannelRemoteID string                   `json:"channel_remote_id,omitempty"`
	Channels        []FootballFixtureChannel `json:"channels"`
}

// FootballFixtureChannel is an explicitly verified catalog link. It identifies
// a playable LIVE row without exposing its provider URL or credentials.
type FootballFixtureChannel struct {
	ChannelID       string `json:"channel_id"`
	ChannelRemoteID string `json:"channel_remote_id"`
	Name            string `json:"name"`
	LogoURL         string `json:"logo_url,omitempty"`
	MatchSource     string `json:"match_source"`
}

type FootballFixturesResponse struct {
	Items       []FootballFixture `json:"items"`
	GeneratedAt time.Time         `json:"generated_at"`
}

type Media struct {
	ID                 string            `json:"id"`
	ProviderID         int64             `json:"provider_id"`
	RemoteID           string            `json:"remote_id"`
	Type               string            `json:"type"`
	CategoryRemoteID   string            `json:"category_remote_id"`
	Name               string            `json:"name"`
	StreamURL          string            `json:"stream_url,omitempty"`
	LogoURL            string            `json:"logo_url,omitempty"`
	BackdropURL        string            `json:"backdrop_url,omitempty"`
	Plot               string            `json:"plot,omitempty"`
	Cast               string            `json:"cast,omitempty"`
	Director           string            `json:"director,omitempty"`
	Genre              string            `json:"genre,omitempty"`
	Genres             []string          `json:"genres,omitempty"` // resolved genre ids, most relevant first (genres.go); none on LIVE
	ReleaseDate        string            `json:"release_date,omitempty"`
	Year               *int              `json:"year,omitempty"`
	Rating             *float64          `json:"rating,omitempty"`
	DurationMS         *int64            `json:"duration_ms,omitempty"`
	AddedAt            *time.Time        `json:"added_at,omitempty"`
	ContainerExtension string            `json:"container_extension,omitempty"`
	EPGChannelID       string            `json:"epg_channel_id,omitempty"`
	ChannelNumber      *int              `json:"channel_number,omitempty"`
	HasCatchup         bool              `json:"has_catchup"`
	CatchupSource      string            `json:"catchup_source,omitempty"`
	CatchupDays        int               `json:"catchup_days"`
	Headers            map[string]string `json:"headers,omitempty"`
	Metadata           map[string]string `json:"metadata,omitempty"`
	ExternalIDs        map[string]string `json:"external_ids,omitempty"`
	ExactWork          *ExactWorkContext `json:"exact_work,omitempty"`
	Presentation       MediaPresentation `json:"presentation"`
	IsVIP              bool              `json:"is_vip"`
	SourceHash         string            `json:"-"`
	Hidden             bool              `json:"hidden"`
	Locked             bool              `json:"locked"`
	Active             bool              `json:"active"`
	Generation         int64             `json:"generation"`
	CreatedAt          time.Time         `json:"created_at"`
	UpdatedAt          time.Time         `json:"updated_at"`
	LastSeenAt         time.Time         `json:"last_seen_at"`
	Health             Health            `json:"health"`
	// LiveKind is the programming a LIVE channel carries (live_channel_kinds.go).
	LiveKind             string         `json:"live_kind,omitempty"`
	ListedPictureQuality string         `json:"listed_picture_quality,omitempty"` // provider label in a live directory response
	VideoMetadata        *VideoMetadata `json:"video_metadata,omitempty"`
	TechnicalInfo        *TechnicalInfo `json:"technical_info,omitempty"`
}

// VideoMetadata contains dimensions learned by a playback client from a selected
// track, a single rendition, a header-only read, or the maximum advertised in its loaded manifest. Provider titles and catalog metadata
// are never interpreted as evidence of stream resolution.
//
// The track lists were read by a playback client from the copy's container.
// Nil is unknown and omitted from JSON; an empty list was measured to hold no
// tracks and is sent as []. TracksObservedAt is set whenever either list is.
type VideoMetadata struct {
	Width            int                     `json:"width"`
	Height           int                     `json:"height"`
	ObservedAt       time.Time               `json:"observed_at"`
	Source           string                  `json:"source"`
	AudioTracks      []ObservedAudioTrack    `json:"audio_tracks,omitzero"`
	SubtitleTracks   []ObservedSubtitleTrack `json:"subtitle_tracks,omitzero"`
	TracksObservedAt *time.Time              `json:"tracks_observed_at,omitempty"`
}

const (
	TechnicalInfoSourceXtreamVODInfo    = "XTREAM_VOD_INFO"
	TechnicalInfoSourceXtreamSeriesInfo = "XTREAM_SERIES_INFO"
	TechnicalInfoSourceFFprobe          = "FFPROBE"
	TechnicalInfoScopeMedia             = "MEDIA"
	TechnicalInfoScopeEpisode           = "EPISODE"
	TechnicalInfoScopeEpisodeAggregate  = "EPISODE_AGGREGATE"
)

// TechnicalInfo contains provider-declared numeric facts from a focused
// Xtream metadata response. It is deliberately separate from VideoMetadata,
// which holds client playback evidence with explicit provenance. Titles, categories, and presentation tags are never used to
// populate this object.
type TechnicalInfo struct {
	Width        int        `json:"width,omitempty"`
	Height       int        `json:"height,omitempty"`
	FrameRateFPS *float64   `json:"frame_rate_fps,omitempty"`
	SizeBytes    *int64     `json:"size_bytes,omitempty"`
	Source       string     `json:"source"`
	Scope        string     `json:"scope"`
	ObservedAt   time.Time  `json:"observed_at"`
	ExpiresAt    *time.Time `json:"expires_at,omitempty"`
	Stale        bool       `json:"stale"`
}

type DisplayRating struct {
	Value  float64 `json:"value"`
	Source string  `json:"source"`
}

// MediaPresentation is a conservative, additive interpretation of a
// provider-owned title. Name remains the exact upstream value for playback,
// diagnostics, and backward compatibility; clients use this projection for
// display and metadata/subtitle lookups.
type MediaPresentation struct {
	DisplayYear    *int                      `json:"display_year,omitempty"`
	QualityTags    []string                  `json:"quality_tags,omitempty"`
	LanguageCodes  []string                  `json:"language_codes,omitempty"`
	Rating         *DisplayRating            `json:"rating,omitempty"`
	DisplayTitle   string                    `json:"display_title"`
	CanonicalTitle string                    `json:"canonical_title"`
	Prefix         string                    `json:"prefix,omitempty"`
	Tags           []string                  `json:"tags,omitempty"`
	Year           *int                      `json:"year,omitempty"`
	Country        string                    `json:"country,omitempty"`
	SubtitleHint   *PresentationSubtitleHint `json:"subtitle_hint,omitempty"`
	Confidence     float64                   `json:"confidence"`
	Provenance     string                    `json:"provenance"`
	ParserVersion  string                    `json:"parser_version"`
}

// PresentationSubtitleHint is deliberately not a statement about selectable
// container tracks. Provider labels can only make burned-in subtitles likely;
// a later bounded stream probe would be required to establish track presence.
type PresentationSubtitleHint struct {
	BurnedIn   string   `json:"burned_in"`
	Languages  []string `json:"languages,omitempty"`
	Confidence float64  `json:"confidence"`
	Provenance string   `json:"provenance"`
}

type VODDetails struct {
	Plot          string            `json:"plot,omitempty"`
	RuntimeMS     *int64            `json:"runtime_ms,omitempty"`
	PosterURL     string            `json:"poster_url,omitempty"`
	BackdropURLs  []string          `json:"backdrop_urls,omitempty"`
	Trailer       string            `json:"trailer,omitempty"`
	Genre         string            `json:"genre,omitempty"`
	Cast          string            `json:"cast,omitempty"`
	Director      string            `json:"director,omitempty"`
	ReleaseDate   string            `json:"release_date,omitempty"`
	Year          *int              `json:"year,omitempty"`
	Rating        *float64          `json:"rating,omitempty"`
	ExternalIDs   map[string]string `json:"external_ids,omitempty"`
	TechnicalInfo *TechnicalInfo    `json:"technical_info,omitempty"`
}

type Health struct {
	Status              string     `json:"status"`
	HTTPStatus          *int       `json:"http_status,omitempty"`
	ContentType         string     `json:"content_type,omitempty"`
	Error               string     `json:"error,omitempty"`
	CheckedAt           *time.Time `json:"checked_at,omitempty"`
	LatencyMS           *int64     `json:"latency_ms,omitempty"`
	ConsecutiveFailures int        `json:"consecutive_failures"`
	// OffAirAt is set on live channels a client saw answer with the provider's
	// off-air placeholder within liveOffAirFreshness. Omitted otherwise.
	OffAirAt *time.Time `json:"off_air_at,omitempty"`
}

type Episode struct {
	DisplayTitle       string            `json:"display_title,omitempty"`
	ID                 string            `json:"id"`
	ProviderID         int64             `json:"provider_id"`
	SeriesID           string            `json:"series_id"`
	SeriesRemoteID     string            `json:"series_remote_id"`
	SeriesName         string            `json:"series_name,omitempty"`
	SeasonNumber       int               `json:"season_number"`
	EpisodeNumber      int               `json:"episode_number"`
	Name               string            `json:"name"`
	StreamURL          string            `json:"stream_url"`
	ContainerExtension string            `json:"container_extension,omitempty"`
	Plot               string            `json:"plot,omitempty"`
	ImageURL           string            `json:"image_url,omitempty"`
	DurationMS         *int64            `json:"duration_ms,omitempty"`
	Rating             *float64          `json:"rating,omitempty"`
	Headers            map[string]string `json:"headers,omitempty"`
	Segments           []MediaSegment    `json:"segments,omitempty"`
	TechnicalInfo      *TechnicalInfo    `json:"technical_info,omitempty"`
	ExactWork          *ExactWorkContext `json:"exact_work,omitempty"`
	// ExternalTitle, AirDate, and ExternalMetadata are optional display
	// enrichment. Provider Name is never replaced; Plot, ImageURL, and
	// DurationMS are filled from TMDB only when the provider left them empty.
	ExternalTitle    string                   `json:"external_title,omitempty"`
	AirDate          string                   `json:"air_date,omitempty"`
	ExternalMetadata *EpisodeExternalMetadata `json:"external_metadata,omitempty"`
	// Filler is an anime episode's canon/filler label. It is omitted when the
	// episode has no trustworthy label.
	Filler *EpisodeFiller `json:"filler,omitempty"`
	// StreamTracks are the audio and subtitle tracks the stream probe read from
	// this episode's file. Omitted until a probe of the current stream, and on
	// lists (only single-episode lookups select it).
	StreamTracks *EpisodeStreamTracks `json:"stream_tracks,omitempty"`
}

// EpisodeExternalMetadata records which displayed episode fields came from an
// external source, in which language, and how the episode was matched.
type EpisodeExternalMetadata struct {
	Source string `json:"source"`
	// Language is the language of the supplied plot, or of the external title
	// when the plot came from the provider.
	Language    string                 `json:"language,omitempty"`
	Fields      []EpisodeExternalField `json:"fields"`
	Match       EpisodeExternalMatch   `json:"match"`
	Attribution string                 `json:"attribution"`
	// StillURLs is present when image_url is a TMDB still, keyed by TMDB size.
	StillURLs map[string]string `json:"still_urls,omitempty"`
}

type EpisodeExternalField struct {
	Field    string `json:"field"`
	Language string `json:"language,omitempty"`
}

type EpisodeExternalMatch struct {
	Method     string  `json:"method"`
	Confidence float64 `json:"confidence"`
}

const (
	MediaTypeEpisode         = "EPISODE"
	ContinuationTypeContinue = "CONTINUE"
	ContinuationTypeNext     = "NEXT"
	FeedSectionContinuation  = "CONTINUATION"
	FeedSectionRecommended   = "RECOMMENDED_FOR_YOU"
	FeedSectionPersonalized  = "PERSONALIZED"
)

// PlaybackState is canonical, server-owned playback state for one finite movie
// or episode, or a removal-only series recommendation. PlayedAt and EventID
// form the deterministic last-write-wins ordering key. Removed is a durable
// suppression tombstone rather than a physical deletion, so an older offline
// save cannot resurrect an item.
type PlaybackState struct {
	MediaID        string                `json:"media_id"`
	MediaType      string                `json:"media_type"`
	ParentSeriesID string                `json:"parent_series_id,omitempty"`
	SeasonNumber   *int                  `json:"season_number,omitempty"`
	EpisodeNumber  *int                  `json:"episode_number,omitempty"`
	PositionMS     int64                 `json:"position_ms"`
	DurationMS     int64                 `json:"duration_ms"`
	Completed      bool                  `json:"completed"`
	Removed        bool                  `json:"removed"`
	PlayedAt       time.Time             `json:"played_at"`
	EventID        string                `json:"event_id"`
	UpdatedAt      time.Time             `json:"updated_at"`
	Revision       int64                 `json:"revision"`
	SourceOrigin   *PlaybackSourceOrigin `json:"source_origin,omitempty"`
	ExactWork      *ExactWorkContext     `json:"exact_work,omitempty"`
}

// ExactWorkContext binds conservative matching evidence to the current target
// root. RootIDs cover only Root.ProviderID in this deployment. Witnesses are
// identity facts, including unplayed conflicting offers, never playable rows.
// Revision orders identity snapshots within this deployment/configuration;
// it is independent of watch-event recency and account access authorization.
type ExactWorkContext struct {
	Revision  uint64             `json:"revision"`
	Root      ExactWorkRoot      `json:"root"`
	RootIDs   []string           `json:"root_ids"`
	Witnesses []ExactWorkWitness `json:"witnesses"`
}

type ExactWorkRoot struct {
	ID                string            `json:"id"`
	ProviderID        int64             `json:"provider_id"`
	MediaType         string            `json:"media_type"`
	RemoteID          string            `json:"remote_id"`
	Name              string            `json:"name"`
	CanonicalTitle    string            `json:"canonical_title"`
	Year              int               `json:"year,omitempty"`
	ExternalIDs       map[string]string `json:"external_ids"`
	Locked            bool              `json:"locked"`
	CurrentGeneration int64             `json:"current_generation"`
}

type ExactWorkWitness struct {
	MediaType      string            `json:"media_type"`
	CanonicalTitle string            `json:"canonical_title"`
	Year           int               `json:"year,omitempty"`
	ExternalIDs    map[string]string `json:"external_ids"`
}

// SourceOrigin identifies the actually watched offer, independently of the
// target media ID on a shared progress projection. IDs belong to this catalog
// deployment/provider namespace; clients must not map them across providers.
type PlaybackSourceOrigin struct {
	MediaID        string    `json:"media_id"`
	ParentSeriesID string    `json:"parent_series_id,omitempty"`
	ProviderID     int64     `json:"provider_id"`
	MediaType      string    `json:"media_type"`
	EventID        string    `json:"event_id"`
	PlayedAt       time.Time `json:"played_at"`
	Available      bool      `json:"available"`
}

type ProgressMutationRequest struct {
	PositionMS int64     `json:"position_ms"`
	DurationMS int64     `json:"duration_ms"`
	Completed  bool      `json:"completed"`
	PlayedAt   time.Time `json:"played_at"`
	EventID    string    `json:"event_id"`
}

type RemoveProgressRequest struct {
	PlayedAt time.Time `json:"played_at"`
	EventID  string    `json:"event_id"`
}

type ProgressMutationResponse struct {
	Applied bool          `json:"applied"`
	State   PlaybackState `json:"state"`
}

type FeedResponse struct {
	ProfileID         string        `json:"profile_id"`
	GeneratedAt       time.Time     `json:"generated_at"`
	SnapshotID        string        `json:"snapshot_id,omitempty"`
	FeedRevision      string        `json:"feed_revision,omitempty"`
	CatalogGeneration int64         `json:"catalog_generation"`
	AlgorithmVersion  string        `json:"algorithm_version,omitempty"`
	ExpiresAt         *time.Time    `json:"expires_at,omitempty"`
	Stale             bool          `json:"stale"`
	Sections          []FeedSection `json:"sections"`
}

type FeedSection struct {
	ID         string                   `json:"id"`
	Title      string                   `json:"title"`
	Items      []FeedItem               `json:"items"`
	NextCursor string                   `json:"next_cursor,omitempty"`
	Semantic   *SemanticShelfDescriptor `json:"semantic,omitempty"`
}

type SemanticShelfDescriptor struct {
	Dimension   string `json:"dimension"`
	Value       string `json:"value"`
	ContentType string `json:"content_type"`
}

type FeedItem struct {
	sourceEventID    string
	ID               string                           `json:"id"`
	MediaID          string                           `json:"media_id"`
	ProviderID       int64                            `json:"provider_id"`
	Kind             string                           `json:"kind"`
	ContinuationType string                           `json:"continuation_type,omitempty"`
	Reason           string                           `json:"reason"`
	LastEngagedAt    *time.Time                       `json:"last_engaged_at,omitempty"`
	Media            *Media                           `json:"media,omitempty"`
	Episode          *Episode                         `json:"episode,omitempty"`
	ParentSeries     *Media                           `json:"parent_series,omitempty"`
	Progress         *PlaybackState                   `json:"progress,omitempty"`
	SourceOrigin     *PlaybackSourceOrigin            `json:"source_origin,omitempty"`
	ExactWork        *ExactWorkContext                `json:"exact_work,omitempty"`
	CanonicalWorkID  string                           `json:"canonical_work_id,omitempty"`
	OfferID          string                           `json:"offer_id,omitempty"`
	DeliveryID       string                           `json:"delivery_id,omitempty"`
	SnapshotID       string                           `json:"snapshot_id,omitempty"`
	AlgorithmVersion string                           `json:"algorithm_version,omitempty"`
	RowIndex         *int                             `json:"row_index,omitempty"`
	Rank             *int                             `json:"rank,omitempty"`
	ReasonCode       string                           `json:"reason_code,omitempty"`
	ReasonParameters map[string]string                `json:"reason_parameters"`
	AllowedActions   []string                         `json:"allowed_actions,omitempty"`
	Discovery        *RecommendationDiscoveryMetadata `json:"discovery,omitempty"`
	SourceSectionID  string                           `json:"source_section_id,omitempty"`
}

type Program struct {
	ID             string     `json:"id"`
	MediaID        string     `json:"media_id"`
	StreamRemoteID string     `json:"stream_remote_id"`
	EPGChannelID   string     `json:"epg_channel_id,omitempty"`
	ChannelID      string     `json:"channel_id,omitempty"`
	Title          string     `json:"title"`
	Description    string     `json:"description,omitempty"`
	Start          string     `json:"start,omitempty"`
	End            string     `json:"end,omitempty"`
	StartAt        *time.Time `json:"start_at,omitempty"`
	EndAt          *time.Time `json:"end_at,omitempty"`
	Lang           string     `json:"lang,omitempty"`
	NowPlaying     bool       `json:"now_playing"`
	HasArchive     bool       `json:"has_archive"`
}

type StatusResponse struct {
	Provider                 *Provider                      `json:"provider,omitempty"`
	Counts                   map[string]int64               `json:"counts"`
	HealthCounts             map[string]int64               `json:"health_counts"`
	WorkflowCounts           map[string]int64               `json:"workflow_counts"`
	InteractionCounts        map[string]int64               `json:"interaction_counts"`
	MetadataCounts           map[string]int64               `json:"metadata_counts"`
	MetadataSources          []MetadataSourceStatus         `json:"metadata_sources"`
	Recommendation           *RecommendationSnapshotStatus  `json:"recommendation,omitempty"`
	RecommendationPipeline   *RecommendationPipelineStatus  `json:"recommendation_pipeline,omitempty"`
	RecommendationEngagement RecommendationEngagementStatus `json:"recommendation_engagement"`
	SkipDB                   *SkipDBSnapshot                `json:"skipdb,omitempty"`
	ProviderAccount          *ProviderAccount               `json:"provider_account,omitempty"`
	Guide                    *GuideStatus                   `json:"guide,omitempty"`
	Features                 []string                       `json:"features"`
	SyncRunning              bool                           `json:"sync_running"`
	ChecksRunning            bool                           `json:"checks_running"`
	LastSyncRun              *SyncRun                       `json:"last_sync_run,omitempty"`
	Config                   map[string]string              `json:"config"`
}

type RecommendationEngagementStatus struct {
	PublishedProfilesByArm      map[string]int64 `json:"published_profiles_by_arm"`
	Exposures                   int64            `json:"exposures"`
	DetailsOpens                int64            `json:"details_opens"`
	SearchSelections            int64            `json:"search_selections"`
	PlaybackStarts              int64            `json:"playback_starts"`
	QualifiedPlays              int64            `json:"qualified_plays"`
	Completions                 int64            `json:"completions"`
	PlaybackFailures            int64            `json:"playback_failures"`
	NotInterested               int64            `json:"not_interested"`
	Undos                       int64            `json:"undos"`
	ExposureToQualifiedPlayRate float64          `json:"exposure_to_qualified_play_rate"`
	MeanNormalizedProgress      float64          `json:"mean_normalized_progress"`
	HideRate                    float64          `json:"hide_rate"`
	PlaybackFailureRate         float64          `json:"playback_failure_rate"`
}

type RecommendationSnapshotStatus struct {
	AssignedArm      string    `json:"assigned_arm"`
	PublishedArm     string    `json:"published_arm"`
	ProfileID        string    `json:"profile_id"`
	SnapshotID       string    `json:"snapshot_id"`
	FeedRevision     int64     `json:"feed_revision"`
	AlgorithmVersion string    `json:"algorithm_version"`
	GeneratedAt      time.Time `json:"generated_at"`
	ExpiresAt        time.Time `json:"expires_at"`
	Stale            bool      `json:"stale"`
	RowCount         int64     `json:"row_count"`
	ItemCount        int64     `json:"item_count"`
}

type SyncRun struct {
	ID                    int64      `json:"id"`
	StartedAt             time.Time  `json:"started_at"`
	FinishedAt            *time.Time `json:"finished_at,omitempty"`
	Status                string     `json:"status"`
	Message               string     `json:"message,omitempty"`
	LiveCount             int64      `json:"live_count"`
	MovieCount            int64      `json:"movie_count"`
	SeriesCount           int64      `json:"series_count"`
	CategoryCount         int64      `json:"category_count"`
	ArchivedMediaCount    int64      `json:"archived_media_count"`
	ArchivedCategoryCount int64      `json:"archived_category_count"`
}

type ListResponse[T any] struct {
	Items             []T               `json:"items"`
	NextCursor        string            `json:"next_cursor,omitempty"`
	CatalogGeneration *int64            `json:"catalog_generation,omitempty"`
	SnapshotRevision  string            `json:"snapshot_revision,omitempty"`
	ExactWork         *ExactWorkContext `json:"exact_work,omitempty"`
}

func (r ListResponse[T]) MarshalJSON() ([]byte, error) {
	if r.Items == nil {
		r.Items = []T{}
	}
	type wireList ListResponse[T]
	return json.Marshal(wireList(r))
}

type CountSet struct {
	Live               int64
	Movie              int64
	Series             int64
	Categories         int64
	ArchivedMedia      int64
	ArchivedCategories int64
}

func stableMediaID(providerID int64, contentType, remoteID string) string {
	return strconv.FormatInt(providerID, 10) + ":" + strings.ToLower(contentType) + ":" + remoteID
}

func stringHash(value string) string {
	sum := sha1.Sum([]byte(value))
	return hex.EncodeToString(sum[:])
}

func pathEscape(value string) string {
	return url.PathEscape(value)
}

func boolInt(value bool) int {
	if value {
		return 1
	}
	return 0
}

func intBool(value int) bool {
	return value != 0
}

func epochMillisFromUnixSeconds(raw string) *time.Time {
	seconds, err := strconv.ParseInt(strings.TrimSpace(raw), 10, 64)
	if err != nil || seconds <= 0 {
		return nil
	}
	t := time.Unix(seconds, 0).UTC()
	return &t
}

func parseDurationMS(formatted string, seconds int64) *int64 {
	if seconds > 0 {
		value := seconds * 1000
		return &value
	}
	parts := strings.Split(strings.TrimSpace(formatted), ":")
	values := make([]int64, 0, len(parts))
	for _, part := range parts {
		value, err := strconv.ParseInt(part, 10, 64)
		if err != nil {
			return nil
		}
		values = append(values, value)
	}
	var total int64
	switch len(values) {
	case 3:
		total = values[0]*3600 + values[1]*60 + values[2]
	case 2:
		total = values[0]*60 + values[1]
	case 1:
		total = values[0]
	default:
		return nil
	}
	if total <= 0 {
		return nil
	}
	value := total * 1000
	return &value
}

func jsonMap(value map[string]string) string {
	if len(value) == 0 {
		return "{}"
	}
	data, err := json.Marshal(value)
	if err != nil {
		return "{}"
	}
	return string(data)
}

func parseStringMap(raw string) map[string]string {
	if strings.TrimSpace(raw) == "" || raw == "{}" {
		return nil
	}
	var out map[string]string
	if err := json.Unmarshal([]byte(raw), &out); err != nil || len(out) == 0 {
		return nil
	}
	return out
}

func normalizeType(value string) string {
	switch strings.ToUpper(strings.TrimSpace(value)) {
	case ContentLive, "LIVE_TV", "TV":
		return ContentLive
	case ContentMovie, "VOD", "VIDEO":
		return ContentMovie
	case ContentSeries, "SHOW":
		return ContentSeries
	default:
		return ""
	}
}
