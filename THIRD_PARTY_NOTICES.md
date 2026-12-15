# Third-party notices

| Material included in the repository | Credit and terms |
| --- | --- |
| Gradle wrapper in [android](android/) | Gradle authors, [Apache 2.0](android/LICENSE). The wrapper downloads the Gradle distribution identified by [its properties](android/gradle/wrapper/gradle-wrapper.properties). |
| Archivo variable font and web subsets | The Archivo Project Authors, [SIL Open Font License 1.1](catalog/internal/webapp/static/archivo.LICENSE). The [TV copy](catalog/deploy/tizen/app/archivo.LICENSE) travels with the widget. [Subset script](catalog/deploy/web/subset-archivo.py). |
| hls.js 1.7.2, full and light distributions | Dailymotion and contributors. Retain the [library notice and credits](catalog/internal/webapp/static/hls.LICENSE) and [Apache 2.0 text](catalog/internal/webapp/static/Apache-2.0.txt). Tizen uses the light distribution. |
| htmx 2.0.10 | [Zero-Clause BSD](catalog/internal/webapp/static/htmx.LICENSE) |
| QR Code Generator 1.4.4 for Tizen | Kazuhiko Arase, [MIT](catalog/deploy/tizen/app/qrcode.LICENSE) |
| [Subtitle alignment timings](catalog/deploy/tizen/tests/fixtures/tears-of-steel-timing.json) | Timestamps derived from the English subtitles and speech intervals of [Tears of Steel](https://download.blender.org/demo/movies/ToS/), Blender Foundation, [CC BY 3.0](https://creativecommons.org/licenses/by/3.0/). The fixture contains numeric intervals only. |

The [Android playback samples](android/app/src/androidTest/assets/) are synthetic test inputs. The [parser fixture generator](catalog/testdata/anime_filler/generate.py) writes small offline examples. The [Tizen search module](catalog/deploy/tizen/app/search-wasm.js) contains WebAssembly generated from [the included Rust source](catalog/deploy/tizen/wasm/search.rs).

## Optional services

Operators supply their own access and permissions for guide data, artwork, metadata, subtitles, segment markers, sports listings and other integrations. Review the terms and attribution requirements for each source before enabling it or redistributing results.

The TMDB attribution used by the clients reads “This product uses the TMDB API but is not endorsed or certified by TMDB.” Preserve the appropriate credit and branding when using TMDB data. Keep the SkipDB attribution with data derived from that service.

The Android [Gradle configuration](android/app/build.gradle.kts), [catalog module](catalog/go.mod), [account module](catalog/services/account-service/go.mod) and [browser dependency lockfile](catalog/package-lock.json) identify additional dependencies. Review licenses and notices for the actual dependency versions included in any future distribution.
