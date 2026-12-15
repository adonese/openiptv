package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"slices"
	"sort"
	"strings"
	"time"
)

// A checkpoint mutation replaces or removes prior state on each shared
// playable. The event ledger has one source row even when the projection
// fanned that viewing out across many editions.
type evaluationCheckpoint struct {
	aliases []string
	episode bool
	removed bool
}

func checkpointEligible(event RecommendationEvaluationEvent) bool {
	return !event.checkpoint.removed && (event.EventType == CompletionEvent || event.PositionMS >= 30_000)
}

func evaluationEventBefore(a, b RecommendationEvaluationEvent) bool {
	if !a.OccurredAt.Equal(b.OccurredAt) {
		return a.OccurredAt.Before(b.OccurredAt)
	}
	if a.EventID != b.EventID {
		return a.EventID < b.EventID
	}
	return a.checkpoint == nil && b.checkpoint != nil
}

type evaluationHistoryState struct {
	behaviors       []RecommendationBehavior
	engagedOrHidden map[string]bool
}

// Active works outside the retrieval sample remain available to taste. Apply
// the snapshot's retired-work lookup bound only to history without a current
// offer. Input is sorted oldest first, including event-ID ties.
func (h evaluationHistoryState) tasteBehaviors(lookup snapshotWorkLookup, limits *RecommendationEvaluationHistoryLimits) []RecommendationBehavior {
	retired := make(map[string]bool)
	for i := len(h.behaviors) - 1; i >= 0; i-- {
		id := h.behaviors[i].WorkID
		if _, sampled := lookup.catalog.byID[id]; sampled || lookup.history[id].Active || retired[id] {
			continue
		}
		if len(retired) == recommendationHistoryWorkLimit {
			limits.RetiredWorks = true
			out := slices.Clone(h.behaviors)
			return slices.DeleteFunc(out, func(b RecommendationBehavior) bool {
				_, sampled := lookup.catalog.byID[b.WorkID]
				return !sampled && !lookup.history[b.WorkID].Active && !retired[b.WorkID]
			})
		}
		retired[id] = true
	}
	return h.behaviors
}

// Home reconciles visible rows against completions and effective negative
// verdicts even when an older signal fell outside the snapshot taste window.
func (h evaluationHistoryState) servedExclusions(lookup snapshotWorkLookup) map[string]struct{} {
	subjects := make(map[string]struct{}, len(h.engagedOrHidden))
	for id := range h.engagedOrHidden {
		if id == "" {
			continue
		}
		subjects[id] = struct{}{}
		work, ok := lookup.seed(id)
		if !ok {
			continue
		}
		if title := recommendationEditionSignature(work); title != "" {
			subjects["edition:"+title] = struct{}{}
		}
		if external := recommendationExternalEditionSignature(work); external != "" {
			subjects["edition:"+external] = struct{}{}
		}
	}
	return subjects
}

