package main

import (
	"database/sql/driver"

	"modernc.org/sqlite"
)

// Legacy SQLite fixtures register the historical search function only in test
// binaries. The production server gets the equivalent function from its
// PostgreSQL golang-migrate schema and never loads a SQLite driver.
func init() {
	sqlite.MustRegisterDeterministicScalarFunction(
		mediaSearchRankFunction,
		9,
		func(_ *sqlite.FunctionContext, args []driver.Value) (driver.Value, error) {
			return mediaSearchRelevance(args), nil
		},
	)
}
