package main

import (
	"context"
	"errors"
	"strings"

	"github.com/jackc/pgx/v5/pgconn"
)

type sqlStateError interface {
	SQLState() string
}

type sqliteCodeError interface {
	Code() int
}

// isTransientStorageError identifies PostgreSQL failures for which repeating
// the complete operation is safe and useful. Constraint and data errors are
// intentionally excluded: those are deterministic application failures.
func isTransientStorageError(err error) bool {
	return storageFailureKind(err) != ""
}

func storageFailureKind(err error) string {
	if err == nil || errors.Is(err, context.Canceled) || errors.Is(err, context.DeadlineExceeded) {
		return ""
	}
	var stateError sqlStateError
	if errors.As(err, &stateError) {
		switch state := stateError.SQLState(); state {
		case "40001":
			return "postgres_serialization_failure"
		case "40P01":
			return "postgres_deadlock"
		case "55P03":
			return "postgres_lock_timeout"
		case "57014":
			return "postgres_statement_timeout"
		case "53300":
			return "postgres_too_many_connections"
		case "57P01", "57P02", "57P03", "57P05":
			return "postgres_unavailable"
		default:
			if strings.HasPrefix(state, "08") {
				return "postgres_connection_failure"
			}
		}
	}
	if pgconn.SafeToRetry(err) {
		return "postgres_connection_failure"
	}
	// The production store is PostgreSQL, while local migrations and the full
	// behavioral suite also exercise modernc SQLite. Extended SQLITE_BUSY and
	// SQLITE_LOCKED codes retain their primary code in the low byte. Retrying
	// the complete lease-fenced operation is safe and prevents transient local
	// writer contention from stopping the workflow runner.
	var sqliteErr sqliteCodeError
	if errors.As(err, &sqliteErr) {
		switch sqliteErr.Code() & 0xff {
		case 5:
			return "sqlite_busy"
		case 6:
			return "sqlite_locked"
		}
	}
	return ""
}