// Events are ordered by event time. Withhold the entire cutoff timestamp.
// Receipt time is a second clock: an offline batch cannot shape an earlier Home.
func evaluationHistory(events []RecommendationEvaluationEvent, cutoff time.Time, limits *RecommendationEvaluationHistoryLimits) evaluationHistoryState {
	state := evaluationHistoryState{engagedOrHidden: make(map[string]bool)}
	var implicit []RecommendationBehavior
	var explicit []RecommendationEvaluationEvent
	checkpoints := make(map[string]RecommendationEvaluationEvent)
	for _, e := range events {
		if !e.OccurredAt.Before(cutoff) {
			break
		}
		if !e.ReceivedAt.IsZero() && !e.ReceivedAt.Before(cutoff) {
			continue
		}
		switch {
		case e.checkpoint != nil:
			for _, media := range e.checkpoint.aliases {
				checkpoints[media] = e
			}
		case feedbackTypeForInteraction(InteractionEventType(e.EventType)) != "" || isContentRating(InteractionEventType(e.EventType)) || e.EventType == UndoFeedbackEvent:
			explicit = append(explicit, e)
		case e.EventType != PlaybackStart && e.EventType != RecommendationExposure && e.EventType != PlaybackFailure:
			if e.EventType == CompletionEvent {
				state.engagedOrHidden[e.WorkID] = true
			}
			implicit = append(implicit, e.RecommendationBehavior)
		}
	}
	if len(implicit) > snapshotInteractionLimit {
		limits.SnapshotInteractions = true
		implicit = implicit[len(implicit)-snapshotInteractionLimit:]
	}
	implicit = slices.DeleteFunc(implicit, func(b RecommendationBehavior) bool { return b.WorkID == "" })
	result := collapseRecommendationBehaviors(implicit)
	richWorks, richMedia := make(map[string]bool), make(map[string]bool)
	for _, b := range result {
		switch b.EventType {
		case ProgressEvent, CompletionEvent, QualifiedPlay:
			richWorks[b.WorkID], richMedia[b.PlaybackTarget] = true, true
		}
	}
	checkpointIDs := make(map[string]bool)
	for media, e := range checkpoints {
		if !checkpointEligible(e) || e.WorkID == "" || checkpointIDs[e.EventID] {
			continue
		}
		state.engagedOrHidden[e.WorkID] = true
		if (e.checkpoint.episode && richMedia[media]) || (!e.checkpoint.episode && richWorks[e.WorkID]) {
			continue
		}
		checkpointIDs[e.EventID] = true
		result = append(result, e.RecommendationBehavior)
	}
	feedback := evaluationFeedback(explicit, state.engagedOrHidden, limits)
	result = append(result, feedback...)
	// The checkpoint and explicit projections are maps. Give callers the
	// same deterministic (time, ID) order for every replay.
	sort.Slice(result, func(i, j int) bool {
		if result[i].OccurredAt.Equal(result[j].OccurredAt) {
			return result[i].EventID < result[j].EventID
		}
		return result[i].OccurredAt.Before(result[j].OccurredAt)
	})
	state.behaviors = result
	return state
}

// Reconstruct the two LWW projections, then apply the same canonical-work
// arbitration as the snapshot reader. Undo may only deactivate the specific
// active legacy row named by its target; it cannot undo a rating.
func evaluationFeedback(events []RecommendationEvaluationEvent, excluded map[string]bool, limits *RecommendationEvaluationHistoryLimits) []RecommendationBehavior {
	type slot struct{ subjectType, subjectID, kind string }
	// Undo checks the active source at ingestion time. An older mutation
	// arriving later still has to win the projection's (event time, ID) guard.
	sort.SliceStable(events, func(i, j int) bool {
		a, b := events[i].ReceivedAt, events[j].ReceivedAt
		if a.IsZero() {
			a = events[i].OccurredAt
		}
		if b.IsZero() {
			b = events[j].OccurredAt
		}
		return a.Before(b)
	})
	state := make(map[slot]RecommendationEvaluationEvent)
	legacy := make(map[string]slot)
	for _, e := range events {
		key := slot{e.SubjectType, e.SubjectID, string(e.EventType)}
		if key.subjectID == "" {
			key.subjectType, key.subjectID = "WORK", e.WorkID
		}
		switch {
		case e.EventType == UndoFeedbackEvent:
			target, found := legacy[e.UndoEventID]
			if !found {
				limits.MissingFeedbackSource = true
				continue
			}
			key = target
			if state[key].EventID != e.UndoEventID {
				continue
			}
		case isContentRating(InteractionEventType(e.EventType)):
			key.kind = "rating"
			if e.WorkID != "" {
				key.subjectType, key.subjectID = "WORK", e.WorkID
			}
		default:
			legacy[e.EventID] = key
		}
		if prior, ok := state[key]; !ok || evaluationEventBefore(prior, e) {
			state[key] = e
		}
	}
	active := make([]RecommendationEvaluationEvent, 0, len(state))
	for _, e := range state {
		if e.EventType != UndoFeedbackEvent {
			active = append(active, e)
		}
	}
	sort.Slice(active, func(i, j int) bool { return evaluationEventBefore(active[j], active[i]) })
	limits.SnapshotFeedback = limits.SnapshotFeedback || len(active) > snapshotFeedbackLimit
	seen := make(map[string]bool)
	var result []RecommendationBehavior
	for i, e := range active {
		f := effectiveRecommendationFeedback{RecommendationBehavior: e.RecommendationBehavior, SubjectType: e.SubjectType, SubjectID: e.SubjectID}
		if keepEffectiveFeedback(f, seen) && e.WorkID != "" {
			switch e.EventType {
			case NotInterestedEvent, NotMyThingEvent, AlreadyWatchedEvent:
				excluded[e.WorkID] = true
			}
			if i < snapshotFeedbackLimit {
				result = append(result, e.RecommendationBehavior)
			}
		}
	}
	return result
}

