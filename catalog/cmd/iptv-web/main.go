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

	"openiptv/server/iptv-catalog/internal/configloader"
	"openiptv/server/iptv-catalog/internal/webapp"
)

func main() {
	demo := flag.Bool("demo", false, "run with local preview data and no external services")
	catalogPreview := flag.Bool("catalog-preview", false, "preview a configured catalog with an ephemeral read-only viewer")
	listen := flag.String("listen", "", "override listen address")
	publicURL := flag.String("public-url", "http://127.0.0.1:8092", "public URL for catalog preview")
	catalogURL := flag.String("catalog-url", "http://127.0.0.1:8088", "catalog API URL for catalog preview")
	catalogConfig := flag.String("catalog-config", "/etc/iptv-catalog/config.yaml", "catalog settings used to load its read token")
	catalogSecrets := flag.String("catalog-secrets", "/etc/iptv-catalog/secrets.enc.yaml", "catalog SOPS secrets")
	ageKey := flag.String("age-key", "", "age identity for catalog secrets")
	flag.Parse()

	if *demo && *catalogPreview {
		slog.Error("choose either -demo or -catalog-preview")
		os.Exit(2)
	}
	var config webapp.Config
	var err error
	if *catalogPreview {
		catalog, loadErr := configloader.Load(configloader.Paths{Config: *catalogConfig, Secrets: *catalogSecrets, AgeIdentity: *ageKey})
		if loadErr != nil {
			slog.Error("load catalog preview configuration", "error", loadErr)
			os.Exit(2)
		}
		config, err = webapp.NewCatalogPreviewConfig("127.0.0.1:8092", *publicURL, *catalogURL, catalog.ReadToken)
	} else {
		config, err = webapp.ConfigFromEnvWithDemo(*demo)
	}
	if err != nil {
		slog.Error("invalid web configuration", "error", err)
		os.Exit(2)
	}
	if *listen != "" {
		config.ListenAddress = *listen
	}
	if err == nil {
		err = config.Validate()
	}
	if err != nil {
		slog.Error("invalid web configuration", "error", err)
		os.Exit(2)
	}

	var sessions webapp.SessionStore
	if config.Demo || config.CatalogPreview {
		sessions = webapp.NewMemorySessionStore()
	} else {
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		sessions, err = webapp.NewPostgresSessionStore(ctx, config.DatabaseURL, config.SessionKey)
		cancel()
		if err != nil {
			slog.Error("connect web session store", "error", err)
			os.Exit(1)
		}
	}

	app, err := webapp.New(config, sessions)
	if err != nil {
		slog.Error("initialize web app", "error", err)
		os.Exit(1)
	}
	defer app.Close()

	server := &http.Server{
		Addr: config.ListenAddress, Handler: app.Handler(),
		ReadHeaderTimeout: 3 * time.Second, ReadTimeout: 15 * time.Second,
		WriteTimeout: 0, IdleTimeout: 90 * time.Second, MaxHeaderBytes: 32 << 10,
	}
	shutdownSignal := make(chan os.Signal, 1)
	signal.Notify(shutdownSignal, os.Interrupt, syscall.SIGTERM)
	defer signal.Stop(shutdownSignal)
	serveErr := make(chan error, 1)
	go func() {
		serveErr <- server.ListenAndServe()
	}()
	slog.Info("OpenIPTV web listening", "address", config.ListenAddress, "demo", config.Demo, "catalog_preview", config.CatalogPreview)
	select {
	case err := <-serveErr:
		if !errors.Is(err, http.ErrServerClosed) {
			slog.Error("web server stopped", "error", err)
			return
		}
	case <-shutdownSignal:
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		err := server.Shutdown(ctx)
		cancel()
		if err != nil {
			slog.Error("web server shutdown", "error", err)
			return
		}
		if err = <-serveErr; !errors.Is(err, http.ErrServerClosed) {
			slog.Error("web server stopped", "error", err)
		}
	}
}
