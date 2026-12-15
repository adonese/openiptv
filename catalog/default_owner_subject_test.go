package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestReadDefaultOwnerSubjectFileRequiresPrivateSingleValue(t *testing.T) {
	path := filepath.Join(t.TempDir(), "owner-subject")
	if err := os.WriteFile(path, []byte("keycloak-subject-123\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	got, err := readDefaultOwnerSubjectFile(path)
	if err != nil || got != "keycloak-subject-123" {
		t.Fatalf("subject=%q err=%v", got, err)
	}
	if err = os.Chmod(path, 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err = readDefaultOwnerSubjectFile(path); err == nil || !strings.Contains(err.Error(), "private regular file") {
		t.Fatalf("public file error=%v", err)
	}
	if err = os.Chmod(path, 0o600); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(path, []byte("one\ntwo\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err = readDefaultOwnerSubjectFile(path); err == nil || !strings.Contains(err.Error(), "one valid subject") {
		t.Fatalf("multiline file error=%v", err)
	}
}

func TestReadProgressRecoverySubjectFileUsesDedicatedOptionName(t *testing.T) {
	if _, err := readProgressRecoverySubjectFile(""); err == nil ||
		!strings.Contains(err.Error(), "-progress-recovery-owner-sub-file") {
		t.Fatalf("progress recovery subject error=%v", err)
	}
}

func TestRedactDefaultOwnerMigrationErrorRemovesRawSubject(t *testing.T) {
	rawSubject := "84e62db7-raw-owner-subject"
	err := redactDefaultOwnerMigrationError(fmt.Errorf("insert account_profiles subject_id=%s: rejected", rawSubject), rawSubject)
	if err == nil || strings.Contains(err.Error(), rawSubject) || !strings.Contains(err.Error(), "[owner-subject-redacted]") {
		t.Fatalf("redacted error=%v", err)
	}
}