// Keep the training lookback separate from holdout arrivals. Filling a later
// batch must never evict evidence from a prediction already evaluated.
func (s *Store) loadEvaluationEvents(ctx context.Context, request RecommendationStoreEvaluationRequest) ([]RecommendationEvaluationEvent, RecommendationEvaluationHistoryLimits, error) {
	var limits RecommendationEvaluationHistoryLimits
	history, err := s.readEvaluationWindow(ctx, request.ProfileID, evaluationWindow{end: request.HoldoutStart, limit: request.MaxBehaviors}, &limits)
	if err != nil {
		return nil, limits, err
	}
	arrivals, err := s.readEvaluationWindow(ctx, request.ProfileID, evaluationWindow{start: request.HoldoutStart, end: request.EvaluationEnd, limit: request.MaxBehaviors}, &limits)
	if err != nil {
		return nil, limits, err
	}
	events := append(history, arrivals...)
	sort.Slice(events, func(i, j int) bool { return evaluationEventBefore(events[i], events[j]) })
	return events, limits, nil
}

type evaluationWindow struct {
	start, end time.Time
	limit      int
}

// An event becomes available only when both its clocks have advanced. Before
// holdout keep the most recent history. During holdout keep the first arrivals
// so overflow cannot retroactively change an earlier prediction.
func (w evaluationWindow) query(at, received, id string) (filter, order string, args []any) {
	filter = at + "<? AND " + received + "<?"
	args = []any{w.end.UnixMilli(), w.end.UnixMilli()}
	if w.start.IsZero() {
		return filter, at + " DESC, " + id + " DESC", args
	}
	filter += " AND (" + at + ">=? OR " + received + ">=?)"
	args = append(args, w.start.UnixMilli(), w.start.UnixMilli())
	order = "CASE WHEN " + at + ">" + received + " THEN " + at + " ELSE " + received + " END, " + at + ", " + id
	return filter, order, args
}

func (s *Store) readEvaluationWindow(ctx context.Context, profileID string, window evaluationWindow, limits *RecommendationEvaluationHistoryLimits) ([]RecommendationEvaluationEvent, error) {
	filter, order, args := window.query("ie.event_at", "ie.received_at", "ie.event_id")
	args = append([]any{profileID}, args...)
	args = append(args, window.limit+1)
	rows, err := s.db.QueryContext(ctx, `
		SELECT ie.event_id, COALESCE(NULLIF(ie.canonical_work_id,''), oo.work_id, om.work_id, os.work_id,''),
			ie.event_type, ie.event_at, ie.received_at, ie.position_ms, ie.duration_ms, ie.engaged_ms,
			ie.installation_id, ie.session_id, COALESCE(NULLIF(ie.media_id,''),ie.offer_id),
			ie.subject_type,ie.subject_id,ie.undo_event_id
		FROM interaction_events ie
		LEFT JOIN catalog_offerings oo ON oo.offer_id=ie.offer_id
		LEFT JOIN catalog_offerings om ON om.media_id=ie.media_id
		LEFT JOIN episodes ep ON ep.id=ie.media_id
		LEFT JOIN catalog_offerings os ON os.media_id=ep.series_id
		WHERE ie.profile_id=? AND `+filter+`
			AND ie.event_type NOT IN ('recommendation_exposure','playback_start','playback_failure')
		ORDER BY `+order+` LIMIT ?
	`, args...)
	if err != nil {
		return nil, err
	}
	var events []RecommendationEvaluationEvent
	for rows.Next() {
		var e RecommendationEvaluationEvent
		var at, receipt int64
		var position, duration sql.NullInt64
		if err := rows.Scan(&e.EventID, &e.WorkID, &e.EventType, &at, &receipt, &position, &duration, &e.EngagedMS,
			&e.InstallationID, &e.SessionID, &e.PlaybackTarget, &e.SubjectType, &e.SubjectID, &e.UndoEventID); err != nil {
			rows.Close()
			return nil, err
		}
		e.OccurredAt, e.ReceivedAt = time.UnixMilli(at).UTC(), time.UnixMilli(receipt).UTC()
		e.PositionMS, e.DurationMS = position.Int64, duration.Int64
		events = append(events, e)
	}
	if err := rows.Close(); err != nil {
		return nil, err
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}

	progress, fallback, err := s.loadEvaluationCheckpoints(ctx, profileID, window)
	if err != nil {
		return nil, err
	}
	events = append(events, progress...)
	limits.CheckpointWithoutLedger = limits.CheckpointWithoutLedger || fallback
	sort.Slice(events, func(i, j int) bool {
		a, b := events[i], events[j]
		if window.start.IsZero() {
			return evaluationEventBefore(b, a)
		}
		left, right := a.availableAt(), b.availableAt()
		if !left.Equal(right) {
			return left.Before(right)
		}
		return evaluationEventBefore(a, b)
	})
	if len(events) > window.limit {
		if window.start.IsZero() {
			limits.LookbackBound = true
		} else {
			limits.HoldoutBound = true
		}
		events = events[:window.limit]
	}
	return events, nil
}

