package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
	"time"

	dbmigrations "openiptv/server/iptv-catalog/migrations"
)

// Exercise both admissions against the same durable ledger, across connections
// on PostgreSQL and against the SQLite fixtures in the normal Go suite.
func TestSubtitleConcurrentAdmission(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	assertSubtitleConcurrentAdmission(t, store, false)
}

func TestPostgresSubtitleConcurrentAdmission(t *testing.T) {
	if *postgresIntegrationMainURL == "" {
		t.Skip("disposable PostgreSQL URL not supplied")
	}
	resetPostgresRehearsal(t, *postgresIntegrationMainURL)
	db, err := openPostgresDatabase(*postgresIntegrationMainURL, "subtitle-admission-test", 8, 2)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = db.Close() })
	// The translation tables are independent of the media search extension.
	for _, name := range []string{"000036_subtitle_translations", "000037_subtitle_translation_cues"} {
		schema, err := dbmigrations.Files.ReadFile("postgres/main/" + name + ".up.sql")
		if err != nil {
			t.Fatal(err)
		}
		if _, err := db.ExecContext(t.Context(), string(schema)); err != nil {
			t.Fatal(err)
		}
	}
	assertSubtitleConcurrentAdmission(t, &Store{db: db}, true)
}

func assertSubtitleConcurrentAdmission(t *testing.T, store *Store, multipleServices bool) {
	t.Helper()
	runner := &fakeSubtitleTranslationRunner{inputs: map[string]subtitleTranslationWorkflowInput{}, release: make(chan struct{})}
	close(runner.release)
	cfg := SubtitleTranslationConfig{Enabled: true, Model: "fixture", ReasoningEffort: "low", BatchTimeout: 30 * time.Second, DailyLimit: 1}
	fixed := time.Date(2026, 10, 1, 12, 30, 0, 0, time.UTC)
	newService := func() *subtitleTranslationService {
		s := newSubtitleTranslationService(cfg, store, runner)
		s.now = func() time.Time { return fixed }
		s.cueLimit = 1
		t.Cleanup(s.Close)
		return s
	}
	a := newService()
	b := a
	if multipleServices {
		b = newService()
	}
	concurrent := func(fn func(*subtitleTranslationService, int) error) []error {
		t.Helper()
		errs := make([]error, 4)
		start := make(chan struct{})
		var group sync.WaitGroup
		for i, s := range []*subtitleTranslationService{a, b, a, b} {
			group.Go(func() { <-start; errs[i] = fn(s, i) })
		}
		close(start)
		group.Wait()
		return errs
	}
	file := func(s *subtitleTranslationService, subject, line string) error {
		p, err := s.prepare(subtitleTranslationRequest{MediaID: "movie-fixture", TargetLanguage: "ar", Source: &subtitleTranslationSourceInput{Language: "en", Format: "srt", Content: "00:00:01,000 --> 00:00:02,000\n" + line}})
		if err != nil {
			return err
		}
		_, err = s.request(t.Context(), subject, p)
		return err
	}
	cue := func(s *subtitleTranslationService, subject, track, text string) error {
		p, err := s.prepareCues(subtitleCueTranslationRequest{MediaID: "episode-fixture", Track: &subtitleCueTrack{Key: track, Language: "en"}, TargetLanguage: "ar", Cues: []subtitleCueInput{{1000, 2000, text}}})
		if err != nil {
			return err
		}
		reply, err := s.translateCues(t.Context(), subject, p)
		if err == nil && (len(reply) != 1 || reply[0].StartMS != 1000 || reply[0].EndMS != 2000 || reply[0].Text != "ترجمة "+text) {
			return fmt.Errorf("wrong reply: %v", reply)
		}
		return err
	}
	for _, tc := range []struct {
		name            string
		run             func(*subtitleTranslationService, int) error
		allowed, starts int
	}{
		{"same file at limit", func(s *subtitleTranslationService, i int) error { return file(s, "file-owner", "Same line") }, 4, 1},
		{"different files at limit", func(s *subtitleTranslationService, i int) error {
			return file(s, "other-file-owner", fmt.Sprint("File ", i))
		}, 1, 1},
		{"same cue across accounts", func(s *subtitleTranslationService, i int) error {
			return cue(s, fmt.Sprint("owner", i), "same-track", "Same")
		}, 4, 1},
		{"different tracks at limit", func(s *subtitleTranslationService, i int) error {
			return cue(s, "cue-owner", fmt.Sprint("track", i), "New")
		}, 1, 1},
	} {
		t.Run(tc.name, func(t *testing.T) {
			before := runner.starts
			ok := 0
			for _, err := range concurrent(tc.run) {
				if err == nil {
					ok++
					continue
				}
				var quota *subtitleQuotaError
				if !errors.As(err, &quota) {
					t.Fatal(err)
				}
				rec := httptest.NewRecorder()
				writeSubtitleTranslationError(rec, err)
				var response struct {
					Code, Error string
					RetryAt     time.Time `json:"retry_at"`
				}
				if json.Unmarshal(rec.Body.Bytes(), &response) != nil || response.Code != "rate_limited" || response.Error == "" || !response.RetryAt.Equal(fixed.Add(24*time.Hour)) || rec.Code != http.StatusTooManyRequests || rec.Header().Get("Retry-After") != "86400" {
					t.Fatalf("quota response %d %s %v", rec.Code, rec.Body, rec.Header())
				}
			}
			if ok != tc.allowed || runner.starts-before != tc.starts {
				t.Fatalf("allowed %d starts %d", ok, runner.starts-before)
			}
		})
	}
}

