package main

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"regexp"
	"slices"
	"strings"
	"time"
)

const (
	contextBatchSize    = 16
	contextBodyLimit    = 32 << 10
	contextHourlyLimit  = 200
	contextProfileLimit = 5000
	contextRetryWindow  = 14 * 24 * time.Hour
	contextRetention    = 30 * 24 * time.Hour
)

var (
	errContextInvalid  = errors.New("invalid viewing context")
	errContextConflict = errors.New("viewing context generation or event conflict")
	errContextDisabled = errors.New("viewing context disabled")
	errContextLimit    = errors.New("viewing context limit exceeded")
	contextRandomID    = regexp.MustCompile("^[a-f0-9]{32}$")
	contextMediaID     = regexp.MustCompile("^[1-9][0-9]{0,9}:(movie|series|episode|live):[0-9]{1,20}$")
	contextSemanticID  = regexp.MustCompile("^semantic_[0-9a-f]{32}$")
	contextItemID      = regexp.MustCompile("^item_[0-9a-f]{32}$")
	contextDeliveryID  = regexp.MustCompile("^delivery_[0-9a-f]{32}$")
)

type contextEvent struct {
	EventID      string    `json:"event_id"`
	Type         string    `json:"event_type"`
	At           time.Time `json:"event_at"`
	Installation string    `json:"installation_id"`
	Session      string    `json:"session_id"`
	Journey      string    `json:"journey_id"`
	Surface      string    `json:"surface"`
	Media        string    `json:"media_id,omitempty"`
	Item         string    `json:"item_id,omitempty"`
	Delivery     string    `json:"delivery_id,omitempty"`
	Interaction  string    `json:"interaction_event_id,omitempty"`
	Section      string    `json:"display_section_id,omitempty"`
	Rank         *int      `json:"display_rank,omitempty"`
	Dwell        string    `json:"dwell_bucket,omitempty"`
	Exit         string    `json:"exit_kind,omitempty"`
	End          string    `json:"end_kind,omitempty"`
	Start        string    `json:"start_kind,omitempty"`
	Engaged      *int      `json:"engaged_ms,omitempty"`
	Duration     *int      `json:"duration_ms,omitempty"`
	Stalled      *bool     `json:"had_stall,omitempty"`
	Sought       *bool     `json:"did_seek,omitempty"`
	From         string    `json:"from_media_id,omitempty"`
	Previous     string    `json:"previous_session_id,omitempty"`
	Transition   string    `json:"transition_kind,omitempty"`
	Band         string    `json:"engaged_bucket,omitempty"`
	Ordinal      *int      `json:"segment_ordinal,omitempty"`
	Visible      *int      `json:"visible_count,omitempty"`
	Passed       *int      `json:"passed_count,omitempty"`
	Results      string    `json:"result_count_band,omitempty"`
	Outcome      string    `json:"outcome,omitempty"`
}

var contextFields = map[string]string{
	"stage_dwell":        "dwell_bucket",
	"details_exit":       "dwell_bucket exit_kind",
	"attempt_end":        "end_kind start_kind engaged_ms duration_ms had_stall did_seek",
	"episode_transition": "from_media_id previous_session_id transition_kind",
	"live_segment_end":   "engaged_bucket exit_kind segment_ordinal",
	"rail_pass":          "visible_count passed_count",
	"search_outcome":     "result_count_band outcome",
}

const commonContextFields = "event_id event_type event_at installation_id session_id journey_id surface media_id interaction_event_id item_id delivery_id display_section_id display_rank"

func contextRange(v *int, low, high int) bool          { return v != nil && *v >= low && *v <= high }
func contextEnum(value string, choices ...string) bool { return slices.Contains(choices, value) }

