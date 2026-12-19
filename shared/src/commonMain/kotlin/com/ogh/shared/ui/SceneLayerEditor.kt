package com.ogh.shared.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.ogh.shared.domain.CanvasPoint
import com.ogh.shared.domain.LayerCorner
import com.ogh.shared.domain.LayerCrop
import com.ogh.shared.domain.LayerFrame
import com.ogh.shared.domain.LayerGeometry
import com.ogh.shared.domain.OverlayContent
import com.ogh.shared.domain.Scene
import com.ogh.shared.domain.SceneOverlay
import com.ogh.shared.ui.theme.OghColors
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Draws [overlays] exactly as the stream composes them, on a [width]×[height]
 * transparent canvas; null when nothing is drawn. The editor preview uses it so
 * that what is placed here matches the output.
 */
typealias LayerPreviewRenderer = suspend (overlays: List<SceneOverlay>, width: Int, height: Int) -> ImageBitmap?

/** Longest edge, in pixels, of the editor's preview composition. */
private const val PREVIEW_LONG_EDGE = 960

/**
 * A scene's layers on a canvas shaped like the stream frame, edited directly:
 * tap to select, drag to move, drag a corner to resize, drag the round handle
 * to rotate, and pinch to scale and rotate. Arrow keys nudge the selected
 * layer (Shift for larger steps), +/- scale it, R rotates it by 90°, Delete
 * removes it and Escape clears the selection. Every change is also offered as
 * an accessibility action.
 *
 * A gesture is shown as a draft and committed once, when it ends. A locked
 * layer can be selected but not moved, resized, rotated, cropped or removed.
 */
@Composable
internal fun SceneLayerEditor(
    scene: Scene,
    selectedId: String?,
    onSelect: (String?) -> Unit,
    renderPreview: LayerPreviewRenderer,
    onUpdateLayout: (overlayId: String, frame: LayerFrame, rotationDegrees: Float) -> String?,
    onSetCrop: (overlayId: String, crop: LayerCrop) -> String?,
    onSetLocked: (overlayId: String, locked: Boolean) -> Unit,
    onRequestRemove: (SceneOverlay) -> Unit,
    modifier: Modifier = Modifier,
) {
    // An upright camera is composed on a portrait picture; a screen always on the landscape frame.
    var portraitPreview by rememberSaveable(scene.id) { mutableStateOf(scene.source.usesCamera) }
    var draft by remember { mutableStateOf<SceneOverlay?>(null) }
    var cropOpen by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val shown = scene.overlays.map { overlay -> if (overlay.id == draft?.id) draft!! else overlay }
    val selected = shown.firstOrNull { it.id == selectedId }
    LaunchedEffect(selectedId) {
        cropOpen = false
        error = null
    }

    fun commitLayout(overlay: SceneOverlay) {
        error = onUpdateLayout(overlay.id, overlay.frame, overlay.rotationDegrees)
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (scene.source.usesCamera) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Camera held", style = MaterialTheme.typography.bodySmall, color = OghColors.OnSurfaceMuted)
                EditorChip("Upright", selected = portraitPreview) { portraitPreview = true }
                EditorChip("Sideways", selected = !portraitPreview) { portraitPreview = false }
            }
        }
        EditorCanvas(
            scene = scene,
            shown = shown,
            selected = selected,
            portrait = portraitPreview,
            renderPreview = renderPreview,
            onSelect = onSelect,
            onDraft = { draft = it },
            onCommit = { overlay ->
                commitLayout(overlay)
                draft = null
            },
            onRequestRemove = onRequestRemove,
        )
        if (selected == null) {
            Text(
                text = if (scene.overlays.isEmpty()) {
                    "Add a layer to place it here."
                } else {
                    "Tap a layer here or in the list to edit it."
                },
                style = MaterialTheme.typography.bodySmall,
                color = OghColors.OnSurfaceMuted,
            )
        } else {
            SelectedLayerTools(
                overlay = selected,
                cropOpen = cropOpen,
                onToggleLock = { onSetLocked(selected.id, !selected.locked) },
                onRotate = {
                    commitLayout(
                        selected.copy(rotationDegrees = LayerGeometry.snapRotation(selected.rotationDegrees + 90f)),
                    )
                },
                onStraighten = { commitLayout(selected.copy(rotationDegrees = 0f)) },
                onToggleCrop = { cropOpen = !cropOpen },
                onRemove = { onRequestRemove(selected) },
            )
            if (cropOpen && selected.content is OverlayContent.Image && !selected.locked) {
                CropControls(
                    crop = selected.crop,
                    onChange = { crop -> draft = selected.copy(crop = crop) },
                    onCommit = { crop ->
                        error = onSetCrop(selected.id, crop)
                        draft = null
                    },
                )
            }
        }
        error?.let { message ->
            Text(message, style = MaterialTheme.typography.bodySmall, color = OghColors.Error)
        }
    }
}

