package main

import (
	"context"
	"crypto/rand"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net/http"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const tvActiveFor = 90 * time.Second
const tvCommandTTL = time.Minute

type tvTenantKey struct{}

// Only the dispatcher supplies the verified provider identity. A standalone
// catalog has one tenant, independent of any caller-supplied HTTP header.
func withTVTenant(r *http.Request, id string) *http.Request {
	return r.WithContext(context.WithValue(r.Context(), tvTenantKey{}, id))
}

type tvBinding struct{ subject, tenant, viewer, device string }

func tvTarget(r *http.Request) tvBinding {
	scope, _ := accountScopeFromRequest(r)
	tenant, _ := r.Context().Value(tvTenantKey{}).(string)
	return tvBinding{scope.Subject, tenant, scope.ProfileID, r.PathValue("device")}
}

var tvID = regexp.MustCompile(`^[a-zA-Z0-9][a-zA-Z0-9._:~-]{0,127}$`)
var tvMediaID = regexp.MustCompile(`^1:(movie|episode|live|series):[a-zA-Z0-9._:~-]{1,256}$`)

func (s *Service) remoteAuth(next http.HandlerFunc) http.HandlerFunc {
	return s.authenticatedViewer(func(w http.ResponseWriter, r *http.Request) {
		if id := r.PathValue("device"); id != "" && !tvID.MatchString(id) {
			writeErrorMessage(w, 404, "TV unavailable")
			return
		}
		next(w, r)
	})
}

type tvDeviceInput struct {
	Name         string   `json:"name"`
	Platform     string   `json:"platform"`
	Capabilities []string `json:"capabilities"`
}

type tvDevice struct {
	tvDeviceInput
	ID         string    `json:"installation_id"`
	LastSeenAt time.Time `json:"last_seen_at"`
}

func tvText(value string, limit int) bool {
	return utf8.ValidString(value) && utf8.RuneCountInString(value) <= limit && !strings.ContainsFunc(value, unicode.IsControl) && !strings.Contains(value, "://")
}

func tvAction(action string) bool {
	return action == "play" || action == "search" || action == "details"
}

func (s *Service) registerTVDevice(w http.ResponseWriter, r *http.Request) {
	var input struct {
		tvDeviceInput
		SessionID string `json:"session_id,omitempty"`
	}
	if err := decodeStrictInteractionJSON(w, r, &input, 2048); err != nil {
		writeInteractionDecodeError(w, err)
		return
	}
	input.Name = strings.TrimSpace(input.Name)
	slices.Sort(input.Capabilities)
	if (input.SessionID != "" && !tvID.MatchString(input.SessionID)) || input.Platform != "tizen" || input.Name == "" || !tvText(input.Name, 64) || len(input.Capabilities) == 0 || len(input.Capabilities) > 3 {
		writeErrorMessage(w, 400, "invalid TV registration")
		return
	}
	for i, c := range input.Capabilities {
		if !tvAction(c) || (i > 0 && c == input.Capabilities[i-1]) {
			writeErrorMessage(w, 400, "invalid TV capabilities")
			return
		}
	}
	b := tvTarget(r)
	now := time.Now().UTC()
	_, err := s.viewerProfileStore.db.ExecContext(r.Context(), `INSERT INTO tv_devices
		(subject_id, installation_id, tenant_id, profile_id, name, capabilities, last_seen_at, session_id) VALUES(?,?,?,?,?,?,?,?)
		ON CONFLICT(subject_id, tenant_id, profile_id, installation_id) DO UPDATE SET session_id=excluded.session_id,
		name=excluded.name, capabilities=excluded.capabilities, last_seen_at=excluded.last_seen_at,
		generation=tv_devices.generation+CASE WHEN tv_devices.session_id<>excluded.session_id
		OR tv_devices.capabilities<>excluded.capabilities OR tv_devices.last_seen_at<=? THEN 1 ELSE 0 END`,
		b.subject, b.device, b.tenant, b.viewer, input.Name, strings.Join(input.Capabilities, ","), now.UnixMilli(), input.SessionID, now.Add(-tvActiveFor).UnixMilli())
	if err != nil {
		writeTVError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Service) listTVDevices(w http.ResponseWriter, r *http.Request) {
	b := tvTarget(r)
	rows, err := s.viewerProfileStore.db.QueryContext(r.Context(), `SELECT installation_id,name,capabilities,last_seen_at FROM tv_devices
		WHERE subject_id=? AND tenant_id=? AND profile_id=? AND last_seen_at>? ORDER BY name, installation_id LIMIT 64`,
		b.subject, b.tenant, b.viewer, time.Now().Add(-tvActiveFor).UnixMilli())
	if err != nil {
		writeTVError(w, err)
		return
	}
	defer rows.Close()
	devices := []tvDevice{}
	for rows.Next() {
		var d tvDevice
		var caps string
		var seen int64
		if err := rows.Scan(&d.ID, &d.Name, &caps, &seen); err != nil {
			writeTVError(w, err)
			return
		}
		d.Platform = "tizen"
		d.Capabilities = strings.Split(caps, ",")
		d.LastSeenAt = time.UnixMilli(seen).UTC()
		devices = append(devices, d)
	}
	if err := rows.Err(); err != nil {
		writeTVError(w, err)
		return
	}
	writeJSON(w, 200, map[string]any{"devices": devices})
}

type tvCommand struct {
	Type       string  `json:"type"`
	MediaID    string  `json:"media_id,omitempty"`
	PositionMS *int64  `json:"position_ms,omitempty"`
	Query      *string `json:"query,omitempty"`
	Viewer     string  `json:"viewer_profile_id,omitempty"`
}

func (c tvCommand) valid() bool {
	if c.Type == "search" {
		return c.Query != nil && tvText(*c.Query, 160) && c.MediaID == "" && c.PositionMS == nil
	}
	if (c.Type != "play" && c.Type != "details") || !tvMediaID.MatchString(c.MediaID) || c.Query != nil {
		return false
	}
	return c.PositionMS == nil || (c.Type == "play" && (strings.HasPrefix(c.MediaID, "1:movie:") || strings.HasPrefix(c.MediaID, "1:episode:")) && *c.PositionMS >= 0 && *c.PositionMS <= 604800000)
}

type tvReceipt struct {
	ID        string    `json:"id"`
	ExpiresAt time.Time `json:"expires_at"`
}

var errTVConflict = errors.New("idempotency key has a different command")
var errTVLimit = errors.New("TV command limit reached")

func writeTVError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, sql.ErrNoRows):
		writeErrorMessage(w, 404, "TV or title unavailable")
	case errors.Is(err, errTVLimit):
		w.Header().Set("Retry-After", "60")
		writeErrorMessage(w, 429, errTVLimit.Error())
	case errors.Is(err, errTVConflict):
		writeErrorCode(w, 409, "idempotency_conflict", errTVConflict.Error())
	default:
		writeErrorMessage(w, 503, "TV control temporarily unavailable")
	}
}

