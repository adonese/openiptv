package main

import "openiptv/server/iptv-catalog/internal/configloader"

func EncryptSecrets(inputPath, outputPath string) error {
	return configloader.EncryptSecrets(inputPath, outputPath)
}

func DecryptSecrets(inputPath, outputPath, ageIdentityPath string) error {
	return configloader.DecryptSecrets(inputPath, outputPath, ageIdentityPath)
}
