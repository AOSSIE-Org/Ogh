package com.ogh.shared.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ogh.shared.domain.LayerCrop
import com.ogh.shared.domain.LayerFrame
import com.ogh.shared.domain.OverlayContent
import com.ogh.shared.domain.OverlayPosition
import com.ogh.shared.domain.Scene
import com.ogh.shared.domain.SceneOverlay
import com.ogh.shared.domain.SceneOverlays
import com.ogh.shared.ui.theme.OghColors
import kotlin.math.roundToInt

/** High-contrast text colors offered for text layers. */
internal val overlayTextColors = listOf("#FFFFFF", "#000000", "#FACC15", "#D946EF", "#8B5CF6", "#22D3EE")

/**
 * A scene's layers: an editor canvas shaped like the stream frame, then the
 * overlays listed top first, above the scene's base source.
 *
 * A layer is selected on the canvas or in the list, then moved, resized,
 * rotated, cropped or locked on the canvas, or snapped to a preset with
 * Position. Operations that can fail return an error message, or null on
 * success.
 */
@Composable
fun SceneLayersScreen(
    scene: Scene,
    unavailableOverlayIds: Set<String>,
    onBack: () -> Unit,
    onAddImage: () -> Unit,
    onAddText: (text: String, colorHex: String) -> String?,
    onEditText: (overlayId: String, text: String, colorHex: String) -> String?,
    onSetPosition: (overlayId: String, position: OverlayPosition) -> Unit,
    onToggleVisibility: (overlayId: String) -> Unit,
    onMove: (overlayId: String, offset: Int) -> Unit,
    onRemove: (overlayId: String) -> Unit,
    onUpdateLayout: (overlayId: String, frame: LayerFrame, rotationDegrees: Float) -> String?,
    onSetCrop: (overlayId: String, crop: LayerCrop) -> String?,
    onSetLocked: (overlayId: String, locked: Boolean) -> Unit,
    renderPreview: LayerPreviewRenderer,
) {
    var selection by rememberSaveable(scene.id) { mutableStateOf<String?>(null) }
    // A removed layer is no longer selected.
    val selectedId = selection?.takeIf { id -> scene.overlays.any { it.id == id } }
    var addMenuOpen by remember { mutableStateOf(false) }
    var addingText by remember { mutableStateOf(false) }
    var editTextTarget by remember { mutableStateOf<SceneOverlay?>(null) }
    var positionTarget by remember { mutableStateOf<SceneOverlay?>(null) }
    var removeTarget by remember { mutableStateOf<SceneOverlay?>(null) }
    val canAdd = scene.overlays.size < SceneOverlays.MAX_PER_SCENE
    // Listed top first, the way the layers stack in the output.
    val topFirst = scene.overlays.asReversed()

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "←",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClickLabel = "Back", onClick = onBack)
                            .semantics { contentDescription = "Back" }
                            .wrapContentSize(Alignment.Center),
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        text = "${scene.name} layers",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box {
                    Text(
                        text = "+ Add",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (canAdd) OghColors.Violet else OghColors.OnSurfaceMuted,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = canAdd, role = Role.Button) { addMenuOpen = true }
                            .semantics { contentDescription = "Add layer" }
                            .padding(horizontal = 12.dp)
                            .wrapContentHeight(Alignment.CenterVertically),
                    )
                    DropdownMenu(expanded = addMenuOpen, onDismissRequest = { addMenuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Image") },
                            onClick = {
                                addMenuOpen = false
                                onAddImage()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Text") },
                            onClick = {
                                addMenuOpen = false
                                addingText = true
                            },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "editor") {
                SceneLayerEditor(
                    scene = scene,
                    selectedId = selectedId,
                    onSelect = { selection = it },
                    renderPreview = renderPreview,
                    onUpdateLayout = onUpdateLayout,
                    onSetCrop = onSetCrop,
                    onSetLocked = onSetLocked,
                    onRequestRemove = { removeTarget = it },
                )
            }
            item {
                Text(
                    text = if (canAdd) {
                        "Layers are drawn over the ${scene.source.displayName.lowercase()}, top first."
                    } else {
                        "A scene can have up to ${SceneOverlays.MAX_PER_SCENE} layers."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = OghColors.OnSurfaceMuted,
                )
            }
            items(topFirst, key = SceneOverlay::id) { overlay ->
                val index = scene.overlays.indexOf(overlay)
                LayerCard(
                    overlay = overlay,
                    unavailable = overlay.id in unavailableOverlayIds,
                    selected = overlay.id == selectedId,
                    onSelect = { selection = overlay.id },
                    canMoveUp = index < scene.overlays.lastIndex,
                    canMoveDown = index > 0,
                    onToggleVisibility = { onToggleVisibility(overlay.id) },
                    onEditText = { editTextTarget = overlay },
                    onChoosePosition = { positionTarget = overlay },
                    onMoveUp = { onMove(overlay.id, 1) },
                    onMoveDown = { onMove(overlay.id, -1) },
                    onRemove = { removeTarget = overlay },
                )
            }
            item {
                BaseSourceCard(scene)
            }
        }
    }

    if (addingText) {
        TextLayerDialog(
            title = "New text layer",
            confirmLabel = "Add",
            initialText = "",
            initialColor = overlayTextColors.first(),
            onConfirm = onAddText,
            onDismiss = { addingText = false },
        )
    }

    editTextTarget?.let { overlay ->
        val content = overlay.content as? OverlayContent.Text
        if (content != null) {
            TextLayerDialog(
                title = "Edit text",
                confirmLabel = "Save",
                initialText = content.text,
                initialColor = content.colorHex,
                onConfirm = { text, color -> onEditText(overlay.id, text, color) },
                onDismiss = { editTextTarget = null },
            )
        }
    }

    positionTarget?.let { overlay ->
        PositionDialog(
            current = OverlayPosition.of(overlay.frame),
            onSelect = { position ->
                onSetPosition(overlay.id, position)
                positionTarget = null
            },
            onDismiss = { positionTarget = null },
        )
    }

    removeTarget?.let { overlay ->
        AlertDialog(
            onDismissRequest = { removeTarget = null },
            title = { Text("Remove ${overlayKind(overlay).lowercase()} layer?") },
            text = { Text("This layer will be removed from ${scene.name}.") },
            confirmButton = {
                TextButton(onClick = {
                    onRemove(overlay.id)
                    removeTarget = null
                }) {
                    Text("Remove", color = OghColors.Error)
                }
            },
            dismissButton = {
                TextButton(onClick = { removeTarget = null }) { Text("Cancel") }
            },
            containerColor = OghColors.SurfaceContainerHigh,
        )
    }
}

