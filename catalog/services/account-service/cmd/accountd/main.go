package main

import (
	"context"
	"errors"
	"flag"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"openiptv.local/account-service/internal/config"
	"openiptv.local/account-service/internal/cryptobox"
	"openiptv.local/account-service/internal/httpapi"
	"openiptv.local/account-service/internal/oidc"
	"openiptv.local/account-service/internal/service"
	"openiptv.local/account-service/internal/store"
)

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stdout, &slog.HandlerOptions{Level: slog.LevelInfo}))
	var configPath string
	var secretsPath string
	var ageIdentityPath string
	var checkConfig bool
	flag.StringVar(&configPath, "config", "", "path to public YAML configuration")
	flag.StringVar(&secretsPath, "secrets", "", "path to SOPS-encrypted YAML secrets")
	flag.StringVar(&ageIdentityPath, "age-key", "", "absolute path to the age identity used for SOPS decryption")
	flag.BoolVar(&checkConfig, "check-config", false, "validate configuration and key separation, then exit without connecting to the database")
	flag.Parse()

	cfg, err := loadConfig(configPath, secretsPath, ageIdentityPath)
	if err != nil {
		logger.Error("invalid configuration", "error", err)
		os.Exit(2)
	}

	keyRing, err := cryptobox.ParseKeyRing(cfg.CredentialKeysJSON, cfg.ActiveCredentialKeyID)
	if err != nil {
		logger.Error("credential keyring is invalid", "error", err)
		os.Exit(2)
	}
	idempotencyKeys, err := cryptobox.ParseHMACKeyRing(cfg.IdempotencyKeysJSON, cfg.ActiveIdempotencyKeyID)
	if err != nil {
		logger.Error("idempotency HMAC keyring is invalid", "error", err)
		os.Exit(2)
	}
	if cryptobox.KeyMaterialOverlaps(keyRing, idempotencyKeys) {
		logger.Error("credential and idempotency HMAC keyrings must use independent key material")
		os.Exit(2)
	}
	cookieCodec, err := cryptobox.NewOpaqueCodec(cfg.CookieEncryptionKey)
	if err != nil {
		logger.Error("cookie encryption key is invalid", "error", err)
		os.Exit(2)
	}
	if checkConfig {
		logger.Info("account service configuration is valid")
		return
	}

	ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer cancel()

	db, err := store.OpenPostgres(ctx, cfg.DatabaseURL)
	if err != nil {
		logger.Error("database connection failed", "error", err)
		os.Exit(1)
	}
	defer db.Close()

	apiVerifier := oidc.NewVerifier(oidc.VerifierConfig{
		Issuer:                   cfg.OIDCIssuer,
		JWKSURL:                  cfg.OIDCJWKSURL,
		RequiredAudience:         cfg.APIAudience,
		AllowedAuthorizedParties: cfg.AllowedAZP,
		HTTPClient:               &http.Client{Timeout: 5 * time.Second},
	})
	portalVerifier := oidc.NewVerifier(oidc.VerifierConfig{
		Issuer:                   cfg.OIDCIssuer,
		JWKSURL:                  cfg.OIDCJWKSURL,
		RequiredAudience:         cfg.PortalClientID,
		AllowedAuthorizedParties: []string{cfg.PortalClientID},
		HTTPClient:               &http.Client{Timeout: 5 * time.Second},
	})

	accounts := service.New(db, keyRing, service.Options{
		MaxProvidersPerAccount: cfg.MaxProvidersPerAccount,
		IdempotencyKeys:        idempotencyKeys,
	})
	handler, err := httpapi.New(httpapi.Dependencies{
		Config:         cfg,
		Store:          db,
		Accounts:       accounts,
		APIVerifier:    apiVerifier,
		PortalVerifier: portalVerifier,
		CookieCodec:    cookieCodec,
		Logger:         logger,
	})
	if err != nil {
		logger.Error("HTTP server initialization failed", "error", err)
		os.Exit(1)
	}

	server := &http.Server{
		Addr:              cfg.ListenAddress,
		Handler:           handler,
		ReadHeaderTimeout: 5 * time.Second,
		ReadTimeout:       15 * time.Second,
		WriteTimeout:      30 * time.Second,
		IdleTimeout:       90 * time.Second,
		MaxHeaderBytes:    32 << 10,
	}
	errCh := make(chan error, 1)
	go func() {
		logger.Info("account service listening", "address", cfg.ListenAddress)
		errCh <- server.ListenAndServe()
	}()

	select {
	case <-ctx.Done():
		shutdownCtx, shutdownCancel := context.WithTimeout(context.Background(), 15*time.Second)
		defer shutdownCancel()
		if err := server.Shutdown(shutdownCtx); err != nil {
			logger.Error("graceful shutdown failed", "error", err)
		}
	case err := <-errCh:
		if !errors.Is(err, http.ErrServerClosed) {
			logger.Error("HTTP server stopped", "error", err)
			os.Exit(1)
		}
	}
}

func loadConfig(configPath, secretsPath, ageIdentityPath string) (config.Config, error) {
	if configPath == "" && secretsPath == "" && ageIdentityPath == "" {
		return config.Load()
	}
	return config.LoadFiles(config.FilePaths{
		Config:      configPath,
		Secrets:     secretsPath,
		AgeIdentity: ageIdentityPath,
	})
}
