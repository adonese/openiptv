package main

import (
	"flag"
	"fmt"
	"log"

	"openiptv/server/iptv-catalog/internal/configloader"
	"openiptv/server/iptv-catalog/internal/probecontract"
)

func main() {
	var configPath, secretsPath, ageIdentityPath string
	flag.StringVar(&configPath, "config", "/etc/iptv-catalog/config.yaml", "catalog public configuration")
	flag.StringVar(&secretsPath, "secrets", "/etc/iptv-catalog/secrets.enc.yaml", "catalog SOPS secrets")
	flag.StringVar(&ageIdentityPath, "age-key", "", "explicit SOPS age identity file")
	flag.Parse()
	values, err := configloader.Load(configloader.Paths{
		Config: configPath, Secrets: secretsPath, AgeIdentity: ageIdentityPath,
	})
	if err != nil {
		log.Fatal(err)
	}
	if values.AdminToken == "" {
		log.Fatal("catalog auth.admin.token is not configured")
	}
	// This command is intentionally pipe-friendly. Callers should direct the
	// value straight into a read-only Kubernetes Secret volume rather than a
	// shell variable, terminal transcript, or file in the repository.
	fmt.Println(probecontract.DeriveToken(values.AdminToken))
}