@Composable
private fun LayerCard(
    overlay: SceneOverlay,
    unavailable: Boolean,
    selected: Boolean,
    onSelect: () -> Unit,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onToggleVisibility: () -> Unit,
    onEditText: () -> Unit,
    onChoosePosition: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onRemove: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val kind = overlayKind(overlay)

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = if (selected) 2.dp else 0.dp,
                color = if (selected) OghColors.Violet else Color.Transparent,
                shape = RoundedCornerShape(8.dp),
            )
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClickLabel = "Select on the canvas", onClick = onSelect)
            .semantics { this.selected = selected },
        shape = RoundedCornerShape(8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Row(
            modifier = Modifier.padding(start = 18.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = overlayLabel(overlay),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = if (overlay.visible) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        OghColors.OnSurfaceMuted
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = listOfNotNull(
                        kind,
                        OverlayPosition.of(overlay.frame)?.displayName ?: "Custom",
                        "Rotated ${overlay.rotationDegrees.roundToInt()}°".takeIf { overlay.rotationDegrees != 0f },
                        "Cropped".takeUnless { overlay.crop.isNone },
                        "Locked".takeIf { overlay.locked },
                        "Hidden".takeUnless { overlay.visible },
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = OghColors.OnSurfaceMuted,
                )
                if (unavailable) {
                    Text(
                        text = "Can't be shown — the file may have moved",
                        style = MaterialTheme.typography.bodySmall,
                        color = OghColors.Error,
                    )
                }
            }
            Switch(
                checked = overlay.visible,
                onCheckedChange = { onToggleVisibility() },
                modifier = Modifier.semantics { contentDescription = "Show $kind layer" },
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.White,
                    checkedTrackColor = OghColors.Violet,
                    uncheckedThumbColor = OghColors.OnSurfaceMuted,
                    uncheckedTrackColor = OghColors.Outline,
                ),
            )
            Box {
                Text(
                    text = "⋮",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { menuOpen = true }
                        .semantics { contentDescription = "More options for ${overlayLabel(overlay)}" }
                        .wrapContentSize(Alignment.Center),
                )
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    if (overlay.content is OverlayContent.Text) {
                        DropdownMenuItem(text = { Text("Edit text") }, onClick = { menuOpen = false; onEditText() })
                    }
                    DropdownMenuItem(
                        text = { Text("Position") },
                        enabled = !overlay.locked,
                        onClick = { menuOpen = false; onChoosePosition() },
                    )
                    DropdownMenuItem(
                        text = { Text("Bring forward") },
                        enabled = canMoveUp,
                        onClick = { menuOpen = false; onMoveUp() },
                    )
                    DropdownMenuItem(
                        text = { Text("Send backward") },
                        enabled = canMoveDown,
                        onClick = { menuOpen = false; onMoveDown() },
                    )
                    DropdownMenuItem(
                        text = { Text("Remove") },
                        enabled = !overlay.locked,
                        onClick = { menuOpen = false; onRemove() },
                    )
                }
            }
        }
    }
}

