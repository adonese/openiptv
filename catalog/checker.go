package main

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"io"
	"log"
	"net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

func (s *Service) RunCheckBatch(ctx context.Context) (int, error) {
	batchStart := time.Now()
	if s.syncRunning.Load() {
		return 0, nil
	}
	if !s.checksRunning.CompareAndSwap(false, true) {
		return 0, errors.New("stream check batch already running")
	}
	defer s.checksRunning.Store(false)
	s.operationMu.Lock()
	defer s.operationMu.Unlock()
	if s.syncRunning.Load() {
		return 0, nil
	}

	candidates, err := s.store.DueCheckCandidates(ctx, s.cfg.ValidateBatchSize, s.cfg.ValidateInterval)
	if err != nil {
		s.reportStorageContention("stream_check_candidates", "background/stream_checks", 0, time.Since(batchStart), err)
		return 0, err
	}
	if len(candidates) == 0 {
		return 0, nil
	}

	jobs := make(chan CheckCandidate)
	var checked atomic.Int64
	var failures atomic.Int64
	var wg sync.WaitGroup
	workerCount := s.cfg.ValidateConcurrency
	if workerCount > len(candidates) {
		workerCount = len(candidates)
	}

	for i := 0; i < workerCount; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			client := probeClient(s.cfg.ValidateTimeout)
			for candidate := range jobs {
				health := probeStream(ctx, client, candidate, s.cfg.UserAgent)
				if err := s.store.UpdateCheck(ctx, candidate.MediaID, health); err != nil {
					failures.Add(1)
					s.reportStorageContention("stream_check_update", "background/stream_checks", 0, time.Since(batchStart), err)
					log.Printf("stream check update failed media_id=%s err=%v", candidate.MediaID, err)
					continue
				}
				checked.Add(1)
			}
		}()
	}

	for _, candidate := range candidates {
		select {
		case <-ctx.Done():
			close(jobs)
			wg.Wait()
			return int(checked.Load()), ctx.Err()
		case jobs <- candidate:
		}
	}
	close(jobs)
	wg.Wait()
	if failures.Load() > 0 {
		return int(checked.Load()), errors.New("some stream check updates failed")
	}
	return int(checked.Load()), nil
}

func probeClient(timeout time.Duration) *http.Client {
	return &http.Client{
		Timeout: timeout,
		Transport: &http.Transport{
			Proxy: http.ProxyFromEnvironment,
			DialContext: (&net.Dialer{
				Timeout:   3 * time.Second,
				KeepAlive: 30 * time.Second,
			}).DialContext,
			TLSHandshakeTimeout:   3 * time.Second,
			ResponseHeaderTimeout: timeout,
			IdleConnTimeout:       30 * time.Second,
			MaxIdleConns:          100,
		},
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			if len(via) >= 5 {
				return http.ErrUseLastResponse
			}
			return nil
		},
	}
}

func probeStream(ctx context.Context, client *http.Client, candidate CheckCandidate, defaultUserAgent string) Health {
	start := time.Now()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, candidate.StreamURL, nil)
	if err != nil {
		return probeError(start, "error", err)
	}
	req.Header.Set("Range", "bytes=0-1")
	req.Header.Set("Accept", "*/*")
	if defaultUserAgent != "" {
		req.Header.Set("User-Agent", defaultUserAgent)
	}
	for key, value := range candidate.Headers {
		if strings.TrimSpace(key) != "" && strings.TrimSpace(value) != "" {
			req.Header.Set(key, value)
		}
	}
	resp, err := client.Do(req)
	if err != nil {
		// Dial, DNS and header timeouts describe this host's route to the provider,
		// not the stream: the catalog host does not share the viewer's network path.
		return probeError(start, "unknown", err)
	}
	defer resp.Body.Close()

	body, _ := io.ReadAll(io.LimitReader(resp.Body, 1024))
	latency := time.Since(start).Milliseconds()
	statusCode := resp.StatusCode
	contentType := resp.Header.Get("Content-Type")
	health := Health{
		Status:      classifyProbe(statusCode, contentType, body),
		HTTPStatus:  &statusCode,
		ContentType: contentType,
		LatencyMS:   &latency,
	}
	if health.Status != "ok" {
		health.Error = probeMessage(statusCode, body)
	}
	return health
}

func classifyProbe(statusCode int, contentType string, body []byte) string {
	// 511 is how Xtream providers refuse a connection beyond the subscription's
	// limit. It says the viewer is already watching, not that this stream failed.
	if statusCode == http.StatusNetworkAuthenticationRequired {
		return "unknown"
	}
	if statusCode < 200 || statusCode >= 400 {
		if statusCode == http.StatusTooManyRequests || statusCode >= 500 {
			return "warning"
		}
		return "error"
	}
	lowerType := strings.ToLower(contentType)
	lowerBody := strings.ToLower(string(bytes.TrimSpace(body)))
	if strings.Contains(lowerType, "text/html") && containsAny(lowerBody, "not found", "expired", "invalid", "denied", "forbidden", "error") {
		return "error"
	}
	if strings.Contains(lowerType, "application/json") && containsAny(lowerBody, "not found", "expired", "invalid", "denied", "forbidden", "error") {
		return "error"
	}
	if len(body) == 0 && statusCode == http.StatusNoContent {
		return "warning"
	}
	return "ok"
}

func probeMessage(statusCode int, body []byte) string {
	text := strings.TrimSpace(string(body))
	if text == "" {
		return http.StatusText(statusCode)
	}
	scanner := bufio.NewScanner(strings.NewReader(text))
	if scanner.Scan() {
		text = scanner.Text()
	}
	if len(text) > 180 {
		text = text[:180]
	}
	return text
}

func probeError(start time.Time, status string, err error) Health {
	latency := time.Since(start).Milliseconds()
	return Health{
		Status:    status,
		Error:     redactError(err),
		LatencyMS: &latency,
	}
}

func containsAny(value string, needles ...string) bool {
	for _, needle := range needles {
		if strings.Contains(value, needle) {
			return true
		}
	}
	return false
}
