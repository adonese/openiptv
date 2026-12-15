# Catalog and backend

The catalog indexes provider data, serves the [REST API](openapi.yaml), and can synchronize household profiles, favorites, playback and recommendations. Android and Tizen can also use local providers directly. For an initial look at the interface, use the [web demo](deploy/web/README.md) without configuring a database or identity server.

## Components

| Directory | Purpose |
| --- | --- |
| [Root Go module](go.mod) | Catalog API, provider imports, search and personalization. Uses Go 1.27.4. |
| [cmd/iptv-web](cmd/iptv-web/) | Web server with demo, catalog preview and authenticated modes |
| [services/account-service](services/account-service/README.md) | Account API and portal. Separate Go 1.25 module with its own migrations. |
| [deploy/identity/keycloak](deploy/identity/keycloak/) | Realm template, theme and device login handoff |
| [deploy/tizen](deploy/tizen/README.md) | Samsung TV application and browser tests |
| [migrations](migrations/) | Embedded PostgreSQL migrations for the main and archive databases |
| [cmd](cmd/) | Optional worker, probe credential and migration utilities |

## Configure an isolated development catalog

Run these steps from `catalog/` when you are ready to run the application. The example binds to `127.0.0.1:8088`, disables account access and leaves the catalog empty. It performs no automatic provider imports or scheduled stream checks.

### 1. Create private configuration

Use [age](https://github.com/FiloSottile/age) and [SOPS](https://getsops.io/docs/) on your development machine. These commands use Python 3 to create two independent bearer tokens. They write a new private configuration directory under your home directory. Keep that directory outside any Git checkout. Run the block once in Bash or Zsh, in a fresh shell where your home directory is an absolute path.

```sh
umask 077
private="$(mktemp -d "$HOME/openiptv-dev.XXXXXXXX")"
cp examples/catalog.yaml "$private/catalog.yaml"
age-keygen -o "$private/catalog.age"
recipient="$(age-keygen -y "$private/catalog.age")"
python3 -c 'import json, secrets
print(json.dumps({"auth": {role: {"token": secrets.token_hex(32)} for role in ("read", "admin")}}))' |
  sops encrypt --age "$recipient" --filename-override catalog.json \
    --input-type json --output-type yaml --output "$private/catalog.enc.yaml"
```

The YAML settings and [encrypted values](internal/configloader/types.go) follow separate, strict schemas. Keep your age identity private and preserve it separately from backups. Supply its absolute path explicitly. The [loader](internal/configloader/loader.go) invokes the `sops` executable and reads decrypted values in memory.

**Configure a separate administrator credential.** The [authorization code](api.go) falls back to read access for admin routes when no administrator credential is set. Keep administrative routes private. For clients using Basic authentication, add both `auth.read.username` and `auth.read.password` to the encrypted file.

Validate the two files without opening a database connection. Keep the output private because it can identify your database and provider.

```sh
go run . -config "$private/catalog.yaml" -secrets "$private/catalog.enc.yaml" \
  -age-key "$private/catalog.age" -print-config
```

### 2. Prepare PostgreSQL

Use PostgreSQL 18 with `pg_trgm` and ParadeDB `pg_search` available. The reference extension versions are `pg_search` 0.25.10 and pgvector 0.8.6. Add `pg_search` to `shared_preload_libraries` alongside any existing entries and restart the database server. The [search migration](migrations/postgres/main/000020_paradedb_search.up.sql) checks the PostgreSQL version.

For a new local cluster, create a dedicated development role and two distinct databases owned by that role. The sample [catalog settings](examples/catalog.yaml) use the current OS user and the Unix socket in `/var/run/postgresql`. Adjust the socket path and user for your environment. PostgreSQL administrators can preinstall extensions in the catalog database so the service does not need superuser access.

```sh
createdb iptv
createdb iptv_archive
psql -v ON_ERROR_STOP=1 -d iptv -c 'CREATE EXTENSION IF NOT EXISTS pg_trgm'
psql -v ON_ERROR_STOP=1 -d iptv -c 'CREATE EXTENSION IF NOT EXISTS pg_search CASCADE'
```

Keep passwords out of the catalog settings. Use local peer authentication or a private PostgreSQL client credential file. The service applies [main and archive migrations](migrations/postgres.go) on startup. Use empty databases for development. Back up existing data before applying migrations in another environment.

### 3. Start the catalog

```sh
go run . -config "$private/catalog.yaml" -secrets "$private/catalog.enc.yaml" \
  -age-key "$private/catalog.age"
```

For a provider import, edit your private copy of the settings and supply `upstream.base_url` without a login, query or fragment. Use `SOPS_AGE_KEY_FILE="$private/catalog.age" sops edit "$private/catalog.enc.yaml"` to add `upstream.username` and `upstream.password`. Choose `sync_on_start` or a nonzero `sync_interval` only after verifying you have permission to import the source. Restart the service to load the new configuration.

## Optional accounts

Follow the [account setup](services/account-service/README.md). To isolate catalogs by account and provider, replace the existing `account_auth` section in the private catalog settings and add the managed service URLs. Replace all reserved domains.

```yaml
managed_account_url: http://127.0.0.1:8090/account
managed_catalog_url: https://catalog.example.invalid
account_auth:
  enabled: true
  issuer: https://identity.example.invalid/realms/openiptv
  jwks_url: https://identity.example.invalid/realms/openiptv/protocol/openid-connect/certs
  api_audience: openiptv-catalog-api
  allowed_azp: [openiptv-tv, openiptv-mobile, openiptv-web]
```

The managed catalog URL is the public HTTPS origin. The managed account URL must reach the account service including its configured path. The service verifies the signed-in viewer and checks ownership of the selected provider. Review [data handling](../PRIVACY.md) before connecting real viewers.

## Optional workers and integrations

- The [Temporal worker](cmd/iptv-temporal-worker/) reads `-config` using [this schema](internal/temporalworker/config.go). Supply a protected database URL file, Temporal address, namespace, task queue, TLS settings as appropriate and permitted feed definitions. The YAML in `testdata/` is for offline tests.
- The [stream probe worker](cmd/iptv-stream-probe-worker/) needs FFprobe, an operator-controlled Temporal connection, a catalog URL and a dedicated probe token file. See [worker settings](internal/streamprobeworker/config.go) and the [token utility](cmd/iptv-stream-probe-token/). Review resource limits and provider permissions before enabling checks.
- Metadata, segment markers, subtitles, AI-assisted classification and recommendations have independent settings and may contact external services. See [the configuration schema](internal/configloader/types.go) and [third-party notices](../THIRD_PARTY_NOTICES.md). Keep credentials in private configuration.
- The [migration utility](cmd/iptv-migrate/) is for an existing migration project. A clean installation uses startup migrations.

For development checks, see [the contributor guide](../CONTRIBUTING.md). Run the account module's checks separately.
