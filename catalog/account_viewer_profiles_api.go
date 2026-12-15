package main

import (
	"context"
	"errors"
	"net/http"
	"strings"
)

func viewerProfilesPath(path string) bool {
	return path == "/v1/me/profiles" || strings.HasPrefix(path, "/v1/me/profiles/")
}

// Profile management needs an authenticated account, even before that account
// has a subscription. It always uses the root registry, not a selected provider.
func (s *Service) viewerProfilesAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		setPrivateNoStore(w)
		if _, supplied := r.URL.Query()["profile_id"]; supplied {
			writeErrorMessage(w, http.StatusBadRequest, "profile_id must not be supplied")
			return
		}
		token, ok := strictBearerCredential(r)
		if !ok || s.accountVerifier == nil {
			writeBearerUnauthorized(w)
			return
		}
		claims, err := s.accountVerifier.Verify(r.Context(), token)
		if err != nil {
			writeCatalogVerificationError(w, r, err)
			return
		}
		scope, err := s.viewerProfileStore.EnsureAccountScope(r.Context(), claims.Subject)
		if err != nil {
			writeViewerProfileError(w, err)
			return
		}
		request := r.WithContext(context.WithValue(r.Context(), accountScopeContextKey{}, scope))
		if id := r.PathValue("profile"); id != "" {
			scope.ProfileID = id
		}
		s.serveAccountHomeMutation(w, request, scope, next)
	}
}

func (s *Service) resolveViewerScope(r *http.Request, subject string) (AccountScope, error) {
	values := r.Header.Values(viewerProfileHeader)
	id := defaultProfileID
	if len(values) > 1 {
		return AccountScope{}, ErrViewerProfileNotFound
	}
	if len(values) == 1 {
		id = values[0]
		if !validViewerProfileID(id) {
			return AccountScope{}, ErrViewerProfileNotFound
		}
	}
	profile, err := s.viewerProfileStore.ViewerProfile(r.Context(), subject, id)
	if err != nil {
		return AccountScope{}, err
	}
	return s.store.ensureViewerScope(r.Context(), subject, profile)
}

func (s *Service) viewerProfilesList(w http.ResponseWriter, r *http.Request) {
	scope, _ := accountScopeFromRequest(r)
	profiles, err := s.viewerProfileStore.ListViewerProfiles(r.Context(), scope.Subject)
	if err != nil {
		writeViewerProfileError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, struct {
		Profiles []ViewerProfile `json:"profiles"`
	}{profiles})
}

func (s *Service) viewerProfilesCreate(w http.ResponseWriter, r *http.Request) {
	var request struct {
		Name   string `json:"name"`
		IsKids bool   `json:"is_kids"`
	}
	if err := decodeStrictInteractionJSON(w, r, &request, 4096); err != nil {
		writeInteractionDecodeError(w, err)
		return
	}
	scope, _ := accountScopeFromRequest(r)
	profile, err := s.viewerProfileStore.CreateViewerProfile(r.Context(), scope.Subject, request.Name, request.IsKids)
	if err != nil {
		writeViewerProfileError(w, err)
		return
	}
	writeJSON(w, http.StatusCreated, profile)
}

func (s *Service) viewerProfilesRename(w http.ResponseWriter, r *http.Request) {
	var request struct {
		Name string `json:"name"`
	}
	if err := decodeStrictInteractionJSON(w, r, &request, 4096); err != nil {
		writeInteractionDecodeError(w, err)
		return
	}
	scope, _ := accountScopeFromRequest(r)
	profile, err := s.viewerProfileStore.RenameViewerProfile(r.Context(), scope.Subject, r.PathValue("profile"), request.Name)
	if err != nil {
		writeViewerProfileError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, profile)
}

func (s *Service) viewerProfilesDelete(w http.ResponseWriter, r *http.Request) {
	scope, _ := accountScopeFromRequest(r)
	if err := s.viewerProfileStore.DeleteViewerProfile(r.Context(), scope.Subject, r.PathValue("profile")); err != nil {
		writeViewerProfileError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func writeViewerProfileError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, ErrViewerProfileNotFound):
		writeErrorCode(w, http.StatusNotFound, "profile_not_found", "profile not found")
	case errors.Is(err, ErrViewerProfileName):
		writeError(w, http.StatusBadRequest, err)
	case errors.Is(err, ErrViewerProfileLimit), errors.Is(err, ErrDefaultProfileDelete):
		writeError(w, http.StatusConflict, err)
	default:
		writeErrorMessage(w, http.StatusServiceUnavailable, "profiles are temporarily unavailable")
	}
}
