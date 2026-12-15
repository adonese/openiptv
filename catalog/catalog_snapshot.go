package main

import (
	"context"
	"database/sql"
	"errors"
	"strings"
	"time"
)

// CatalogSnapshot is the browse bootstrap returned from one database read
// snapshot. Its media cursor is bound to CatalogGeneration and to every media
// ordering/filter option.
type CatalogSnapshot struct {
	CatalogGeneration int64
	Categories        []Category
	Media             []Media
	NextCursor        string
}

type CatalogSnapshotOptions struct {
	CategoryType          string
	CategoryIncludeLocked bool
	Media                 ListMediaOptions
}

type CatalogSnapshotResponse struct {
	CatalogGeneration int64               `json:"catalog_generation"`
	Categories        []Category          `json:"categories"`
	Media             ListResponse[Media] `json:"media"`
}

func (s *Store) ReadCatalogSnapshot(
	ctx context.Context,
	options CatalogSnapshotOptions,
) (CatalogSnapshot, error) {
	if options.Media.Offset != 0 || options.Media.CursorGeneration != nil ||
		options.Media.CursorVersion != 0 || options.Media.CursorOrdering != "" {
		return CatalogSnapshot{}, errors.New("catalog bootstrap supports only the first media page")
	}
	if err := s.ensureContentIdentities(ctx); err != nil {
		return CatalogSnapshot{}, err
	}
	ctx = withExactWorkReads(ctx)
	readTx, err := s.db.BeginTx(ctx, &sql.TxOptions{
		Isolation: sql.LevelRepeatableRead,
		ReadOnly:  true,
	})
	if err != nil {
		return CatalogSnapshot{}, err
	}
	defer readTx.Rollback()
	if err := s.prepareMediaSearch(ctx, readTx, options.Media.Query); err != nil {
		return CatalogSnapshot{}, err
	}

	var generation int64
	if err := readTx.QueryRowContext(ctx, `
		SELECT generation FROM providers WHERE id=?
	`, defaultProviderID).Scan(&generation); err != nil {
		return CatalogSnapshot{}, err
	}
	categories, err := listCategoriesAtGeneration(
		ctx, readTx, generation, options.CategoryType,
		options.CategoryIncludeLocked, options.Media.IncludeStale,
	)
	if err != nil {
		return CatalogSnapshot{}, err
	}
	media, nextCursor, err := s.listMediaAtGeneration(ctx, readTx, generation, options.Media)
	if err != nil {
		return CatalogSnapshot{}, err
	}
	if err := attachBrowseExactWork(ctx, readTx, media); err != nil {
		return CatalogSnapshot{}, err
	}
	if err := readTx.Commit(); err != nil {
		return CatalogSnapshot{}, err
	}
	return CatalogSnapshot{
		CatalogGeneration: generation, Categories: categories,
		Media: media, NextCursor: nextCursor,
	}, nil
}

