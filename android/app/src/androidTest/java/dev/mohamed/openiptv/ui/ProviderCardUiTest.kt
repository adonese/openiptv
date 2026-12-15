package dev.mohamed.openiptv.ui

import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyPress
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mohamed.openiptv.domain.ProviderProfile
import dev.mohamed.openiptv.domain.ProviderType
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProviderCardUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun phoneProviderCardKeepsActionsAccessibleWithLongStatus() {
        val provider = ProviderProfile(
            id = 42L,
            name = "A very long IPTV provider name that should never push actions away",
            type = ProviderType.XTREAM,
            serverUrl = "https://provider.example.test/player_api.php?username=demo&password=secret",
            lastSyncError = "Connection timed out while loading a very large catalog from the provider endpoint",
        )
        val syncClicks = AtomicInteger()
        val editClicks = AtomicInteger()
        val deleteClicks = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(280.dp)) {
                        ProviderCard(
                            provider = provider,
                            onSync = { syncClicks.incrementAndGet() },
                            onEdit = { editClicks.incrementAndGet() },
                            onDelete = { deleteClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(ProviderCardTestTags.Name).assertIsDisplayed()
        compose.onNodeWithTag(ProviderCardTestTags.Status).assertIsDisplayed()
        compose.onNodeWithTag(ProviderCardTestTags.SyncAction).assertIsDisplayed().performClick()
        compose.onNodeWithTag(ProviderCardTestTags.EditAction).assertIsDisplayed().performClick()
        compose.onNodeWithTag(ProviderCardTestTags.DeleteAction).assertIsDisplayed().performClick()
        compose.onNodeWithTag(ProviderCardTestTags.DeleteDialog).assertIsDisplayed()
        compose.onNodeWithTag(ProviderCardTestTags.DeleteCancel).performClick()
        compose.onAllNodesWithTag(ProviderCardTestTags.DeleteDialog).assertCountEquals(0)
        compose.onNodeWithTag(ProviderCardTestTags.DeleteAction).performClick()
        compose.onNodeWithTag(ProviderCardTestTags.DeleteConfirm).performClick()

        assertEquals(1, syncClicks.get())
        assertEquals(1, editClicks.get())
        assertEquals(1, deleteClicks.get())
    }

    @Test
    fun tvProviderCardKeepsTypeChipAndActionsClickable() {
        val provider = ProviderProfile(
            id = 7L,
            name = "Living Room Provider",
            type = ProviderType.M3U,
            playlistUrl = "https://lists.example.test/live/channels.m3u8",
        )
        val syncClicks = AtomicInteger()
        val editClicks = AtomicInteger()
        val deleteClicks = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(900.dp)) {
                        ProviderCard(
                            provider = provider,
                            onSync = { syncClicks.incrementAndGet() },
                            onEdit = { editClicks.incrementAndGet() },
                            onDelete = { deleteClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(ProviderCardTestTags.ActionsRow).assertIsDisplayed()
        compose.onNodeWithTag(ProviderCardTestTags.TypeChip).assertIsDisplayed().performClick()
        compose.onNodeWithTag(ProviderCardTestTags.SyncAction).assertIsDisplayed().performClick()
        compose.onNodeWithTag(ProviderCardTestTags.EditAction).assertIsDisplayed().performClick()
        compose.onNodeWithTag(ProviderCardTestTags.DeleteAction).assertIsDisplayed().performClick()
        compose.onNodeWithTag(ProviderCardTestTags.DeleteDialog).assertIsDisplayed()

        assertEquals(0, deleteClicks.get())

        compose.onNodeWithTag(ProviderCardTestTags.DeleteConfirm).performClick()

        assertEquals(1, syncClicks.get())
        assertEquals(2, editClicks.get())
        assertEquals(1, deleteClicks.get())
    }

    @Test
    fun providerCardRedactsCredentialsInSyncErrors() {
        val provider = ProviderProfile(
            id = 9L,
            name = "Private Provider",
            type = ProviderType.XTREAM,
            serverUrl = "https://provider.example.test",
            lastSyncError = "HTTP 401 for https://provider.example.test/player_api.php?username=demo&password=secret",
        )

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Phone) {
                    KeepScreenOnForTest()
                    Box(Modifier.width(360.dp)) {
                        ProviderCard(
                            provider = provider,
                            onSync = {},
                            onEdit = {},
                            onDelete = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithText(
            "Last sync failed. Access was refused. Check the provider's sign-in details.",
        ).assertIsDisplayed()
        compose.onAllNodesWithText("secret", substring = true).assertCountEquals(0)
        compose.onAllNodesWithTag(ProviderCardTestTags.Status).assertCountEquals(1)
    }

    @Test
    fun tvProviderDeleteDialogConsumesModalEscapingKeys() {
        val provider = ProviderProfile(
            id = 8L,
            name = "Shortcut Safe Provider",
            type = ProviderType.XTREAM,
            serverUrl = "https://provider.example.test",
        )
        val bubbledKeyCount = AtomicInteger()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(
                        Modifier
                            .width(900.dp)
                            .onKeyEvent {
                                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN) {
                                    bubbledKeyCount.incrementAndGet()
                                }
                                false
                            },
                    ) {
                        ProviderCard(
                            provider = provider,
                            onSync = {},
                            onEdit = {},
                            onDelete = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(ProviderCardTestTags.DeleteAction).performClick()
        compose.onNodeWithTag(ProviderCardTestTags.DeleteDialog).assertIsDisplayed()
        compose.onNodeWithTag(ProviderCardTestTags.DeleteCancel).assertIsFocused()
        tvModalEscapingKeyCodes.forEach { keyCode ->
            compose.onNodeWithTag(ProviderCardTestTags.DeleteDialog).performKeyPress(nativeKeyEvent(keyCode))
        }
        compose.waitForIdle()

        compose.onNodeWithTag(ProviderCardTestTags.DeleteDialog).assertIsDisplayed()
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun tvProviderDeleteDialogContainsDeviceRemoteActions() {
        val provider = ProviderProfile(
            id = 8L,
            name = "Shortcut Safe Provider",
            type = ProviderType.XTREAM,
            serverUrl = "https://provider.example.test",
        )
        val deleteClicks = AtomicInteger()
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(
                        Modifier
                            .width(900.dp)
                            .onKeyEvent {
                                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                                    bubbledKeyCount.incrementAndGet()
                                }
                                false
                            },
                    ) {
                        ProviderCard(
                            provider = provider,
                            onSync = {},
                            onEdit = {},
                            onDelete = { deleteClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(ProviderCardTestTags.DeleteAction).performClick()
        compose.onNodeWithTag(ProviderCardTestTags.DeleteDialog).assertIsDisplayed()
        compose.onNodeWithTag(ProviderCardTestTags.DeleteCancel).assertIsFocused()
        tvModalDeviceRemoteKeyCodes.forEach { keyCode -> remote.pressKey(keyCode, compose) }

        compose.onNodeWithTag(ProviderCardTestTags.DeleteDialog).assertIsDisplayed()
        assertEquals(0, deleteClicks.get())
        assertEquals(0, bubbledKeyCount.get())

        remote.pressKey(NativeKeyEvent.KEYCODE_DPAD_CENTER, compose)

        compose.onAllNodesWithTag(ProviderCardTestTags.DeleteDialog).assertCountEquals(0)
        assertEquals(0, deleteClicks.get())
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun tvProviderDeleteDialogContainsDeviceRemoteDpadKeys() {
        val provider = ProviderProfile(
            id = 8L,
            name = "Shortcut Safe Provider",
            type = ProviderType.XTREAM,
            serverUrl = "https://provider.example.test",
        )
        val deleteClicks = AtomicInteger()
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(
                        Modifier
                            .width(900.dp)
                            .onKeyEvent {
                                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                                    bubbledKeyCount.incrementAndGet()
                                }
                                false
                            },
                    ) {
                        ProviderCard(
                            provider = provider,
                            onSync = {},
                            onEdit = {},
                            onDelete = { deleteClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(ProviderCardTestTags.DeleteAction).performClick()
        compose.onNodeWithTag(ProviderCardTestTags.DeleteDialog).assertIsDisplayed()
        tvModalDirectionalDeviceRemoteKeyCodes.forEach { keyCode -> remote.pressKey(keyCode, compose) }

        compose.onNodeWithTag(ProviderCardTestTags.DeleteDialog).assertIsDisplayed()
        assertEquals(0, deleteClicks.get())
        assertEquals(0, bubbledKeyCount.get())
    }

    @Test
    fun tvProviderDeleteDialogDeviceBackDismissesWithoutDeleting() {
        val provider = ProviderProfile(
            id = 8L,
            name = "Shortcut Safe Provider",
            type = ProviderType.XTREAM,
            serverUrl = "https://provider.example.test",
        )
        val deleteClicks = AtomicInteger()
        val bubbledKeyCount = AtomicInteger()
        val remote = DeviceRemote.create()

        compose.setContent {
            OpenIptvTheme(dynamic = false) {
                CompositionLocalProvider(LocalAppDeviceClass provides AppDeviceClass.Television) {
                    KeepScreenOnForTest()
                    Box(
                        Modifier
                            .width(900.dp)
                            .onKeyEvent {
                                if (it.nativeKeyEvent.action == NativeKeyEvent.ACTION_DOWN || it.nativeKeyEvent.action == NativeKeyEvent.ACTION_UP) {
                                    bubbledKeyCount.incrementAndGet()
                                }
                                false
                            },
                    ) {
                        ProviderCard(
                            provider = provider,
                            onSync = {},
                            onEdit = {},
                            onDelete = { deleteClicks.incrementAndGet() },
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag(ProviderCardTestTags.DeleteAction).performClick()
        compose.onNodeWithTag(ProviderCardTestTags.DeleteDialog).assertIsDisplayed()
        remote.pressKey(NativeKeyEvent.KEYCODE_BACK, compose)

        compose.onAllNodesWithTag(ProviderCardTestTags.DeleteDialog).assertCountEquals(0)
        assertEquals(0, deleteClicks.get())
        assertEquals(0, bubbledKeyCount.get())
    }
}
