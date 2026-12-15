package dev.mohamed.openiptv.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.util.Log
import dev.mohamed.openiptv.BuildConfig
import dev.mohamed.openiptv.network.HttpClient
import dev.mohamed.openiptv.network.awaitCancellableResponseBody
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

internal sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data class Available(val release: AppRelease) : AppUpdateState
    data class Downloading(val release: AppRelease, val progressPercent: Int) : AppUpdateState
    data class PermissionRequired(val update: DownloadedAppUpdate) : AppUpdateState
    data class Failed(val release: AppRelease, val message: String) : AppUpdateState
}

internal data class DownloadedAppUpdate(
    val release: AppRelease,
    val file: File,
)

internal class AppUpdateManager(
    context: Context,
    http: HttpClient,
    private val manifestUrl: String = BuildConfig.UPDATE_MANIFEST_URL,
    private val installedVersionCode: Long = BuildConfig.VERSION_CODE.toLong(),
    private val expectedApplicationId: String = BuildConfig.APPLICATION_ID,
    private val enabled: Boolean = BuildConfig.UPDATE_CHECK_ENABLED,
) {
    private val appContext = context.applicationContext
    private val manifestClient: OkHttpClient = http.client.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()
    private val apkClient: OkHttpClient = http.client.newBuilder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.MINUTES)
        .callTimeout(20, TimeUnit.MINUTES)
        .build()
    private val _state = MutableStateFlow<AppUpdateState>(AppUpdateState.Idle)
    val state: StateFlow<AppUpdateState> = _state

    private var checkStarted = false

    suspend fun checkForUpdate() {
        if (!enabled || !claimUpdateCheck()) return
        try {
            val manifest = fetchManifest()
            val release = parseAppRelease(manifest, manifestUrl, expectedApplicationId)
            if (isNewerAppRelease(release, installedVersionCode)) {
                _state.value = AppUpdateState.Available(release)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.i(LOG_TAG, "App update check unavailable (${error.javaClass.simpleName})")
        }
    }

    suspend fun download(release: AppRelease): DownloadedAppUpdate? = withContext(Dispatchers.IO) {
        _state.value = AppUpdateState.Downloading(release, progressPercent = 0)
        var partialFile: File? = null
        var finalFile: File? = null
        try {
            val directory = File(appContext.cacheDir, UPDATE_CACHE_DIRECTORY)
            if ((!directory.exists() && !directory.mkdirs()) || !directory.isDirectory) {
                throw IOException("Unable to create update cache")
            }
            partialFile = File(directory, "OpenIPTV-${release.versionCode}.apk.partial")
            finalFile = File(directory, "OpenIPTV-${release.versionCode}.apk")
            if (partialFile.exists() && !partialFile.delete()) {
                throw IOException("Unable to replace partial update")
            }

            downloadAPK(release, partialFile)
            if (finalFile.exists() && !finalFile.delete()) {
                throw IOException("Unable to replace cached update")
            }
            if (!partialFile.renameTo(finalFile)) {
                throw IOException("Unable to publish downloaded update")
            }
            verifyDownloadedAPK(finalFile, release)
            DownloadedAppUpdate(release, finalFile)
        } catch (cancelled: CancellationException) {
            partialFile?.delete()
            if ((_state.value as? AppUpdateState.Downloading)?.release?.versionCode == release.versionCode) {
                _state.value = AppUpdateState.Available(release)
            }
            throw cancelled
        } catch (error: Exception) {
            partialFile?.delete()
            finalFile?.delete()
            Log.w(LOG_TAG, "App update download failed (${error.javaClass.simpleName})")
            _state.value = AppUpdateState.Failed(
                release = release,
                message = if (error is AppUpdateVerificationException) {
                    "The downloaded update could not be verified, so it was not opened."
                } else {
                    "The update could not be downloaded. Check your connection and try again."
                },
            )
            null
        }
    }

    fun requireInstallPermission(update: DownloadedAppUpdate) {
        _state.value = AppUpdateState.PermissionRequired(update)
    }

    fun installPermissionNotGranted(update: DownloadedAppUpdate) {
        _state.value = AppUpdateState.PermissionRequired(update)
    }

    fun installLaunchFailed(update: DownloadedAppUpdate) {
        update.file.delete()
        _state.value = AppUpdateState.Failed(
            release = update.release,
            message = "Android could not open the package installer for this update.",
        )
    }

    fun markInstallLaunched() {
        _state.value = AppUpdateState.Idle
    }

    fun dismiss() {
        (_state.value as? AppUpdateState.PermissionRequired)?.update?.file?.delete()
        _state.value = AppUpdateState.Idle
    }

    private fun claimUpdateCheck(): Boolean = synchronized(this) {
        if (checkStarted) return@synchronized false
        checkStarted = true
        true
    }

    private suspend fun fetchManifest(): String {
        val request = Request.Builder()
            .url(manifestUrl)
            .header("Accept", "application/json")
            .header("User-Agent", updateUserAgent())
            .build()
        return manifestClient.newCall(request).awaitCancellableResponseBody { response ->
            if (!response.isSuccessful) throw IOException("Update manifest HTTP ${response.code}")
            val body = response.body ?: throw IOException("Empty update manifest")
            val advertisedLength = body.contentLength()
            if (advertisedLength > MAXIMUM_APP_RELEASE_MANIFEST_BYTES) {
                throw IOException("Update manifest is too large")
            }
            val bytes = body.bytes()
            if (bytes.isEmpty() || bytes.size > MAXIMUM_APP_RELEASE_MANIFEST_BYTES) {
                throw IOException("Update manifest has an invalid size")
            }
            bytes.toString(Charsets.UTF_8)
        }
    }

    private suspend fun downloadAPK(release: AppRelease, destination: File) {
        val expectedURL = release.apkDownloadUrl.toHttpUrl()
        val request = Request.Builder()
            .url(expectedURL)
            .header("Accept", "application/vnd.android.package-archive")
            .header("Accept-Encoding", "identity")
            .header("User-Agent", updateUserAgent())
            .build()
        apkClient.newCall(request).awaitCancellableResponseBody { response ->
            if (!response.isSuccessful) throw IOException("Update APK HTTP ${response.code}")
            val responseURL = response.request.url
            if (!responseURL.isHttps || responseURL.host != expectedURL.host || responseURL.port != expectedURL.port) {
                throw AppUpdateVerificationException("APK download left the trusted origin")
            }
            val body = response.body ?: throw IOException("Empty update APK")
            val advertisedLength = body.contentLength()
            if (advertisedLength >= 0L && advertisedLength != release.apkSize) {
                throw AppUpdateVerificationException("APK length does not match manifest")
            }

            val digest = MessageDigest.getInstance("SHA-256")
            var received = 0L
            var lastProgress = -1
            body.byteStream().use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        received += count
                        if (received > release.apkSize) {
                            throw AppUpdateVerificationException("APK exceeds manifest size")
                        }
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        val progress = ((received * 100L) / release.apkSize).toInt().coerceIn(0, 100)
                        if (progress != lastProgress) {
                            lastProgress = progress
                            _state.value = AppUpdateState.Downloading(release, progress)
                        }
                    }
                    output.fd.sync()
                }
            }
            if (received != release.apkSize) {
                throw AppUpdateVerificationException("APK size does not match manifest")
            }
            val expectedDigest = release.apkSha256.hexToBytes()
            if (!MessageDigest.isEqual(digest.digest(), expectedDigest)) {
                throw AppUpdateVerificationException("APK checksum does not match manifest")
            }
        }
    }

    private fun verifyDownloadedAPK(file: File, release: AppRelease) {
        val packageManager = appContext.packageManager
        val candidate = packageManager.archivePackageInfo(file)
            ?: throw AppUpdateVerificationException("APK package metadata is unavailable")
        if (candidate.packageName != expectedApplicationId) {
            throw AppUpdateVerificationException("APK package name does not match")
        }
        if (candidate.longVersionCodeCompat() != release.versionCode) {
            throw AppUpdateVerificationException("APK version does not match manifest")
        }
        val installed = packageManager.installedPackageInfo(expectedApplicationId)
        if (!signingCertificateSetsOverlap(installed.signingCertificates(), candidate.signingCertificates())) {
            throw AppUpdateVerificationException("APK signing certificate does not match")
        }
    }

    private fun updateUserAgent(): String = "OpenIPTV/${BuildConfig.VERSION_NAME} Android updater"

    companion object {
        private const val LOG_TAG = "OpenIPTV/Update"
        private const val UPDATE_CACHE_DIRECTORY = "app-updates"
    }
}

