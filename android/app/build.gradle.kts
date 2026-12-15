plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// This checkout is intentionally shared with Windows. Kotlin incremental
// caches contain absolute paths, so WSL writes into a separate build tree and
// never leaves Linux paths in Android Studio's normal app/build directory.
if (providers.environmentVariable("WSL_DISTRO_NAME").isPresent) {
    layout.buildDirectory.set(rootProject.layout.projectDirectory.dir(".wsl-build/app"))
}

// Use the Android plugin’s developer debug keystore. Release signing is external.
val telemetryRevision = providers.gradleProperty("openIptvRevision").orElse("unknown").map {
    it.takeIf { sha -> sha.matches(Regex("[0-9a-f]{12,16}")) } ?: "unknown"
}

android {
    namespace = "dev.mohamed.openiptv"
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "dev.mohamed.openiptv.community"
        minSdk = 23
        targetSdk = 37
        versionCode = providers.gradleProperty("openIptvVersionCode").orNull?.toIntOrNull() ?: 2
        versionName = providers.gradleProperty("openIptvVersionName").orNull ?: "0.2.0"
        buildConfigField("String", "TELEMETRY_REVISION", "\"${telemetryRevision.get()}\"")
        buildConfigField("String", "UPDATE_MANIFEST_URL", "\"\"")
        buildConfigField("boolean", "UPDATE_CHECK_ENABLED", "false")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
        ndk {
            abiFilters += setOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=c++_static"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        create("benchmark") {
            initWith(getByName("release"))
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-benchmark"
            signingConfig = signingConfigs.getByName("debug")
            isProfileable = true
            matchingFallbacks += listOf("release")
        }
        // Synthetic parser/presentation measurements must never replace the signed-in app.
        create("performanceProbe") {
            initWith(getByName("release"))
            applicationIdSuffix = ".perfprobe"
            versionNameSuffix = "-perfprobe"
            signingConfig = signingConfigs.getByName("debug")
            isProfileable = true
            proguardFiles("src/performanceProbe/proguard-rules.pro")
            matchingFallbacks += listOf("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions {
        managedDevices {
            localDevices {
                create("managedPhoneApi36") {
                    device = "Pixel 2"
                    sdkVersion = 36
                    sdkExtensionVersion = 18
                    systemImageSource = "google_apis_playstore"
                    testedAbi = "x86_64"
                }
            }
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging.resources.excludes += setOf(
        "/META-INF/{AL2.0,LGPL2.1}",
        "META-INF/DEPENDENCIES",
        "META-INF/LICENSE*",
        "META-INF/NOTICE*",
    )
}

dependencies {
    implementation("com.google.zxing:core:3.5.3")

    val composeBom = platform("androidx.compose:compose-bom:2026.06.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.core:core-splashscreen:1.2.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    implementation("androidx.work:work-runtime-ktx:2.11.2")

    val media3 = "1.10.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-exoplayer-smoothstreaming:$media3")
    implementation("androidx.media3:media3-exoplayer-rtsp:$media3")
    implementation("androidx.media3:media3-extractor:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-session:$media3")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:logging-interceptor:4.12.0")
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.3.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.4.0-rc01")
}
