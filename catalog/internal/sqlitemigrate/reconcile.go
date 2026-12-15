package sqlitemigrate

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"hash"
	"strings"
	"time"

	"github.com/jackc/pgx/v5"
)

type ProgressFunc func(string)

// Reconcile atomically makes the PostgreSQL target equal to one immutable
// SQLite snapshot. Re-running it against a later snapshot is the final delta:
// unchanged rows are not rewritten, deleted rows are removed, and new/changed
// rows are applied in dependency order.
func Reconcile(ctx context.Context, spec DatabaseSpec, progress ProgressFunc) (DatabaseReport, error) {
	report := DatabaseReport{
		Name: spec.Name, SQLiteSnapshot: spec.SQLiteSnapshot, StartedAt: time.Now().UTC(),
	}
	if spec.Name == "" || spec.ExpectedDatabase == "" || len(spec.Tables) == 0 {
		return report, errors.New("migration database specification is incomplete")
	}
	sqliteDB, size, sourceVersion, fileDigest, err := openSQLiteSnapshot(
		ctx, spec.SQLiteSnapshot, !spec.SnapshotValidated,
	)
	if err != nil {
		return report, fmt.Errorf("open %s SQLite snapshot: %w", spec.Name, err)
	}
	defer sqliteDB.Close()
	report.SQLiteBytes = size
	report.SQLiteSHA256 = fileDigest
	report.SQLiteMigrationVersion = sourceVersion

	postgres, databaseName, err := preparePostgres(ctx, spec)
	if err != nil {
		return report, fmt.Errorf("prepare %s PostgreSQL target: %w", spec.Name, err)
	}
	defer postgres.Close(context.Background())
	report.PostgresDatabase = databaseName
	lockName := "openiptv:sqlite-migration:" + databaseName
	if _, err := postgres.Exec(ctx, `SELECT pg_advisory_lock(hashtextextended($1, 0))`, lockName); err != nil {
		return report, fmt.Errorf("acquire PostgreSQL migration lock: %w", err)
	}
	defer func() {
		unlockCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_, _ = postgres.Exec(unlockCtx, `SELECT pg_advisory_unlock(hashtextextended($1, 0))`, lockName)
	}()

	sourceTx, err := sqliteDB.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return report, fmt.Errorf("begin SQLite snapshot transaction: %w", err)
	}
	defer sourceTx.Rollback()
	targetTx, err := postgres.BeginTx(ctx, pgx.TxOptions{})
	if err != nil {
		return report, fmt.Errorf("begin PostgreSQL reconciliation: %w", err)
	}
	defer targetTx.Rollback(context.Background())
	for _, statement := range []string{
		`SET LOCAL statement_timeout = 0`,
		`SET LOCAL lock_timeout = '30s'`,
		`SET LOCAL idle_in_transaction_session_timeout = 0`,
		`SET LOCAL work_mem = '128MB'`,
	} {
		if _, err := targetTx.Exec(ctx, statement); err != nil {
			return report, err
		}
	}
	for _, table := range spec.TriggerTables {
		if _, err := targetTx.Exec(ctx, `ALTER TABLE `+postgresIdentifier("public", table)+` DISABLE TRIGGER USER`); err != nil {
			return report, fmt.Errorf("disable %s triggers: %w", table, err)
		}
	}

	mappings := make([]tableMapping, 0, len(spec.Tables))
	for index, table := range spec.Tables {
		mapping, err := postgresTableMapping(ctx, targetTx, sourceTx, table, index+1)
		if err != nil {
			return report, fmt.Errorf("map table %s: %w", table, err)
		}
		mappings = append(mappings, mapping)
	}
	durations := make([]time.Duration, len(mappings))
	for index, mapping := range mappings {
		started := time.Now()
		if progress != nil {
			progress(fmt.Sprintf("%s: staging %s", spec.Name, mapping.Name))
		}
		tableReport, err := stageTable(ctx, sourceTx, targetTx, mapping)
		if err != nil {
			return report, fmt.Errorf("stage %s.%s: %w", spec.Name, mapping.Name, err)
		}
		durations[index] += time.Since(started)
		report.Tables = append(report.Tables, tableReport)
	}

	// The manifest is dependency ordered. Delete in reverse order so children
	// disappear before parents, then insert/update in forward order so every
	// referenced parent exists before its children are applied. This is what
	// makes a later delta reconciliation safe with PostgreSQL foreign keys.
	for index := len(mappings) - 1; index >= 0; index-- {
		started := time.Now()
		deleted, err := deleteMissingRows(ctx, targetTx, mappings[index])
		if err != nil {
			return report, fmt.Errorf("delete missing %s.%s: %w", spec.Name, mappings[index].Name, err)
		}
		durations[index] += time.Since(started)
		report.Tables[index].DeletedRows = deleted
	}
	for index, mapping := range mappings {
		started := time.Now()
		changed, err := upsertStagedRows(ctx, targetTx, mapping)
		if err != nil {
			return report, fmt.Errorf("apply %s.%s: %w", spec.Name, mapping.Name, err)
		}
		durations[index] += time.Since(started)
		report.Tables[index].InsertedOrUpdatedRows = changed
		report.Tables[index].Duration = durations[index].Round(time.Millisecond)
		if progress != nil {
			progress(fmt.Sprintf(
				"%s: reconciled %s source=%d changed=%d deleted=%d",
				spec.Name, mapping.Name, report.Tables[index].SourceRows,
				report.Tables[index].InsertedOrUpdatedRows, report.Tables[index].DeletedRows,
			))
		}
		if _, err := targetTx.Exec(ctx, `DROP TABLE `+postgresIdentifier(mapping.StageName)); err != nil {
			return report, fmt.Errorf("drop %s staging table: %w", mapping.Name, err)
		}
	}
	for _, mapping := range mappings {
		if err := resetIdentitySequences(ctx, targetTx, mapping); err != nil {
			return report, fmt.Errorf("reset %s identities: %w", mapping.Name, err)
		}
	}
	for _, table := range spec.TriggerTables {
		if _, err := targetTx.Exec(ctx, `ALTER TABLE `+postgresIdentifier("public", table)+` ENABLE TRIGGER USER`); err != nil {
			return report, fmt.Errorf("enable %s triggers: %w", table, err)
		}
	}
	for _, statement := range spec.AfterReconcileSQL {
		if _, err := targetTx.Exec(ctx, statement); err != nil {
			return report, fmt.Errorf("refresh %s derived state: %w", spec.Name, err)
		}
	}
	if err := sourceTx.Commit(); err != nil {
		return report, fmt.Errorf("finish SQLite snapshot transaction: %w", err)
	}
	if err := targetTx.Commit(ctx); err != nil {
		return report, fmt.Errorf("commit PostgreSQL reconciliation: %w", err)
	}

	for index, mapping := range mappings {
		if progress != nil {
			progress(fmt.Sprintf("%s: validating %s", spec.Name, mapping.Name))
		}
		rows, digest, err := postgresTableDigest(ctx, postgres, mapping)
		if err != nil {
			return report, fmt.Errorf("validate %s.%s: %w", spec.Name, mapping.Name, err)
		}
		report.Tables[index].TargetRows = rows
		report.Tables[index].TargetSHA256 = digest
		if rows != report.Tables[index].SourceRows || digest != report.Tables[index].SourceSHA256 {
			return report, fmt.Errorf(
				"validation mismatch for %s: source rows/hash %d/%s, target rows/hash %d/%s",
				mapping.Name, report.Tables[index].SourceRows, report.Tables[index].SourceSHA256,
				rows, digest,
			)
		}
		if _, err := postgres.Exec(ctx, `ANALYZE `+postgresIdentifier("public", mapping.Name)); err != nil {
			return report, fmt.Errorf("analyze %s: %w", mapping.Name, err)
		}
	}
	report.CompletedAt = time.Now().UTC()
	return report, nil
}