private class AppUpdateVerificationException(message: String) : IOException(message)

@Suppress("DEPRECATION")
private fun PackageManager.archivePackageInfo(file: File): PackageInfo? {
    val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        PackageManager.GET_SIGNING_CERTIFICATES
    } else {
        PackageManager.GET_SIGNATURES
    }
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
    } else {
        getPackageArchiveInfo(file.absolutePath, flags)
    }
}

@Suppress("DEPRECATION")
private fun PackageManager.installedPackageInfo(applicationId: String): PackageInfo {
    val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        PackageManager.GET_SIGNING_CERTIFICATES
    } else {
        PackageManager.GET_SIGNATURES
    }
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        getPackageInfo(applicationId, PackageManager.PackageInfoFlags.of(flags.toLong()))
    } else {
        getPackageInfo(applicationId, flags)
    }
}

@Suppress("DEPRECATION")
private fun PackageInfo.longVersionCodeCompat(): Long =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) longVersionCode else versionCode.toLong()

@Suppress("DEPRECATION")
private fun PackageInfo.signingCertificates(): List<ByteArray> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
        return signatures?.map(Signature::toByteArray).orEmpty()
    }
    val details = signingInfo ?: return emptyList()
    val signatures = if (details.hasMultipleSigners()) {
        details.apkContentsSigners
    } else {
        details.signingCertificateHistory
    }
    return signatures?.map(Signature::toByteArray).orEmpty()
}

internal fun signingCertificateSetsOverlap(
    installed: List<ByteArray>,
    candidate: List<ByteArray>,
): Boolean = installed.isNotEmpty() && candidate.isNotEmpty() && installed.any { installedCertificate ->
    candidate.any { candidateCertificate ->
        MessageDigest.isEqual(installedCertificate, candidateCertificate)
    }
}

private fun String.hexToBytes(): ByteArray {
    require(length % 2 == 0)
    return ByteArray(length / 2) { index ->
        substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }
}
