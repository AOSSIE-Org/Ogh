package com.ogh.shared.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class UnifiedChatControllerTest {

    @Test
    fun multiSourceMessages_mergeChronologicallyWithAttributionAndUnreadTracking() = runTest {
        val transport = FakeChatTransport()
        val controller = UnifiedChatController(
            transport = transport,
            scope = TestScope(UnconfinedTestDispatcher(testScheduler)),
        )

        val twitch = ChatSource("tw-1", ChatPlatform.TWITCH, "#ogh-live", status = ChatSourceStatus.CONNECTED)
        val youtube = ChatSource("yt-1", ChatPlatform.YOUTUBE, "Ogh Channel", status = ChatSourceStatus.CONNECTED)
        transport.setSources(listOf(twitch, youtube))
        transport.setConnectionState(ChatConnectionState.Connected)

        transport.emit(
            ChatMessage("m2", "yt-1", ChatPlatform.YOUTUBE, "Ogh Channel", "ViewerB", "Later msg", timestampMs = 2000L),
        )
        transport.emit(
            ChatMessage("m1", "tw-1", ChatPlatform.TWITCH, "#ogh-live", "ViewerA", "Earlier msg", timestampMs = 1000L),
        )
        // Duplicate delivery of m1 must be ignored.
        transport.emit(
            ChatMessage("m1", "tw-1", ChatPlatform.TWITCH, "#ogh-live", "ViewerA", "Earlier msg", timestampMs = 1000L),
        )
        advanceUntilIdle()

        val state = controller.uiState.value
        assertEquals(listOf("m1", "m2"), state.messages.map(ChatMessage::id))
        assertEquals(listOf(ChatPlatform.TWITCH, ChatPlatform.YOUTUBE), state.messages.map(ChatMessage::platform))
        assertEquals(2, state.unreadCount)

        controller.openPanel()
        assertTrue(controller.uiState.value.isPanelOpen)
        assertEquals(0, controller.uiState.value.unreadCount)

        controller.closePanel()
        assertFalse(controller.uiState.value.isPanelOpen)
        controller.dispose()
    }

    @Test
    fun explicitReplyRouting_enforcesSelectionReadOnlyAndOutcomesWithoutReplyToAll() = runTest {
        val transport = FakeChatTransport()
        val controller = UnifiedChatController(
            transport = transport,
            scope = TestScope(UnconfinedTestDispatcher(testScheduler)),
        )

        val writable = ChatSource("tw-1", ChatPlatform.TWITCH, "#ogh-live", canRead = true, canSend = true, status = ChatSourceStatus.CONNECTED)
        val readOnly = ChatSource("tt-1", ChatPlatform.TIKTOK, "@ogh", canRead = true, canSend = false, status = ChatSourceStatus.CONNECTED)
        val disconnected = ChatSource("yt-1", ChatPlatform.YOUTUBE, "Ogh", canRead = true, canSend = true, status = ChatSourceStatus.DISCONNECTED)
        transport.setSources(listOf(writable, readOnly, disconnected))
        advanceUntilIdle()

        // No implicit reply-to-all: sending without selecting a destination fails explicitly.
        controller.updateDraft("Hello!")
        controller.sendReply()
        assertIs<ChatSendOutcome.Failed>(controller.uiState.value.sendOutcome)
        assertTrue(transport.sentReplies.isEmpty())

        // Selecting a read-only source cannot send.
        controller.selectReplySource(readOnly.id)
        controller.sendReply()
        assertIs<ChatSendOutcome.Failed>(controller.uiState.value.sendOutcome)
        assertTrue(transport.sentReplies.isEmpty())

        // Selecting a disconnected source cannot send.
        controller.selectReplySource(disconnected.id)
        controller.sendReply()
        assertIs<ChatSendOutcome.Failed>(controller.uiState.value.sendOutcome)
        assertTrue(transport.sentReplies.isEmpty())

        // Explicit writable destination routes only to that single target.
        controller.selectReplySource(writable.id)
        controller.sendReply()
        advanceUntilIdle()
        assertIs<ChatSendOutcome.Sent>(controller.uiState.value.sendOutcome)
        assertEquals("", controller.uiState.value.draftMessage)
        assertEquals(listOf("tw-1" to "Hello!"), transport.sentReplies)

        // Transport failure preserves draft and reports error.
        transport.nextReplyResult = ChatReplyResult.Failed("Rate limited")
        controller.updateDraft("Retry me")
        controller.sendReply()
        advanceUntilIdle()
        val failed = assertIs<ChatSendOutcome.Failed>(controller.uiState.value.sendOutcome)
        assertEquals("Rate limited", failed.reason)
        assertEquals("Retry me", controller.uiState.value.draftMessage)

        // Removing the selected source clears stale reply target.
        transport.setSources(listOf(readOnly))
        advanceUntilIdle()
        assertNull(controller.uiState.value.selectedReplySourceId)
        controller.dispose()
    }

    @Test
    fun reconnectAndDisconnect_updateStateGracefully() = runTest {
        val transport = FakeChatTransport()
        val controller = UnifiedChatController(
            transport = transport,
            scope = TestScope(UnconfinedTestDispatcher(testScheduler)),
        )

        transport.setConnectionState(ChatConnectionState.Error("Socket closed"))
        advanceUntilIdle()
        assertIs<ChatConnectionState.Error>(controller.uiState.value.connectionState)

        controller.reconnect()
        advanceUntilIdle()
        assertIs<ChatConnectionState.Connected>(controller.uiState.value.connectionState)

        controller.disconnect()
        advanceUntilIdle()
        assertIs<ChatConnectionState.Disconnected>(controller.uiState.value.connectionState)
        controller.dispose()
    }

    @Test
    fun unconfiguredTransport_failsClosedWithDisconnectedState() = runTest {
        val transport = UnconfiguredChatTransport()
        val controller = UnifiedChatController(
            transport = transport,
            scope = TestScope(UnconfinedTestDispatcher(testScheduler)),
        )

        assertIs<ChatConnectionState.Disconnected>(controller.uiState.value.connectionState)
        assertTrue(controller.uiState.value.sources.isEmpty())
        assertTrue(controller.uiState.value.messages.isEmpty())
        val replyResult = transport.sendReply("any", "hi")
        assertIs<ChatReplyResult.NotConnected>(replyResult)
        controller.dispose()
    }

    private class FakeChatTransport : ChatTransport {
        private val _sources = MutableStateFlow<List<ChatSource>>(emptyList())
        override val sources: StateFlow<List<ChatSource>> = _sources.asStateFlow()

        private val _incomingMessages = MutableSharedFlow<ChatMessage>(extraBufferCapacity = 32)
        override val incomingMessages: Flow<ChatMessage> = _incomingMessages

        private val _connectionState = MutableStateFlow<ChatConnectionState>(
            ChatConnectionState.Disconnected(),
        )
        override val connectionState: StateFlow<ChatConnectionState> = _connectionState.asStateFlow()

        val sentReplies = mutableListOf<Pair<String, String>>()
        var nextReplyResult: ChatReplyResult = ChatReplyResult.Sent(timestampMs = 9999L)

        fun setSources(sources: List<ChatSource>) {
            _sources.value = sources
        }

        fun setConnectionState(state: ChatConnectionState) {
            _connectionState.value = state
        }

        suspend fun emit(message: ChatMessage) {
            _incomingMessages.emit(message)
        }

        override suspend fun connect() {
            _connectionState.value = ChatConnectionState.Connected
        }

        override suspend fun reconnect() {
            _connectionState.value = ChatConnectionState.Connected
        }

        override suspend fun disconnect() {
            _connectionState.value = ChatConnectionState.Disconnected("Disconnected")
        }

        override suspend fun sendReply(
            sourceId: String,
            message: String,
            replyToMessageId: String?,
        ): ChatReplyResult {
            if (nextReplyResult is ChatReplyResult.Sent) {
                sentReplies += sourceId to message
            }
            return nextReplyResult
        }
    }
}