func stageTable(
	ctx context.Context,
	sourceTx *sql.Tx,
	targetTx pgx.Tx,
	mapping tableMapping,
) (TableReport, error) {
	report := TableReport{Name: mapping.Name}
	targetName := postgresIdentifier("public", mapping.Name)
	stageName := postgresIdentifier(mapping.StageName)
	columns := postgresColumnList(mapping.Columns)
	if _, err := targetTx.Exec(ctx, `CREATE TEMP TABLE `+stageName+` AS SELECT `+columns+` FROM `+targetName+` WITH NO DATA`); err != nil {
		return report, err
	}
	if mapping.SourceExists {
		rows, digest, err := copySQLiteTable(ctx, sourceTx, targetTx, mapping)
		if err != nil {
			return report, err
		}
		report.SourceRows = rows
		report.SourceSHA256 = digest
	} else {
		report.SourceSHA256 = digestString(newDigest())
	}
	return report, nil
}

func deleteMissingRows(ctx context.Context, targetTx pgx.Tx, mapping tableMapping) (int64, error) {
	targetName := postgresIdentifier("public", mapping.Name)
	stageName := postgresIdentifier(mapping.StageName)
	keyComparisons := make([]string, len(mapping.PrimaryKey))
	for index, key := range mapping.PrimaryKey {
		quoted := postgresIdentifier(key)
		keyComparisons[index] = `target.` + quoted + `=source.` + quoted
	}
	deleteTag, err := targetTx.Exec(ctx, `
		DELETE FROM `+targetName+` AS target
		WHERE NOT EXISTS (
			SELECT 1 FROM `+stageName+` AS source WHERE `+strings.Join(keyComparisons, " AND ")+`
		)
	`)
	if err != nil {
		return 0, err
	}
	return deleteTag.RowsAffected(), nil
}

