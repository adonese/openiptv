package main

import (
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
)

func redactDefaultOwnerMigrationError(err error, subject string) error {
	if err == nil {
		return nil
	}
	message := err.Error()
	if subject != "" {
		message = strings.ReplaceAll(message, subject, "[owner-subject-redacted]")
	}
	return errors.New(message)
}

func readDefaultOwnerSubjectFile(path string) (string, error) {
	return readPrivateCatalogSubjectFile(path, "-default-owner-sub-file", "default-owner")
}

func readProgressRecoverySubjectFile(path string) (string, error) {
	return readPrivateCatalogSubjectFile(path, "-progress-recovery-owner-sub-file", "progress-recovery owner")
}

func readPrivateCatalogSubjectFile(path, optionName, label string) (string, error) {
	path = strings.TrimSpace(path)
	if path == "" || !filepath.IsAbs(path) {
		return "", errors.New(optionName + " must name an absolute mode-0600 file")
	}
	before, err := os.Lstat(path)
	if err != nil {
		return "", fmt.Errorf("%s subject file could not be inspected", label)
	}
	if !before.Mode().IsRegular() || before.Mode()&os.ModeSymlink != 0 ||
		before.Mode().Perm()&0o077 != 0 || before.Mode().Perm()&0o400 == 0 {
		return "", fmt.Errorf("%s subject file must be a private regular file readable only by its owner", label)
	}
	file, err := os.Open(path)
	if err != nil {
		return "", fmt.Errorf("%s subject file could not be opened", label)
	}
	defer file.Close()
	after, err := file.Stat()
	if err != nil || !os.SameFile(before, after) {
		return "", fmt.Errorf("%s subject file changed while opening", label)
	}
	data, err := io.ReadAll(io.LimitReader(file, 1025))
	if err != nil || len(data) == 0 || len(data) > 1024 {
		return "", fmt.Errorf("%s subject file must contain one bounded subject", label)
	}
	subject := strings.TrimSuffix(string(data), "\n")
	subject = strings.TrimSuffix(subject, "\r")
	if strings.ContainsAny(subject, "\r\n") || validateCatalogSubject(subject) != nil {
		return "", fmt.Errorf("%s subject file does not contain one valid subject", label)
	}
	return subject, nil
}