func (e RecommendationEvaluationEvent) availableAt() time.Time {
	if e.ReceivedAt.After(e.OccurredAt) {
		return e.ReceivedAt
	}
	return e.OccurredAt
}

func (s *Store) loadEvaluationCheckpoints(ctx context.Context, profileID string, window evaluationWindow) ([]RecommendationEvaluationEvent, bool, error) {
	var account AccountScope
	err := s.db.QueryRowContext(ctx, `SELECT subject_id,profile_id FROM account_profiles WHERE storage_profile_id=?`, profileID).Scan(&account.Subject, &account.ProfileID)
	var scope *AccountScope
	if err == nil {
		scope = &account
	} else if !errors.Is(err, sql.ErrNoRows) {
		return nil, false, err
	} else if profileID != defaultProfileID {
		return nil, false, nil
	}
	table, filter, scopeArgs := progressTable(scope)
	ledger, prefix := "playback_events", "legacy-progress:"
	if scope != nil {
		ledger, prefix = "account_playback_events", "account-progress:"
	}

	// The immutable ledger contains one source row per mutation. A surviving
	// checkpoint whose ledger aged out can only be used from its last write.
	// Group fallback rows by event ID before applying the read bound.
	ledgerFilter, order, ledgerArgs := window.query("played_at", "received_at", "event_id")
	checkpointFilter, _, checkpointArgs := window.query("played_at", "updated_at", "event_id")
	args := append(slices.Clone(scopeArgs), ledgerArgs...)
	args = append(args, scopeArgs...)
	args = append(args, scopeArgs...)
	args = append(args, checkpointArgs...)
	args = append(args, window.limit+1)
	rows, err := s.db.QueryContext(ctx, `
		WITH mutations AS (
			SELECT event_id,media_id,played_at,received_at,position_ms,duration_ms,completed,operation,'' AS parent_series_id,0 AS fallback
			FROM `+ledger+` WHERE `+filter+ledgerFilter+`
			UNION ALL
			SELECT event_id,media_id,played_at,updated_at,position_ms,duration_ms,completed,
				CASE WHEN removed=1 THEN 'REMOVE' ELSE 'UPSERT' END,parent_series_id,1
			FROM (
				SELECT p.*, ROW_NUMBER() OVER (PARTITION BY event_id ORDER BY updated_at, media_id) AS n
				FROM `+table+` p WHERE `+filter+` NOT EXISTS(SELECT 1 FROM `+ledger+` WHERE `+filter+` event_id=p.event_id)
			) retained WHERE n=1 AND `+checkpointFilter+`
		)
		SELECT p.event_id,p.media_id,p.played_at,p.received_at,p.position_ms,p.duration_ms,p.completed,p.operation,p.fallback,
			COALESCE(NULLIF(p.parent_series_id,''),ep.series_id,''),COALESCE(om.work_id,os.work_id,'')
		FROM mutations p LEFT JOIN episodes ep ON ep.id=p.media_id
		LEFT JOIN catalog_offerings om ON om.media_id=p.media_id
		LEFT JOIN catalog_offerings os ON os.media_id=COALESCE(NULLIF(p.parent_series_id,''),ep.series_id)
		ORDER BY `+order+` LIMIT ?
	`, args...)
	if err != nil {
		return nil, false, err
	}
	partial := false
	var result []RecommendationEvaluationEvent
	for rows.Next() {
		var e RecommendationEvaluationEvent
		var played, received int64
		var operation, parent string
		var completed, fallback int
		if err := rows.Scan(&e.EventID, &e.PlaybackTarget, &played, &received, &e.PositionMS, &e.DurationMS, &completed, &operation, &fallback, &parent, &e.WorkID); err != nil {
			rows.Close()
			return nil, false, err
		}
		e.EventID = prefix + e.EventID
		e.EventType = ProgressEvent
		if completed != 0 {
			e.EventType = CompletionEvent
		}
		e.OccurredAt, e.ReceivedAt = time.UnixMilli(played).UTC(), time.UnixMilli(received).UTC()
		e.checkpoint = &evaluationCheckpoint{episode: parent != "", removed: operation == "REMOVE"}
		partial = partial || fallback != 0
		result = append(result, e)
	}
	if err := rows.Close(); err != nil {
		return nil, false, err
	}
	if err := rows.Err(); err != nil {
		return nil, false, err
	}
	if err := s.resolveEvaluationCheckpointCopies(ctx, scope, prefix, result); err != nil {
		return nil, false, err
	}
	return result, partial, nil
}

