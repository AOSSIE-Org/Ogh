package com.ogh.shared.ui

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
import com.ogh.shared.domain.Scene
import com.ogh.shared.domain.SceneCollection
import com.ogh.shared.domain.SceneNames
import com.ogh.shared.domain.SceneTransition
import com.ogh.shared.domain.SceneTransitionType
import com.ogh.shared.domain.VideoSource
import com.ogh.shared.ui.theme.OghColors

/**
 * Scene management: create, rename, duplicate, reorder, select, and delete.
 *
 * Operations that can fail return an error message, or null on success, so the
 * open dialog can show why a name was rejected.
 */
@Composable
fun ScenesScreen(
    scenes: SceneCollection,
    availableSources: List<VideoSource>,
    onBack: () -> Unit,
    onSelectScene: (String) -> Unit,
    onEditLayers: (String) -> Unit,
    onAddScene: (name: String, source: VideoSource) -> String?,
    onRenameScene: (id: String, name: String) -> String?,
    onDuplicateScene: (String) -> String?,
    onMoveScene: (id: String, offset: Int) -> Unit,
    onDeleteScene: (String) -> String?,
    transition: SceneTransition = SceneTransition(),
    onTransitionChanged: (SceneTransition) -> Unit = {},
) {
    var adding by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<Scene?>(null) }
    var deleteTarget by remember { mutableStateOf<Scene?>(null) }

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
                Row(verticalAlignment = Alignment.CenterVertically) {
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
                        text = "Scenes",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                Text(
                    text = "+ Add",
                    style = MaterialTheme.typography.labelLarge,
                    color = OghColors.Violet,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { adding = true }
                        .semantics { contentDescription = "Add scene" }
                        .padding(horizontal = 12.dp)
                        .wrapContentHeight(Alignment.CenterVertically),
                )
            }
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                TransitionSetting(transition = transition, onChanged = onTransitionChanged)
            }
            item {
                Text(
                    text = "Tap a scene to use it. Each scene keeps its own video source.",
                    style = MaterialTheme.typography.bodySmall,
                    color = OghColors.OnSurfaceMuted,
                )
            }
            items(scenes.scenes, key = Scene::id) { scene ->
                val index = scenes.scenes.indexOf(scene)
                SceneCard(
                    scene = scene,
                    isActive = scene.id == scenes.activeSceneId,
                    canMoveUp = index > 0,
                    canMoveDown = index < scenes.scenes.lastIndex,
                    canDelete = scenes.scenes.size > 1,
                    onSelect = { onSelectScene(scene.id) },
                    onEditLayers = { onEditLayers(scene.id) },
                    onRename = { renameTarget = scene },
                    onDuplicate = { onDuplicateScene(scene.id) },
                    onMoveUp = { onMoveScene(scene.id, -1) },
                    onMoveDown = { onMoveScene(scene.id, 1) },
                    onDelete = { deleteTarget = scene },
                )
            }
        }
    }

    if (adding) {
        SceneDialog(
            title = "New scene",
            confirmLabel = "Create",
            initialName = "",
            sources = availableSources,
            initialSource = scenes.active.source.takeIf { it in availableSources }
                ?: availableSources.firstOrNull()
                ?: VideoSource.SCREEN,
            onConfirm = onAddScene,
            onDismiss = { adding = false },
        )
    }

    renameTarget?.let { scene ->
        SceneDialog(
            title = "Rename scene",
            confirmLabel = "Save",
            initialName = scene.name,
            sources = null,
            initialSource = scene.source,
            onConfirm = { name, _ -> onRenameScene(scene.id, name) },
            onDismiss = { renameTarget = null },
        )
    }

    deleteTarget?.let { scene ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete ${scene.name}?") },
            text = { Text("This scene will be permanently removed.") },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteScene(scene.id)
                    deleteTarget = null
                }) {
                    Text("Delete", color = OghColors.Error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
            },
            containerColor = OghColors.SurfaceContainerHigh,
        )
    }
}

