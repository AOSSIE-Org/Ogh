package com.ogh.shared.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ogh.shared.chat.ChatConnectionState
import com.ogh.shared.chat.ChatMessage
import com.ogh.shared.chat.ChatPanelUiState
import com.ogh.shared.chat.ChatSendOutcome
import com.ogh.shared.chat.ChatSource
import com.ogh.shared.chat.ChatSourceStatus
import com.ogh.shared.ui.theme.OghColors
import com.ogh.shared.ui.theme.OghSpacing

/** Compact toggle pill rendered in the Preview overlay without interrupting controls. */
@Composable
fun ChatTogglePill(
    isOpen: Boolean,
    unreadCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = if (isOpen) "Hide Chat" else "Chat"
    Surface(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(MaterialTheme.shapes.large)
            .clickable(onClick = onClick)
            .semantics {
                contentDescription = if (isOpen) "Close Live Chat" else "Open Live Chat"
            },
        color = if (isOpen) OghColors.VioletDark.copy(alpha = 0.9f) else Color.Black.copy(alpha = 0.68f),
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(
            width = 1.dp,
            color = if (isOpen) OghColors.Violet else OghColors.Outline,
        ),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = Color.White,
            )
            if (!isOpen && unreadCount > 0) {
                Box(
                    modifier = Modifier
                        .background(OghColors.Violet, CircleShape)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (unreadCount > 99) "99+" else unreadCount.toString(),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                    )
                }
            }
        }
    }
}

/**
 * Floating collapsible unified chat panel with source attribution and
 * explicit single-destination reply routing.
 */
@Composable
fun FloatingChatPanel(
    state: ChatPanelUiState,
    onSelectReplySource: (String?) -> Unit,
    onDraftChanged: (String) -> Unit,
    onSendReply: () -> Unit,
    onReconnect: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) {
            listState.animateScrollToItem(state.messages.lastIndex)
        }
    }

    Surface(
        modifier = modifier
            .widthIn(max = 400.dp)
            .fillMaxWidth()
            .heightIn(min = 240.dp, max = 380.dp),
        color = OghColors.SurfaceDark.copy(alpha = 0.94f),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, OghColors.Outline),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            ChatPanelHeader(
                connectionState = state.connectionState,
                canReconnect = state.sources.isNotEmpty(),
                onReconnect = onReconnect,
                onClose = onClose,
            )

            if (state.sources.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                ChatSourcesRow(sources = state.sources)
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                thickness = 0.5.dp,
                color = OghColors.Outline,
            )

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (state.messages.isEmpty()) {
                    ChatEmptyState(
                        connectionState = state.connectionState,
                        hasSources = state.sources.isNotEmpty(),
                        modifier = Modifier.align(Alignment.Center),
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        items(
                            items = state.messages,
                            key = { "${it.sourceId}:${it.id}" },
                        ) { msg ->
                            ChatMessageRow(message = msg)
                        }
                    }
                }
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                thickness = 0.5.dp,
                color = OghColors.Outline,
            )

            ReplyRoutingBar(
                sources = state.sources,
                selectedSourceId = state.selectedReplySourceId,
                onSelectReplySource = onSelectReplySource,
            )

            Spacer(Modifier.height(6.dp))

            ReplyComposer(
                selectedSource = state.selectedReplySource,
                draftMessage = state.draftMessage,
                isSending = state.isSending,
                sendOutcome = state.sendOutcome,
                onDraftChanged = onDraftChanged,
                onSendReply = onSendReply,
            )
        }
    }
}

