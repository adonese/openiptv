package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"strconv"
	"strings"
)

const recommendationCursorPrefix = "rc1."

type recommendationCursor struct {
	SnapshotID string `json:"snapshot_id"`
	SectionID  string `json:"section_id"`
	Offset     int    `json:"offset"`
	Binding    string `json:"binding"`
}

type StaleRecommendationCursorError struct{}

func (*StaleRecommendationCursorError) Error() string {
	return "recommendation snapshot changed; refresh the first page"
}

func encodeRecommendationCursor(snapshotID, sectionID string, offset int, options feedOptions) string {
	payload, err := json.Marshal(recommendationCursor{
		SnapshotID: snapshotID,
		SectionID:  sectionID,
		Offset:     offset,
		Binding:    recommendationCursorBinding(options),
	})
	if err != nil {
		return ""
	}
	return recommendationCursorPrefix + base64.RawURLEncoding.EncodeToString(payload)
}

func parseRecommendationCursor(value string) (recommendationCursor, error) {
	value = strings.TrimSpace(value)
	if value == "" {
		return recommendationCursor{}, nil
	}
	if !strings.HasPrefix(value, recommendationCursorPrefix) || len(value) > 2048 {
		return recommendationCursor{}, errors.New("invalid recommendation cursor")
	}
	payload, err := base64.RawURLEncoding.DecodeString(strings.TrimPrefix(value, recommendationCursorPrefix))
	if err != nil || len(payload) > 1536 {
		return recommendationCursor{}, errors.New("invalid recommendation cursor")
	}
	var cursor recommendationCursor
	decoder := json.NewDecoder(strings.NewReader(string(payload)))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&cursor); err != nil {
		return recommendationCursor{}, errors.New("invalid recommendation cursor")
	}
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		return recommendationCursor{}, errors.New("invalid recommendation cursor")
	}
	if !safeSnapshotIdentifier(cursor.SnapshotID) || len(cursor.SnapshotID) > 128 ||
		!safeRecommendationSectionID(cursor.SectionID) || len(cursor.SectionID) > 256 ||
		cursor.Offset < 1 || cursor.Offset > maximumSnapshotItems || !validMediaCursorBinding(cursor.Binding) {
		return recommendationCursor{}, errors.New("invalid recommendation cursor")
	}
	return cursor, nil
}

func (cursor recommendationCursor) isZero() bool {
	return cursor.SnapshotID == "" && cursor.SectionID == "" && cursor.Offset == 0
}

func recommendationCursorBinding(options feedOptions) string {
	payload := strings.Join([]string{
		"recommendation-feed-v1",
		strings.ToUpper(strings.TrimSpace(options.ContentType)),
		strconv.FormatBool(options.IncludeLocked),
	}, "\x00")
	digest := sha256.Sum256([]byte(payload))
	return base64.RawURLEncoding.EncodeToString(digest[:16])
}

func safeRecommendationSectionID(value string) bool {
	if value == "" {
		return false
	}
	for _, char := range value {
		if (char >= 'a' && char <= 'z') || (char >= 'A' && char <= 'Z') ||
			(char >= '0' && char <= '9') || strings.ContainsRune("._:~-", char) {
			continue
		}
		return false
	}
	return true
}
