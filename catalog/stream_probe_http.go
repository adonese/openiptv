package main

import (
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"strings"
	"time"

	"openiptv/server/iptv-catalog/internal/probecontract"
)

func (s *Service) streamProbeAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !s.cfg.StreamProbes.Enabled || !privateProbePeer(r.RemoteAddr) ||
			!bearerMatches(r, probecontract.DeriveToken(s.cfg.AdminToken)) {
			w.Header().Set("Cache-Control", "private, no-store")
			writeErrorMessage(w, http.StatusUnauthorized, "unauthorized")
			return
		}
		next(w, r)
	}
}

func privateProbePeer(remoteAddress string) bool {
	host, _, err := net.SplitHostPort(strings.TrimSpace(remoteAddress))
	if err != nil {
		return false
	}
	ip := net.ParseIP(host)
	return ip != nil && (ip.IsLoopback() || isTailscaleIP(ip))
}

func decodeStreamProbeJSON(w http.ResponseWriter, r *http.Request, target any) error {
	// A completion carries up to 128 track entries (probecontract.MaximumProbeTracks per kind).
	if r.ContentLength < 0 || r.ContentLength > 64<<10 {
		return errors.New("stream probe request body is missing or too large")
	}
	r.Body = http.MaxBytesReader(w, r.Body, 64<<10)
	decoder := json.NewDecoder(r.Body)
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(target); err != nil {
		return err
	}
	if err := decoder.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		if err == nil {
			return errors.New("stream probe request contains more than one JSON value")
		}
		return err
	}
	return nil
}

func (s *Service) streamProbeClaim(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	var request probecontract.ClaimRequest
	if err := decodeStreamProbeJSON(w, r, &request); err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	if s.cfg.StreamProbes.Window.Timezone != "" {
		if open, _ := s.cfg.StreamProbes.Window.Bounds(time.Now()); !open {
			writeJSON(w, http.StatusOK, probecontract.ClaimResponse{Jobs: []probecontract.Job{}})
			return
		}
		// This deployment has one subscription connection. Never lease a batch
		// that a different worker configuration could execute concurrently.
		request.Limit = 1
		// A probe opens a stream. Defer it while a viewer holds the
		// connection, rather than cutting them off or failing with HTTP 511.
		if !s.streamProbeConnectionFree(r.Context()) {
			w.Header().Set("Retry-After", "60")
			writeJSON(w, http.StatusOK, probecontract.ClaimResponse{Jobs: []probecontract.Job{}})
			return
		}
	}
	jobs, err := s.store.ClaimStreamProbeJobs(
		r.Context(), request.WorkerID, request.Limit,
		time.Duration(request.LeaseSeconds)*time.Second, time.Now().UTC(),
	)
	if err != nil {
		if errors.Is(err, ErrStreamProbeInvalid) {
			writeError(w, http.StatusBadRequest, err)
		} else {
			writeError(w, http.StatusInternalServerError, err)
		}
		return
	}
	if jobs == nil {
		jobs = []probecontract.Job{}
	}
	writeJSON(w, http.StatusOK, probecontract.ClaimResponse{Jobs: jobs})
}

func (s *Service) streamProbeWarm(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	var request struct{}
	if err := decodeStreamProbeJSON(w, r, &request); err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	result, err := s.warmNextSeries(r.Context(), time.Now())
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	writeJSON(w, http.StatusOK, result)
}

func (s *Service) streamProbeComplete(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	var request probecontract.CompletionRequest
	if err := decodeStreamProbeJSON(w, r, &request); err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	err := s.store.CompleteStreamProbeJob(r.Context(), request, time.Now().UTC())
	switch {
	case err == nil:
		writeJSON(w, http.StatusOK, probecontract.CompletionResponse{Accepted: true})
	case errors.Is(err, ErrStreamProbeJobNotFound):
		writeError(w, http.StatusNotFound, err)
	case errors.Is(err, ErrStreamProbeLeaseLost), errors.Is(err, ErrStreamProbeSourceChanged):
		writeError(w, http.StatusConflict, err)
	case errors.Is(err, ErrStreamProbeInvalid):
		writeError(w, http.StatusBadRequest, err)
	default:
		writeError(w, http.StatusInternalServerError, err)
	}
}

func (s *Service) streamProbeWarmMovie(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Cache-Control", "private, no-store")
	var request probecontract.MovieWarmRequest
	if err := decodeStreamProbeJSON(w, r, &request); err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	now := time.Now()
	if request.RunUntil.Sub(now) > probecontract.MaximumMovieWarmRun {
		writeErrorMessage(w, http.StatusBadRequest, "manual movie warming must end within 30 minutes")
		return
	}
	result, err := s.warmNextMovie(r.Context(), now, request)
	if err != nil {
		writeError(w, http.StatusInternalServerError, err)
		return
	}
	writeJSON(w, http.StatusOK, result)
}