// Validate against the caller's selected tenant. An episode carries its catalog
// parent so the receiver can use the bounded, source-checked episode endpoint.
func (s *Service) tvMediaParent(r *http.Request, id string) (string, error) {
	if id == "" {
		return "", nil
	}
	ctx := r.Context()
	rootID, parent := id, ""
	if strings.HasPrefix(id, "1:episode:") {
		ep, err := s.store.EpisodeByID(ctx, id)
		if err != nil {
			return "", err
		}
		if ep == nil || !strings.HasPrefix(ep.SeriesID, "1:series:") || !tvMediaID.MatchString(ep.SeriesID) {
			return "", sql.ErrNoRows
		}
		rootID, parent = ep.SeriesID, ep.SeriesID
	}
	m, err := currentMediaByID(ctx, s.store.db, rootID)
	if err != nil {
		return "", err
	}
	hidden, locked, err := currentContinuationVisibility(ctx, s.store.db, m)
	if err != nil {
		return "", err
	}
	if hidden || locked {
		return "", sql.ErrNoRows
	}
	if parent != "" {
		ep, err := s.store.AvailableEpisodeForSeries(ctx, *m, id)
		if err != nil {
			return "", err
		}
		if ep == nil {
			return "", sql.ErrNoRows
		}
	}
	if m.Type == ContentLive {
		scope, _ := accountScopeFromRequest(r)
		h, err := s.store.AccountHiddenChannel(ctx, scope, id)
		if err != nil && !errors.Is(err, ErrHiddenChannelStateNotFound) {
			return "", err
		}
		if h.Hidden {
			return "", sql.ErrNoRows
		}
	}
	return parent, nil
}

