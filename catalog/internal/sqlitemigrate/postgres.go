package sqlitemigrate

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"hash"
	"math"
	"net/url"
	"strconv"
	"strings"

	"github.com/jackc/pgx/v5"
	_ "github.com/jackc/pgx/v5/stdlib"

	"openiptv/server/iptv-catalog/migrations"
)

type postgresColumn struct {
	Name      string
	DataType  string
	Nullable  bool
	Default   *string
	Identity  bool
	Generated bool
}

type tableMapping struct {
	Name            string
	Columns         []postgresColumn
	PrimaryKey      []string
	IdentityColumns []string
	SourceExists    bool
	StageName       string
}

func preparePostgres(ctx context.Context, spec DatabaseSpec) (*pgx.Conn, string, error) {
	if err := validatePostgresTargetURL(spec.PostgresURL); err != nil {
		return nil, "", err
	}
	migrationDB, err := sql.Open("pgx", spec.PostgresURL)
	if err != nil {
		return nil, "", err
	}
	var databaseName string
	if err := migrationDB.QueryRowContext(ctx, `SELECT current_database()`).Scan(&databaseName); err != nil {
		_ = migrationDB.Close()
		return nil, "", err
	}
	if databaseName != spec.ExpectedDatabase {
		_ = migrationDB.Close()
		return nil, "", fmt.Errorf(
			"refusing target database %q: configuration explicitly requires %q",
			databaseName, spec.ExpectedDatabase,
		)
	}
	if err := migrations.Apply(ctx, migrationDB, spec.MigrationSet); err != nil {
		_ = migrationDB.Close()
		return nil, "", err
	}
	if err := migrationDB.Close(); err != nil {
		return nil, "", err
	}
	connection, err := pgx.Connect(ctx, spec.PostgresURL)
	if err != nil {
		return nil, "", err
	}
	if err := connection.QueryRow(ctx, `SELECT current_database()`).Scan(&databaseName); err != nil {
		_ = connection.Close(ctx)
		return nil, "", err
	}
	if databaseName != spec.ExpectedDatabase {
		_ = connection.Close(ctx)
		return nil, "", fmt.Errorf(
			"refusing target database %q: configuration explicitly requires %q",
			databaseName, spec.ExpectedDatabase,
		)
	}
	return connection, databaseName, nil
}

func validatePostgresTargetURL(raw string) error {
	parsed, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || (parsed.Scheme != "postgres" && parsed.Scheme != "postgresql") {
		return errors.New("target must be a postgres:// or postgresql:// URL")
	}
	if parsed.User != nil {
		if _, hasPassword := parsed.User.Password(); hasPassword {
			return errors.New("target URL must not contain a password")
		}
	}
	for key := range parsed.Query() {
		if strings.EqualFold(key, "password") || strings.EqualFold(key, "pass") {
			return errors.New("target URL must not contain a password query parameter")
		}
	}
	return nil
}

func postgresTableMapping(
	ctx context.Context,
	queryer interface {
		Query(context.Context, string, ...any) (pgx.Rows, error)
	},
	sqliteTx *sql.Tx,
	table string,
	stageIndex int,
) (tableMapping, error) {
	rows, err := queryer.Query(ctx, `
		SELECT column_name, data_type, is_nullable='YES', column_default,
			is_identity='YES', is_generated='ALWAYS'
		FROM information_schema.columns
		WHERE table_schema='public' AND table_name=$1
		ORDER BY ordinal_position
	`, table)
	if err != nil {
		return tableMapping{}, err
	}
	var destinationColumns []postgresColumn
	for rows.Next() {
		var column postgresColumn
		if err := rows.Scan(
			&column.Name, &column.DataType, &column.Nullable, &column.Default,
			&column.Identity, &column.Generated,
		); err != nil {
			rows.Close()
			return tableMapping{}, err
		}
		destinationColumns = append(destinationColumns, column)
	}
	if err := rows.Err(); err != nil {
		rows.Close()
		return tableMapping{}, err
	}
	rows.Close()
	if len(destinationColumns) == 0 {
		return tableMapping{}, fmt.Errorf("PostgreSQL migration did not create table %q", table)
	}

	primaryRows, err := queryer.Query(ctx, `
		SELECT attribute.attname
		FROM pg_index AS idx
		JOIN pg_class AS relation ON relation.oid=idx.indrelid
		JOIN pg_namespace AS namespace ON namespace.oid=relation.relnamespace
		JOIN pg_attribute AS attribute
			ON attribute.attrelid=relation.oid AND attribute.attnum=ANY(idx.indkey)
		WHERE namespace.nspname='public' AND relation.relname=$1 AND idx.indisprimary
		ORDER BY array_position(idx.indkey::smallint[], attribute.attnum::smallint)
	`, table)
	if err != nil {
		return tableMapping{}, err
	}
	var primaryKey []string
	for primaryRows.Next() {
		var column string
		if err := primaryRows.Scan(&column); err != nil {
			primaryRows.Close()
			return tableMapping{}, err
		}
		primaryKey = append(primaryKey, column)
	}
	if err := primaryRows.Err(); err != nil {
		primaryRows.Close()
		return tableMapping{}, err
	}
	primaryRows.Close()
	if len(primaryKey) == 0 {
		return tableMapping{}, fmt.Errorf("PostgreSQL table %q has no primary key", table)
	}

	sourceExists, err := sqliteTableExists(ctx, sqliteTx, table)
	if err != nil {
		return tableMapping{}, err
	}
	sourceColumns := []string(nil)
	if sourceExists {
		sourceColumns, err = sqliteTableColumns(ctx, sqliteTx, table)
		if err != nil {
			return tableMapping{}, err
		}
	}
	sourceSet := make(map[string]bool, len(sourceColumns))
	for _, column := range sourceColumns {
		sourceSet[column] = true
	}
	destinationSet := make(map[string]postgresColumn, len(destinationColumns))
	for _, column := range destinationColumns {
		destinationSet[column.Name] = column
	}
	for _, column := range sourceColumns {
		if _, found := destinationSet[column]; !found {
			return tableMapping{}, fmt.Errorf("SQLite table %q column %q has no PostgreSQL destination", table, column)
		}
	}
	columns := make([]postgresColumn, 0, len(sourceColumns))
	var identities []string
	for _, column := range destinationColumns {
		if column.Identity {
			identities = append(identities, column.Name)
		}
		if column.Generated || sourceExists && !sourceSet[column.Name] {
			if sourceExists && !column.Generated && !column.Nullable && column.Default == nil && !column.Identity {
				return tableMapping{}, fmt.Errorf(
					"PostgreSQL table %q required column %q is absent from SQLite", table, column.Name,
				)
			}
			continue
		}
		columns = append(columns, column)
	}
	for _, primaryColumn := range primaryKey {
		if !sourceSet[primaryColumn] && sourceExists {
			return tableMapping{}, fmt.Errorf("SQLite table %q lacks PostgreSQL primary key column %q", table, primaryColumn)
		}
	}
	return tableMapping{
		Name: table, Columns: columns, PrimaryKey: primaryKey, IdentityColumns: identities,
		SourceExists: sourceExists, StageName: fmt.Sprintf("openiptv_migrate_%03d", stageIndex),
	}, nil
}