func upsertStagedRows(ctx context.Context, targetTx pgx.Tx, mapping tableMapping) (int64, error) {
	targetName := postgresIdentifier("public", mapping.Name)
	stageName := postgresIdentifier(mapping.StageName)
	columns := postgresColumnList(mapping.Columns)
	primarySet := make(map[string]bool, len(mapping.PrimaryKey))
	for _, column := range mapping.PrimaryKey {
		primarySet[column] = true
	}
	var updateColumns []string
	for _, column := range mapping.Columns {
		if !primarySet[column.Name] {
			updateColumns = append(updateColumns, column.Name)
		}
	}
	conflictColumns := make([]string, len(mapping.PrimaryKey))
	for index, column := range mapping.PrimaryKey {
		conflictColumns[index] = postgresIdentifier(column)
	}
	conflictAction := `DO NOTHING`
	if len(updateColumns) > 0 {
		assignments := make([]string, len(updateColumns))
		targetValues := make([]string, len(updateColumns))
		excludedValues := make([]string, len(updateColumns))
		for index, column := range updateColumns {
			quoted := postgresIdentifier(column)
			assignments[index] = quoted + `=EXCLUDED.` + quoted
			targetValues[index] = `target.` + quoted
			excludedValues[index] = `EXCLUDED.` + quoted
		}
		conflictAction = `DO UPDATE SET ` + strings.Join(assignments, ", ") +
			` WHERE (` + strings.Join(targetValues, ", ") + `) IS DISTINCT FROM (` +
			strings.Join(excludedValues, ", ") + `)`
	}
	upsertTag, err := targetTx.Exec(ctx, `
		INSERT INTO `+targetName+` AS target (`+columns+`)
		SELECT `+columns+` FROM `+stageName+` WHERE true
		ON CONFLICT (`+strings.Join(conflictColumns, ", ")+`) `+conflictAction+`
	`)
	if err != nil {
		return 0, err
	}
	return upsertTag.RowsAffected(), nil
}

type sqliteCopySource struct {
	rows    *sql.Rows
	columns []postgresColumn
	values  []any
	scan    []any
	digest  hash.Hash
	count   int64
	err     error
}

func newSQLiteCopySource(rows *sql.Rows, columns []postgresColumn) *sqliteCopySource {
	values := make([]any, len(columns))
	scan := make([]any, len(columns))
	for index := range values {
		scan[index] = &values[index]
	}
	return &sqliteCopySource{rows: rows, columns: columns, values: values, scan: scan, digest: newDigest()}
}