private enum class DragMode { MOVE, RESIZE, ROTATE }

@Composable
private fun EditorCanvas(
    scene: Scene,
    shown: List<SceneOverlay>,
    selected: SceneOverlay?,
    portrait: Boolean,
    renderPreview: LayerPreviewRenderer,
    onSelect: (String?) -> Unit,
    onDraft: (SceneOverlay) -> Unit,
    onCommit: (SceneOverlay) -> Unit,
    onRequestRemove: (SceneOverlay) -> Unit,
) {
    val density = LocalDensity.current
    val touchSlop = LocalViewConfiguration.current.touchSlop
    val windowHeight = with(density) { LocalWindowInfo.current.containerSize.height.toDp() }
    val focusRequester = remember { FocusRequester() }
    val currentShown by rememberUpdatedState(shown)
    val currentSelected by rememberUpdatedState(selected)
    val currentOnSelect by rememberUpdatedState(onSelect)
    val currentOnDraft by rememberUpdatedState(onDraft)
    val currentOnCommit by rememberUpdatedState(onCommit)

    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val aspect = if (portrait) 9f / 16f else 16f / 9f
        // Leave room for the tools and the list, also in landscape.
        val maxHeight = windowHeight * 0.55f
        val width = minOf(maxWidth, maxHeight * aspect)
        val height = width / aspect
        val (renderWidth, renderHeight) = with(density) {
            val w = width.toPx()
            val h = height.toPx()
            val scale = minOf(1f, PREVIEW_LONG_EDGE / max(w, h))
            max(1, (w * scale).roundToInt()) to max(1, (h * scale).roundToInt())
        }
        val preview by produceState<ImageBitmap?>(null, shown, renderWidth, renderHeight) {
            value = renderPreview(shown, renderWidth, renderHeight)
        }

        Box(
            modifier = Modifier
                .size(width, height)
                .semantics { contentDescription = "Layer editor for ${scene.name}" }
                .focusRequester(focusRequester)
                .focusable()
                .onPreviewKeyEvent { event ->
                    val overlay = currentSelected
                    if (event.type != KeyEventType.KeyDown || overlay == null) return@onPreviewKeyEvent false
                    if (event.key == Key.Escape) {
                        currentOnSelect(null)
                        return@onPreviewKeyEvent true
                    }
                    if (overlay.locked) return@onPreviewKeyEvent false
                    val step = if (event.isShiftPressed) LayerGeometry.LARGE_NUDGE_STEP else LayerGeometry.NUDGE_STEP
                    val changed = when (event.key) {
                        Key.DirectionLeft -> overlay.copy(frame = LayerGeometry.moved(overlay.frame, -step, 0f))
                        Key.DirectionRight -> overlay.copy(frame = LayerGeometry.moved(overlay.frame, step, 0f))
                        Key.DirectionUp -> overlay.copy(frame = LayerGeometry.moved(overlay.frame, 0f, -step))
                        Key.DirectionDown -> overlay.copy(frame = LayerGeometry.moved(overlay.frame, 0f, step))
                        Key.Plus, Key.Equals ->
                            overlay.copy(frame = LayerGeometry.scaled(overlay.frame, LayerGeometry.SCALE_STEP))
                        Key.Minus ->
                            overlay.copy(frame = LayerGeometry.scaled(overlay.frame, 1f / LayerGeometry.SCALE_STEP))
                        Key.R -> overlay.copy(
                            rotationDegrees = LayerGeometry.snapRotation(overlay.rotationDegrees + 90f),
                        )
                        Key.Delete, Key.Backspace -> {
                            onRequestRemove(overlay)
                            return@onPreviewKeyEvent true
                        }
                        else -> return@onPreviewKeyEvent false
                    }
                    currentOnCommit(changed)
                    true
                }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        focusRequester.requestFocus()
                        val canvasWidth = size.width.toFloat()
                        val canvasHeight = size.height.toFloat()
                        val point = CanvasPoint(down.position.x, down.position.y)
                        val handleRadius = 24.dp.toPx()
                        val handleDistance = RotationHandleDistance.toPx()
                        val active = currentSelected?.takeIf { !it.locked && it.visible }

                        var mode = DragMode.MOVE
                        var corner = LayerCorner.BOTTOM_RIGHT
                        // A handle below the layer points at its bottom edge; fixed for the gesture.
                        var handleBelow = false
                        var target: SceneOverlay? = null
                        if (active != null) {
                            val rotationHandle = rotationHandle(active, canvasWidth, canvasHeight, handleDistance)
                            val nearCorner = LayerCorner.entries.firstOrNull { candidate ->
                                distance(
                                    point,
                                    LayerGeometry.cornerPosition(
                                        active.frame, active.rotationDegrees, candidate, canvasWidth, canvasHeight,
                                    ),
                                ) <= handleRadius
                            }
                            when {
                                distance(point, rotationHandle) <= handleRadius -> {
                                    mode = DragMode.ROTATE
                                    handleBelow = LayerGeometry.rotationHandleBelow(
                                        active.frame, active.rotationDegrees, canvasWidth, canvasHeight, handleDistance,
                                    )
                                    target = active
                                }
                                nearCorner != null -> {
                                    mode = DragMode.RESIZE
                                    corner = nearCorner
                                    target = active
                                }
                            }
                        }
                        if (target == null) {
                            val hit = LayerGeometry.hitTest(currentShown, point, canvasWidth, canvasHeight)
                            if (hit == null) {
                                // Not consumed, so the list can still scroll from here.
                                if (waitForUpOrCancellation() != null) currentOnSelect(null)
                                return@awaitEachGesture
                            }
                            currentOnSelect(hit.id)
                            if (hit.locked) {
                                down.consume()
                                return@awaitEachGesture
                            }
                            target = hit
                        }
                        down.consume()

                        var working: SceneOverlay = target
                        var dragging = mode != DragMode.MOVE
                        var travelled = Offset.Zero
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (mode == DragMode.MOVE && pressed.size >= 2) {
                                val pan = event.calculatePan()
                                working = working.copy(
                                    frame = LayerGeometry.moved(
                                        LayerGeometry.scaled(working.frame, event.calculateZoom()),
                                        pan.x / canvasWidth,
                                        pan.y / canvasHeight,
                                    ),
                                    rotationDegrees = LayerGeometry.normalizeRotation(
                                        working.rotationDegrees + event.calculateRotation(),
                                    ),
                                )
                                dragging = true
                            } else {
                                val change = pressed.first()
                                val position = CanvasPoint(change.position.x, change.position.y)
                                when (mode) {
                                    DragMode.MOVE -> {
                                        val delta = change.positionChange()
                                        travelled += delta
                                        if (dragging || travelled.getDistance() > touchSlop) {
                                            dragging = true
                                            working = working.copy(
                                                frame = LayerGeometry.moved(
                                                    working.frame,
                                                    delta.x / canvasWidth,
                                                    delta.y / canvasHeight,
                                                ),
                                            )
                                        }
                                    }
                                    DragMode.RESIZE -> working = working.copy(
                                        frame = LayerGeometry.resizedFromCorner(
                                            working.frame, working.rotationDegrees, corner, position,
                                            canvasWidth, canvasHeight,
                                        ),
                                    )
                                    DragMode.ROTATE -> {
                                        val towards = LayerGeometry.rotationTowards(
                                            working.frame, working.rotationDegrees, position,
                                            canvasWidth, canvasHeight,
                                        )
                                        working = working.copy(
                                            rotationDegrees = if (handleBelow) {
                                                LayerGeometry.snapRotation(towards + 180f)
                                            } else {
                                                towards
                                            },
                                        )
                                    }
                                }
                            }
                            if (dragging) currentOnDraft(working)
                            event.changes.forEach { it.consume() }
                        }
                        if (dragging && working != target) currentOnCommit(working)
                    }
                },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(8.dp))
                    .background(OghColors.SurfaceContainerHigh)
                    .border(1.dp, OghColors.Outline, RoundedCornerShape(8.dp)),
            ) {
                Text(
                    text = scene.source.displayName,
                    style = MaterialTheme.typography.labelLarge,
                    color = OghColors.OnSurfaceMuted,
                    modifier = Modifier.align(Alignment.Center),
                )
                preview?.let { bitmap ->
                    Image(
                        bitmap = bitmap,
                        contentDescription = null,
                        contentScale = ContentScale.FillBounds,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            // Handles at an edge stay visible; a rotated frame never spills over the tools.
            Box(
                Modifier
                    .requiredSize(width + HandleMargin * 2, height + HandleMargin * 2)
                    .clipToBounds()
                    .padding(HandleMargin),
            ) {
                LayerOutlines(shown = shown, selected = selected)
            }
            LayerSemantics(
                shown = shown,
                selected = selected,
                canvasWidth = width,
                canvasHeight = height,
                onSelect = onSelect,
                onCommit = onCommit,
            )
        }
    }
}