func postgresIdentifier(parts ...string) string {
	return pgx.Identifier(parts).Sanitize()
}

func postgresColumnList(columns []postgresColumn) string {
	names := make([]string, len(columns))
	for index, column := range columns {
		names[index] = postgresIdentifier(column.Name)
	}
	return strings.Join(names, ", ")
}

func postgresNames(columns []postgresColumn) []string {
	names := make([]string, len(columns))
	for index, column := range columns {
		names[index] = column.Name
	}
	return names
}

func canonicalValue(value any, dataType string) ([]byte, error) {
	if value == nil {
		return nil, nil
	}
	switch dataType {
	case "bigint", "integer", "smallint":
		integer, err := integerValue(value)
		if err != nil {
			return nil, err
		}
		return []byte(strconv.FormatInt(integer, 10)), nil
	case "double precision", "real", "numeric", "decimal":
		floating, err := floatValue(value)
		if err != nil {
			return nil, err
		}
		return []byte(strconv.FormatFloat(floating, 'g', -1, 64)), nil
	case "boolean":
		boolean, err := boolValue(value)
		if err != nil {
			return nil, err
		}
		return []byte(strconv.FormatBool(boolean)), nil
	default:
		switch typed := value.(type) {
		case string:
			return []byte(typed), nil
		case []byte:
			return typed, nil
		default:
			return []byte(fmt.Sprint(value)), nil
		}
	}
}

func normalizedValue(value any, dataType string) (any, error) {
	if value == nil {
		return nil, nil
	}
	switch dataType {
	case "bigint", "integer", "smallint":
		return integerValue(value)
	case "double precision", "real", "numeric", "decimal":
		return floatValue(value)
	case "boolean":
		return boolValue(value)
	default:
		if bytes, ok := value.([]byte); ok {
			return string(bytes), nil
		}
		return value, nil
	}
}

func integerValue(value any) (int64, error) {
	switch typed := value.(type) {
	case int64:
		return typed, nil
	case int32:
		return int64(typed), nil
	case int:
		return int64(typed), nil
	case float64:
		if math.Trunc(typed) != typed || typed > math.MaxInt64 || typed < math.MinInt64 {
			return 0, fmt.Errorf("non-integral value %v", typed)
		}
		return int64(typed), nil
	case string:
		return strconv.ParseInt(typed, 10, 64)
	case []byte:
		return strconv.ParseInt(string(typed), 10, 64)
	default:
		return 0, fmt.Errorf("cannot convert %T to integer", value)
	}
}

func floatValue(value any) (float64, error) {
	switch typed := value.(type) {
	case float64:
		return typed, nil
	case float32:
		return float64(typed), nil
	case int64:
		return float64(typed), nil
	case string:
		return strconv.ParseFloat(typed, 64)
	case []byte:
		return strconv.ParseFloat(string(typed), 64)
	default:
		return 0, fmt.Errorf("cannot convert %T to float", value)
	}
}

func boolValue(value any) (bool, error) {
	switch typed := value.(type) {
	case bool:
		return typed, nil
	case int64:
		if typed == 0 || typed == 1 {
			return typed == 1, nil
		}
	case string:
		return strconv.ParseBool(typed)
	}
	return false, fmt.Errorf("cannot convert %T to boolean", value)
}

func writeDigestRow(destination hash.Hash, columns []postgresColumn, values []any) error {
	if len(columns) != len(values) {
		return errors.New("digest column/value length mismatch")
	}
	var length [8]byte
	for index, value := range values {
		if value == nil {
			destination.Write([]byte{0})
			continue
		}
		destination.Write([]byte{1})
		canonical, err := canonicalValue(value, columns[index].DataType)
		if err != nil {
			return fmt.Errorf("column %s: %w", columns[index].Name, err)
		}
		binary.BigEndian.PutUint64(length[:], uint64(len(canonical)))
		destination.Write(length[:])
		destination.Write(canonical)
	}
	return nil
}

func digestString(destination hash.Hash) string {
	return hex.EncodeToString(destination.Sum(nil))
}

func newDigest() hash.Hash {
	return sha256.New()
}
