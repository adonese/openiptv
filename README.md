# OpenIPTV

OpenIPTV is an IPTV player for Android phones and TVs, browsers, and Samsung TVs. The Go backend provides a searchable catalog, optional accounts and playback history across devices.

Bring a playlist or provider account you have permission to use. This repository contains source, development tools and test fixtures. It includes no subscriptions, provider logins, channel packages or signed app releases.

## Try the web demo

The demo uses sample data and keeps sessions in memory. With Go 1.27.4 available, run the following from the repository root.

```sh
cd catalog
go run ./cmd/iptv-web -demo
```

Open [the local player](http://127.0.0.1:8091/). Stop it with Ctrl+C. You can explore the interface without a provider, database, identity server or API key. Keep this demo on your own machine.

## Explore the source

| Component | Start here | What it contains |
| --- | --- | --- |
| Android and Android TV | [Android guide](android/README.md) | Kotlin, Compose, Media3 and a native title parser |
| Browser | [Web guide](catalog/deploy/web/README.md) | [Go entry point](catalog/cmd/iptv-web/main.go), [templates, player and HTTP handlers](catalog/internal/webapp/) |
| Samsung TV | [Tizen guide](catalog/deploy/tizen/README.md) | [Widget source](catalog/deploy/tizen/app/), native playback integration and remote navigation |
| Catalog and workers | [Backend guide](catalog/README.md) | [REST API](catalog/openapi.yaml), PostgreSQL migrations, imports, search and background tasks |
| Accounts and identity | [Account guide](catalog/services/account-service/README.md) | Independent Go module, provider vault, account portal and [Keycloak realm and theme](catalog/deploy/identity/keycloak/) |

Android and Tizen support device-local providers by default. Account sign-in is optional. The web server can run a local demo, preview a configured catalog, or serve authenticated viewers. Keep the `catalog/` directory together. The TV widget shares web playback assets, and the browser tests use the identity theme.

## Before using real accounts

- Read [how data moves between devices and services](PRIVACY.md). Keep provider details, signing identities, database backups and encrypted configuration outside the checkout.
- Read [the security reporting guide](SECURITY.md) before sharing a bug report. Use [the development guide](CONTRIBUTING.md) for local checks.
- Review [licensing by component](LICENSE.md) and [third-party notices](THIRD_PARTY_NOTICES.md). Optional services and media can have separate terms.