func (s *Service) sendTVCommand(w http.ResponseWriter, r *http.Request) {
	var c tvCommand
	if err := decodeStrictInteractionJSON(w, r, &c, 2048); err != nil {
		writeInteractionDecodeError(w, err)
		return
	}
	b := tvTarget(r)
	key := r.Header.Get("Idempotency-Key")
	if len(r.Header.Values("Idempotency-Key")) != 1 || !tvID.MatchString(key) || !c.valid() {
		writeErrorMessage(w, 400, "invalid command or idempotency key")
		return
	}
	if c.Viewer != "" && c.Viewer != b.viewer {
		writeTVError(w, sql.ErrNoRows)
		return
	}
	c.Viewer = b.viewer
	payload, err := json.Marshal(c)
	if err != nil {
		writeTVError(w, err)
		return
	}
	receipt, err := lookupTVReceipt(r.Context(), s.viewerProfileStore.db, b, key, string(payload), time.Now())
	if err == nil {
		writeJSON(w, http.StatusOK, receipt)
		return
	}
	if !errors.Is(err, sql.ErrNoRows) {
		writeTVError(w, err)
		return
	}
	parent, err := s.tvMediaParent(r, c.MediaID)
	if err != nil {
		writeTVError(w, err)
		return
	}
	receipt, status, err := s.viewerProfileStore.enqueueTVCommand(r.Context(), b, c.Type, string(payload), parent, key, time.Now().UTC())
	if err != nil {
		writeTVError(w, err)
		return
	}
	writeJSON(w, status, receipt)
}

// A replay can recover the original receipt even if the catalog title has
// since disappeared. Only the currently active device binding can recover it.
func lookupTVReceipt(ctx context.Context, db sqlQueryer, b tvBinding, key, payload string, now time.Time) (tvReceipt, error) {
	var stored, id string
	var expires int64
	err := db.QueryRowContext(ctx, `SELECT c.id,c.payload,c.expires_at FROM tv_commands c JOIN tv_devices d
		ON c.subject_id=d.subject_id AND c.installation_id=d.installation_id AND c.tenant_id=d.tenant_id
		AND c.profile_id=d.profile_id AND c.generation=d.generation
		WHERE c.subject_id=? AND c.tenant_id=? AND c.profile_id=? AND c.installation_id=? AND c.request_key=? AND d.last_seen_at>?`,
		b.subject, b.tenant, b.viewer, b.device, key, now.Add(-tvActiveFor).UnixMilli()).Scan(&id, &stored, &expires)
	if err != nil {
		return tvReceipt{}, err
	}
	if stored != payload {
		return tvReceipt{}, errTVConflict
	}
	return tvReceipt{ID: id, ExpiresAt: time.UnixMilli(expires).UTC()}, nil
}

func (s *Store) enqueueTVCommand(ctx context.Context, b tvBinding, action, payload, parent, key string, now time.Time) (tvReceipt, int, error) {
	var random [16]byte
	rand.Read(random[:])
	receipt := tvReceipt{hex.EncodeToString(random[:]), now.Add(tvCommandTTL).Truncate(time.Millisecond)}
	status := http.StatusAccepted
	err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
		// The unique key serializes concurrent submissions. Inserting from the
		// current binding fences any concurrent profile/provider change.
		res, err := tx.ExecContext(ctx, `INSERT INTO tv_commands
			(id,subject_id,tenant_id,profile_id,installation_id,generation,request_key,payload,parent_series_id,expires_at)
			SELECT ?,subject_id,tenant_id,profile_id,installation_id,generation,?,?,?,? FROM tv_devices
			WHERE subject_id=? AND tenant_id=? AND profile_id=? AND installation_id=? AND last_seen_at>? AND (','||capabilities||',') LIKE ?
			ON CONFLICT(subject_id,tenant_id,profile_id,installation_id,request_key) DO NOTHING`,
			receipt.ID, key, payload, parent, receipt.ExpiresAt.UnixMilli(), b.subject, b.tenant, b.viewer, b.device, now.Add(-tvActiveFor).UnixMilli(), "%,"+action+",%")
		if err != nil {
			return err
		}
		n, err := res.RowsAffected()
		if err != nil {
			return err
		}
		if n == 0 {
			status = http.StatusOK
			receipt, err = lookupTVReceipt(ctx, tx, b, key, payload, now)
			return err
		}
		res, err = tx.ExecContext(ctx, `INSERT INTO tv_command_limits(subject_id,window_start,used) VALUES(?,?,1)
			ON CONFLICT(subject_id) DO UPDATE SET window_start=excluded.window_start,
			used=CASE WHEN tv_command_limits.window_start<>excluded.window_start THEN 1 ELSE tv_command_limits.used+1 END
			WHERE tv_command_limits.window_start<excluded.window_start OR (tv_command_limits.window_start=excluded.window_start AND tv_command_limits.used<30)`, b.subject, now.Truncate(time.Minute).UnixMilli())
		if err != nil {
			return err
		}
		n, err = res.RowsAffected()
		if n == 0 && err == nil {
			return errTVLimit
		}
		return err
	})
	return receipt, status, err
}