private val RotationHandleDistance = 28.dp

/** How far outlines and handles may be drawn outside the canvas. */
private val HandleMargin = 12.dp

/** The rotation handle above the layer, or below it when there is no room above. */
private fun rotationHandle(overlay: SceneOverlay, width: Float, height: Float, distance: Float): CanvasPoint {
    val below = LayerGeometry.rotationHandleBelow(overlay.frame, overlay.rotationDegrees, width, height, distance)
    return LayerGeometry.rotationHandlePosition(overlay.frame, overlay.rotationDegrees, width, height, distance, below)
}

/** Thin outlines for every visible layer, and frame, corner and rotation handles for the selected one. */
@Composable
private fun LayerOutlines(shown: List<SceneOverlay>, selected: SceneOverlay?) {
    Canvas(Modifier.fillMaxSize()) {
        fun outline(overlay: SceneOverlay): Path = Path().apply {
            val corners = listOf(
                LayerCorner.TOP_LEFT,
                LayerCorner.TOP_RIGHT,
                LayerCorner.BOTTOM_RIGHT,
                LayerCorner.BOTTOM_LEFT,
            ).map { LayerGeometry.cornerPosition(overlay.frame, overlay.rotationDegrees, it, size.width, size.height) }
            moveTo(corners[0].x, corners[0].y)
            corners.drop(1).forEach { lineTo(it.x, it.y) }
            close()
        }

        shown.filter { it.visible && it.id != selected?.id }.forEach { overlay ->
            drawPath(outline(overlay), Color.White.copy(alpha = 0.35f), style = Stroke(width = 1.dp.toPx()))
        }
        selected ?: return@Canvas
        val dashed = selected.locked || !selected.visible
        drawPath(
            outline(selected),
            OghColors.VioletLight,
            style = Stroke(
                width = 2.dp.toPx(),
                pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(10f, 8f)) else null,
            ),
        )
        if (dashed) return@Canvas
        LayerCorner.entries.forEach { corner ->
            val point = LayerGeometry.cornerPosition(selected.frame, selected.rotationDegrees, corner, size.width, size.height)
            drawCircle(Color.White, radius = 7.dp.toPx(), center = Offset(point.x, point.y))
            drawCircle(OghColors.Violet, radius = 7.dp.toPx(), center = Offset(point.x, point.y), style = Stroke(2.dp.toPx()))
        }
        val distance = RotationHandleDistance.toPx()
        val below = LayerGeometry.rotationHandleBelow(
            selected.frame, selected.rotationDegrees, size.width, size.height, distance,
        )
        val handle = rotationHandle(selected, size.width, size.height, distance)
        val edgeMiddle = LayerGeometry.rotationHandlePosition(
            selected.frame, selected.rotationDegrees, size.width, size.height, 0f, below,
        )
        drawLine(OghColors.VioletLight, Offset(edgeMiddle.x, edgeMiddle.y), Offset(handle.x, handle.y), 2.dp.toPx())
        drawCircle(OghColors.Violet, radius = 9.dp.toPx(), center = Offset(handle.x, handle.y))
        drawCircle(Color.White, radius = 9.dp.toPx(), center = Offset(handle.x, handle.y), style = Stroke(2.dp.toPx()))
    }
}

