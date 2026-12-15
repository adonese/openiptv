package main

import (
	"context"
	"errors"
	"strings"
)

const (
	// maxCategoryPrefixLength bounds the provider taxonomy value a client may send.
	maxCategoryPrefixLength = 64
	// maxMediaPerCategory bounds a per-category browse sample.
	maxMediaPerCategory = 50
	// maxCategorySampleItems caps a whole per-category sample response. A sample
	// is an overview of every category in a collection, so it replaces the 500
	// item page limit; clients fill individual categories with category_id pages.
	maxCategorySampleItems = 2_000
)

var (
	errCategoryPrefixNeedsType = errors.New("category_prefix requires type")
	errCategoryPrefixAndID     = errors.New("use either category_id or category_prefix")
	errPerCategoryWithQuery    = errors.New("per_category cannot be combined with q or category_id")
)

// normalizeCategoryPrefix validates a category_prefix query value. The prefix is
// the provider's own taxonomy (the text before "|" in a category name, such as
// "AR" or "UK"); it is opaque and is not interpreted as a language or country.
func normalizeCategoryPrefix(raw string) (string, error) {
	prefix := strings.TrimSpace(raw)
	if len(prefix) > maxCategoryPrefixLength || strings.Contains(prefix, "|") {
		return "", errors.New("invalid category_prefix")
	}
	return prefix, nil
}

// appendMediaCategoryPrefixFilter restricts media to the categories whose
// provider prefix matches. Categories are resolved inside the caller's read
// transaction with the same generation and lock visibility as the media query.
// An unknown prefix matches no media.
func appendMediaCategoryPrefixFilter(
	ctx context.Context,
	queryer sqlQueryer,
	generation int64,
	opts ListMediaOptions,
	clauses []string,
	args []any,
) ([]string, []any, error) {
	if opts.CategoryPrefix == "" {
		return clauses, args, nil
	}
	if opts.Type == "" {
		return nil, nil, errCategoryPrefixNeedsType
	}
	categoryClauses := []string{"provider_id=?", "type=?"}
	categoryArgs := []any{defaultProviderID, opts.Type}
	if !opts.IncludeLocked {
		categoryClauses = append(categoryClauses, "locked=0")
	}
	if !opts.IncludeStale {
		categoryClauses = append(categoryClauses, "generation=?")
		categoryArgs = append(categoryArgs, generation)
	}
	rows, err := queryer.QueryContext(ctx, `
		SELECT remote_id, name FROM categories WHERE `+strings.Join(categoryClauses, " AND "),
		categoryArgs...)
	if err != nil {
		return nil, nil, err
	}
	defer rows.Close()
	var remoteIDs []string
	for rows.Next() {
		var remoteID, name string
		if err := rows.Scan(&remoteID, &name); err != nil {
			return nil, nil, err
		}
		if prefix, _ := splitCategoryName(name); prefix == opts.CategoryPrefix {
			remoteIDs = append(remoteIDs, remoteID)
		}
	}
	if err := rows.Err(); err != nil {
		return nil, nil, err
	}
	if len(remoteIDs) == 0 {
		return append(clauses, "1=0"), args, nil
	}
	placeholders := strings.TrimSuffix(strings.Repeat("?,", len(remoteIDs)), ",")
	clauses = append(clauses, "m.category_remote_id IN ("+placeholders+")")
	for _, remoteID := range remoteIDs {
		args = append(args, remoteID)
	}
	return clauses, args, nil
}