func listCategoriesAtGeneration(
	ctx context.Context,
	queryer sqlQueryer,
	generation int64,
	typ string,
	includeLocked bool,
	includeStale bool,
) ([]Category, error) {
	args := []any{defaultProviderID}
	clauses := []string{"c.provider_id=?"}
	if typ != "" {
		clauses = append(clauses, "c.type=?")
		args = append(args, typ)
	}
	if !includeLocked {
		clauses = append(clauses, "c.locked=0")
	}
	if !includeStale {
		clauses = append(clauses, "c.generation=?")
		args = append(args, generation)
	}
	rows, err := queryer.QueryContext(ctx, `
		SELECT c.id, c.provider_id, c.remote_id, c.name, c.type, c.sort_order,
			c.group_id, c.group_name, c.group_sort_order,
			c.hidden, c.locked, CASE WHEN c.generation>=p.generation THEN 1 ELSE 0 END AS active,
			c.updated_at
		FROM categories c
		JOIN providers p ON p.id=c.provider_id
		WHERE `+strings.Join(clauses, " AND ")+`
		ORDER BY c.type, CASE WHEN c.generation>=p.generation THEN 0 ELSE 1 END,
			COALESCE(c.group_sort_order, 2147483647), c.group_id, c.sort_order, lower(c.name)
	`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	categories := make([]Category, 0)
	for rows.Next() {
		var category Category
		var hidden, locked, active int
		var groupSortOrder sql.NullInt64
		var updatedAt int64
		if err := rows.Scan(
			&category.ID, &category.ProviderID, &category.RemoteID, &category.Name,
			&category.Type, &category.SortOrder, &category.GroupID, &category.GroupName,
			&groupSortOrder, &hidden, &locked, &active, &updatedAt,
		); err != nil {
			return nil, err
		}
		category.Hidden = intBool(hidden)
		category.Locked = intBool(locked)
		category.Active = intBool(active)
		if groupSortOrder.Valid {
			value := int(groupSortOrder.Int64)
			category.GroupSortOrder = &value
		}
		category.UpdatedAt = time.UnixMilli(updatedAt).UTC()
		populateCategoryNameParts(&category)
		categories = append(categories, category)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if err := rows.Close(); err != nil {
		return nil, err
	}
	distinguishCategoryNames(categories)
	return appendVirtualVIPCategory(ctx, queryer, categories, generation, typ, includeLocked)
}

func (s *Store) listMediaAtGeneration(
	ctx context.Context,
	queryer sqlQueryer,
	generation int64,
	options ListMediaOptions,
) ([]Media, string, error) {
	sortMode, err := parseMediaSort(string(options.Sort))
	if err != nil {
		return nil, "", err
	}
	orderBy, err := mediaSortOrder(sortMode)
	if err != nil {
		return nil, "", err
	}
	if options.Limit <= 0 {
		options.Limit = 100
	}
	if options.Limit > 500 {
		options.Limit = 500
	}
	sampled := options.PerCategory > 0
	if sampled {
		if options.Query != "" || options.CategoryID != "" {
			return nil, "", errPerCategoryWithQuery
		}
		if options.PerCategory > maxMediaPerCategory {
			options.PerCategory = maxMediaPerCategory
		}
		options.Limit = maxCategorySampleItems
	}

	orderingBinding := mediaCursorOrderingBinding(options, sortMode)
	args := []any{defaultProviderID}
	clauses := []string{"m.provider_id=?"}
	if options.Type != "" {
		clauses = append(clauses, "m.type=?")
		args = append(args, options.Type)
	}
	clauses, args = appendMediaCategoryFilter(clauses, args, options.CategoryID)
	clauses, args, err = appendMediaCategoryPrefixFilter(ctx, queryer, generation, options, clauses, args)
	if err != nil {
		return nil, "", err
	}
	if options.Query != "" {
		return s.listMediaSearchPage(ctx, queryer, generation, options, sortMode, orderBy, clauses, args)
	}
	if options.Health != "" {
		clauses = append(clauses, "COALESCE(sc.status, 'unknown')=?")
		args = append(args, options.Health)
	}
	clauses, args = appendMediaGuideFilter(clauses, args, options.Guide)
	if !options.IncludeLocked {
		clauses = append(clauses, "m.locked=0")
	}
	if !options.IncludeStale {
		clauses = append(clauses, "m.generation=?")
		args = append(args, generation)
	}
	orderParts := make([]string, 0, 3)
	if options.IncludeStale {
		orderParts = append(orderParts, "CASE WHEN m.generation=p.generation THEN 0 ELSE 1 END")
	}
	orderParts = append(orderParts, orderBy)
	query := `
		SELECT ` + mediaSelectColumns + `
		FROM media m
		JOIN providers p ON p.id=m.provider_id
		LEFT JOIN stream_checks sc ON sc.media_id=m.id
		LEFT JOIN episode_cache ec ON m.type='SERIES' AND ec.series_id=m.id AND ec.source_hash=m.source_hash
		WHERE ` + strings.Join(clauses, " AND ") + `
		ORDER BY ` + strings.Join(orderParts, ", ") + `
		LIMIT ?
	`
	if sampled {
		// Rank within each category by the requested order, then return the
		// leading items of every category in that same overall order.
		query = `
		WITH ranked AS (
			SELECT m.id AS ranked_id,
				row_number() OVER (PARTITION BY m.category_remote_id ORDER BY ` + orderBy + `) AS category_rank
			FROM media m
			JOIN providers p ON p.id=m.provider_id
			LEFT JOIN stream_checks sc ON sc.media_id=m.id
			WHERE ` + strings.Join(clauses, " AND ") + `
		)
		SELECT ` + mediaSelectColumns + `
		FROM ranked r
		JOIN media m ON m.id=r.ranked_id
		JOIN providers p ON p.id=m.provider_id
		LEFT JOIN stream_checks sc ON sc.media_id=m.id
		LEFT JOIN episode_cache ec ON m.type='SERIES' AND ec.series_id=m.id AND ec.source_hash=m.source_hash
		WHERE r.category_rank <= ?
		ORDER BY ` + strings.Join(orderParts, ", ") + `
		LIMIT ?
	`
		args = append(args, options.PerCategory)
	}
	args = append(args, options.Limit+1)
	rows, err := queryer.QueryContext(ctx, query, args...)
	if err != nil {
		return nil, "", err
	}
	defer rows.Close()
	media := make([]Media, 0, options.Limit+1)
	for rows.Next() {
		item, err := scanMedia(rows)
		if err != nil {
			return nil, "", err
		}
		media = append(media, item)
	}
	if err := rows.Err(); err != nil {
		return nil, "", err
	}
	nextCursor := ""
	if len(media) > options.Limit {
		media = media[:options.Limit]
		if !sampled {
			nextCursor = encodeMediaCursor(generation, options.Limit, orderingBinding)
		}
	}
	return media, nextCursor, nil
}
