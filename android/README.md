# OpenIPTV for Android

Open `android/` as the Gradle project. The phone and TV interfaces share one Android application. On first launch, add a provider or playlist that you are authorized to access. No account server is needed for a local provider.

## Development prerequisites

| Tool | Project setting |
| --- | --- |
| Gradle | 9.4.1 through [the wrapper](gradle/wrapper/gradle-wrapper.properties) |
| Gradle daemon | JDK 25, selected by [daemon criteria](gradle/gradle-daemon-jvm.properties) |
| Android Gradle plugin and Compose plugin | 9.2.1 and 2.3.21 |
| Java source and target compatibility | 17 |
| Android SDK | Compile and target 37, minimum 23 |
| Native tools | NDK 29.0.14206865 and CMake 3.22.1 |

Configure the SDK locally with Android Studio, `ANDROID_HOME` or an untracked `local.properties`. Use `./gradlew` on Unix systems or `gradlew.bat` on Windows. For a future development build, run `./gradlew assembleDebug` here. Use `./gradlew lintDebug testDebugUnitTest` for source and unit checks. Run instrumentation on a dedicated emulator or test device. Tests can change device settings and app state.

## Package and signing

- The application ID is `dev.mohamed.openiptv.community`. Debug and benchmark builds share `dev.mohamed.openiptv.community.debug`, so installing one can replace the other. The performance probe uses `.perfprobe`.
- The [Kotlin namespace](app/build.gradle.kts) remains `dev.mohamed.openiptv`. The Android plugin supplies the developer's debug key. Keep the same key for successive installs if you need to retain local data.
- Release signing is external. No distribution keystore, managed debug key or update feed is included. The built-in update check is disabled in every variant. An optional `-PopenIptvRevision=` value can identify a build with 12–16 lowercase hexadecimal characters. The default is `unknown`.

## Optional self-hosted sign-in

The [default resource file](app/src/main/res/values/openiptv_account.xml) disables account prompts, Settings sign-in and the callback activity. For a local debug setup, create `app/src/debug/res/values/local_accounts.xml` with the following overrides. Replace the reserved hosts with your own HTTPS endpoints. Keep this file out of Git.

```xml
<resources>
    <bool name="openiptv_account_enabled">true</bool>
    <string name="openiptv_account_oidc_issuer" translatable="false">https://identity.example.invalid/realms/openiptv</string>
    <string name="openiptv_account_api_base_url" translatable="false">https://catalog.example.invalid/account</string>
    <string name="openiptv_account_catalog_api_base_url" translatable="false">https://catalog.example.invalid</string>
</resources>
```

Use canonical HTTPS URLs without query strings or trailing slashes. The [identity setup](../catalog/services/account-service/README.md) uses `openiptv-mobile` with the exact callback `openiptv-community://oauth/callback` and `openiptv-tv` with device authorization. Keep the manifest, resources, realm and contract tests in sync if you change the callback. Mobile and TV clients must never hold confidential client secrets.

See [data handling](../PRIVACY.md) for the distinction between account connections and user-supplied media URLs. Some providers require cleartext HTTP. Prefer HTTPS whenever available.

## Test data

[Playback fixtures](app/src/androidTest/assets/README.md) use generated video, audio and subtitle samples. Keep fixture generation offline and free of provider recordings. The [host parser check](scripts/validate-native-title-parser-host.py) and regression scripts are optional development tools.

See the [license](LICENSE) and [copyright notice](NOTICE).
