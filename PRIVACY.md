# How OpenIPTV handles data

This describes the source defaults and optional features. An operator chooses which services to run, where to host them and how long to keep logs and backups. Ask that operator about a particular installation.

## Devices and playback

| Mode | What leaves the device | What is stored |
| --- | --- | --- |
| Android with a local provider | The device requests listings, artwork and media from the configured services. Provider URLs can include login information. | [Provider secrets](android/app/src/main/java/dev/mohamed/openiptv/data/SecretVault.kt) use Android Keystore. The app also keeps a private database, cache, preferences, favorites and progress. |
| Samsung TV with a local provider | The TV contacts the selected service and its media and artwork hosts. | The [local registry](catalog/deploy/tizen/app/state.js) stores connection information, including the login or playlist URL, in widget storage. A person with access to this storage may read it. |
| Web demo | Sample pages are served locally without an account. | Session data lives in the running process. A browser can retain cookies, cache and site preferences. |
| Configured browser service | The web server handles account and catalog requests and can [proxy media](catalog/internal/webapp/stream.go). A direct delivery path can also contact an upstream host. | Authenticated deployments store [encrypted sessions](catalog/internal/webapp/session.go) in PostgreSQL. A browser cookie identifies the session. |

A media provider, CDN or artwork host can see the connecting IP address and requested resource. Some providers use cleartext HTTP, which can reveal credentials and viewing activity on the network. Prefer HTTPS and use only sources you trust.

## Optional accounts

The identity service handles sign-in. The account service holds a subject identifier, profile details and [encrypted provider connections](catalog/services/account-service/internal/cryptobox/keyring.go). An authorized client or server can retrieve the connection to use it. Keep both the service and its keys private. The TV uses [platform key storage or a browser-encrypted fallback](catalog/deploy/tizen/app/account-storage.js) for its account grant.

The catalog may synchronize favorites, positions, watch history, profile and subtitle preferences, hidden channels, and playback feedback. Recommendation features can process impressions, selections, skips and viewing context. TV discovery and remote control can expose device names, activity and recent titles to household members. Smart Hub may show artwork and titles while the widget is closed.

Signed-in Android playback can queue [stream observations](android/app/src/main/java/dev/mohamed/openiptv/data/StreamTelemetry.kt) including installation and session identifiers, title, network type, timings, status and the stream, request and resolved URLs. **Those URLs can contain provider credentials.** The [catalog](catalog/stream_observations.go) receives the original values and [redacts recognized URL fields](catalog/stream_observation_redaction.go) for storage. Protect the whole request path and avoid recording request bodies or authenticated URLs in logs.

## Optional external processing

Depending on configuration, guide and metadata lookups can disclose title, season, episode or channel identifiers. Subtitle search, translation and analysis may involve text, timing or audio data. Recommendation and classification workers can send selected information to configured processing services. Review integrations, result storage and provider terms before enabling them.

## Retention and removal

- Remove an unwanted local provider on each device. To clear local application state, use the platform's app-data controls. Sign out on shared devices and clear browser site data when appropriate.
- For an account, remove the provider through the account portal. Signing out ends a session. Profile records, synchronized history, separate local copies, identity records and backups may remain. Ask the operator about a full removal request.
- The default web session lifetime is eight hours. The [catalog maintenance routines](catalog/retention.go) remove eligible records in batches. Source cutoffs include [30 days for viewing context](catalog/viewing_context.go), [90 days for stream observations](catalog/stream_observations.go) and [120 days for playback events](catalog/playback_feed.go). These periods apply to specific records. They do not set a universal deletion deadline for derived state or backups.

Use fictional details in [public bug reports](SECURITY.md).
