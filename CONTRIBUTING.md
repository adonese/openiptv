# Development guide

Start with the [source map](README.md) and [component licenses](LICENSE.md). Keep changes focused and use synthetic test data. For a sensitive problem, follow [the private reporting process](SECURITY.md).

## Local checks

These commands describe a development checkout. They do not deploy a service or sign a release. Run only the checks relevant to your change, and say which ones you ran.

| Area | Working directory | Checks |
| --- | --- | --- |
| Android | `android/` | `./gradlew lintDebug testDebugUnitTest` with the [Android prerequisites](android/README.md) |
| Catalog, web and workers | `catalog/` | `go vet ./...` and `go test -count=1 ./...` |
| Accounts | `catalog/services/account-service/` | `go vet ./...` and `go test -count=1 ./...` |
| Web player | `catalog/` | `npm test` |
| Browser and device sign-in | `catalog/` | [Web test instructions](catalog/deploy/web/README.md) |
| Samsung TV | `catalog/` | [Widget test instructions](catalog/deploy/tizen/README.md) |

Use disposable databases for integration tests. Keep real provider connections and production environment variables out of test processes. Browser performance checks depend on CPU load and the installed Chromium version. Record both when investigating a timing failure.

## Before sharing changes

1. Include a regression test or a short reproduction with invented data. Explain any change to storage, endpoint access or authentication.
2. Check `git diff --check`, `git diff --cached` and `git status --short`. Keep local settings, generated app packages, fixtures from live providers and diagnostic captures out of the diff.
3. Inspect new files, including ignored paths, for secrets. Keep existing copyright notices and document new dependencies and their terms.
4. Report the affected device class, configuration, checks run and any remaining limitations. Remove sensitive data using the [reporting guide](SECURITY.md).