// Validate exact, case-sensitive keys for this event variant before canonicalizing.
// Only the typed encoding reaches storage. Keys, invalid values and raw bodies never reach logs.
func parseContextEvent(raw json.RawMessage, now time.Time) (contextEvent, error) {
	var e contextEvent
	var fields map[string]json.RawMessage
	if json.Unmarshal(raw, &e) != nil || json.Unmarshal(raw, &fields) != nil {
		return e, errContextInvalid
	}
	variant, ok := contextFields[e.Type]
	if !ok {
		return e, errContextInvalid
	}
	allowed := strings.Fields(commonContextFields + " " + variant)
	for k, v := range fields {
		if !slices.Contains(allowed, k) || string(v) == "null" {
			return e, errContextInvalid
		}
	}
	if !contextRandomID.MatchString(e.EventID) || !contextRandomID.MatchString(e.Installation) || !contextRandomID.MatchString(e.Session) || !contextRandomID.MatchString(e.Journey) ||
		e.At.Before(now.Add(-contextRetryWindow)) || e.At.After(now.Add(5*time.Minute)) ||
		(e.Media != "" && !contextMediaID.MatchString(e.Media)) ||
		(e.Interaction != "" && !contextRandomID.MatchString(e.Interaction)) ||
		((e.Item != "" || e.Delivery != "") && (!contextItemID.MatchString(e.Item) || !contextDeliveryID.MatchString(e.Delivery))) ||
		(e.Section != "" && !validContextSection(e.Section)) || (e.Rank != nil && (e.Section == "" || !contextRange(e.Rank, 0, 1000))) {
		return e, errContextInvalid
	}
	if e.Type != "rail_pass" && e.Type != "search_outcome" && e.Media == "" {
		return e, errContextInvalid
	}
	e.At = e.At.UTC()
	var valid bool
	switch e.Type {
	case "stage_dwell":
		valid = e.Surface == "home_stage" && contextEnum(e.Dwell, "3_9s", "10s_plus")
	case "details_exit":
		valid = e.Surface == "details" &&
			e.Interaction != "" &&
			contextEnum(e.Dwell, "lt8s", "8s_plus") &&
			contextEnum(e.Exit, "back", "play", "related", "suspend")
	case "attempt_end":
		valid = e.Surface == "vod_player" &&
			(strings.Contains(e.Media, ":movie:") || strings.Contains(e.Media, ":episode:")) &&
			contextEnum(e.End, "back", "next", "ended", "error", "suspend", "handoff") &&
			contextEnum(e.Start, "beginning", "resume", "replay", "next") &&
			contextRange(e.Engaged, 0, 7*86400000) &&
			(e.Duration == nil || contextRange(e.Duration, 1, 30*86400000)) &&
			e.Stalled != nil &&
			e.Sought != nil
	case "episode_transition":
		valid = e.Surface == "vod_player" &&
			contextMediaID.MatchString(e.From) &&
			strings.Contains(e.From, ":episode:") &&
			strings.Contains(e.Media, ":episode:") &&
			e.From != e.Media &&
			contextRandomID.MatchString(e.Previous) &&
			e.Previous != e.Session &&
			contextEnum(e.Transition, "manual_next", "auto_next")
	case "live_segment_end":
		valid = strings.Contains(e.Media, ":live:") &&
			contextEnum(e.Surface, "live_full", "guide_preview", "catchup") &&
			contextEnum(e.Band, "lt10s", "10_59s", "1_4m", "5m_plus") &&
			contextEnum(e.Exit, "zap", "expand", "preview", "back", "error", "suspend") &&
			contextRange(e.Ordinal, 0, 1000)
	case "rail_pass":
		valid = e.Surface == "home_rail" &&
			e.Section != "" &&
			e.Media == "" &&
			e.Item == "" &&
			contextRange(e.Visible, 1, 1000) &&
			contextRange(e.Passed, 1, *e.Visible)
	case "search_outcome":
		valid = e.Surface == "search" &&
			contextEnum(e.Results, "0", "1_5", "6_plus", "unknown") &&
			contextEnum(e.Outcome, "zero", "no_open", "selected", "error", "reformulated") &&
			(e.Outcome != "zero" || e.Results == "0") &&
			(e.Outcome != "error" || e.Results == "unknown") &&
			(e.Media == "" || e.Outcome == "selected")
	}
	if !valid {
		return e, errContextInvalid
	}
	return e, nil
}

func validContextSection(section string) bool {
	key := strings.TrimPrefix(strings.TrimPrefix(section, "discover-"), "home-")
	key = strings.TrimPrefix(key, "profile-")
	return contextSemanticID.MatchString(key) || contextEnum(strings.ToLower(key),
		"movie", "series", "live", "personalized", "continuation", "your_genres", "diverse_popular",
		"explore", "continue", "favorites", "recent", "because_you_watched", "new_for_you", "hidden_gems", "continue_watching")
}

type contextPreference struct {
	Enabled    bool  `json:"enabled"`
	Generation int64 `json:"generation"`
}

