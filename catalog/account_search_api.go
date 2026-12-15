package main

import (
	"errors"
	"net/http"
	"net/url"
)

func searchQueryParameters(r *http.Request) (string, string, error) {
	values, err := url.ParseQuery(r.URL.RawQuery)
	if err != nil {
		return "", "", errInvalidSearch
	}
	if len(values["q"]) > 1 || len(values["type"]) > 1 {
		return "", "", errInvalidSearch
	}
	return normalizeAccountSearch(values.Get("q"), values.Get("type"))
}
func writeAccountSearchError(w http.ResponseWriter, err error) {
	if errors.Is(err, errInvalidSearch) {
		writeErrorMessage(w, http.StatusBadRequest, "invalid search query or type")
	} else if errors.Is(err, ErrAccountCatalogAccess) {
		writeErrorCode(w, http.StatusForbidden, "catalog_access_required", "this account has no access to this catalog")
	} else {
		writeErrorMessage(w, http.StatusServiceUnavailable, "search is temporarily unavailable")
	}
}
func (s *Service) accountSearchSuggestions(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	query, typ, err := searchQueryParameters(r)
	if err != nil {
		writeAccountSearchError(w, err)
		return
	}
	limit, err := strictLimitQuery(r, "limit", 8, 20)
	if err != nil {
		writeError(w, http.StatusBadRequest, err)
		return
	}
	result, err := s.store.AccountSearchSuggestions(r.Context(), scope, query, typ, limit)
	if err != nil {
		writeAccountSearchError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, result)
}
func (s *Service) accountSearchHistoryPost(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	var request struct {
		Query string `json:"query"`
		Type  string `json:"type"`
	}
	if err := decodeStrictJSONWithLimit(r, &request, 16<<10); err != nil {
		writeErrorMessage(w, http.StatusBadRequest, "invalid search history request")
		return
	}
	result, err := s.store.RecordAccountSearch(r.Context(), scope, request.Query, request.Type)
	if err != nil {
		writeAccountSearchError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, result)
}
func (s *Service) accountSearchHistoryDelete(w http.ResponseWriter, r *http.Request) {
	scope, ok := accountScopeFromRequest(r)
	if !ok {
		writeBearerUnauthorized(w)
		return
	}
	query, typ, err := searchQueryParameters(r)
	if err != nil {
		writeAccountSearchError(w, err)
		return
	}
	// Only a genuinely empty raw query authorizes clear-all. ParseQuery can
	// return an empty map for nonempty input such as "&"; missing/empty q in
	// any nonempty query must instead fail the single-entry validation.
	clear := r.URL.RawQuery == ""
	if err = s.store.DeleteAccountSearchHistory(r.Context(), scope, query, typ, clear); err != nil {
		writeAccountSearchError(w, err)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}