/** The scene's full-frame source, always drawn beneath every layer. */
@Composable
private fun BaseSourceCard(scene: Scene) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
            Text(
                text = scene.source.displayName,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = "Base · full frame · change it with the Screen and Camera controls",
                style = MaterialTheme.typography.bodySmall,
                color = OghColors.OnSurfaceMuted,
            )
        }
    }
}

@Composable
private fun TextLayerDialog(
    title: String,
    confirmLabel: String,
    initialText: String,
    initialColor: String,
    onConfirm: (text: String, colorHex: String) -> String?,
    onDismiss: () -> Unit,
) {
    // The cursor starts after existing text, as Android edit fields do.
    var text by remember { mutableStateOf(TextFieldValue(initialText, TextRange(initialText.length))) }
    var color by remember { mutableStateOf(initialColor) }
    var error by remember { mutableStateOf<String?>(null) }
    val focusRequester = remember { FocusRequester() }
    val confirm = {
        error = onConfirm(text.text, color)
        if (error == null) onDismiss()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            // Scrolls when the keyboard or a landscape screen leaves too little height.
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = if (it.text.length > SceneOverlays.MAX_TEXT_LENGTH) {
                            it.copy(text = it.text.take(SceneOverlays.MAX_TEXT_LENGTH))
                        } else {
                            it
                        }
                        error = null
                    },
                    label = { Text("Layer text") },
                    singleLine = true,
                    // The keyboard's Done key confirms, also when it covers the dialog buttons.
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { confirm() }),
                    isError = error != null,
                    supportingText = error?.let { message -> { Text(message) } },
                    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                )
                // Inside the dialog, so the field exists when focus is requested.
                LaunchedEffect(focusRequester) { focusRequester.requestFocus() }
                Text("Color", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    overlayTextColors.forEach { hex ->
                        val selected = hex.equals(color, ignoreCase = true)
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.RadioButton) { color = hex }
                                .semantics {
                                    contentDescription = "Text color $hex"
                                    this.selected = selected
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .background(colorFromHex(hex, Color.White), CircleShape)
                                    .border(
                                        width = if (selected) 3.dp else 1.dp,
                                        color = if (selected) OghColors.VioletLight else OghColors.Outline,
                                        shape = CircleShape,
                                    ),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = confirm) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
        containerColor = OghColors.SurfaceContainerHigh,
    )
}

@Composable
private fun PositionDialog(
    current: OverlayPosition?,
    onSelect: (OverlayPosition) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Position") },
        text = {
            FlowRow(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                OverlayPosition.entries.forEach { position ->
                    FilterChip(
                        selected = position == current,
                        onClick = { onSelect(position) },
                        label = { Text(position.displayName) },
                        modifier = Modifier.heightIn(min = 48.dp),
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = OghColors.Violet.copy(alpha = 0.24f),
                            selectedLabelColor = OghColors.VioletLight,
                        ),
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
        containerColor = OghColors.SurfaceContainerHigh,
    )
}

internal fun overlayKind(overlay: SceneOverlay): String = when (overlay.content) {
    is OverlayContent.Image -> "Image"
    is OverlayContent.Text -> "Text"
}

/** Text layers show their text; images show their kind, never their file location. */
internal fun overlayLabel(overlay: SceneOverlay): String = when (val content = overlay.content) {
    is OverlayContent.Image -> "Image"
    is OverlayContent.Text -> "“${content.text}”"
}
