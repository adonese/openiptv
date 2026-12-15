package main

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"time"
	"unicode"
)

// Kids is a recommendation policy, not an age certification or playback lock.
// Require positive family/children metadata; animation alone can be adult content.
func kidsRecommendationEligible(work RecommendationWorkFeatures) bool {
	if work.Locked {
		return false
	}
	family := false
	for _, value := range append(append([]string{}, work.Genres...), work.Tags...) {
		for _, word := range strings.FieldsFunc(strings.ToLower(value), func(r rune) bool { return !unicode.IsLetter(r) }) {
			switch word {
			case "adult", "adults", "horror", "thriller", "crime", "war", "erotic", "porn", "رعب", "جريمة":
				return false
			case "family", "kids", "children", "childrens", "preschool", "عائلي", "عائلية", "أطفال", "اطفال":
				family = true
			}
		}
	}
	return family
}

// Filter before the SQL LIMIT as well as after metadata resolution. Otherwise
// popular adult works could exhaust the candidate budget ahead of family titles.
func kidsRecommendationCandidateSQL() string {
	fields := "LOWER(w.genres_json || ' ' || w.tags_json)"
	positive := []string{}
	for _, term := range []string{"family", "kids", "children", "preschool", "عائلي", "عائلية", "أطفال", "اطفال"} {
		positive = append(positive, fields+" LIKE '%"+term+"%'")
	}
	condition := "(" + strings.Join(positive, " OR ") + ")"
	for _, term := range []string{"adult", "horror", "thriller", "crime", "erotic", "porn", "رعب", "جريمة"} {
		condition += " AND " + fields + " NOT LIKE '%" + term + "%'"
	}
	return "(" + condition + ")"
}

// How long a first Home read waits for a new viewer's picks, and how long the
// build itself may run once nobody is waiting for it.
var viewerRecommendationReadWait = 2500 * time.Millisecond

const viewerRecommendationBuildLimit = 30 * time.Second

var errViewerRecommendationPending = errors.New("viewer recommendations are still being prepared")

// A new viewer should have useful picks on the first visit, without waiting for
// the background scheduler or borrowing another profile's snapshot. The existing
// cold ranker uses quality, popularity, recency and diversity; later builds use
// only this viewer's own feedback and watch history.
//
// A switch must feel immediate, so the read waits only briefly. The build keeps
// running without the request; the next read (or a concurrent one) uses it.
func (s *Store) ensureViewerRecommendationSnapshot(ctx context.Context, scope AccountScope) error {
	if scope.ProfileID == defaultProfileID {
		return nil
	}
	if _, err := loadActiveRecommendationSnapshotHeader(ctx, s.db, scope.StorageProfileID, time.Now()); err == nil {
		return nil
	} else if !errors.Is(err, ErrRecommendationSnapshotNotFound) {
		return err
	}
	done := make(chan error, 1)
	go func() {
		// The detached waiter keeps the single-flight build alive after the
		// request returns; concurrent reads of the same viewer join it.
		done <- s.buildViewerRecommendationSnapshot(context.WithoutCancel(ctx), scope)
	}()
	timer := time.NewTimer(viewerRecommendationReadWait)
	defer timer.Stop()
	select {
	case err := <-done:
		return err
	case <-timer.C:
		return errViewerRecommendationPending
	case <-ctx.Done():
		return ctx.Err()
	}
}

func (s *Store) buildViewerRecommendationSnapshot(ctx context.Context, scope AccountScope) error {
	_, err := s.viewerRecommendationBuilds.Do(ctx, scope.StorageProfileID, viewerRecommendationBuildLimit, func(ctx context.Context) (struct{}, error) {
		if _, err := loadActiveRecommendationSnapshotHeader(ctx, s.db, scope.StorageProfileID, time.Now()); err == nil {
			return struct{}{}, nil
		} else if !errors.Is(err, ErrRecommendationSnapshotNotFound) {
			return struct{}{}, err
		}
		var generation int64
		if err := s.db.QueryRowContext(ctx, `SELECT generation FROM providers WHERE id=?`, defaultProviderID).Scan(&generation); err != nil {
			if errors.Is(err, sql.ErrNoRows) {
				return struct{}{}, nil
			}
			return struct{}{}, err
		}
		now := time.Now().UTC().Truncate(time.Millisecond)
		request := RecommendationSnapshotBuildRequest{
			ProfileID: scope.StorageProfileID, ProviderIDs: []int64{defaultProviderID},
			ModelVersion: recommendationPipelineModelVersion, BuildKey: fmt.Sprintf("viewer-start-%d", generation),
			GeneratedAt: now,
			// The first Home waits only briefly; rank the index already in hand.
			AllowStaleCatalog: true,
		}
		_, neutralSalt, _, err := normalizeSnapshotBuildRequest(request)
		if err != nil {
			return struct{}{}, err
		}
		request.AlgorithmSalt = neutralSalt
		if s.profileHoldout {
			request.ModelVersion = modelInArm(request.ModelVersion, fixedProfileArm(accountStorageProfileID(scope.Subject, scope.ProfileID)))
		}
		_, err = s.BuildRecommendationSnapshot(ctx, request)
		return struct{}{}, err
	})
	return err
}