func readContextPreference(ctx context.Context, q sqlQueryer, profile string) (contextPreference, error) {
	var p contextPreference
	var enabled int
	err := q.QueryRowContext(ctx, "SELECT enabled,generation FROM viewing_context_preferences WHERE profile_id=?", profile).Scan(&enabled, &p.Generation)
	if errors.Is(err, sql.ErrNoRows) {
		return contextPreference{true, 1}, nil
	}
	p.Enabled = enabled == 1
	return p, err
}

// Serialize writes per viewer across ingest, clear and consent changes. A delayed
// batch keeps its original generation, even when the viewer re-enables capture.
func (s *Store) updateContext(ctx context.Context, profile string, fn func(*sql.Tx, contextPreference) error) error {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	_, err = tx.ExecContext(ctx, `INSERT INTO viewing_context_preferences(profile_id,enabled,generation) VALUES(?,1,1)
 ON CONFLICT(profile_id) DO UPDATE SET generation=viewing_context_preferences.generation`, profile)
	if err != nil {
		return err
	}
	p, err := readContextPreference(ctx, tx, profile)
	if err != nil {
		return err
	}
	if err = fn(tx, p); err != nil {
		return err
	}
	return tx.Commit()
}

func (s *Store) ingestContext(ctx context.Context, profile, namespace, catalogProfile string, generation int64, events []contextEvent, now time.Time) error {
	return s.updateContext(ctx, profile, func(tx *sql.Tx, p contextPreference) error {
		if !p.Enabled {
			return errContextDisabled
		}
		if p.Generation != generation {
			return errContextConflict
		}
		inserted := 0
		for _, e := range events {
			payload, err := json.Marshal(e)
			if err != nil {
				return err
			}
			hash := fmt.Sprintf("%x", sha256.Sum256(payload))
			result, err := tx.ExecContext(ctx, `INSERT INTO viewing_context_events(profile_id,event_id,catalog_namespace,catalog_profile_id,event_type,journey_id,session_id,installation_id,event_at,received_at,expires_at,payload_hash,payload)
 VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(profile_id,event_id) DO NOTHING`, profile, e.EventID, namespace, catalogProfile, e.Type, e.Journey, e.Session, e.Installation, e.At.UnixMilli(), now.UnixMilli(), e.At.Add(contextRetention).UnixMilli(), hash, string(payload))
			if err != nil {
				return err
			}
			count, err := result.RowsAffected()
			if err != nil {
				return err
			}
			if count > 0 {
				inserted++
				continue
			}
			var stored, catalog string
			if err := tx.QueryRowContext(ctx, "SELECT payload_hash,catalog_namespace FROM viewing_context_events WHERE profile_id=? AND event_id=?", profile, e.EventID).Scan(&stored, &catalog); err != nil {
				return err
			}
			if stored != hash || catalog != namespace {
				return errContextConflict
			}
		}
		if inserted == 0 {
			return nil
		}
		// Keep the quota across clear/off/on. Only a UTC-hour bucket and
		// aggregate count survive erasure. Identical retries cost no quota.
		hour := now.UTC().Truncate(time.Hour).UnixMilli()
		result, err := tx.ExecContext(ctx, `UPDATE viewing_context_preferences SET
          quota_count=CASE WHEN quota_hour=? THEN quota_count ELSE 0 END + ?, quota_hour=?
          WHERE profile_id=? AND (quota_hour<>? OR quota_count+?<=?)`,
			hour, inserted, hour, profile, hour, inserted, contextHourlyLimit)
		if err != nil {
			return err
		}
		count, err := result.RowsAffected()
		if err != nil {
			return err
		}
		if count != 1 {
			return errContextLimit
		}
		var total int
		if err := tx.QueryRowContext(ctx, "SELECT COUNT(*) FROM viewing_context_events WHERE profile_id=?", profile).Scan(&total); err != nil {
			return err
		}
		if total > contextProfileLimit {
			return errContextLimit
		}
		return nil
	})
}

// encoding/json accepts duplicate and case-insensitive keys. Validate the shape
// before decoding the bounded object so proxies and clients agree on its meaning.
func strictContextObject(dec *json.Decoder, depth int) error {
	if depth > 4 {
		return errContextInvalid
	}
	tok, err := dec.Token()
	if err != nil {
		return err
	}
	if tok == nil {
		return errContextInvalid
	}
	switch tok {
	case json.Delim('{'):
		seen := map[string]bool{}
		for dec.More() {
			key, err := dec.Token()
			if err != nil {
				return err
			}
			k, ok := key.(string)
			if !ok || k != strings.ToLower(k) || seen[k] {
				return errContextInvalid
			}
			seen[k] = true
			if err := strictContextObject(dec, depth+1); err != nil {
				return err
			}
		}
		_, err = dec.Token()
	case json.Delim('['):
		for dec.More() {
			if err := strictContextObject(dec, depth+1); err != nil {
				return err
			}
		}
		_, err = dec.Token()
	}
	return err
}

