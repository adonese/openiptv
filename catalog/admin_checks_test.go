package main

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestAdminChecksRunRefusesPausedChecks(t *testing.T) {
	// No store or upstream: a refused request cannot start any background work.
	service := &Service{cfg: Config{AdminToken: "test-admin"}}
	for _, query := range []string{"", "?force=0", "?force=true", "?force=1&force=1", "?force="} {
		request := httptest.NewRequest(http.MethodPost, "/admin/checks/run"+query, nil)
		request.Header.Set("Authorization", "Bearer test-admin")
		response := httptest.NewRecorder()
		service.Routes().ServeHTTP(response, request)
		var body apiErrorResponse
		if err := json.Unmarshal(response.Body.Bytes(), &body); err != nil {
			t.Fatal(err)
		}
		if response.Code != http.StatusConflict || body.Code != "stream_checks_paused" || body.Error == "" {
			t.Fatalf("query=%s status=%d body=%+v", query, response.Code, body)
		}
	}
	response := httptest.NewRecorder()
	service.Routes().ServeHTTP(response, httptest.NewRequest(http.MethodPost, "/admin/checks/run?force=1", nil))
	if response.Code != http.StatusUnauthorized {
		t.Fatalf("force bypassed admin auth: %d", response.Code)
	}
}

func TestAdminChecksRunAllowsForcedOrEnabledBatch(t *testing.T) {
	for _, enabled := range []bool{false, true} {
		t.Run(map[bool]string{false: "forced", true: "enabled"}[enabled], func(t *testing.T) {
			store, _, _, _ := newFeedFixture(t)
			called := make(chan struct{}, 1)
			provider := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				called <- struct{}{}
				w.Header().Set("Content-Type", "video/mp2t")
				_, _ = w.Write([]byte{0, 1})
			}))
			defer provider.Close()
			if _, err := store.db.Exec(`UPDATE media SET stream_url=? WHERE type='MOVIE'`, provider.URL+"/live/user/pass/1.ts"); err != nil {
				t.Fatal(err)
			}
			service := NewService(Config{AdminToken: "test-admin", ScheduledStreamChecks: enabled, ValidateBatchSize: 1, ValidateConcurrency: 1, ValidateTimeout: time.Second, ValidateInterval: time.Hour}, store)
			defer service.Close()
			target := "/admin/checks/run"
			if !enabled {
				target += "?force=1"
			}
			request := httptest.NewRequest(http.MethodPost, target, nil)
			request.Header.Set("Authorization", "Bearer test-admin")
			response := httptest.NewRecorder()
			service.Routes().ServeHTTP(response, request)
			if response.Code != http.StatusAccepted {
				t.Fatalf("status=%d body=%s", response.Code, response.Body.String())
			}
			select {
			case <-called:
			case <-time.After(2 * time.Second):
				t.Fatal("accepted batch did not check stream")
			}
			deadline := time.Now().Add(2 * time.Second)
			for service.checksRunning.Load() && time.Now().Before(deadline) {
				time.Sleep(time.Millisecond)
			}
			if service.checksRunning.Load() {
				t.Fatal("batch did not finish")
			}
			if service.cfg.ScheduledStreamChecks != enabled {
				t.Fatal("one-off force changed configuration")
			}
		})
	}
}