@Composable
private fun SceneCard(
    scene: Scene,
    isActive: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    canDelete: Boolean,
    onSelect: () -> Unit,
    onEditLayers: () -> Unit,
    onRename: () -> Unit,
    onDuplicate: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        border = if (isActive) BorderStroke(1.dp, OghColors.Violet) else null,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 64.dp)
                    .clickable(role = Role.Button, onClickLabel = "Use scene", onClick = onSelect)
                    .semantics { selected = isActive }
                    .padding(horizontal = 18.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = scene.name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (isActive) {
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Active",
                            style = MaterialTheme.typography.labelSmall,
                            color = OghColors.VioletLight,
                        )
                    }
                }
                Text(
                    text = sceneContentSummary(scene),
                    style = MaterialTheme.typography.bodySmall,
                    color = OghColors.OnSurfaceMuted,
                )
            }
            Box {
                Text(
                    text = "⋮",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Button) { menuOpen = true }
                        .semantics { contentDescription = "More options for ${scene.name}" }
                        .wrapContentSize(Alignment.Center),
                )
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    SceneMenuItem("Layers", enabled = true) { menuOpen = false; onEditLayers() }
                    SceneMenuItem("Rename", enabled = true) { menuOpen = false; onRename() }
                    SceneMenuItem("Duplicate", enabled = true) { menuOpen = false; onDuplicate() }
                    SceneMenuItem("Move up", enabled = canMoveUp) { menuOpen = false; onMoveUp() }
                    SceneMenuItem("Move down", enabled = canMoveDown) { menuOpen = false; onMoveDown() }
                    SceneMenuItem("Delete", enabled = canDelete) { menuOpen = false; onDelete() }
                }
            }
        }
    }
}

/** How a live session changes between scenes: Cut, or Fade with a duration. */
@Composable
private fun TransitionSetting(transition: SceneTransition, onChanged: (SceneTransition) -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Transition", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(
                text = when (transition.type) {
                    SceneTransitionType.CUT -> "Live scene changes switch immediately."
                    SceneTransitionType.FADE ->
                        "Live scene changes crossfade; a change of source fades through black."
                },
                style = MaterialTheme.typography.bodySmall,
                color = OghColors.OnSurfaceMuted,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SceneTransitionType.entries.forEach { type ->
                    TransitionChip(
                        label = type.displayName,
                        selected = transition.type == type,
                        onClick = { onChanged(transition.copy(type = type)) },
                    )
                }
            }
            if (transition.type == SceneTransitionType.FADE) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SceneTransition.DURATIONS_MS.forEach { duration ->
                        TransitionChip(
                            label = transitionDurationLabel(duration),
                            selected = transition.durationMs == duration,
                            onClick = { onChanged(transition.copy(durationMs = duration)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TransitionChip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        modifier = Modifier.heightIn(min = 48.dp),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = OghColors.Violet.copy(alpha = 0.24f),
            selectedLabelColor = OghColors.VioletLight,
        ),
    )
}

/** "0.25 s", "0.5 s", "1 s". */
internal fun transitionDurationLabel(durationMs: Int): String {
    val seconds = durationMs / 1000.0
    val text = if (seconds == seconds.toLong().toDouble()) seconds.toLong().toString() else seconds.toString()
    return "$text s"
}

/** "Back camera", or "Back camera · 2 layers" when the scene has overlays. */
internal fun sceneContentSummary(scene: Scene): String = when (val count = scene.overlays.size) {
    0 -> scene.source.displayName
    1 -> "${scene.source.displayName} · 1 layer"
    else -> "${scene.source.displayName} · $count layers"
}

@Composable
private fun SceneMenuItem(label: String, enabled: Boolean, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(label) }, enabled = enabled, onClick = onClick)
}

/**
 * Name entry for a new or renamed scene. [sources] is shown only when creating;
 * the dialog stays open with the returned error until [onConfirm] succeeds.
 */
@Composable
private fun SceneDialog(
    title: String,
    confirmLabel: String,
    initialName: String,
    sources: List<VideoSource>?,
    initialSource: VideoSource,
    onConfirm: (name: String, source: VideoSource) -> String?,
    onDismiss: () -> Unit,
) {
    // The cursor starts after an existing name, as Android rename fields do.
    var name by remember { mutableStateOf(TextFieldValue(initialName, TextRange(initialName.length))) }
    var source by remember { mutableStateOf(initialSource) }
    var error by remember { mutableStateOf<String?>(null) }
    val focusRequester = remember { FocusRequester() }
    val confirm = {
        error = onConfirm(name.text, source)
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
                    value = name,
                    onValueChange = {
                        name = if (it.text.length > SceneNames.MAX_LENGTH) {
                            it.copy(text = it.text.take(SceneNames.MAX_LENGTH))
                        } else {
                            it
                        }
                        error = null
                    },
                    label = { Text("Scene name") },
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
                if (sources != null) {
                    Text("Video source", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        sources.forEach { option ->
                            FilterChip(
                                selected = source == option,
                                onClick = { source = option },
                                label = { Text(option.displayName) },
                                modifier = Modifier.heightIn(min = 48.dp),
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = OghColors.Violet.copy(alpha = 0.24f),
                                    selectedLabelColor = OghColors.VioletLight,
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
