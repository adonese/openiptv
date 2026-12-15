package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestLoadConfigRejectsEncryptedMonolithicPublicConfig(t *testing.T) {
	path := writeConfig(t, `
upstream:
  base_url: http://example.invalid
  username: user
  password: pass
`)
	if err := os.WriteFile(path, []byte("value: ENC[AES256_GCM,data:test]\nsops:\n  mac: ENC[AES256_GCM,data:test]\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	_, err := loadConfig(t, path)
	if err == nil || !strings.Contains(err.Error(), "public config must not be SOPS-encrypted") {
		t.Fatalf("LoadConfig error = %v", err)
	}
}

func TestLoadConfigReportsMissingSOPS(t *testing.T) {
	dir := t.TempDir()
	configPath := filepath.Join(dir, "config.yaml")
	secretsPath := filepath.Join(dir, "secrets.enc.yaml")
	ageIdentityPath := filepath.Join(dir, "age-identity.txt")
	if err := os.WriteFile(configPath, []byte("sync_on_start: false\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(secretsPath, []byte("sops:\n  mac: encrypted\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(ageIdentityPath, []byte("fake identity\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", t.TempDir())

	_, err := LoadConfig(configPath, secretsPath, ageIdentityPath)
	if err == nil || !strings.Contains(err.Error(), "decrypt secrets") || !strings.Contains(err.Error(), "executable file not found") {
		t.Fatalf("LoadConfig error = %v", err)
	}
}

func TestEncryptAndDecryptSecretsWrappers(t *testing.T) {
	dir := t.TempDir()
	plainPath := filepath.Join(dir, "secrets.yaml")
	encryptedPath := filepath.Join(dir, "secrets.enc.yaml")
	decryptedPath := filepath.Join(dir, "secrets.decrypted.yaml")
	ageIdentityPath := filepath.Join(dir, "age-identity.txt")
	plaintext := "upstream:\n  username: user\n  password: pass\n"
	if err := os.WriteFile(plainPath, []byte(plaintext), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(ageIdentityPath, []byte("fake identity\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	installSecretsFakeSOPS(t, plainPath, ageIdentityPath)

	if err := EncryptSecrets(plainPath, encryptedPath); err != nil {
		t.Fatal(err)
	}
	if err := DecryptSecrets(encryptedPath, decryptedPath, ageIdentityPath); err != nil {
		t.Fatal(err)
	}
	info, err := os.Stat(decryptedPath)
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("decrypted secrets mode = %04o, want 0600", info.Mode().Perm())
	}
}

func installSecretsFakeSOPS(t *testing.T, plaintextPath, expectedAgeIdentityPath string) {
	t.Helper()
	dir := t.TempDir()
	path := filepath.Join(dir, "sops")
	script := `#!/bin/sh
set -eu
action="$1"
/bin/cat >/dev/null
case "$action" in
  encrypt)
    printf '%s\n' \
      'upstream:' \
      '  username: ENC[AES256_GCM,data:test]' \
      '  password: ENC[AES256_GCM,data:test]' \
      'sops:' \
      '  mac: ENC[AES256_GCM,data:test]'
    ;;
  decrypt)
    test "${SOPS_AGE_KEY_FILE:-}" = "${FAKE_EXPECTED_AGE_KEY_FILE:-}"
    /bin/cat "$FAKE_SOPS_PLAINTEXT"
    ;;
  *)
    exit 64
    ;;
esac
`
	if err := os.WriteFile(path, []byte(script), 0o700); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir)
	t.Setenv("FAKE_SOPS_PLAINTEXT", plaintextPath)
	t.Setenv("FAKE_EXPECTED_AGE_KEY_FILE", expectedAgeIdentityPath)
}
