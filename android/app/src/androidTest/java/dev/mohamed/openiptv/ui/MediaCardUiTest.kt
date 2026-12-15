package dev.mohamed.openiptv.ui

import android.util.Base64
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.mohamed.openiptv.domain.ContentType
import dev.mohamed.openiptv.domain.Episode
import dev.mohamed.openiptv.domain.MediaEntry
import dev.mohamed.openiptv.domain.Program
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class MediaCardUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun observedVideoQualityAppearsAsACompactArtworkBadge() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "movie:quality",
                        providerId = 1,
                        remoteId = "quality",
                        type = ContentType.MOVIE,
                        name = "4K-AR - Feature",
                        observedVideoWidth = 3_840,
                        observedVideoHeight = 2_160,
                        videoTrackObservedAt = 1L,
                        videoTrackVerificationScope = "MEDIA3_SELECTED_TRACK",
                    ),
                    onClick = {},
                    modifier = Modifier.width(180.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.VideoQualityBadge, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("4K", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun vipLiveCardUsesARestrainedBadgeAndCleanTitle() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "live:vip",
                        providerId = 1,
                        remoteId = "vip",
                        type = ContentType.LIVE,
                        name = "VIP: TNT SPORT 1 HD",
                    ),
                    onClick = {},
                    modifier = Modifier.width(240.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.VipBadge, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("VIP", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("TNT SPORT 1", useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithText("VIP: TNT SPORT 1 HD", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun qualityLookingTitleAloneDoesNotCreateABadge() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "movie:title-only-quality",
                        providerId = 1,
                        remoteId = "title-only-quality",
                        type = ContentType.MOVIE,
                        name = "4K UHD MAX - Feature",
                    ),
                    onClick = {},
                    modifier = Modifier.width(180.dp),
                )
            }
        }

        compose.onAllNodesWithTag(MediaCardTestTags.VideoQualityBadge, useUnmergedTree = true)
            .assertCountEquals(0)
    }

    @Test
    fun liveCardArtworkKeepsSixteenByNineRatio() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "live:aspect",
                        providerId = 1,
                        remoteId = "aspect",
                        type = ContentType.LIVE,
                        name = "Aspect News",
                    ),
                    onClick = {},
                    modifier = Modifier.width(320.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.Artwork, useUnmergedTree = true)
            .assertWidthIsEqualTo(320.dp)
            .assertHeightIsEqualTo(180.dp)
    }

    @Test
    fun movieCardArtworkKeepsPosterRatio() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "movie:aspect",
                        providerId = 1,
                        remoteId = "aspect",
                        type = ContentType.MOVIE,
                        name = "Aspect Movie",
                    ),
                    onClick = {},
                    modifier = Modifier.width(180.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.Artwork, useUnmergedTree = true)
            .assertWidthIsEqualTo(180.dp)
            .assertHeightIsEqualTo(270.dp)
    }

    @Test
    fun movieCardWithBackdropFallbackUsesLandscapeFrame() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "movie:backdrop-aspect",
                        providerId = 1,
                        remoteId = "backdrop-aspect",
                        type = ContentType.MOVIE,
                        name = "Backdrop Movie",
                        backdropUrl = "https://cdn.example.invalid/backdrop/movie.jpg",
                    ),
                    onClick = {},
                    modifier = Modifier.width(320.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.Artwork, useUnmergedTree = true)
            .assertWidthIsEqualTo(320.dp)
            .assertHeightIsEqualTo(180.dp)
    }

    @Test
    fun episodeCardArtworkKeepsLandscapeRatio() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "episode:aspect",
                        providerId = 1,
                        remoteId = "aspect",
                        type = ContentType.EPISODE,
                        name = "Aspect Episode",
                        logoUrl = "https://cdn.example.invalid/images/episode-still.jpg",
                    ),
                    onClick = {},
                    modifier = Modifier.width(320.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.Artwork, useUnmergedTree = true)
            .assertWidthIsEqualTo(320.dp)
            .assertHeightIsEqualTo(180.dp)
    }

    @Test
    fun tvMediaCardDetailsKeepStableHeightForLongTitles() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    Row {
                        MediaCard(
                            entry = MediaEntry(
                                id = "live:short-title",
                                providerId = 1,
                                remoteId = "short-title",
                                type = ContentType.LIVE,
                                name = "News",
                            ),
                            onClick = {},
                            modifier = Modifier.width(270.dp),
                        )
                        MediaCard(
                            entry = MediaEntry(
                                id = "live:long-title",
                                providerId = 1,
                                remoteId = "long-title",
                                type = ContentType.LIVE,
                                name = "International Documentary Channel Extra Long HD",
                            ),
                            onClick = {},
                            modifier = Modifier.width(270.dp),
                        )
                    }
                }
            }
        }

        val details = compose.onAllNodesWithTag(MediaCardTestTags.Details, useUnmergedTree = true)
        details.assertCountEquals(2)
        details[0].assertHeightIsEqualTo(80.dp)
        details[1].assertHeightIsEqualTo(80.dp)
    }

    @Test
    fun phoneMediaCardDetailsKeepStableHeightForLongTitles() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    Row {
                        MediaCard(
                            entry = MediaEntry(
                                id = "movie:short-title",
                                providerId = 1,
                                remoteId = "short-title",
                                type = ContentType.MOVIE,
                                name = "Film",
                            ),
                            onClick = {},
                            modifier = Modifier.width(180.dp),
                        )
                        MediaCard(
                            entry = MediaEntry(
                                id = "movie:long-title",
                                providerId = 1,
                                remoteId = "long-title",
                                type = ContentType.MOVIE,
                                name = "The Completely Overlong Film Title That Should Not Resize Cards",
                            ),
                            onClick = {},
                            modifier = Modifier.width(180.dp),
                        )
                    }
                }
            }
        }

        val details = compose.onAllNodesWithTag(MediaCardTestTags.Details, useUnmergedTree = true)
        details.assertCountEquals(2)
        details[0].assertHeightIsEqualTo(56.dp)
        details[1].assertHeightIsEqualTo(56.dp)
    }

    @Test
    fun liveFallbackUsesChannelMonogramWhenArtworkIsMissing() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "live:12",
                        providerId = 1,
                        remoteId = "12",
                        type = ContentType.LIVE,
                        name = "City News",
                        channelNumber = 12,
                    ),
                    onClick = {},
                    modifier = Modifier.width(260.dp).height(220.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ArtworkFallback, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("CN").assertIsDisplayed()
    }

    @Test
    fun narrowLiveFallbackKeepsChannelMonogramVisible() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "live:narrow",
                        providerId = 1,
                        remoteId = "narrow",
                        type = ContentType.LIVE,
                        name = "Tiny News",
                        channelNumber = 8,
                    ),
                    onClick = {},
                    modifier = Modifier.width(130.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ArtworkFallback, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("TN").assertIsDisplayed()
    }

    @Test
    fun movieFallbackUsesTitleInitialsWhenArtworkIsMissing() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "movie:1",
                        providerId = 1,
                        remoteId = "1",
                        type = ContentType.MOVIE,
                        name = "Angel Has Fallen",
                    ),
                    onClick = {},
                    modifier = Modifier.width(260.dp).height(220.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ArtworkFallback, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("AH").assertIsDisplayed()
    }

    @Test
    fun liveFallbackDoesNotDuplicateChannelNumberBadge() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "live:45",
                        providerId = 1,
                        remoteId = "45",
                        type = ContentType.LIVE,
                        name = "World News",
                        channelNumber = 45,
                    ),
                    onClick = {},
                    modifier = Modifier.width(260.dp).height(220.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ArtworkFallback, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("WN").assertIsDisplayed()
        compose.onAllNodesWithTag(MediaCardTestTags.ChannelBadge, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun liveCardShowsProgramProgressWhenProgramIsAvailable() {
        val now = System.currentTimeMillis()
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "live:12",
                        providerId = 1,
                        remoteId = "12",
                        type = ContentType.LIVE,
                        name = "City News",
                        channelNumber = 12,
                    ),
                    program = Program(
                        id = "program:1",
                        providerId = 1,
                        channelId = "12",
                        title = "Evening bulletin",
                        startAt = now - 30_000L,
                        endAt = now + 30_000L,
                    ),
                    onClick = {},
                    modifier = Modifier.width(260.dp).height(220.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ProgramProgress, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Evening bulletin").assertIsDisplayed()
    }

    @Test
    fun movieCardShowsResumeProgressWhenDurationIsKnown() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "movie:resume",
                        providerId = 1,
                        remoteId = "resume",
                        type = ContentType.MOVIE,
                        name = "Resume Movie",
                        resumePositionMs = 30 * 60_000L,
                        durationMs = 120 * 60_000L,
                    ),
                    onClick = {},
                    modifier = Modifier.width(180.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ResumeProgress, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("30m").assertIsDisplayed()
    }

    @Test
    fun movieCardHidesResumeProgressWhenDurationIsUnknown() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "movie:resume-no-duration",
                        providerId = 1,
                        remoteId = "resume-no-duration",
                        type = ContentType.MOVIE,
                        name = "Resume Movie",
                        resumePositionMs = 30 * 60_000L,
                    ),
                    onClick = {},
                    modifier = Modifier.width(180.dp),
                )
            }
        }

        compose.onAllNodesWithTag(MediaCardTestTags.ResumeProgress, useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText("30m").assertIsDisplayed()
    }

    @Test
    fun movieCardHidesResumeBadgeWhenKnownPositionIsNearComplete() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "movie:near-complete",
                        providerId = 1,
                        remoteId = "near-complete",
                        type = ContentType.MOVIE,
                        name = "Almost Done Movie",
                        resumePositionMs = 92 * 60_000L,
                        durationMs = 100 * 60_000L,
                    ),
                    onClick = {},
                    modifier = Modifier.width(180.dp),
                )
            }
        }

        compose.onAllNodesWithTag(MediaCardTestTags.ResumeProgress, useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("1h 32m").assertCountEquals(0)
    }

    @Test
    fun mediaCardAcceptsArtworkRequestHeaders() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "live:headers",
                        providerId = 1,
                        remoteId = "headers",
                        type = ContentType.LIVE,
                        name = "Header Protected Channel",
                        logoUrl = "https://cdn.example.invalid/logo.png",
                        headers = mapOf("User-Agent" to "Provider UA", "Referer" to "https://provider.example/"),
                    ),
                    onClick = {},
                    modifier = Modifier.width(260.dp).height(220.dp),
                )
            }
        }

        compose.onNodeWithText("Header Protected Channel").assertIsDisplayed()
        compose.onNodeWithTag(MediaCardTestTags.ArtworkFallback, useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithTag(MediaCardTestTags.ArtworkLoading, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun mediaCardShowsFallbackWhileRemoteArtworkLoads() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "movie:remote-loading",
                        providerId = 1,
                        remoteId = "remote-loading",
                        type = ContentType.MOVIE,
                        name = "Slow Poster",
                        logoUrl = "https://cdn.example.invalid/poster.png",
                    ),
                    onClick = {},
                    modifier = Modifier.width(180.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ArtworkFallback, useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithTag(MediaCardTestTags.ArtworkLoading, useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithText("SP").assertIsDisplayed()
    }

    @Test
    fun mediaCardTriesBackupArtworkBeforeFallback() {
        LocalArtworkServer().use { server ->
            compose.setContent {
                OpenIptvTheme(dynamic = false) {
                    MediaCard(
                        entry = MediaEntry(
                            id = "movie:backup-artwork",
                            providerId = 1,
                            remoteId = "backup-artwork",
                            type = ContentType.MOVIE,
                            name = "Backup Poster",
                            logoUrl = server.missingPosterUrl,
                            backdropUrl = server.backupArtworkUrl,
                        ),
                        onClick = {},
                        modifier = Modifier.width(180.dp),
                    )
                }
            }

            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithTag(MediaCardTestTags.ArtworkFallback, useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isEmpty() &&
                    compose.onAllNodesWithTag(MediaCardTestTags.ArtworkLoading, useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .isEmpty()
            }
            compose.onAllNodesWithTag(MediaCardTestTags.ArtworkFallback, useUnmergedTree = true).assertCountEquals(0)
            compose.onAllNodesWithContentDescription("Backup Poster", useUnmergedTree = true).assertCountEquals(0)
        }
    }

    @Test
    fun episodeThumbnailTriesSeriesBackdropWhenEpisodeImageFails() {
        LocalArtworkServer().use { server ->
            compose.setContent {
                OpenIptvTheme(dynamic = false) {
                    EpisodeThumbnail(
                        episode = Episode(
                            id = "episode:backup-artwork",
                            providerId = 1,
                            seriesRemoteId = "series:backup-artwork",
                            seasonNumber = 1,
                            episodeNumber = 4,
                            name = "Broken Episode",
                            streamUrl = "https://stream.example/episode.mp4",
                            imageUrl = server.missingPosterUrl,
                        ),
                        series = MediaEntry(
                            id = "series:backup-artwork",
                            providerId = 1,
                            remoteId = "backup-artwork",
                            type = ContentType.SERIES,
                            name = "Backup Series",
                            backdropUrl = server.backupArtworkUrl,
                        ),
                        modifier = Modifier.width(130.dp).height(72.dp),
                    )
                }
            }

            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithTag(MediaCardTestTags.EpisodeThumbnailFallback, useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isEmpty() &&
                    compose.onAllNodesWithTag(MediaCardTestTags.ArtworkLoading, useUnmergedTree = true)
                        .fetchSemanticsNodes()
                        .isEmpty()
            }
            compose.onAllNodesWithTag(MediaCardTestTags.EpisodeThumbnailFallback, useUnmergedTree = true).assertCountEquals(0)
            compose.onAllNodesWithContentDescription("Broken Episode", useUnmergedTree = true).assertCountEquals(0)
        }
    }

    @Test
    fun mediaCardSkipsPlaceholderArtworkUrl() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "live:placeholder",
                        providerId = 1,
                        remoteId = "placeholder",
                        type = ContentType.LIVE,
                        name = "Placeholder Channel",
                        logoUrl = "N/A",
                    ),
                    onClick = {},
                    modifier = Modifier.width(260.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ArtworkFallback, useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithTag(MediaCardTestTags.Artwork, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithContentDescription("Placeholder Channel", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun mediaCardSkipsUnsupportedArtworkScheme() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaCard(
                    entry = MediaEntry(
                        id = "live:unsupported-art",
                        providerId = 1,
                        remoteId = "unsupported-art",
                        type = ContentType.LIVE,
                        name = "Unsupported Artwork Channel",
                        logoUrl = "ftp://cdn.example/logo.png",
                    ),
                    onClick = {},
                    modifier = Modifier.width(260.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ArtworkFallback, useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Unsupported Artwork Channel", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun channelLogoFallbackUsesChannelMonogramWhenLogoIsMissing() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                ChannelLogo(
                    channel = MediaEntry(
                        id = "live:7",
                        providerId = 1,
                        remoteId = "7",
                        type = ContentType.LIVE,
                        name = "World Sports",
                        channelNumber = 7,
                    ),
                    modifier = Modifier.width(72.dp).height(72.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ChannelLogoFallback, useUnmergedTree = true)
            .assertIsDisplayed()
            .assertWidthIsEqualTo(72.dp)
            .assertHeightIsEqualTo(72.dp)
        compose.onNodeWithText("WS").assertIsDisplayed()
    }

    @Test
    fun guideSizedChannelLogoFallbackKeepsChannelMonogramVisible() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                ChannelLogo(
                    channel = MediaEntry(
                        id = "live:102",
                        providerId = 1,
                        remoteId = "102",
                        type = ContentType.LIVE,
                        name = "Guide Logo Channel",
                        channelNumber = 102,
                    ),
                    modifier = Modifier.width(52.dp).height(52.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ChannelLogoFallback, useUnmergedTree = true)
            .assertIsDisplayed()
            .assertWidthIsEqualTo(52.dp)
            .assertHeightIsEqualTo(52.dp)
        compose.onNodeWithText("GL").assertIsDisplayed()
    }

    @Test
    fun mediaBackdropUsesFallbackWhenArtworkIsMissing() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaBackdrop(
                    entry = MediaEntry(
                        id = "movie:backdrop-missing",
                        providerId = 1,
                        remoteId = "backdrop-missing",
                        type = ContentType.MOVIE,
                        name = "Missing Backdrop",
                    ),
                    modifier = Modifier.width(320.dp).height(180.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.BackdropArtwork, useUnmergedTree = true)
            .assertWidthIsEqualTo(320.dp)
            .assertHeightIsEqualTo(180.dp)
        compose.onNodeWithTag(MediaCardTestTags.ArtworkFallback, useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithText("MB").assertCountEquals(0)
    }

    @Test
    fun carouselBackdropShowsAnInitialsPlaceholderWhenArtworkIsMissing() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaBackdrop(
                    entry = MediaEntry(
                        id = "movie:toy-story",
                        providerId = 1,
                        remoteId = "toy-story",
                        type = ContentType.MOVIE,
                        name = "Toy Story 5",
                    ),
                    modifier = Modifier.width(291.dp).height(164.dp),
                    showFallbackMonogram = true,
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ArtworkFallback, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag(MediaCardTestTags.BackdropMonogram, useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("TS", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun mediaBackdropSkipsPlaceholderLogoUrl() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                MediaBackdrop(
                    entry = MediaEntry(
                        id = "live:backdrop-placeholder",
                        providerId = 1,
                        remoteId = "backdrop-placeholder",
                        type = ContentType.LIVE,
                        name = "Placeholder Backdrop",
                        logoUrl = "none",
                    ),
                    modifier = Modifier.width(320.dp).height(180.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.ArtworkFallback, useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithContentDescription("Placeholder Backdrop", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun episodeThumbnailFallbackUsesEpisodeNumberWhenArtworkIsMissing() {
        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                EpisodeThumbnail(
                    episode = Episode(
                        id = "episode:3",
                        providerId = 1,
                        seriesRemoteId = "series:1",
                        seasonNumber = 1,
                        episodeNumber = 3,
                        name = "Pilot",
                        streamUrl = "https://example.invalid/episode.mp4",
                    ),
                    series = MediaEntry(
                        id = "series:1",
                        providerId = 1,
                        remoteId = "1",
                        type = ContentType.SERIES,
                        name = "Example Show",
                    ),
                    modifier = Modifier.width(130.dp).height(72.dp),
                )
            }
        }

        compose.onNodeWithTag(MediaCardTestTags.EpisodeThumbnailFallback, useUnmergedTree = true)
            .assertIsDisplayed()
            .assertWidthIsEqualTo(130.dp)
            .assertHeightIsEqualTo(72.dp)
        compose.onNodeWithText("E3").assertIsDisplayed()
    }
}

private class LocalArtworkServer : AutoCloseable {
    private val running = AtomicBoolean(true)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val thread = Thread(::serve, "local-media-card-artwork-server")
    val missingPosterUrl: String = "http://127.0.0.1:${server.localPort}/missing-poster.png"
    val backupArtworkUrl: String = "http://127.0.0.1:${server.localPort}/backup-artwork.png"

    init {
        thread.start()
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        runCatching { thread.join(1_000L) }
    }

    private fun serve() {
        while (running.get()) {
            val socket = try {
                server.accept()
            } catch (_: SocketException) {
                return
            }
            runCatching { socket.use(::respond) }
        }
    }

    private fun respond(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        val requestLine = reader.readLine().orEmpty()
        while (reader.readLine()?.isNotBlank() == true) Unit
        val target = requestLine.split(' ').getOrNull(1).orEmpty()
        val path = URI.create("http://127.0.0.1$target").path
        if (path == "/backup-artwork.png") {
            writeResponse(
                socket,
                Base64.decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/p9sAAAAASUVORK5CYII=",
                    Base64.DEFAULT,
                ),
                "image/png",
            )
            return
        }
        writeResponse(socket, ByteArray(0), "text/plain", status = "404 Not Found")
    }

    private fun writeResponse(
        socket: Socket,
        body: ByteArray,
        contentType: String,
        status: String = "200 OK",
    ) {
        val headers = (
            "HTTP/1.1 $status\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Connection: close\r\n" +
                "\r\n"
            ).toByteArray(Charsets.UTF_8)
        val output = socket.getOutputStream()
        output.write(headers)
        output.write(body)
        output.flush()
    }
}