/**
 * One accessibility node per layer, over its frame: it can be selected, and
 * the selected, unlocked layer offers move, resize and rotate actions.
 */
@Composable
private fun LayerSemantics(
    shown: List<SceneOverlay>,
    selected: SceneOverlay?,
    canvasWidth: androidx.compose.ui.unit.Dp,
    canvasHeight: androidx.compose.ui.unit.Dp,
    onSelect: (String?) -> Unit,
    onCommit: (SceneOverlay) -> Unit,
) {
    val density = LocalDensity.current
    // Top first, the order a screen reader user expects from the list.
    shown.asReversed().filter { it.visible || it.id == selected?.id }.forEach { overlay ->
        val isSelected = overlay.id == selected?.id
        val description = buildString {
            append(overlayLabel(overlay))
            append(" layer")
            if (overlay.locked) append(", locked")
            if (!overlay.visible) append(", hidden")
            if (overlay.rotationDegrees != 0f) append(", rotated ${overlay.rotationDegrees.roundToInt()} degrees")
        }
        val actions = if (isSelected && !overlay.locked) layerActions(overlay, onCommit) else emptyList()
        Box(
            Modifier
                .offset {
                    with(density) {
                        IntOffset(
                            (overlay.frame.x * canvasWidth.toPx()).roundToInt(),
                            (overlay.frame.y * canvasHeight.toPx()).roundToInt(),
                        )
                    }
                }
                .size(canvasWidth * overlay.frame.width, canvasHeight * overlay.frame.height)
                .semantics {
                    contentDescription = description
                    this.selected = isSelected
                    onClick(label = "Select") {
                        onSelect(overlay.id)
                        true
                    }
                    if (actions.isNotEmpty()) customActions = actions
                },
        )
    }
}

