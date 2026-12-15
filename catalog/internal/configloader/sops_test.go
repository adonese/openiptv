package configloader

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestEncryptAndDecryptSecretsWritePrivateFiles(t *testing.T) {
	dir := t.TempDir()
	plainPath := filepath.Join(dir, "secrets.yaml")
	encryptedPath := filepath.Join(dir, "secrets.enc.yaml")
	decryptedPath := filepath.Join(dir, "secrets.decrypted.yaml")
	ageIdentityPath := filepath.Join(dir, "age-identity.txt")
	if err := os.WriteFile(plainPath, []byte("upstream:\n  username: user\n  password: pass\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(ageIdentityPath, []byte("fake identity\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	installFakeSOPS(t, plainPath, ageIdentityPath)

	if err := EncryptSecrets(plainPath, encryptedPath); err != nil {
		t.Fatal(err)
	}
	encrypted, err := os.ReadFile(encryptedPath)
	if err != nil {
		t.Fatal(err)
	}
	if !hasSOPSMetadata(encrypted) {
		t.Fatalf("encrypted output lacks SOPS metadata:\n%s", encrypted)
	}
	assertPrivateMode(t, encryptedPath)

	if err := DecryptSecrets(encryptedPath, decryptedPath, ageIdentityPath); err != nil {
		t.Fatal(err)
	}
	decrypted, err := os.ReadFile(decryptedPath)
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(decrypted), "password: pass") {
		t.Fatal("decrypted secrets output was not returned by SOPS")
	}
	assertPrivateMode(t, decryptedPath)
}

func TestEncryptSecretsRejectsPublicConfigurationFields(t *testing.T) {
	dir := t.TempDir()
	inputPath := filepath.Join(dir, "config.yaml")
	outputPath := filepath.Join(dir, "secrets.enc.yaml")
	if err := os.WriteFile(inputPath, []byte("listen_addr: :8088\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	err := EncryptSecrets(inputPath, outputPath)
	if err == nil || !strings.Contains(err.Error(), "field listen_addr not found") {
		t.Fatalf("EncryptSecrets error = %v", err)
	}
}

func TestSecretsTransformRejectsInPlaceOperation(t *testing.T) {
	path := filepath.Join(t.TempDir(), "secrets.yaml")
	if err := os.WriteFile(path, []byte("upstream: {}\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := EncryptSecrets(path, path); err == nil || !strings.Contains(err.Error(), "must differ") {
		t.Fatalf("EncryptSecrets error = %v", err)
	}
}

func assertPrivateMode(t *testing.T, path string) {
	t.Helper()
	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if got := info.Mode().Perm(); got != privateFileMode {
		t.Fatalf("%s mode = %04o, want %04o", path, got, privateFileMode)
	}
}
