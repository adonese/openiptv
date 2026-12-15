package dev.mohamed.openiptv.update

import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

internal const val APP_RELEASE_SCHEMA_VERSION = 1
internal const val MAXIMUM_APP_RELEASE_MANIFEST_BYTES = 64 * 1024L
internal const val MAXIMUM_APP_RELEASE_APK_BYTES = 1024L * 1024L * 1024L

private val versionTokenPattern = Regex("^[0-9A-Za-z][0-9A-Za-z._+-]{0,63}$")
private val releaseTagPattern = Regex("^[0-9A-Za-z][0-9A-Za-z._+-]{0,127}$")
private val releaseCommitPattern = Regex("^[0-9a-fA-F]{7,64}$")
private val releasePublishedAtPattern = Regex("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z$")
private val sha256Pattern = Regex("^[0-9a-fA-F]{64}$")

internal data class AppRelease(
    val applicationId: String,
    val versionName: String,
    val versionCode: Long,
    val tag: String,
    val publishedAt: String,
    val apkFile: String,
    val apkSha256: String,
    val apkSize: Long,
    val apkDownloadUrl: String,
)

internal fun parseAppRelease(
    rawManifest: String,
    manifestUrl: String,
    expectedApplicationId: String,
): AppRelease {
    val root = JSONObject(rawManifest)
    require(root.getInt("schemaVersion") == APP_RELEASE_SCHEMA_VERSION) {
        "Unsupported app release schema"
    }
    val applicationId = root.getString("applicationId")
    require(applicationId == expectedApplicationId) { "Unexpected application id" }

    val versionName = root.getString("versionName")
    require(versionTokenPattern.matches(versionName)) { "Invalid version name" }
    val versionCode = root.getLong("versionCode")
    require(versionCode in 1..2_100_000_000L) { "Invalid version code" }
    val tag = root.getString("tag")
    require(releaseTagPattern.matches(tag)) { "Invalid release tag" }
    require(releaseCommitPattern.matches(root.getString("commit"))) { "Invalid release commit" }
    val publishedAt = root.getString("publishedAt")
    require(releasePublishedAtPattern.matches(publishedAt)) { "Invalid publication time" }

    val apk = root.getJSONObject("apk")
    val apkFile = apk.getString("file")
    require(apkFile == "OpenIPTV-$versionName.apk") { "Invalid APK filename" }
    val apkSha256 = apk.getString("sha256")
    require(sha256Pattern.matches(apkSha256)) { "Invalid APK checksum" }
    val apkSize = apk.getLong("size")
    require(apkSize in 1..MAXIMUM_APP_RELEASE_APK_BYTES) { "Invalid APK size" }

    val endpoint = manifestUrl.toHttpUrl()
    require(endpoint.isHttps && endpoint.username.isEmpty() && endpoint.password.isEmpty()) {
        "Update endpoint must use credential-free HTTPS"
    }
    val download = requireNotNull(endpoint.resolve(apkFile)) { "Invalid APK URL" }
    require(
        download.isHttps &&
            download.host == endpoint.host &&
            download.port == endpoint.port &&
            download.username.isEmpty() &&
            download.password.isEmpty(),
    ) {
        "APK URL must use the update endpoint origin"
    }

    return AppRelease(
        applicationId = applicationId,
        versionName = versionName,
        versionCode = versionCode,
        tag = tag,
        publishedAt = publishedAt,
        apkFile = apkFile,
        apkSha256 = apkSha256.lowercase(Locale.US),
        apkSize = apkSize,
        apkDownloadUrl = download.toString(),
    )
}

internal fun isNewerAppRelease(release: AppRelease, installedVersionCode: Long): Boolean =
    release.versionCode > installedVersionCode

internal fun formatAppReleaseSize(size: Long): String {
    val mebibytes = size.toDouble() / (1024.0 * 1024.0)
    return if (mebibytes >= 10.0) {
        String.format(Locale.US, "%.0f MB", mebibytes)
    } else {
        String.format(Locale.US, "%.1f MB", mebibytes)
    }
}
