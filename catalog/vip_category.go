package main

import (
	"context"
	"database/sql"
	"errors"
	"strings"
	"time"
)

const (
	// virtualVIPCategoryRemoteID is server-owned and deliberately outside the
	// numeric Xtream category namespace. Media keeps its provider category; this
	// value selects the additive VIP facet instead of replacing that identity.
	virtualVIPCategoryRemoteID = "openiptv:virtual:vip"
	vipPresentationTag         = "SERVICE:VIP"
)

// vipMediaSQLPredicate mirrors splitVIPProviderTitle for catalog filtering.
// Both SQLite behavior fixtures and production PostgreSQL support these
// scalar functions. The second condition rejects an all-decoration title.
const vipMediaSQLPredicate = `
	lower(ltrim(m.name)) LIKE 'vip:%'
	AND length(trim(substr(ltrim(m.name), 5))) > 0
`

func splitVIPProviderTitle(raw string) (string, bool) {
	title := strings.TrimSpace(raw)
	if len(title) < len("VIP:") || !strings.EqualFold(title[:len("VIP:")], "VIP:") {
		return title, false
	}
	remainder := strings.TrimSpace(title[len("VIP:"):])
	if remainder == "" {
		return title, false
	}
	return remainder, true
}

func isVIPProviderTitle(raw string) bool {
	_, classified := splitVIPProviderTitle(raw)
	return classified
}

func appendMediaCategoryFilter(
	clauses []string,
	args []any,
	categoryID string,
) ([]string, []any) {
	if categoryID == "" {
		return clauses, args
	}
	if categoryID == virtualVIPCategoryRemoteID {
		return append(clauses, "m.type='LIVE'", vipMediaSQLPredicate), args
	}
	return append(clauses, "m.category_remote_id=?"), append(args, categoryID)
}

func appendVirtualVIPCategory(
	ctx context.Context,
	queryer sqlQueryer,
	categories []Category,
	generation int64,
	typ string,
	includeLocked bool,
) ([]Category, error) {
	if typ != "" && typ != ContentLive {
		return categories, nil
	}
	for _, category := range categories {
		if category.ProviderID == defaultProviderID && category.Type == ContentLive &&
			category.RemoteID == virtualVIPCategoryRemoteID {
			return categories, nil
		}
	}

	clauses := []string{
		"m.provider_id=?",
		"m.type='LIVE'",
		"m.generation=?",
		vipMediaSQLPredicate,
	}
	args := []any{defaultProviderID, generation}
	if !includeLocked {
		clauses = append(clauses, "m.locked=0")
	}
	var updatedAt int64
	err := queryer.QueryRowContext(ctx, `
		SELECT m.updated_at
		FROM media m
		WHERE `+strings.Join(clauses, " AND ")+`
		ORDER BY m.updated_at DESC
		LIMIT 1
	`, args...).Scan(&updatedAt)
	if errors.Is(err, sql.ErrNoRows) {
		return categories, nil
	}
	if err != nil {
		return nil, err
	}

	category := Category{
		ProviderID: defaultProviderID,
		RemoteID:   virtualVIPCategoryRemoteID,
		Name:       "VIP",
		Type:       ContentLive,
		SortOrder:  -1,
		Synthetic:  true,
		Active:     true,
		UpdatedAt:  time.UnixMilli(updatedAt).UTC(),
	}
	populateCategoryNameParts(&category)
	return append([]Category{category}, categories...), nil
}
