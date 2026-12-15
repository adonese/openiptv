package main

import (
	"context"
	"fmt"
	"log"
	"strings"
	"time"
)

const workflowDeadAlertInterval = 30 * time.Minute

type workflowDeadGroup struct {
	JobType, Category string
	Count             int64
}

func (s *Service) checkDeadWorkflowJobs(ctx context.Context, now time.Time) {
	if !s.workflowAlertMu.TryLock() {
		return
	}
	defer s.workflowAlertMu.Unlock()
	if !s.lastWorkflowDeadCheck.IsZero() && now.Sub(s.lastWorkflowDeadCheck) < workflowDeadAlertInterval {
		return
	}
	since := s.lastWorkflowDeadCheck
	if since.IsZero() {
		since = now.Add(-workflowDeadAlertInterval)
	}
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	groups, err := s.store.deadWorkflowGroups(ctx, since, now)
	if err != nil {
		// Do not advance the watermark on failure; the next tick retries it.
		log.Printf("event=workflow_dead_check error=%q", redactError(err))
		return
	}
	if len(groups) > 0 {
		s.incidents.ReportBackground("workflow_dead", formatWorkflowDeadGroups(groups))
	}
	s.lastWorkflowDeadCheck = now
}

func (s *Store) deadWorkflowGroups(ctx context.Context, since, until time.Time) ([]workflowDeadGroup, error) {
	// Use transition time, not job id: an old job can become DEAD again after
	// admin requeue. The interval is (since, until], including equal timestamps
	// in the same grouped read. No payload or free-form error is selected.
	rows, err := s.db.QueryContext(ctx, `SELECT job_type,last_error_category,COUNT(*) FROM workflow_jobs
		WHERE state='DEAD' AND updated_at>? AND updated_at<=?
		GROUP BY job_type,last_error_category ORDER BY COUNT(*) DESC,job_type,last_error_category`, since.UnixMilli(), until.UnixMilli())
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var groups []workflowDeadGroup
	for rows.Next() {
		var group workflowDeadGroup
		if err := rows.Scan(&group.JobType, &group.Category, &group.Count); err != nil {
			return nil, err
		}
		groups = append(groups, group)
	}
	return groups, rows.Err()
}

func formatWorkflowDeadGroups(groups []workflowDeadGroup) string {
	var detail strings.Builder
	var total, omitted int64
	for _, group := range groups {
		total += group.Count
	}
	fmt.Fprintf(&detail, "New DEAD workflow jobs: %d", total)
	for _, group := range groups {
		line := fmt.Sprintf("\n%s / %s: %d", safeWorkflowAlertLabel(group.JobType), safeWorkflowAlertLabel(group.Category), group.Count)
		// Leave ample room for the common incident envelope under Telegram's
		// message limit. Omitted groups still contribute to the total.
		if detail.Len()+len(line) > 3000 {
			omitted += group.Count
			continue
		}
		detail.WriteString(line)
	}
	if omitted > 0 {
		fmt.Fprintf(&detail, "\nAdditional groups: %d jobs", omitted)
	}
	return detail.String()
}

func safeWorkflowAlertLabel(value string) string {
	if value == "" || len(value) > 64 {
		return "UNKNOWN"
	}
	for _, r := range value {
		if !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '_' || r == '-') {
			return "UNKNOWN"
		}
	}
	return value
}
