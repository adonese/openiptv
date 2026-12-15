package main

import (
	"context"
	"database/sql"
	"fmt"
)

// InstallRecommendationSnapshotSchema is retained only for legacy SQLite
// migration fixtures. Production schema installation is exclusively handled
// by the embedded golang-migrate PostgreSQL migrations.
func InstallRecommendationSnapshotSchema(ctx context.Context, db *sql.DB) error {
	if db == nil {
		return fmt.Errorf("install recommendation snapshot schema: nil database")
	}
	return withSQLTransaction(ctx, db, func(tx *sql.Tx) error {
		_, err := tx.ExecContext(ctx, recommendationSnapshotSchemaSQL)
		return err
	})
}
