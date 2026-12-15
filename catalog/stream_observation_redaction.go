package main

import (
	"context"
	"database/sql"
	"encoding/json"
	"log"
	"net/url"
	"strings"
)

func redactStreamObservation(o StreamObservation) StreamObservation {
	o.StreamURL = redactStreamObservationURL(o.StreamURL)
	o.RequestURL = redactStreamObservationURL(o.RequestURL)
	o.ResolvedURL = redactStreamObservationURL(o.ResolvedURL)
	return o
}

func redactStreamObservationURL(raw string) string {
	if raw == "" {
		return ""
	}
	u, err := url.Parse(raw)
	if err != nil || u.Hostname() == "" || (u.Scheme != "http" && u.Scheme != "https") {
		return ""
	}
	u.User, u.Fragment = nil, ""
	// Normalize encoded query keys and path markers before using the shared
	// redactor. Split the escaped path so encoded slashes inside a credential
	// cannot move the username/password boundary or consume the stream id.
	parts := strings.Split(u.EscapedPath(), "/")
	for i := 0; i < len(parts); i++ {
		part, err := url.PathUnescape(parts[i])
		if err != nil {
			return ""
		}
		switch strings.ToLower(part) {
		case "live", "movie", "series", "timeshift":
			parts[i] = strings.ToLower(part)
			// Also cover malformed/partial provider paths with just a username.
			for j := i + 1; j < len(parts) && j <= i+2; j++ {
				parts[j] = "redacted"
			}
			i += 2
		}
	}
	u.RawPath = strings.Join(parts, "/")
	u.Path, _ = url.PathUnescape(u.RawPath)
	query, err := url.ParseQuery(u.RawQuery)
	if err != nil {
		// Malformed query strings are not useful telemetry. Never retain their
		// unparsed credential values as a fallback.
		u.RawQuery = ""
	} else {
		u.RawQuery = query.Encode()
	}
	return redactURL(u.String())
}

// Migration 41 adds only this tiny cursor table. Existing payloads are updated
// in primary-key order in independent 500-row transactions by maintenance.
// Hashes stay unchanged so old retries and stream grouping remain compatible.
func (s *Store) redactLegacyStreamObservations(ctx context.Context) (int64, error) {
	var total, skipped int64
	defer func() {
		if skipped > 0 {
			log.Printf("event=stream_observation_redact_skipped rows=%d reason=undecodable_payload", skipped)
		}
	}()
	for range retentionMaxBatches {
		var scanned int
		var changed, undecodable int64
		err := withSQLTransaction(ctx, s.db, func(tx *sql.Tx) error {
			var subject, profile, event string
			var complete int
			if err := tx.QueryRowContext(ctx, `SELECT subject_id,profile_id,event_id,complete FROM stream_observation_redaction WHERE id=1`).Scan(&subject, &profile, &event, &complete); err != nil {
				return err
			}
			if complete != 0 {
				return nil
			}
			rows, err := tx.QueryContext(ctx, `SELECT subject_id,profile_id,event_id,payload FROM stream_observations
				WHERE (subject_id,profile_id,event_id)>(?,?,?) ORDER BY subject_id,profile_id,event_id LIMIT ?`, subject, profile, event, retentionBatchSize)
			if err != nil {
				return err
			}
			type row struct{ subject, profile, event, payload string }
			batch := make([]row, 0, retentionBatchSize)
			for rows.Next() {
				var item row
				if err := rows.Scan(&item.subject, &item.profile, &item.event, &item.payload); err != nil {
					rows.Close()
					return err
				}
				batch = append(batch, item)
			}
			err = rows.Err()
			rows.Close()
			if err != nil {
				return err
			}
			scanned = len(batch)
			for _, item := range batch {
				subject, profile, event = item.subject, item.profile, item.event
				var observation StreamObservation
				if json.Unmarshal([]byte(item.payload), &observation) != nil {
					// One bad row must not stop the backfill for good: pass it and
					// count it. Never echo malformed payloads into errors or logs.
					undecodable++
					continue
				}
				payload, err := json.Marshal(redactStreamObservation(observation))
				if err != nil {
					return err
				}
				if string(payload) != item.payload {
					result, err := tx.ExecContext(ctx, `UPDATE stream_observations SET payload=? WHERE subject_id=? AND profile_id=? AND event_id=?`, string(payload), item.subject, item.profile, item.event)
					if err != nil {
						return err
					}
					n, err := result.RowsAffected()
					if err != nil {
						return err
					}
					changed += n
				}
			}
			_, err = tx.ExecContext(ctx, `UPDATE stream_observation_redaction SET subject_id=?,profile_id=?,event_id=?,complete=? WHERE id=1`, subject, profile, event, boolInt(scanned < retentionBatchSize))
			return err
		})
		if err != nil {
			return total, err
		}
		total += changed
		skipped += undecodable
		if scanned < retentionBatchSize {
			break
		}
	}
	return total, nil
}
