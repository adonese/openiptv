# Samsung TV widget

The [app directory](app/) contains the Tizen web application, TV remote navigation, player and Smart Hub preview service. The [manifest](app/config.xml) targets the Samsung TV profile and declares Tizen 6.0 as its minimum. Test on the specific TV model you plan to support.

## Local provider mode

An empty TV opens on **Add a provider**. Enter an authorized Xtream login or M3U URL on the TV. The widget stores this connection locally. Keep passwords, playlists, signing profiles and TV identifiers outside the source tree. Widget files are readable by anyone who receives the widget.

The [staging script](prepare.py) needs Python 3 and the shared [web assets](../../internal/webapp/static/). For a future desktop preview from `catalog/`, run the following and open the resulting `index.html` in a browser.

```sh
stage="$(mktemp -d)"
python3 deploy/tizen/prepare.py "$stage"
printf '%s\n' "$stage/index.html"
```

The directory must be new or empty. The script assembles scripts in document order, embeds the font and copies the light hls.js distribution and its licenses. The browser preview cannot reproduce every Samsung API, codec or remote control behavior. Use synthetic data.

## Optional account setup

[config.js](app/config.js) sets `window.TV_SERVICES` to `null` by default. For your own installation, supply public endpoint values in a private working copy. Replace every example hostname.

```js
window.TV_SERVICES = Object.freeze({
  issuer: "https://identity.example.invalid/realms/openiptv",
  catalogOrigin: "https://catalog.example.invalid",
  artworkURL: "https://watch.example.invalid/static/og.png"
});
```

The issuer must be a canonical HTTPS realm URL without a trailing slash. Use an HTTPS origin for the catalog, with the account API mounted under `/account`. The `openiptv-tv` public client uses device authorization. Smart Hub can display the selected profile's titles and artwork. Choose a public fallback image without a token. See the [account guide](../../services/account-service/README.md).

## Signing later

Use your own Tizen Studio certificate profile and the Samsung TV tooling. From `catalog/`, `bash deploy/tizen/build.sh YOUR_PROFILE` writes the widget to `deploy/tizen/out/`. Set `TIZEN_CLI` if the CLI is outside your path. The Windows script takes `-Profile`, `-Sdk` and `-Profiles`, uses the selected profiles file and writes to the local application data directory. Both scripts omit provider provisioning.

Choose a package and widget identifier you control before distribution. If replacing `OpenTVDev1`, update the manifest, the `.Web` and `.service` caller checks, Smart Hub launch target and test fixtures together. Keep the original signing identity for future updates to your own installation.

## Development checks

From `catalog/`, use Node.js 22 or newer, Python 3, `npm ci` and `npx playwright install chromium`. Run `npm run test:tizen`. The suite uses temporary stages and synthetic servers. `--fixture-services` is reserved for tests and selects the [mock endpoints](tests/fixtures/services.js). A separate first-run check covers the default local mode.

Keep [benchmark helpers](bench/) alongside the tests. Navigation comparisons against an explicit Git revision require Git history. For search changes, [the Rust source](wasm/search.rs) and [regeneration script](wasm/build.sh) accompany the generated module. Rust with the `wasm32-unknown-unknown` target is only needed when regenerating it.