// Fan out using the identity saved with the viewing. A provider can reuse a
// media ID for another title; a newer identity may not inherit that viewing.
func (s *Store) resolveEvaluationCheckpointCopies(ctx context.Context, scope *AccountScope, prefix string, events []RecommendationEvaluationEvent) error {
	ctx = withProgressIdentityReads(ctx, scope)
	states := make([]PlaybackState, len(events))
	for i, e := range events {
		states[i] = PlaybackState{MediaID: e.PlaybackTarget, EventID: strings.TrimPrefix(e.EventID, prefix)}
	}
	if err := preloadProgressIdentityReads(ctx, s.db, scope, states); err != nil {
		return err
	}
	groups := make(map[contentIdentity][]progressTarget)
	for i, state := range states {
		e := &events[i]
		origin, err := progressOrigin(ctx, s.db, scope, state.EventID)
		if errors.Is(err, sql.ErrNoRows) {
			origin, err = readContentIdentity(ctx, s.db, state.MediaID)
		}
		if errors.Is(err, sql.ErrNoRows) {
			e.checkpoint.aliases = []string{state.MediaID}
			continue
		}
		if err != nil {
			return err
		}
		group, ok := groups[origin]
		if !ok {
			group, err = progressAliasesForIdentity(ctx, s.db, origin)
			if err != nil {
				return fmt.Errorf("resolve checkpoint aliases: %w", err)
			}
			groups[origin] = group
		}
		e.checkpoint.episode = origin.MediaType == MediaTypeEpisode
		sourceCompatible := false
		for _, alias := range group {
			e.checkpoint.aliases = append(e.checkpoint.aliases, alias.MediaID)
			sourceCompatible = sourceCompatible || alias.MediaID == state.MediaID
		}
		if sourceCompatible && e.WorkID != "" {
			continue
		}
		e.WorkID = ""
		for _, alias := range group {
			id := alias.MediaID
			if alias.MediaType == MediaTypeEpisode {
				id = alias.ParentSeriesID
			}
			err = s.db.QueryRowContext(ctx, "SELECT work_id FROM catalog_offerings WHERE media_id=?", id).Scan(&e.WorkID)
			if err == nil {
				e.PlaybackTarget = alias.MediaID
				break
			}
			if !errors.Is(err, sql.ErrNoRows) {
				return err
			}
		}
	}
	return nil
}
