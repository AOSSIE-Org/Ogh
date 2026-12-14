package com.ogh.shared.chat

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Platform-neutral UI state for the floating unified live-chat panel. */
data class ChatPanelUiState(
    val isPanelOpen: Boolean = false,
    val unreadCount: Int = 0,
    val messages: List<ChatMessage> = emptyList(),
    val sources: List<ChatSource> = emptyList(),
    val connectionState: ChatConnectionState = ChatConnectionState.Disconnected(),
    val selectedReplySourceId: String? = null,
    val draftMessage: String = "",
    val sendOutcome: ChatSendOutcome = ChatSendOutcome.Idle,
    val isSending: Boolean = false,
) {
    val selectedReplySource: ChatSource?
        get() = sources.firstOrNull { it.id == selectedReplySourceId }
}

/**
 * Manages the unified chronological chat feed and explicit reply routing
 * independently of capture and RTMP session state.
 */
class UnifiedChatController(
    private val transport: ChatTransport,
    private val scope: CoroutineScope,
    private val maxMessages: Int = DEFAULT_MAX_MESSAGES,
) {
    private val _uiState = MutableStateFlow(
        ChatPanelUiState(
            sources = transport.sources.value,
            connectionState = transport.connectionState.value,
        ),
    )
    val uiState: StateFlow<ChatPanelUiState> = _uiState.asStateFlow()

    private val entries = mutableListOf<IndexedMessage>()
    private val seenKeys = HashSet<MessageKey>()
    private var nextSequence = 0L
    private val collectorJobs = mutableListOf<Job>()

    init {
        require(maxMessages > 0) { "maxMessages must be positive" }
        startObservingTransport()
    }

    private fun startObservingTransport() {
        collectorJobs += scope.launch {
            transport.sources.collect { updatedSources ->
                _uiState.update { state ->
                    val validSelection = state.selectedReplySourceId
                        ?.takeIf { id -> updatedSources.any { it.id == id } }
                    state.copy(
                        sources = updatedSources,
                        selectedReplySourceId = validSelection,
                    )
                }
            }
        }
        collectorJobs += scope.launch {
            transport.connectionState.collect { nextConnection ->
                _uiState.update { it.copy(connectionState = nextConnection) }
            }
        }
        collectorJobs += scope.launch {
            transport.incomingMessages.collect { incoming ->
                appendMessage(incoming)
            }
        }
    }

    private fun appendMessage(message: ChatMessage) {
        val key = MessageKey(sourceId = message.sourceId, id = message.id)
        if (!seenKeys.add(key)) return

        entries.add(IndexedMessage(sequence = nextSequence++, message = message))
        entries.sortWith(CHRONOLOGICAL_ORDER)
        while (entries.size > maxMessages) {
            val evicted = entries.removeAt(0)
            seenKeys.remove(MessageKey(evicted.message.sourceId, evicted.message.id))
        }

        val sortedMessages = entries.map(IndexedMessage::message)
        _uiState.update { state ->
            state.copy(
                messages = sortedMessages,
                unreadCount = if (state.isPanelOpen) 0 else state.unreadCount + 1,
            )
        }
    }

    fun openPanel() {
        _uiState.update { it.copy(isPanelOpen = true, unreadCount = 0) }
    }

    fun closePanel() {
        _uiState.update { it.copy(isPanelOpen = false) }
    }

    fun togglePanel() {
        _uiState.update { state ->
            val opening = !state.isPanelOpen
            state.copy(
                isPanelOpen = opening,
                unreadCount = if (opening) 0 else state.unreadCount,
            )
        }
    }

    /**
     * Selects a single explicit destination for outgoing replies.
     * Passing null clears the selection; there is never an implicit reply-to-all target.
     */
    fun selectReplySource(sourceId: String?) {
        _uiState.update { state ->
            val target = sourceId?.let { id -> state.sources.firstOrNull { it.id == id } }
            state.copy(
                selectedReplySourceId = target?.id,
                sendOutcome = ChatSendOutcome.Idle,
            )
        }
    }

    fun updateDraft(message: String) {
        _uiState.update { state ->
            state.copy(
                draftMessage = message,
                sendOutcome = if (state.sendOutcome is ChatSendOutcome.Failed) {
                    ChatSendOutcome.Idle
                } else {
                    state.sendOutcome
                },
            )
        }
    }

    fun connect() {
        scope.launch { transport.connect() }
    }

    fun reconnect() {
        scope.launch { transport.reconnect() }
    }

    fun disconnect() {
        scope.launch { transport.disconnect() }
    }

    fun sendReply(replyToMessageId: String? = null) {
        val current = _uiState.value
        if (current.isSending) return

        val selectedId = current.selectedReplySourceId
        if (selectedId == null) {
            _uiState.update {
                it.copy(sendOutcome = ChatSendOutcome.Failed("Select a reply destination first."))
            }
            return
        }

        val target = current.sources.firstOrNull { it.id == selectedId }
        if (target == null) {
            _uiState.update {
                it.copy(
                    selectedReplySourceId = null,
                    sendOutcome = ChatSendOutcome.Failed("Selected reply destination is unavailable."),
                )
            }
            return
        }

        if (!target.canSend) {
            _uiState.update {
                it.copy(
                    sendOutcome = ChatSendOutcome.Failed(
                        "${target.displayLabel} is read-only.",
                    ),
                )
            }
            return
        }

        if (target.status != ChatSourceStatus.CONNECTED) {
            _uiState.update {
                it.copy(
                    sendOutcome = ChatSendOutcome.Failed(
                        "${target.displayLabel} is ${target.status.label.lowercase()}.",
                    ),
                )
            }
            return
        }

        val trimmed = current.draftMessage.trim()
        if (trimmed.isEmpty()) {
            _uiState.update {
                it.copy(sendOutcome = ChatSendOutcome.Failed("Enter a message to send."))
            }
            return
        }

        _uiState.update {
            it.copy(
                isSending = true,
                sendOutcome = ChatSendOutcome.Sending(target.displayLabel),
            )
        }

        scope.launch {
            val result = try {
                transport.sendReply(
                    sourceId = target.id,
                    message = trimmed,
                    replyToMessageId = replyToMessageId,
                )
            } catch (error: Throwable) {
                ChatReplyResult.Failed(error.message ?: "Failed to send message.")
            }

            _uiState.update { state ->
                when (result) {
                    is ChatReplyResult.Sent -> state.copy(
                        isSending = false,
                        draftMessage = "",
                        sendOutcome = ChatSendOutcome.Sent(target.displayLabel, result.timestampMs),
                    )
                    is ChatReplyResult.ReadOnly -> state.copy(
                        isSending = false,
                        sendOutcome = ChatSendOutcome.Failed(result.reason),
                    )
                    is ChatReplyResult.NotConnected -> state.copy(
                        isSending = false,
                        sendOutcome = ChatSendOutcome.Failed(result.reason),
                    )
                    is ChatReplyResult.Failed -> state.copy(
                        isSending = false,
                        sendOutcome = ChatSendOutcome.Failed(result.reason),
                    )
                }
            }
        }
    }

    fun dispose() {
        collectorJobs.forEach(Job::cancel)
        collectorJobs.clear()
    }

    private data class MessageKey(val sourceId: String, val id: String)

    private data class IndexedMessage(
        val sequence: Long,
        val message: ChatMessage,
    )

    companion object {
        const val DEFAULT_MAX_MESSAGES = 200

        private val CHRONOLOGICAL_ORDER = compareBy<IndexedMessage>(
            { it.message.timestampMs },
            { it.sequence },
        )
    }
}
