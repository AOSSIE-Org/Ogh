package com.ogh.shared.chat

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

/** Streaming platforms supported by the unified chat panel contract. */
enum class ChatPlatform(
    val displayName: String,
    val shortBadge: String,
    val colorHex: String,
) {
    YOUTUBE("YouTube", "YT", "#FF0000"),
    TWITCH("Twitch", "TW", "#9146FF"),
    KICK("Kick", "KK", "#53FC18"),
    TIKTOK("TikTok LIVE", "TT", "#FE2C55"),
    INSTAGRAM("Instagram Live", "IG", "#E1306C"),
    FACEBOOK("Facebook Live", "FB", "#1877F2"),
    CUSTOM("Custom", "CH", "#D946EF"),
}

/** Per-source lifecycle state reported by the active [ChatTransport]. */
enum class ChatSourceStatus(val label: String) {
    DISCONNECTED("Disconnected"),
    CONNECTING("Connecting"),
    CONNECTED("Connected"),
    RECONNECTING("Reconnecting"),
    ERROR("Error"),
}

/**
 * One connected or configured chat channel belonging to an active chat session.
 *
 * Read and send permissions are explicit per source so read-only channels
 * cannot be treated as writable reply targets.
 */
data class ChatSource(
    val id: String,
    val platform: ChatPlatform,
    val channelLabel: String,
    val canRead: Boolean = true,
    val canSend: Boolean = true,
    val status: ChatSourceStatus = ChatSourceStatus.DISCONNECTED,
    val statusDetail: String? = null,
) {
    val displayLabel: String
        get() = "${platform.displayName} · $channelLabel"

    val canReplyNow: Boolean
        get() = canSend && status == ChatSourceStatus.CONNECTED
}

/** Single incoming chat message attributed to its originating [ChatSource]. */
data class ChatMessage(
    val id: String,
    val sourceId: String,
    val platform: ChatPlatform,
    val channelLabel: String,
    val senderName: String,
    val content: String,
    val timestampMs: Long,
    val senderBadge: String? = null,
    val replyToMessageId: String? = null,
)

/** Aggregate transport connection state for the unified chat panel. */
sealed interface ChatConnectionState {
    data class Disconnected(
        val reason: String = "Multi-platform chat requires a connected cloud chat provider.",
    ) : ChatConnectionState

    data object Connecting : ChatConnectionState
    data object Connected : ChatConnectionState
    data class Reconnecting(val reason: String) : ChatConnectionState
    data class Error(val reason: String) : ChatConnectionState
}

/** Outcome of the latest explicit reply attempt in the UI. */
sealed interface ChatSendOutcome {
    data object Idle : ChatSendOutcome
    data class Sending(val targetLabel: String) : ChatSendOutcome
    data class Sent(val targetLabel: String, val timestampMs: Long) : ChatSendOutcome
    data class Failed(val reason: String) : ChatSendOutcome
}

/** Transport-level result returned when sending a reply to a single [ChatSource]. */
sealed interface ChatReplyResult {
    data class Sent(val timestampMs: Long) : ChatReplyResult
    data class ReadOnly(val reason: String) : ChatReplyResult
    data class Failed(val reason: String) : ChatReplyResult
    data class NotConnected(val reason: String) : ChatReplyResult
}

/**
 * Client-side transport contract for unified live chat.
 *
 * Implementations (such as a Cloud Services Interface client adapter) own protocol
 * connection details while [UnifiedChatController] owns chronological aggregation,
 * explicit reply-destination routing, and UI state.
 */
interface ChatTransport {
    val sources: StateFlow<List<ChatSource>>
    val incomingMessages: Flow<ChatMessage>
    val connectionState: StateFlow<ChatConnectionState>

    suspend fun connect()
    suspend fun reconnect()
    suspend fun disconnect()
    suspend fun sendReply(
        sourceId: String,
        message: String,
        replyToMessageId: String? = null,
    ): ChatReplyResult
}

/** Explicit disconnected transport used when no cloud chat provider is connected. */
class UnconfiguredChatTransport(
    private val reason: String =
        "Connect a cloud provider (CSI) to receive and reply to multi-platform live chat.",
) : ChatTransport {

    private val _sources = MutableStateFlow<List<ChatSource>>(emptyList())
    override val sources: StateFlow<List<ChatSource>> = _sources.asStateFlow()

    override val incomingMessages: Flow<ChatMessage> = emptyFlow()

    private val _connectionState = MutableStateFlow<ChatConnectionState>(
        ChatConnectionState.Disconnected(reason),
    )
    override val connectionState: StateFlow<ChatConnectionState> = _connectionState.asStateFlow()

    override suspend fun connect() {
        _connectionState.value = ChatConnectionState.Disconnected(reason)
    }

    override suspend fun reconnect() {
        _connectionState.value = ChatConnectionState.Disconnected(reason)
    }

    override suspend fun disconnect() {
        _connectionState.value = ChatConnectionState.Disconnected(reason)
    }

    override suspend fun sendReply(
        sourceId: String,
        message: String,
        replyToMessageId: String?,
    ): ChatReplyResult = ChatReplyResult.NotConnected(reason)
}
