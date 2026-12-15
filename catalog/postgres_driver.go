package main

import (
	"context"
	"database/sql"
	"database/sql/driver"
	"fmt"
	"strings"
	"sync"

	"github.com/jackc/pgx/v5/stdlib"
)

const postgresDriverName = "openiptv-postgres"

var registerPostgresDriverOnce sync.Once

// registerPostgresDriver installs a narrow database/sql adapter around pgx.
// The application uses question marks as neutral bind markers throughout its
// query corpus; PostgreSQL requires numbered markers. Rebinding happens below
// the transaction boundary so DB, Tx, and prepared-statement calls all have
// identical behavior.
func registerPostgresDriver() {
	registerPostgresDriverOnce.Do(func() {
		sql.Register(postgresDriverName, postgresRebindingDriver{wrapped: stdlib.GetDefaultDriver()})
	})
}

type postgresRebindingDriver struct {
	wrapped driver.Driver
}

func (d postgresRebindingDriver) Open(name string) (driver.Conn, error) {
	connection, err := d.wrapped.Open(name)
	if err != nil {
		return nil, err
	}
	return &postgresRebindingConn{Conn: connection}, nil
}

type postgresRebindingConn struct {
	driver.Conn
}

func (c *postgresRebindingConn) Prepare(query string) (driver.Stmt, error) {
	return c.Conn.Prepare(postgresBind(query))
}

func (c *postgresRebindingConn) PrepareContext(ctx context.Context, query string) (driver.Stmt, error) {
	connection, ok := c.Conn.(driver.ConnPrepareContext)
	if !ok {
		return nil, driver.ErrSkip
	}
	return connection.PrepareContext(ctx, postgresBind(query))
}

func (c *postgresRebindingConn) BeginTx(ctx context.Context, options driver.TxOptions) (driver.Tx, error) {
	connection, ok := c.Conn.(driver.ConnBeginTx)
	if !ok {
		return nil, driver.ErrSkip
	}
	return connection.BeginTx(ctx, options)
}

func (c *postgresRebindingConn) ExecContext(
	ctx context.Context,
	query string,
	arguments []driver.NamedValue,
) (driver.Result, error) {
	connection, ok := c.Conn.(driver.ExecerContext)
	if !ok {
		return nil, driver.ErrSkip
	}
	return connection.ExecContext(ctx, postgresBind(query), arguments)
}

func (c *postgresRebindingConn) QueryContext(
	ctx context.Context,
	query string,
	arguments []driver.NamedValue,
) (driver.Rows, error) {
	connection, ok := c.Conn.(driver.QueryerContext)
	if !ok {
		return nil, driver.ErrSkip
	}
	return connection.QueryContext(ctx, postgresBind(query), arguments)
}

func (c *postgresRebindingConn) Ping(ctx context.Context) error {
	connection, ok := c.Conn.(driver.Pinger)
	if !ok {
		return driver.ErrSkip
	}
	return connection.Ping(ctx)
}

func (c *postgresRebindingConn) ResetSession(ctx context.Context) error {
	connection, ok := c.Conn.(driver.SessionResetter)
	if !ok {
		return nil
	}
	return connection.ResetSession(ctx)
}

func (c *postgresRebindingConn) IsValid() bool {
	connection, ok := c.Conn.(driver.Validator)
	if !ok {
		return true
	}
	return connection.IsValid()
}

func (c *postgresRebindingConn) CheckNamedValue(value *driver.NamedValue) error {
	connection, ok := c.Conn.(driver.NamedValueChecker)
	if !ok {
		return driver.ErrSkip
	}
	return connection.CheckNamedValue(value)
}

// postgresBind replaces neutral question-mark parameters outside SQL strings,
// quoted identifiers, comments, and dollar-quoted bodies. Keeping the lexer
// here deliberately avoids lossy textual rewrites of PostgreSQL functions and
// JSON literals in migrations.
func postgresBind(query string) string {
	if !strings.Contains(query, "?") {
		return query
	}
	var result strings.Builder
	result.Grow(len(query) + 16)
	parameter := 1
	for index := 0; index < len(query); {
		switch query[index] {
		case '\'':
			next := copyPostgresQuoted(&result, query, index, '\'')
			index = next
		case '"':
			next := copyPostgresQuoted(&result, query, index, '"')
			index = next
		case '-':
			if index+1 < len(query) && query[index+1] == '-' {
				end := strings.IndexByte(query[index+2:], '\n')
				if end < 0 {
					result.WriteString(query[index:])
					index = len(query)
					continue
				}
				end += index + 3
				result.WriteString(query[index:end])
				index = end
				continue
			}
			result.WriteByte(query[index])
			index++
		case '/':
			if index+1 < len(query) && query[index+1] == '*' {
				end := strings.Index(query[index+2:], "*/")
				if end < 0 {
					result.WriteString(query[index:])
					index = len(query)
					continue
				}
				end += index + 4
				result.WriteString(query[index:end])
				index = end
				continue
			}
			result.WriteByte(query[index])
			index++
		case '$':
			delimiter, ok := postgresDollarQuoteDelimiter(query[index:])
			if !ok {
				result.WriteByte(query[index])
				index++
				continue
			}
			end := strings.Index(query[index+len(delimiter):], delimiter)
			if end < 0 {
				result.WriteString(query[index:])
				index = len(query)
				continue
			}
			end += index + 2*len(delimiter)
			result.WriteString(query[index:end])
			index = end
		case '?':
			result.WriteString(fmt.Sprintf("$%d", parameter))
			parameter++
			index++
		default:
			result.WriteByte(query[index])
			index++
		}
	}
	return result.String()
}

func copyPostgresQuoted(result *strings.Builder, query string, start int, quote byte) int {
	result.WriteByte(quote)
	for index := start + 1; index < len(query); index++ {
		result.WriteByte(query[index])
		if query[index] != quote {
			continue
		}
		if index+1 < len(query) && query[index+1] == quote {
			result.WriteByte(query[index+1])
			index++
			continue
		}
		return index + 1
	}
	return len(query)
}

func postgresDollarQuoteDelimiter(value string) (string, bool) {
	if len(value) < 2 || value[0] != '$' {
		return "", false
	}
	for index := 1; index < len(value); index++ {
		switch character := value[index]; {
		case character == '$':
			return value[:index+1], true
		case character == '_' || character >= 'a' && character <= 'z' ||
			character >= 'A' && character <= 'Z' || index > 1 && character >= '0' && character <= '9':
			continue
		default:
			return "", false
		}
	}
	return "", false
}
