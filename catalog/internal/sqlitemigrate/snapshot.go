package sqlitemigrate

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"time"

	"modernc.org/sqlite"
)

type SnapshotSet struct {
	Directory string `json:"directory"`
	Main      string `json:"main"`
	Archive   string `json:"archive"`
}

type sqliteBackuper interface {
	NewBackup(string) (*sqlite.Backup, error)
}

// CreateSnapshots deliberately backs up main before archive. Archive delivery
// can continue between the two snapshots: this order can leave a main outbox
// item pending after its archive row exists, which is safely idempotent. The
// reverse order could capture a delivered main item without its archive row.
func CreateSnapshots(
	ctx context.Context,
	mainSource string,
	archiveSource string,
	snapshotRoot string,
) (SnapshotSet, error) {
	for name, path := range map[string]string{
		"main source": mainSource, "archive source": archiveSource, "snapshot root": snapshotRoot,
	} {
		if !filepath.IsAbs(path) {
			return SnapshotSet{}, fmt.Errorf("%s path must be absolute", name)
		}
	}
	if err := os.MkdirAll(snapshotRoot, 0o700); err != nil {
		return SnapshotSet{}, fmt.Errorf("create snapshot root: %w", err)
	}
	stamp := time.Now().UTC().Format("20060102T150405.000000000Z")
	directory := filepath.Join(snapshotRoot, stamp)
	if err := os.Mkdir(directory, 0o700); err != nil {
		return SnapshotSet{}, fmt.Errorf("create unique snapshot directory: %w", err)
	}
	set := SnapshotSet{
		Directory: directory,
		Main:      filepath.Join(directory, "catalog.db"),
		Archive:   filepath.Join(directory, "catalog.archive.db"),
	}
	if err := backupSQLite(ctx, mainSource, set.Main); err != nil {
		return set, fmt.Errorf("snapshot main SQLite database: %w", err)
	}
	if err := backupSQLite(ctx, archiveSource, set.Archive); err != nil {
		return set, fmt.Errorf("snapshot archive SQLite database: %w", err)
	}
	return set, nil
}

func backupSQLite(ctx context.Context, sourcePath, destinationPath string) (finalErr error) {
	if sourcePath == destinationPath {
		return errors.New("source and destination must differ")
	}
	sourceInfo, err := os.Stat(sourcePath)
	if err != nil {
		return err
	}
	if !sourceInfo.Mode().IsRegular() {
		return errors.New("source is not a regular file")
	}
	if _, err := os.Lstat(destinationPath); err == nil {
		return errors.New("destination already exists")
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	partialPath := destinationPath + ".partial"
	if _, err := os.Lstat(partialPath); err == nil {
		return errors.New("partial destination already exists")
	} else if !errors.Is(err, os.ErrNotExist) {
		return err
	}
	defer func() {
		if finalErr != nil {
			_ = os.Remove(partialPath)
		}
	}()

	dsn := url.URL{Scheme: "file", Path: sourcePath}
	query := dsn.Query()
	query.Set("mode", "ro")
	query.Add("_pragma", "busy_timeout(30000)")
	query.Add("_pragma", "query_only(1)")
	dsn.RawQuery = query.Encode()
	db, err := sql.Open("sqlite", dsn.String())
	if err != nil {
		return err
	}
	defer db.Close()
	db.SetMaxOpenConns(1)
	connection, err := db.Conn(ctx)
	if err != nil {
		return err
	}
	defer connection.Close()
	if err := connection.Raw(func(driverConnection any) error {
		backuper, ok := driverConnection.(sqliteBackuper)
		if !ok {
			return errors.New("SQLite driver does not expose the online backup API")
		}
		backup, err := backuper.NewBackup(partialPath)
		if err != nil {
			return err
		}
		finished := false
		defer func() {
			if !finished {
				_ = backup.Finish()
			}
		}()
		for {
			more, stepErr := backup.Step(256)
			if stepErr != nil {
				if !isSQLiteBackupContention(stepErr) {
					return stepErr
				}
				timer := time.NewTimer(10 * time.Millisecond)
				select {
				case <-ctx.Done():
					timer.Stop()
					return ctx.Err()
				case <-timer.C:
				}
				continue
			}
			if !more {
				break
			}
			if err := ctx.Err(); err != nil {
				return err
			}
		}
		if err := backup.Finish(); err != nil {
			return err
		}
		finished = true
		return nil
	}); err != nil {
		return err
	}
	if err := os.Chmod(partialPath, 0o600); err != nil {
		return err
	}
	if _, _, err := inspectSQLiteSnapshot(ctx, partialPath); err != nil {
		return err
	}
	return os.Rename(partialPath, destinationPath)
}

func isSQLiteBackupContention(err error) bool {
	var sqliteErr *sqlite.Error
	if !errors.As(err, &sqliteErr) {
		return false
	}
	primary := sqliteErr.Code() & 0xff
	return primary == 5 || primary == 6
}
