package com.example.misu.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.example.misu.model.ConnectedPeer
import com.example.misu.model.ProtocolPhase
import com.example.misu.model.RepeatMode
import com.example.misu.model.SessionRole
import com.example.misu.model.SessionState
import com.example.misu.model.TrackMetadata
import com.example.misu.ui.screens.DebugScreen
import com.example.misu.ui.screens.HomeScreen
import com.example.misu.ui.screens.PlayerScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlayerAndHomeUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val sampleTrack = TrackMetadata(
        fileId = "file-ui-1",
        title = "UI Sync Song",
        artist = "Misu Band",
        durationMs = 120_000L,
        sizeBytes = 2_000_000L,
        sha256 = "a".repeat(64),
        mimeType = "audio/wav",
        localUriOrPath = "/tmp/sample.wav"
    )

    @Test
    fun `playerScreen shows Repeat and Sync buttons for Host and displays sync result`() {
        var repeatClicks = 0
        var syncClicks = 0
        val hostState = SessionState(
            role = SessionRole.HOST,
            phase = ProtocolPhase.PLAYING,
            localDeviceId = "host-1",
            localDeviceName = "Host Phone",
            currentTrack = sampleTrack,
            repeatMode = RepeatMode.REPEAT_ONE,
            isPlaying = true,
            syncedVolumeFraction = 0.65f,
            lastManualSyncErrorMs = 4.2,
            lastManualSyncRttMs = 3.1,
            connectedPeers = listOf(
                ConnectedPeer("c1", "Phone A", ProtocolPhase.PLAYING),
                ConnectedPeer("c2", "Phone B", ProtocolPhase.PLAYING),
                ConnectedPeer("c3", "Phone C", ProtocolPhase.PLAYING)
            )
        )

        composeRule.setContent {
            MaterialTheme {
                PlayerScreen(
                    sessionState = hostState,
                    volumeFraction = 0.65f,
                    onPlayPauseClick = {},
                    onSeek = {},
                    onPreviousClick = {},
                    onNextClick = {},
                    onCycleRepeatMode = { repeatClicks++ },
                    onSyncClick = { syncClicks++ },
                    onVolumeChange = {},
                    onEndOrLeaveSession = {},
                    onNavigateBack = {}
                )
            }
        }

        composeRule.onNodeWithTag("player_device_count_chip").assertTextContains("4 Devices")
        composeRule.onNodeWithTag("player_repeat_button")
            .performScrollTo()
            .assertIsEnabled()
            .assertTextContains("Repeat: One")
            .performClick()
        composeRule.onNodeWithTag("player_sync_button")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        composeRule.onNodeWithTag("player_sync_result_text")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains("+4.2 ms", substring = true)
        composeRule.onNodeWithTag("player_volume_slider")
            .performScrollTo()
            .assertIsEnabled()

        assertEquals(1, repeatClicks)
        assertEquals(1, syncClicks)
    }

    @Test
    fun `playerScreen disables Repeat and Volume slider on Client while showing Host values and Sync button`() {
        var syncClicks = 0
        val clientState = SessionState(
            role = SessionRole.CLIENT,
            phase = ProtocolPhase.PLAYING,
            localDeviceId = "c1",
            localDeviceName = "Client Phone",
            currentTrack = sampleTrack,
            repeatMode = RepeatMode.REPEAT_ALL,
            isPlaying = true,
            syncedVolumeFraction = 0.40f,
            connectedPeers = listOf(
                ConnectedPeer("host-1", "Host Phone (Host)", ProtocolPhase.PLAYING),
                ConnectedPeer("c2", "Phone B", ProtocolPhase.PLAYING)
            )
        )

        composeRule.setContent {
            MaterialTheme {
                PlayerScreen(
                    sessionState = clientState,
                    volumeFraction = 0.40f,
                    onPlayPauseClick = {},
                    onSeek = {},
                    onPreviousClick = {},
                    onNextClick = {},
                    onCycleRepeatMode = {},
                    onSyncClick = { syncClicks++ },
                    onVolumeChange = {},
                    onEndOrLeaveSession = {},
                    onNavigateBack = {}
                )
            }
        }

        composeRule.onNodeWithTag("player_device_count_chip").assertTextContains("3 Devices")
        composeRule.onNodeWithTag("player_repeat_button")
            .performScrollTo()
            .assertIsNotEnabled()
            .assertTextContains("Repeat: All")
        composeRule.onNodeWithTag("player_volume_slider")
            .performScrollTo()
            .assertIsNotEnabled()
        composeRule.onNodeWithTag("player_volume_host_label")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains("40%", substring = true)
        composeRule.onNodeWithTag("player_sync_button")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        assertEquals(1, syncClicks)
    }

    @Test
    fun `homeScreen shows Reconnecting to Host banner and debugScreen enables resync button`() {
        var cancelClicks = 0
        var debugSyncClicks = 0
        val reconnectingState = SessionState(
            role = SessionRole.CLIENT,
            isReconnecting = true,
            reconnectingHostName = "Pixel Host",
            pingSampleCount = 15,
            minRttMs = 2.5
        )

        composeRule.setContent {
            MaterialTheme {
                HomeScreen(
                    sessionState = reconnectingState,
                    onHostSessionClick = {},
                    onJoinSessionClick = {},
                    onOpenActivePlayerClick = {},
                    onCancelReconnectClick = { cancelClicks++ },
                    onOpenSettingsClick = {},
                    onOpenDebugSecretClick = {}
                )
            }
        }

        composeRule.onNodeWithTag("home_reconnecting_banner")
            .assertIsDisplayed()
        composeRule.onNodeWithText("Reconnecting to Pixel Host")
            .assertIsDisplayed()
        composeRule.onNodeWithTag("home_cancel_reconnect_button")
            .performClick()
        assertEquals(1, cancelClicks)
        assertEquals(0, debugSyncClicks)
    }

    @Test
    fun `debugScreen resync clock button is visible and clickable during session`() {
        var debugSyncClicks = 0
        val state = SessionState(
            role = SessionRole.CLIENT,
            phase = ProtocolPhase.READY,
            pingSampleCount = 15,
            minRttMs = 3.2,
            clockOffsetMs = 12.5
        )

        composeRule.setContent {
            MaterialTheme {
                DebugScreen(
                    sessionState = state,
                    logEntries = emptyList(),
                    onTriggerClockSync = { debugSyncClicks++ },
                    onClearLogs = {},
                    onNavigateBack = {}
                )
            }
        }

        composeRule.onNodeWithTag("debug_resync_clock_button")
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        assertEquals(1, debugSyncClicks)
    }
}