func decodeContextBody(w http.ResponseWriter, r *http.Request, dest any, limit int64) error {
	var raw json.RawMessage
	if err := decodeStrictInteractionJSON(w, r, &raw, limit); err != nil {
		return err
	}
	if len(raw) == 0 || raw[0] != '{' || strictContextObject(json.NewDecoder(bytes.NewReader(raw)), 0) != nil {
		return errContextInvalid
	}
	d := json.NewDecoder(bytes.NewReader(raw))
	d.DisallowUnknownFields()
	if d.Decode(dest) != nil {
		return errContextInvalid
	}
	return nil
}

func (s *Service) accountViewingContext(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	var pref struct {
		Enabled    *bool `json:"enabled"`
		Generation int64 `json:"generation"`
	}
	// Consent, quota and erasure span all catalogs for the authenticated viewer.
	// The verified catalog namespace disambiguates identically numbered media.
	ctx, profile := r.Context(), accountStorageProfileID(scope.Subject, scope.ProfileID)
	store := s.viewerProfileStore
	capture := s.cfg.Recommendations.ViewingContext && !scope.isKids
	var err error
	var result contextPreference
	switch r.Method {
	case http.MethodGet:
		if !capture {
			http.NotFound(w, r)
			return
		}
		result, err = readContextPreference(ctx, store.db, profile)
	case http.MethodPost:
		if !capture {
			http.NotFound(w, r)
			return
		}
		var batch struct {
			Family     string            `json:"client_family"`
			Version    int               `json:"schema_version"`
			Generation int64             `json:"generation"`
			Events     []json.RawMessage `json:"events"`
		}
		if err := decodeContextBody(w, r, &batch, contextBodyLimit); err != nil {
			writeInteractionDecodeError(w, err)
			return
		}
		now := time.Now().UTC()
		if batch.Family != "tizen" || batch.Version != 1 || batch.Generation < 1 || len(batch.Events) < 1 || len(batch.Events) > contextBatchSize {
			err = errContextInvalid
			break
		}
		events := make([]contextEvent, 0, len(batch.Events))
		for _, raw := range batch.Events {
			var e contextEvent
			e, err = parseContextEvent(raw, now)
			if err != nil {
				break
			}
			events = append(events, e)
		}
		if err == nil {
			err = store.ingestContext(ctx, profile, s.contextNamespace, scope.StorageProfileID, batch.Generation, events, now)
		}
		if err == nil {
			w.WriteHeader(http.StatusNoContent)
			return
		}
	case http.MethodPut, http.MethodDelete:
		if r.Method == http.MethodPut {
			if err := decodeContextBody(w, r, &pref, 512); err != nil {
				writeInteractionDecodeError(w, err)
				return
			}
			if pref.Enabled == nil || pref.Generation < 1 {
				err = errContextInvalid
				break
			}
			if *pref.Enabled && !capture {
				http.NotFound(w, r)
				return
			}
		}
		err = store.updateContext(ctx, profile, func(tx *sql.Tx, p contextPreference) error {
			if pref.Enabled != nil {
				if p.Generation != pref.Generation {
					return errContextConflict
				}
				if *pref.Enabled == p.Enabled {
					result = p
					return nil
				}
				p.Enabled = *pref.Enabled
			}
			p.Generation++
			if _, err := tx.ExecContext(ctx, "DELETE FROM viewing_context_events WHERE profile_id=?", profile); err != nil {
				return err
			}
			_, err := tx.ExecContext(ctx, "UPDATE viewing_context_preferences SET enabled=?,generation=? WHERE profile_id=?", boolInt(p.Enabled), p.Generation, profile)
			result = p
			return err
		})
	}
	switch {
	case err == nil:
		writeJSON(w, http.StatusOK, result)
	case errors.Is(err, errContextInvalid):
		writeError(w, 400, err)
	case errors.Is(err, errContextConflict):
		writeError(w, 409, err)
	case errors.Is(err, errContextDisabled):
		writeError(w, 403, err)
	case errors.Is(err, errContextLimit):
		w.Header().Set("Retry-After", "3600")
		writeError(w, 429, err)
	default:
		writeErrorMessage(w, 500, "viewing context unavailable")
	}
}
