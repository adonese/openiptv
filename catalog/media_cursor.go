package main

import (
	"crypto/sha256"
	"encoding/base64"
	"fmt"
	"strconv"
	"strings"
)

const (
	mediaCursorPrefix       = "mc2."
	legacyMediaCursorPrefix = "mc1."
	mediaOrderingVersion    = "media-order-v2"
)

type mediaCursor struct {
	offset          int
	generation      *int64
	orderingBinding string
	version         int
}

func encodeMediaCursor(generation int64, offset int, orderingBinding string) string {
	payload := strconv.FormatInt(generation, 10) + ":" + strconv.Itoa(offset) + ":" + orderingBinding
	return mediaCursorPrefix + base64.RawURLEncoding.EncodeToString([]byte(payload))
}

func parseMediaCursor(value string) (mediaCursor, error) {
	switch {
	case value == "":
		return mediaCursor{}, nil
	case strings.HasPrefix(value, mediaCursorPrefix):
		return parseBoundMediaCursor(strings.TrimPrefix(value, mediaCursorPrefix))
	case strings.HasPrefix(value, legacyMediaCursorPrefix):
		return parseLegacyMediaCursor(strings.TrimPrefix(value, legacyMediaCursorPrefix))
	case strings.HasPrefix(value, "mc"):
		return mediaCursor{}, fmt.Errorf("invalid media cursor")
	default:
		// Numeric offset cursors were the original public contract. Preserve its
		// forgiving behavior for old clients, including treating invalid values
		// as the first page. Search requests reject this unbound form because a
		// relevance-order deployment can otherwise skip or duplicate results.
		return mediaCursor{offset: parseCursor(value), version: 1}, nil
	}
}

func parseBoundMediaCursor(encoded string) (mediaCursor, error) {
	payload, err := base64.RawURLEncoding.DecodeString(encoded)
	if err != nil {
		return mediaCursor{}, fmt.Errorf("invalid media cursor")
	}
	parts := strings.Split(string(payload), ":")
	if len(parts) != 3 {
		return mediaCursor{}, fmt.Errorf("invalid media cursor")
	}
	generation, offset, err := parseMediaCursorPosition(parts[0], parts[1])
	if err != nil || !validMediaCursorBinding(parts[2]) {
		return mediaCursor{}, fmt.Errorf("invalid media cursor")
	}
	return mediaCursor{
		offset:          offset,
		generation:      &generation,
		orderingBinding: parts[2],
		version:         2,
	}, nil
}

func parseLegacyMediaCursor(encoded string) (mediaCursor, error) {
	payload, err := base64.RawURLEncoding.DecodeString(encoded)
	if err != nil {
		return mediaCursor{}, fmt.Errorf("invalid media cursor")
	}
	parts := strings.Split(string(payload), ":")
	if len(parts) != 2 {
		return mediaCursor{}, fmt.Errorf("invalid media cursor")
	}
	generation, offset, err := parseMediaCursorPosition(parts[0], parts[1])
	if err != nil {
		return mediaCursor{}, err
	}
	return mediaCursor{offset: offset, generation: &generation, version: 1}, nil
}

func parseMediaCursorPosition(generationValue, offsetValue string) (int64, int, error) {
	generation, err := strconv.ParseInt(generationValue, 10, 64)
	if err != nil || generation < 0 {
		return 0, 0, fmt.Errorf("invalid media cursor")
	}
	offset64, err := strconv.ParseInt(offsetValue, 10, 32)
	if err != nil || offset64 < 0 {
		return 0, 0, fmt.Errorf("invalid media cursor")
	}
	return generation, int(offset64), nil

}

func validMediaCursorBinding(value string) bool {
	if len(value) != base64.RawURLEncoding.EncodedLen(16) {
		return false
	}
	decoded, err := base64.RawURLEncoding.DecodeString(value)
	return err == nil && len(decoded) == 16

}

func mediaCursorOrderingBinding(opts ListMediaOptions, sortMode MediaSort) string {
	query := strings.ToLower(strings.Join(strings.Fields(opts.Query), " "))
	version := mediaOrderingVersion
	if query != "" {
		version = "media-search-paradedb-v4"
	}
	parts := []string{
		version,
		string(sortMode),
		strings.TrimSpace(opts.Type),
		strings.TrimSpace(opts.CategoryID),
		query,
		strings.TrimSpace(opts.Health),
		strconv.FormatBool(opts.IncludeLocked),
		strconv.FormatBool(opts.IncludeStale),
	}
	// Appended only when present so cursors issued before prefixes existed stay valid.
	if prefix := strings.TrimSpace(opts.CategoryPrefix); prefix != "" {
		parts = append(parts, "category_prefix:"+prefix)
	}
	// A new guide or a later coverage window can change the filtered channels.
	if opts.Guide != nil {
		parts = append(parts, "guide:"+strconv.FormatInt(opts.Guide.Generation, 10), strconv.FormatInt(opts.Guide.EndsAfter, 10))
	}
	if genre := strings.TrimSpace(opts.Genre); genre != "" {
		parts = append(parts, "genre:"+genre)
	}
	payload := strings.Join(parts, "\x00")
	sum := sha256.Sum256([]byte(payload))
	return base64.RawURLEncoding.EncodeToString(sum[:16])
}

type StaleMediaCursorError struct {
	CursorGeneration int64
	ActiveGeneration int64
}

func (e *StaleMediaCursorError) Error() string {
	return "catalog changed; refresh the first page"
}