type tvDelivery struct {
	tvReceipt
	tvCommand
	Parent string `json:"parent_series_id,omitempty"`
}

func (s *Store) nextTVCommand(ctx context.Context, b tvBinding, now time.Time) (*tvDelivery, error) {
	var payload, id, parent sql.NullString
	var expiry sql.NullInt64
	err := s.db.QueryRowContext(ctx, `SELECT c.id,c.expires_at,c.payload,c.parent_series_id FROM tv_devices d
		LEFT JOIN tv_commands c ON c.subject_id=d.subject_id AND c.installation_id=d.installation_id
		AND c.tenant_id=d.tenant_id AND c.profile_id=d.profile_id AND c.generation=d.generation AND c.acknowledged=0 AND c.expires_at>?
		WHERE d.subject_id=? AND d.tenant_id=? AND d.profile_id=? AND d.installation_id=? AND d.last_seen_at>?
		ORDER BY c.expires_at,c.id LIMIT 1`, now.UnixMilli(), b.subject, b.tenant, b.viewer, b.device, now.Add(-tvActiveFor).UnixMilli()).Scan(&id, &expiry, &payload, &parent)
	if err != nil || !id.Valid {
		return nil, err
	}
	d := tvDelivery{tvReceipt: tvReceipt{id.String, time.UnixMilli(expiry.Int64).UTC()}, Parent: parent.String}
	if err := json.Unmarshal([]byte(payload.String), &d.tvCommand); err != nil {
		return nil, err
	}
	return &d, nil
}

func (s *Service) pollTVCommand(w http.ResponseWriter, r *http.Request) {
	var seconds int
	if values, ok := r.URL.Query()["wait"]; ok {
		n, err := strconv.Atoi(values[0])
		if len(values) != 1 || err != nil || n < 0 || n > 25 {
			writeErrorMessage(w, 400, "wait must be 0 to 25 seconds")
			return
		}
		seconds = n
	}
	ctx := r.Context()
	if seconds > 0 {
		var cancel context.CancelFunc
		ctx, cancel = context.WithTimeout(ctx, time.Duration(seconds)*time.Second)
		defer cancel()
		r = r.WithContext(ctx)
	}
	for {
		cmd, err := s.viewerProfileStore.nextTVCommand(ctx, tvTarget(r), time.Now())
		if ctx.Err() != nil {
			if errors.Is(ctx.Err(), context.DeadlineExceeded) {
				w.WriteHeader(http.StatusNoContent)
			}
			return
		}
		if err != nil {
			writeTVError(w, err)
			return
		}
		if cmd != nil {
			parent, err := s.tvMediaParent(r, cmd.MediaID)
			if err == nil && parent == cmd.Parent {
				writeJSON(w, http.StatusOK, cmd)
				return
			}
			if err != nil && !errors.Is(err, sql.ErrNoRows) {
				writeTVError(w, err)
				return
			}
			// The title, its parent or its visibility changed during the TTL.
			if err := s.viewerProfileStore.acknowledgeTV(r.Context(), tvTarget(r), cmd.ID); err != nil {
				writeTVError(w, err)
				return
			}
			continue
		}
		if seconds == 0 {
			w.WriteHeader(204)
			return
		}
		select {
		case <-ctx.Done():
			if errors.Is(ctx.Err(), context.DeadlineExceeded) {
				w.WriteHeader(http.StatusNoContent)
			}
			return
		case <-time.After(time.Second):
		}
	}
}

func (s *Service) ackTVCommand(w http.ResponseWriter, r *http.Request) {
	if err := s.viewerProfileStore.acknowledgeTV(r.Context(), tvTarget(r), r.PathValue("command")); err != nil {
		writeTVError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func (s *Store) acknowledgeTV(ctx context.Context, b tvBinding, id string) error {
	res, err := s.db.ExecContext(ctx, `UPDATE tv_commands SET acknowledged=1
		WHERE id=? AND subject_id=? AND tenant_id=? AND profile_id=? AND installation_id=?
		AND generation=(SELECT generation FROM tv_devices WHERE subject_id=? AND installation_id=? AND tenant_id=? AND profile_id=? AND last_seen_at>?)`,
		id, b.subject, b.tenant, b.viewer, b.device, b.subject, b.device, b.tenant, b.viewer, time.Now().Add(-tvActiveFor).UnixMilli())
	if err != nil {
		return err
	}
	n, err := res.RowsAffected()
	if err != nil {
		return err
	}
	if n == 0 {
		return sql.ErrNoRows
	}
	return nil
}