private fun layerActions(overlay: SceneOverlay, onCommit: (SceneOverlay) -> Unit): List<CustomAccessibilityAction> {
    val step = LayerGeometry.LARGE_NUDGE_STEP
    fun action(label: String, change: (SceneOverlay) -> SceneOverlay) = CustomAccessibilityAction(label) {
        onCommit(change(overlay))
        true
    }
    return listOf(
        action("Move left") { it.copy(frame = LayerGeometry.moved(it.frame, -step, 0f)) },
        action("Move right") { it.copy(frame = LayerGeometry.moved(it.frame, step, 0f)) },
        action("Move up") { it.copy(frame = LayerGeometry.moved(it.frame, 0f, -step)) },
        action("Move down") { it.copy(frame = LayerGeometry.moved(it.frame, 0f, step)) },
        action("Make larger") { it.copy(frame = LayerGeometry.scaled(it.frame, LayerGeometry.SCALE_STEP)) },
        action("Make smaller") { it.copy(frame = LayerGeometry.scaled(it.frame, 1f / LayerGeometry.SCALE_STEP)) },
        action("Rotate 90 degrees") {
            it.copy(rotationDegrees = LayerGeometry.snapRotation(it.rotationDegrees + 90f))
        },
    )
}

@Composable
private fun SelectedLayerTools(
    overlay: SceneOverlay,
    cropOpen: Boolean,
    onToggleLock: () -> Unit,
    onRotate: () -> Unit,
    onStraighten: () -> Unit,
    onToggleCrop: () -> Unit,
    onRemove: () -> Unit,
) {
    val editable = !overlay.locked
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = when {
                overlay.locked -> "${overlayLabel(overlay)} is locked. Unlock it to move, resize, rotate or crop it."
                else -> "Drag to move, drag a corner to resize, drag the round handle to rotate, or pinch."
            },
            style = MaterialTheme.typography.bodySmall,
            color = OghColors.OnSurfaceMuted,
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EditorChip(if (overlay.locked) "Unlock" else "Lock", selected = overlay.locked, onClick = onToggleLock)
            EditorChip("Rotate 90°", enabled = editable, onClick = onRotate)
            EditorChip("Straighten", enabled = editable && overlay.rotationDegrees != 0f, onClick = onStraighten)
            if (overlay.content is OverlayContent.Image) {
                EditorChip("Crop", selected = cropOpen && editable, enabled = editable, onClick = onToggleCrop)
            }
            EditorChip("Remove", enabled = editable, onClick = onRemove)
        }
    }
}

