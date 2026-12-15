# Account service and identity

This optional Go module serves the account API and provider portal. The [catalog](../../README.md) and [web client](../../deploy/web/README.md) use separate databases and credentials. The local web demo does not need this service.

## Database

1. Create a PostgreSQL database and a dedicated login role, both named `openiptv_account`. Give the role a unique password through your database administration tool. Use a fresh database for development.
2. Review [database-role-hardening.sql](migrations/database-role-hardening.sql) and apply it with `psql` as an administrator connected to that database. It transfers ownership to `openiptv_account_migrator`, a separate non-login role, and restricts the application role.
3. Apply the numbered [up migrations](migrations/) in order as a role that can `SET ROLE openiptv_account_migrator`. Do not run the down migrations during setup. The server expects an initialized schema.

In file-based mode the [database validator](internal/config/files.go) requires the login and database above, a password, `sslmode=verify-full` and `sslrootcert=/etc/iptv-account/postgres-ca.crt`. Provide the matching CA inside the service environment and a hostname on the server certificate. These must be the only two query options.

## Identity and URLs

The [realm template](../../deploy/identity/keycloak/realm-openiptv.json) defines two public clients, two confidential clients and the account and catalog API audiences. Registration is disabled. Provision a test user in your own realm.

| Client | Setup |
| --- | --- |
| `openiptv-tv` | Public client for device authorization |
| `openiptv-mobile` | Public client with PKCE and exact redirect `openiptv-community://oauth/callback` |
| `openiptv-account-web` | Confidential client for the portal, redirect `ACCOUNT_PUBLIC_URL` followed by `/portal/callback` |
| `openiptv-web` | Confidential browser backend, redirect `OPENIPTV_WEB_PUBLIC_URL` followed by `/auth/callback` |

The [Keycloak Dockerfile](../../deploy/identity/keycloak/Dockerfile) installs the theme. Import the realm template separately in your own environment with `ACCOUNT_PUBLIC_URL`, `OPENIPTV_WEB_PUBLIC_URL`, `ACCOUNT_PORTAL_CLIENT_SECRET` and `OPENIPTV_WEB_CLIENT_SECRET` supplied. Keep the two secrets independent. Check the resolved values and registered redirects before enabling users.

For a phone handoff after successful device approval, set `window.OPENIPTV_ACCOUNT_PUBLIC_URL` in your private copy of [the theme settings](../../deploy/identity/keycloak/themes/openiptv/login/resources/js/account-config.js) to the same public account base. A blank value leaves the confirmation page in place.

The [account example](../../examples/account.yaml) expects the public account URL to end in `/account`. Preserve that path at the reverse proxy. The internal listener is `127.0.0.1:8090`, with health and readiness checks at `/account/healthz` and `/account/readyz`. Replace the example hosts with your HTTPS issuer, catalog and web origins.

## Private configuration

Store a copy of the example, a fresh age identity and an encrypted YAML file outside the checkout. Follow the [age and SOPS setup](../../README.md) with a separate identity for this service. Populate the encrypted document using [the file schema](internal/config/files.go).

| Secret field | Required value |
| --- | --- |
| `database_url` | TLS-verified PostgreSQL URL for the account login, with any password characters URL-encoded |
| `portal_client_secret` | Confidential portal secret matching the realm |
| `cookie_encryption_key` | Base64 of 32 fresh random bytes |
| `credential_keys_json` | A YAML string containing a JSON object mapping key IDs to independent base64-encoded 32-byte keys |
| `active_credential_key_id` | ID of a present provider encryption key |
| `idempotency_keys_json` | A second JSON key map using independent material for HMAC fingerprints |
| `active_idempotency_key_id` | ID of a present fingerprint key |

Use standard padded base64 here. Generate a new value for each purpose, for example with `openssl rand -base64 32` in a private terminal. Preserve existing key IDs during rotation until stored records no longer require the old keys. Review the [keyring implementation](internal/cryptobox/keyring.go) before removing a key.

From `catalog/services/account-service/`, set `ACCOUNT_CONFIG_DIR` to your absolute private directory and check the configuration without opening a database.

```sh
go run ./cmd/accountd -config "$ACCOUNT_CONFIG_DIR/account.yaml" \
  -secrets "$ACCOUNT_CONFIG_DIR/account.enc.yaml" \
  -age-key "$ACCOUNT_CONFIG_DIR/account.age" -check-config
```

Remove `-check-config` to start the service after database setup. With no file arguments the service uses [environment variables](internal/config/config.go). When using that mode, bind to loopback and include `openiptv-web` in `ACCOUNT_OIDC_ALLOWED_AZP` if you use the browser client. Keep this module's tests separate from the catalog's.
