package dev.mohamed.openiptv.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppReleaseTest {
    @Test
    fun manifestParsingBuildsSameOriginAPKURLAndUsesVersionCode() {
        val release = parseAppRelease(
            rawManifest = validManifest,
            manifestUrl = "https://catalog.example.invalid/v1/app/releases/latest",
            expectedApplicationId = "dev.mohamed.openiptv.community",
        )

        assertEquals("1.2.3", release.versionName)
        assertEquals(123L, release.versionCode)
        assertEquals(
            "https://catalog.example.invalid/v1/app/releases/OpenIPTV-1.2.3.apk",
            release.apkDownloadUrl,
        )
        assertTrue(isNewerAppRelease(release, installedVersionCode = 122))
        assertFalse(isNewerAppRelease(release, installedVersionCode = 123))
        assertFalse(isNewerAppRelease(release, installedVersionCode = 124))
    }

    @Test
    fun manifestParsingRejectsWrongApplicationAndUnsafeMetadata() {
        val invalidManifests = listOf(
            validManifest.replace("dev.mohamed.openiptv.community", "example.other"),
            validManifest.replace("OpenIPTV-1.2.3.apk", "../OpenIPTV-1.2.3.apk"),
            validManifest.replace("\"versionCode\": 123", "\"versionCode\": 0"),
            validManifest.replace("\"size\": 73400320", "\"size\": 0"),
            validManifest.replace("a".repeat(64), "abcd"),
        )

        invalidManifests.forEach { manifest ->
            assertTrue(
                runCatching {
                    parseAppRelease(
                        rawManifest = manifest,
                        manifestUrl = "https://catalog.example.invalid/v1/app/releases/latest",
                        expectedApplicationId = "dev.mohamed.openiptv.community",
                    )
                }.isFailure,
            )
        }
    }

    @Test
    fun signingCertificateVerificationRequiresAnOverlap() {
        val current = byteArrayOf(1, 2, 3)
        val rotated = byteArrayOf(4, 5, 6)

        assertTrue(signingCertificateSetsOverlap(listOf(current), listOf(rotated, current.copyOf())))
        assertFalse(signingCertificateSetsOverlap(listOf(current), listOf(rotated)))
        assertFalse(signingCertificateSetsOverlap(emptyList(), listOf(current)))
    }

    @Test
    fun releaseSizeFormattingStaysCompact() {
        assertEquals("8.0 MB", formatAppReleaseSize(8L * 1024L * 1024L))
        assertEquals("75 MB", formatAppReleaseSize(75L * 1024L * 1024L))
    }

    private companion object {
        val validManifest = """
            {
              "schemaVersion": 1,
              "applicationId": "dev.mohamed.openiptv.community",
              "versionName": "1.2.3",
              "versionCode": 123,
              "tag": "v1.2.3",
              "commit": "0123456789abcdef0123456789abcdef01234567",
              "publishedAt": "2026-08-17T12:00:00Z",
              "apk": {
                "file": "OpenIPTV-1.2.3.apk",
                "sha256": "${"a".repeat(64)}",
                "size": 73400320
              }
            }
        """.trimIndent()
    }
}
