package configloader

import (
	"bytes"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"

	"gopkg.in/yaml.v3"
)

// Load strictly decodes the public settings, decrypts an operator-provided
// SOPS document in memory with the explicit age identity, and maps
// the pair into one runtime value.
func Load(paths Paths) (Values, error) {
	if strings.TrimSpace(paths.Config) == "" {
		return Values{}, errors.New("config path is required")
	}
	if strings.TrimSpace(paths.Secrets) == "" {
		return Values{}, errors.New("secrets path is required")
	}
	if strings.TrimSpace(paths.AgeIdentity) == "" {
		return Values{}, errors.New("age identity path is required")
	}

	settingsData, err := os.ReadFile(paths.Config)
	if err != nil {
		return Values{}, fmt.Errorf("read config %s: %w", paths.Config, err)
	}
	defer clear(settingsData)
	if hasSOPSMetadata(settingsData) {
		return Values{}, fmt.Errorf("parse config %s: public config must not be SOPS-encrypted", paths.Config)
	}
	var settings settingsFile
	if err := decodeStrict(settingsData, &settings); err != nil {
		return Values{}, fmt.Errorf("parse config %s: %w", paths.Config, err)
	}

	encryptedSecrets, err := os.ReadFile(paths.Secrets)
	if err != nil {
		return Values{}, fmt.Errorf("read secrets %s: %w", paths.Secrets, err)
	}
	defer clear(encryptedSecrets)
	if !hasSOPSMetadata(encryptedSecrets) {
		return Values{}, fmt.Errorf("decrypt secrets %s with sops: encrypted secrets lack SOPS metadata", paths.Secrets)
	}
	plainSecrets, err := decryptSOPS(paths.Secrets, paths.AgeIdentity, encryptedSecrets)
	if err != nil {
		return Values{}, fmt.Errorf("decrypt secrets %s with sops: %w", paths.Secrets, err)
	}
	defer clear(plainSecrets)
	var secrets secretsFile
	if err := decodeStrict(plainSecrets, &secrets); err != nil {
		return Values{}, fmt.Errorf("parse decrypted secrets %s: %w", paths.Secrets, err)
	}

	return mapFiles(settings, secrets)
}

func decodeStrict(data []byte, destination any) error {
	decoder := yaml.NewDecoder(bytes.NewReader(data))
	decoder.KnownFields(true)
	if err := decoder.Decode(destination); err != nil {
		return err
	}
	var trailing any
	if err := decoder.Decode(&trailing); !errors.Is(err, io.EOF) {
		if err == nil {
			return errors.New("multiple YAML documents are not allowed")
		}
		return err
	}
	return nil
}
