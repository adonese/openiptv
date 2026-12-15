# Browser client

The [entry point](../../cmd/iptv-web/main.go) serves [Go templates, JavaScript and styles](../../internal/webapp/) from one process. Commands on this page run from `catalog/`.

## Local demo

```sh
go run ./cmd/iptv-web -demo
```

Open [the demo](http://127.0.0.1:8091/) and check [the health endpoint](http://127.0.0.1:8091/healthz). The demo uses synthetic content, deterministic demo keys and memory sessions. Keep it on loopback. [config.example](config.example) shows equivalent environment settings. The application reads exported variables and command-line options.

## Preview your own catalog

Use `-catalog-preview` instead of `-demo`. This mode creates a temporary viewer on `127.0.0.1:8092`. Provide `-catalog-config`, `-catalog-secrets` and an absolute `-age-key` path using [your own catalog configuration](../../README.md). The server needs `auth.read.token` and a separate administrator credential in the catalog. Set `-catalog-url` if the API is outside `http://127.0.0.1:8088`.

## Authenticated installation

1. Configure the [account service and identity realm](../../services/account-service/README.md). Expose the web server behind HTTPS on its own origin. Keep its listener on loopback.
2. Create an isolated session database with a schema owner named `iptv_web_migrator` and runtime role `iptv_web`. Apply [the web session migration](migrations/000001_web_sessions.sql) as a role that can assume the migrator role and create tables. Connect the web service as the runtime role.
3. Supply the settings below through a private process environment. Remove demo and preview flags. Use a secret manager for sensitive values.

| Environment variable | Value |
| --- | --- |
| `IPTV_WEB_LISTEN_ADDRESS` | Defaults to `127.0.0.1:8091` |
| `IPTV_WEB_PUBLIC_URL` | Public HTTPS origin, matching `OPENIPTV_WEB_PUBLIC_URL` in the realm |
| `IPTV_WEB_CATALOG_URL` | Catalog origin, default `http://127.0.0.1:8088` |
| `IPTV_WEB_ACCOUNT_URL` | Account base, default `http://127.0.0.1:8090/account` |
| `IPTV_WEB_DATABASE_URL` | Private connection string for the session database |
| `IPTV_WEB_OIDC_ISSUER` | HTTPS realm URL |
| `IPTV_WEB_OIDC_AUTHORIZE_URL`, `IPTV_WEB_OIDC_TOKEN_URL`, `IPTV_WEB_OIDC_JWKS_URL` | HTTPS authorization, token and signing-key endpoints from the same realm |
| `IPTV_WEB_OIDC_CLIENT_ID`, `IPTV_WEB_OIDC_CLIENT_SECRET` | `openiptv-web` and its confidential client secret |
| `IPTV_WEB_OIDC_REDIRECT_URL` | Defaults to the public origin followed by `/auth/callback` |
| `IPTV_WEB_SESSION_KEY`, `IPTV_WEB_TICKET_KEY` | Two independent, random 32-byte values, each encoded as unpadded base64url |

Keep secure cookies enabled. Avoid enabling private stream targets or insecure non-loopback connections. The [configuration validator](../../internal/webapp/config.go) describes optional timeouts and the loopback SOCKS relay. A reverse proxy must preserve the public host and support long-running streams.

## Browser checks

Use Node.js 22 or newer. Run `npm ci` and `npx playwright install chromium` once from `catalog/`. Tests default to a separate demo port. Start the demo in one terminal.

```sh
IPTV_WEB_PUBLIC_URL=http://127.0.0.1:8094 go run ./cmd/iptv-web -demo -listen 127.0.0.1:8094
```

Use a second terminal in the same directory.

```sh
npm test
npm run test:web
OPENIPTV_BROWSER_TEST=1 go test -count=1 ./internal/webapp -run '^TestDeviceBrowserJourney$'
```

The device journey starts local identity fixtures. It uses the [Keycloak theme scripts](../identity/keycloak/themes/openiptv/login/resources/js/). Stop the demo when finished.
