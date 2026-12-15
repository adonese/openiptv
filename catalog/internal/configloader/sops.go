package configloader

import (
	"bytes"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"

	"gopkg.in/yaml.v3"
)

const privateFileMode = 0o600

func decryptSOPS(filename, ageIdentityPath string, input []byte) ([]byte, error) {
	if err := validateAgeIdentity(ageIdentityPath); err != nil {
		return nil, err
	}
	return runSOPS("decrypt", filename, ageIdentityPath, input)
}

// EncryptSecrets encrypts a plaintext secrets document to a separate SOPS
// file. The input is schema-checked first so a settings document cannot be
// accidentally committed under the secrets filename.
func EncryptSecrets(inputPath, outputPath string) error {
	return transformSecretsFile("encrypt", inputPath, outputPath, outputPath, "")
}

// DecryptSecrets writes a recovery copy with mode 0600. Normal startup uses
// Load and never writes decrypted secrets to disk.
func DecryptSecrets(inputPath, outputPath, ageIdentityPath string) error {
	return transformSecretsFile("decrypt", inputPath, outputPath, inputPath, ageIdentityPath)
}

func transformSecretsFile(action, inputPath, outputPath, filenameOverride, ageIdentityPath string) error {
	if strings.TrimSpace(inputPath) == "" {
		return fmt.Errorf("%s secrets: input path is required", action)
	}
	if strings.TrimSpace(outputPath) == "" {
		return fmt.Errorf("%s secrets: output path is required", action)
	}
	same, err := sameFilePath(inputPath, outputPath)
	if err != nil {
		return fmt.Errorf("%s secrets: compare paths: %w", action, err)
	}
	if same {
		return fmt.Errorf("%s secrets: input and output paths must differ", action)
	}

	data, err := os.ReadFile(inputPath)
	if err != nil {
		return fmt.Errorf("%s secrets: read %s: %w", action, inputPath, err)
	}
	defer clear(data)
	if action == "encrypt" {
		if hasSOPSMetadata(data) {
			return errors.New("encrypt secrets: input is already SOPS-encrypted")
		}
		var secrets secretsFile
		if err := decodeStrict(data, &secrets); err != nil {
			return fmt.Errorf("encrypt secrets: validate plaintext schema: %w", err)
		}
	} else if !hasSOPSMetadata(data) {
		return errors.New("decrypt secrets: input lacks SOPS metadata")
	}

	if action == "decrypt" {
		if err := validateAgeIdentity(ageIdentityPath); err != nil {
			return fmt.Errorf("decrypt secrets: %w", err)
		}
	}
	result, err := runSOPS(action, filenameOverride, ageIdentityPath, data)
	if err != nil {
		return fmt.Errorf("%s secrets with sops: %w", action, err)
	}
	defer clear(result)
	if action == "encrypt" && !hasSOPSMetadata(result) {
		return errors.New("encrypt secrets with sops: output lacks SOPS metadata")
	}
	if action == "decrypt" {
		var secrets secretsFile
		if err := decodeStrict(result, &secrets); err != nil {
			return fmt.Errorf("decrypt secrets: validate plaintext schema: %w", err)
		}
	}
	if err := writePrivateFile(outputPath, result); err != nil {
		return fmt.Errorf("%s secrets: write %s: %w", action, outputPath, err)
	}
	return nil
}

func validateAgeIdentity(path string) error {
	if strings.TrimSpace(path) == "" {
		return errors.New("age identity path is required")
	}
	if !filepath.IsAbs(path) {
		return errors.New("age identity path must be absolute")
	}
	info, err := os.Stat(path)
	if err != nil {
		return fmt.Errorf("inspect age identity %s: %w", path, err)
	}
	if !info.Mode().IsRegular() {
		return fmt.Errorf("age identity %s must be a regular file", path)
	}
	if info.Mode().Perm()&0o077 != 0 {
		return fmt.Errorf("age identity %s permissions must not grant group or other access", path)
	}
	return nil
}

func hasSOPSMetadata(data []byte) bool {
	var document yaml.Node
	if err := yaml.Unmarshal(data, &document); err != nil || len(document.Content) == 0 {
		return false
	}
	root := document.Content[0]
	if root.Kind != yaml.MappingNode {
		return false
	}
	for i := 0; i+1 < len(root.Content); i += 2 {
		if root.Content[i].Value == "sops" && root.Content[i+1].Kind == yaml.MappingNode {
			return true
		}
	}
	return false
}

func runSOPS(action, filename, ageIdentityPath string, input []byte) ([]byte, error) {
	args := []string{
		action,
		"--input-type", "yaml",
		"--output-type", "yaml",
		"--filename-override", filename,
	}
	command := exec.Command("sops", args...)
	command.Stdin = bytes.NewReader(input)
	command.Env = sopsEnvironment(ageIdentityPath)

	var stdout bytes.Buffer
	var stderr bytes.Buffer
	command.Stdout = &stdout
	command.Stderr = &stderr
	if err := command.Run(); err != nil {
		clear(stdout.Bytes())
		clear(stderr.Bytes())
		hint := "check the explicit age identity and file integrity"
		if action == "encrypt" {
			hint = "check .sops.yaml creation rules and recipients"
		}
		return nil, fmt.Errorf("sops %s failed (%s): %w", action, hint, err)
	}
	clear(stderr.Bytes())
	return stdout.Bytes(), nil
}

func sopsEnvironment(ageIdentityPath string) []string {
	environment := make([]string, 0, len(os.Environ())+1)
	for _, entry := range os.Environ() {
		name, _, _ := strings.Cut(entry, "=")
		switch name {
		case "SOPS_AGE_KEY", "SOPS_AGE_KEY_FILE", "SOPS_AGE_KEY_COMMAND":
			continue
		default:
			environment = append(environment, entry)
		}
	}
	if ageIdentityPath != "" {
		environment = append(environment, "SOPS_AGE_KEY_FILE="+ageIdentityPath)
	}
	return environment
}

func sameFilePath(left, right string) (bool, error) {
	leftPath, err := filepath.Abs(left)
	if err != nil {
		return false, err
	}
	rightPath, err := filepath.Abs(right)
	if err != nil {
		return false, err
	}
	return filepath.Clean(leftPath) == filepath.Clean(rightPath), nil
}

func writePrivateFile(path string, data []byte) error {
	dir := filepath.Dir(path)
	temp, err := os.CreateTemp(dir, "."+filepath.Base(path)+".tmp-*")
	if err != nil {
		return err
	}
	tempPath := temp.Name()
	defer func() {
		_ = temp.Close()
		_ = os.Remove(tempPath)
	}()

	if err := temp.Chmod(privateFileMode); err != nil {
		return err
	}
	if _, err := temp.Write(data); err != nil {
		return err
	}
	if err := temp.Sync(); err != nil {
		return err
	}
	if err := temp.Close(); err != nil {
		return err
	}
	return os.Rename(tempPath, path)
}