func TestSubtitleTranslationStatusReattachesAfterRestart(t *testing.T) {
	service, runner, mediaID := subtitleTranslationTestService(t, 1)
	old := service.subtitleTranslations
	created := performAccountRequest(service.Routes(), http.MethodPost, "/v1/me/subtitle-translations", subtitleTranslationRequestBody(mediaID, ozarkSubRipSample), "token-a")
	if created.Code != http.StatusAccepted {
		t.Fatal(created.Body)
	}
	id := decodeSubtitleTranslation(t, created).ID
	old.Close()
	service.subtitleTranslations = newSubtitleTranslationService(old.cfg, service.store, runner)
	t.Cleanup(service.subtitleTranslations.Close)
	close(runner.release)
	for deadline := time.Now().Add(5 * time.Second); ; {
		response := performAccountRequest(service.Routes(), http.MethodGet, "/v1/me/subtitle-translations/"+id, "", "token-a")
		translation := decodeSubtitleTranslation(t, response)
		if translation.Status == "complete" && translation.TranslatedBatches == translation.TotalBatches {
			break
		}
		if translation.Status != "running" || time.Now().After(deadline) {
			t.Fatalf("reattach=%v", translation)
		}
		time.Sleep(5 * time.Millisecond)
	}
	if runner.starts != 1 {
		t.Fatalf("restart started %d workflows", runner.starts)
	}
}

func TestSubtitleTranslationProgressContract(t *testing.T) {
	for _, tc := range []struct {
		status     string
		done, want int
		known      bool
	}{
		{"running", -1, 0, false}, {"running", 0, 0, true}, {"running", 1, 1, true}, {"complete", 0, 2, true}, {"failed", 0, 0, false},
	} {
		row := subtitleTranslationRow{Status: tc.status, TotalBatches: 2}
		r := subtitleTranslationResource(row, tc.done)
		if r.ProgressKnown != tc.known || r.TranslatedBatches != tc.want || r.Status != tc.status {
			t.Errorf("row=%v done=%d -> %+v", row, tc.done, r)
		}
	}
}

type unavailableSubtitleWait struct{ *fakeSubtitleTranslationRunner }

func (r unavailableSubtitleWait) Wait(context.Context, string) ([]subtitleCue, error) {
	return nil, errSubtitleTranslationUnavailable
}