@Composable
private fun ChatPanelHeader(
    connectionState: ChatConnectionState,
    canReconnect: Boolean,
    onReconnect: () -> Unit,
    onClose: () -> Unit,
) {
    val (statusLabel, statusColor) = when (connectionState) {
        ChatConnectionState.Connected -> "Connected" to OghColors.Success
        ChatConnectionState.Connecting -> "Connecting…" to OghColors.Warning
        is ChatConnectionState.Reconnecting -> "Reconnecting…" to OghColors.Warning
        is ChatConnectionState.Error -> "Error" to OghColors.Error
        is ChatConnectionState.Disconnected -> "Disconnected" to OghColors.OnSurfaceMuted
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Live Chat",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Box(
                modifier = Modifier
                    .background(statusColor.copy(alpha = 0.16f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = statusColor,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (canReconnect && (connectionState is ChatConnectionState.Error ||
                    connectionState is ChatConnectionState.Disconnected)
            ) {
                TextButton(
                    onClick = onReconnect,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text("Reconnect")
                }
            }
            TextButton(
                onClick = onClose,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text("Hide", color = OghColors.OnSurfaceMuted)
            }
        }
    }
}

@Composable
private fun ChatSourcesRow(sources: List<ChatSource>) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        sources.forEach { source ->
            val accent = colorFromHex(source.platform.colorHex, OghColors.Violet)
            Row(
                modifier = Modifier
                    .background(OghColors.SurfaceContainerHigh, RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .background(
                            if (source.status == ChatSourceStatus.CONNECTED) accent else OghColors.OnSurfaceMuted,
                            CircleShape,
                        ),
                )
                Text(
                    text = source.displayLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = OghColors.OnSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!source.canSend) {
                    Text(
                        text = "Read-only",
                        style = MaterialTheme.typography.labelSmall,
                        color = OghColors.OnSurfaceMuted,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatEmptyState(
    connectionState: ChatConnectionState,
    hasSources: Boolean,
    modifier: Modifier = Modifier,
) {
    val text = when (connectionState) {
        is ChatConnectionState.Disconnected -> connectionState.reason
        is ChatConnectionState.Error -> connectionState.reason
        is ChatConnectionState.Reconnecting -> "Reconnecting: ${connectionState.reason}"
        ChatConnectionState.Connecting -> "Connecting to chat sources…"
        ChatConnectionState.Connected -> if (hasSources) {
            "Waiting for incoming live messages…"
        } else {
            "No chat channels active for this session."
        }
    }
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = OghColors.OnSurfaceMuted,
        modifier = modifier.padding(horizontal = 12.dp),
    )
}

@Composable
private fun ChatMessageRow(message: ChatMessage) {
    val platformColor = colorFromHex(message.platform.colorHex, OghColors.Violet)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(OghColors.SurfaceContainer, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = message.platform.shortBadge,
                style = MaterialTheme.typography.labelSmall,
                color = platformColor,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = message.channelLabel,
                style = MaterialTheme.typography.labelSmall,
                color = OghColors.OnSurfaceMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = message.senderName,
                style = MaterialTheme.typography.labelMedium,
                color = Color.White,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = message.content,
            style = MaterialTheme.typography.bodySmall,
            color = OghColors.OnSurface,
        )
    }
}

@Composable
private fun ReplyRoutingBar(
    sources: List<ChatSource>,
    selectedSourceId: String?,
    onSelectReplySource: (String?) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = "Reply to:",
            style = MaterialTheme.typography.labelSmall,
            color = OghColors.OnSurfaceMuted,
        )
        if (sources.isEmpty()) {
            Text(
                text = "No reply targets available",
                style = MaterialTheme.typography.labelSmall,
                color = OghColors.OnSurfaceMuted,
            )
        } else {
            sources.forEach { source ->
                val selected = source.id == selectedSourceId
                FilterChip(
                    selected = selected,
                    onClick = {
                        onSelectReplySource(if (selected) null else source.id)
                    },
                    enabled = source.canReplyNow,
                    label = {
                        Text(
                            text = if (source.canSend) {
                                source.displayLabel
                            } else {
                                "${source.displayLabel} (Read-only)"
                            },
                            maxLines = 1,
                        )
                    },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = OghColors.Violet.copy(alpha = 0.24f),
                        selectedLabelColor = OghColors.VioletLight,
                        labelColor = OghColors.OnSurfaceMuted,
                    ),
                )
            }
        }
    }
}

@Composable
private fun ReplyComposer(
    selectedSource: ChatSource?,
    draftMessage: String,
    isSending: Boolean,
    sendOutcome: ChatSendOutcome,
    onDraftChanged: (String) -> Unit,
    onSendReply: () -> Unit,
) {
    val canCompose = selectedSource?.canReplyNow == true && !isSending

    Column(verticalArrangement = Arrangement.spacedBy(OghSpacing.ExtraSmall)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = draftMessage,
                onValueChange = onDraftChanged,
                enabled = selectedSource != null && !isSending,
                placeholder = {
                    Text(
                        text = if (selectedSource == null) {
                            "Select a reply destination above"
                        } else {
                            "Reply to ${selectedSource.displayLabel}"
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                singleLine = true,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(8.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = OghColors.Violet,
                    unfocusedBorderColor = OghColors.Outline,
                ),
            )
            Button(
                onClick = onSendReply,
                enabled = canCompose && draftMessage.isNotBlank(),
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(8.dp),
                colors = ButtonDefaults.buttonColors(containerColor = OghColors.Violet),
            ) {
                Text(if (isSending) "Sending…" else "Send")
            }
        }

        val outcomeText: Pair<String, Color>? = when (sendOutcome) {
            ChatSendOutcome.Idle -> null
            is ChatSendOutcome.Sending -> "Sending to ${sendOutcome.targetLabel}…" to OghColors.OnSurfaceMuted
            is ChatSendOutcome.Sent -> "Sent to ${sendOutcome.targetLabel}" to OghColors.Success
            is ChatSendOutcome.Failed -> sendOutcome.reason to OghColors.Error
        }
        if (outcomeText != null) {
            Text(
                text = outcomeText.first,
                style = MaterialTheme.typography.labelSmall,
                color = outcomeText.second,
            )
        }
    }
}