@Composable
private fun CropControls(crop: LayerCrop, onChange: (LayerCrop) -> Unit, onCommit: (LayerCrop) -> Unit) {
    var working by remember(crop) { mutableStateOf(crop) }
    Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
        listOf(
            "Left" to LayerCrop::left,
            "Top" to LayerCrop::top,
            "Right" to LayerCrop::right,
            "Bottom" to LayerCrop::bottom,
        ).forEach { (label, edge) ->
            val value = edge.get(working)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "$label ${(value * 100).roundToInt()} %",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.width(92.dp),
                )
                Slider(
                    value = value,
                    onValueChange = { changed ->
                        working = when (label) {
                            "Left" -> working.copy(left = changed)
                            "Top" -> working.copy(top = changed)
                            "Right" -> working.copy(right = changed)
                            else -> working.copy(bottom = changed)
                        }
                        onChange(working)
                    },
                    onValueChangeFinished = { onCommit(working) },
                    valueRange = 0f..LayerCrop.MAX_EDGE,
                    colors = SliderDefaults.colors(thumbColor = OghColors.VioletLight, activeTrackColor = OghColors.Violet),
                    modifier = Modifier.weight(1f).semantics { contentDescription = "Crop $label" },
                )
            }
        }
        TextButton(
            onClick = { onCommit(LayerCrop.NONE) },
            enabled = !crop.isNone,
            modifier = Modifier.heightIn(min = 48.dp),
        ) { Text("Reset crop") }
    }
}

@Composable
private fun EditorChip(
    label: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        label = { Text(label) },
        modifier = Modifier.heightIn(min = 48.dp),
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = OghColors.Violet.copy(alpha = 0.24f),
            selectedLabelColor = OghColors.VioletLight,
        ),
    )
}

private fun distance(a: CanvasPoint, b: CanvasPoint): Float = hypot(a.x - b.x, a.y - b.y)