func (source *sqliteCopySource) Next() bool {
	if source.err != nil || !source.rows.Next() {
		return false
	}
	if err := source.rows.Scan(source.scan...); err != nil {
		source.err = err
		return false
	}
	for index, column := range source.columns {
		source.values[index], source.err = normalizedValue(source.values[index], column.DataType)
		if source.err != nil {
			source.err = fmt.Errorf("column %s: %w", column.Name, source.err)
			return false
		}
	}
	if err := writeDigestRow(source.digest, source.columns, source.values); err != nil {
		source.err = err
		return false
	}
	source.count++
	return true
}

func (source *sqliteCopySource) Values() ([]any, error) { return source.values, source.err }

func (source *sqliteCopySource) Err() error {
	if source.err != nil {
		return source.err
	}
	return source.rows.Err()
}

func copySQLiteTable(
	ctx context.Context,
	sourceTx *sql.Tx,
	targetTx pgx.Tx,
	mapping tableMapping,
) (int64, string, error) {
	columnNames := make([]string, len(mapping.Columns))
	for index, column := range mapping.Columns {
		columnNames[index] = quoteSQLiteIdentifier(column.Name)
	}
	orderColumns := make([]string, len(mapping.PrimaryKey))
	for index, column := range mapping.PrimaryKey {
		orderColumns[index] = quoteSQLiteIdentifier(column)
	}
	rows, err := sourceTx.QueryContext(ctx,
		`SELECT `+strings.Join(columnNames, ", ")+` FROM `+quoteSQLiteIdentifier(mapping.Name)+
			` ORDER BY `+strings.Join(orderColumns, ", "),
	)
	if err != nil {
		return 0, "", err
	}
	defer rows.Close()
	source := newSQLiteCopySource(rows, mapping.Columns)
	copied, err := targetTx.CopyFrom(
		ctx, pgx.Identifier{mapping.StageName}, postgresNames(mapping.Columns), source,
	)
	if err != nil {
		return 0, "", err
	}
	if err := source.Err(); err != nil {
		return 0, "", err
	}
	if copied != source.count {
		return 0, "", fmt.Errorf("COPY reported %d rows after SQLite yielded %d", copied, source.count)
	}
	return source.count, fmt.Sprintf("%x", source.digest.Sum(nil)), nil
}

func resetIdentitySequences(ctx context.Context, tx pgx.Tx, mapping tableMapping) error {
	for _, column := range mapping.IdentityColumns {
		var sequence *string
		if err := tx.QueryRow(ctx, `SELECT pg_get_serial_sequence($1, $2)`,
			"public."+mapping.Name, column,
		).Scan(&sequence); err != nil {
			return err
		}
		if sequence == nil {
			continue
		}
		quotedColumn := postgresIdentifier(column)
		if _, err := tx.Exec(ctx, `
			SELECT setval($1::regclass, COALESCE(MAX(`+quotedColumn+`), 1), COUNT(*)>0)
			FROM `+postgresIdentifier("public", mapping.Name)+`
		`, *sequence); err != nil {
			return err
		}
	}
	return nil
}

func postgresTableDigest(ctx context.Context, connection *pgx.Conn, mapping tableMapping) (int64, string, error) {
	columns := postgresColumnList(mapping.Columns)
	order := make([]string, len(mapping.PrimaryKey))
	columnByName := make(map[string]postgresColumn, len(mapping.Columns))
	for _, column := range mapping.Columns {
		columnByName[column.Name] = column
	}
	for index, primary := range mapping.PrimaryKey {
		column := columnByName[primary]
		quoted := postgresIdentifier(primary)
		if column.DataType == "text" || column.DataType == "character varying" || column.DataType == "character" {
			order[index] = `convert_to(` + quoted + `, 'UTF8')`
		} else {
			order[index] = quoted
		}
	}
	rows, err := connection.Query(ctx, `
		SELECT `+columns+` FROM `+postgresIdentifier("public", mapping.Name)+
		` ORDER BY `+strings.Join(order, ", "))
	if err != nil {
		return 0, "", err
	}
	defer rows.Close()
	digest := newDigest()
	var count int64
	for rows.Next() {
		values, err := rows.Values()
		if err != nil {
			return 0, "", err
		}
		if err := writeDigestRow(digest, mapping.Columns, values); err != nil {
			return 0, "", err
		}
		count++
	}
	if err := rows.Err(); err != nil {
		return 0, "", err
	}
	return count, digestString(digest), nil
}