func TestSubtitleTranslationPollSurvivesLostWorkerConnection(t *testing.T) {
	service, runner, id := subtitleTranslationTestService(t, 1)
	s := service.subtitleTranslations
	p, err := s.prepare(subtitleTranslationRequest{MediaID: id, TargetLanguage: "ar", Source: &subtitleTranslationSourceInput{Language: "en", Format: "srt", Content: "00:00:01,000 --> 00:00:02,000\nExample"}})
	if err != nil {
		t.Fatal(err)
	}
	attempt, _, err := s.store.BeginSubtitleTranslation(t.Context(), p, "fixture", 1, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	job := subtitleTranslationWorkflowID(p.row.ID, attempt)
	if err := runner.Start(t.Context(), job, p.input); err != nil {
		t.Fatal(err)
	}
	s.runner = unavailableSubtitleWait{runner}
	s.follow(p.row.ID, attempt)
	s.group.Wait()
	row, err := s.store.SubtitleTranslation(t.Context(), p.row.ID)
	if err != nil || row.Status != "running" {
		t.Fatalf("connection failure: %+v %v", row, err)
	}
	s.runner = runner
	close(runner.release)
	s.follow(p.row.ID, attempt)
	s.group.Wait()
	row, err = s.store.SubtitleTranslation(t.Context(), p.row.ID)
	if err != nil || row.Status != "complete" || row.Attempt != 1 || runner.starts != 1 {
		t.Fatalf("reattached: %+v %v starts=%d", row, err, runner.starts)
	}
}

func TestEmbeddedTranslationRollingWindow(t *testing.T) {
	store, _, _, _ := newFeedFixture(t)
	now := time.Unix(2000000000, 0).UTC()
	err := withSQLTransaction(t.Context(), store.db, func(tx *sql.Tx) error {
		for i, age := range []time.Duration{23 * time.Hour, 12 * time.Hour, time.Hour} {
			row := subtitleCueTranslationRow{mediaID: "episode", trackKey: "sub1", target: "ar", translator: "model", sourceLanguage: "en", requestedBy: "viewer", cue: SubtitleTranslatedCue{StartMS: int64(i), EndMS: int64(i + 1), SourceText: "Text", Text: "نص"}}
			if err := saveSubtitleTranslationCues(t.Context(), tx, []subtitleCueTranslationRow{row}, now.Add(-age)); err != nil {
				return err
			}
		}
		for _, tc := range []struct {
			elapsed time.Duration
			needed  int
			wait    time.Duration
		}{
			{0, 1, time.Hour}, {0, 2, 12 * time.Hour}, {time.Hour, 1, 0}, {time.Hour, 2, 11 * time.Hour}, {24 * time.Hour, 3, 0},
		} {
			err := checkSubtitleAllowance(t.Context(), tx, "viewer", now.Add(tc.elapsed), 3, tc.needed, true)
			var quota *subtitleQuotaError
			if tc.wait == 0 && err != nil || tc.wait > 0 && (!errors.As(err, &quota) || quota.seconds != int64(tc.wait/time.Second)) {
				t.Errorf("elapsed %v needed %d wait %v: %v", tc.elapsed, tc.needed, tc.wait, err)
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
}

type unacknowledgedSubtitleStart struct{ *fakeSubtitleTranslationRunner }

func (r unacknowledgedSubtitleStart) Start(ctx context.Context, id string, input subtitleTranslationWorkflowInput) error {
	if err := r.fakeSubtitleTranslationRunner.Start(ctx, id, input); err != nil {
		return err
	}
	return errSubtitleTranslationStartUnconfirmed
}

func TestSubtitleTranslationJoinsAnUnacknowledgedStart(t *testing.T) {
	service, runner, mediaID := subtitleTranslationTestService(t, 1)
	service.subtitleTranslations.runner = unacknowledgedSubtitleStart{runner}
	handler := service.Routes()
	body := subtitleTranslationRequestBody(mediaID, ozarkSubRipSample)
	var id string
	for i := 0; i < 2; i++ {
		response := performAccountRequest(handler, http.MethodPost, "/v1/me/subtitle-translations", body, "token-a")
		translation := decodeSubtitleTranslation(t, response)
		if response.Code != http.StatusAccepted || translation.Status != "running" || i > 0 && translation.ID != id {
			t.Fatalf("%d: %d %+v", i, response.Code, translation)
		}
		id = translation.ID
	}
	close(runner.release)
	service.subtitleTranslations.group.Wait()
	row, err := service.store.SubtitleTranslation(t.Context(), id)
	if err != nil || row.Status != "complete" || row.Attempt != 1 || runner.starts != 1 {
		t.Fatalf("row %+v starts %d err %v", row, runner.starts, err)
	}
}
