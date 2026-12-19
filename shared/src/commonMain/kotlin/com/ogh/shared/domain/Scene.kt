package com.ogh.shared.domain

/**
 * A named, reusable description of what the single video pipeline publishes.
 *
 * [source] is the full-frame base the pipeline captures; [overlays] are drawn
 * above it, bottom first, into the same encoded output. Its [id] is stable for
 * the scene's lifetime: renaming, reordering, or selecting never changes it,
 * and a duplicate always receives a new one.
 */
data class Scene(
    val id: String,
    val name: String,
    val source: VideoSource,
    val overlays: List<SceneOverlay> = emptyList(),
)

/**
 * A visual layer drawn above a scene's base source. [id] is unique within its
 * scene and stable while the overlay exists. Hidden overlays keep their place
 * in the order but are not drawn.
 *
 * The content is fitted into [frame], then turned clockwise by
 * [rotationDegrees] around the frame's center. [crop] removes part of an
 * image before it is fitted. A [locked] layer keeps its frame, rotation and
 * crop and cannot be removed; it can still be hidden, reordered and unlocked.
 */
data class SceneOverlay(
    val id: String,
    val content: OverlayContent,
    val frame: LayerFrame,
    val visible: Boolean = true,
    val rotationDegrees: Float = 0f,
    val crop: LayerCrop = LayerCrop.NONE,
    val locked: Boolean = false,
)

/** What an overlay draws. Content always keeps its own aspect ratio inside the overlay's frame. */
sealed interface OverlayContent {
    /** A user-selected image, referenced by a persisted document URI and never copied. */
    data class Image(val uri: String) : OverlayContent

    /** A single line of text in [colorHex] (`#RRGGBB`). */
    data class Text(val text: String, val colorHex: String) : OverlayContent
}

/**
 * Where an overlay is drawn, as fractions of the encoded frame: [x] and [y]
 * are the top-left corner, [width] and [height] the size. The content is
 * fitted inside this rectangle without distortion.
 */
data class LayerFrame(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
) {
    /** Whether the rectangle has a size and lies within the frame. */
    val isValid: Boolean
        get() = width > 0f && height > 0f &&
            x >= 0f && y >= 0f &&
            x + width <= 1f + EPSILON && y + height <= 1f + EPSILON

    private companion object {
        const val EPSILON = 0.0001f
    }
}

/**
 * The part of an image removed before it is fitted into its frame, as
 * fractions of the image cut from each edge. At least 10 % of the image
 * remains in each direction.
 */
data class LayerCrop(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f,
) {
    val isValid: Boolean
        get() = listOf(left, top, right, bottom).all { it.isFinite() && it >= 0f && it <= MAX_EDGE } &&
            left + right <= MAX_TOTAL + EPSILON && top + bottom <= MAX_TOTAL + EPSILON

    val isNone: Boolean
        get() = this == NONE

    companion object {
        val NONE = LayerCrop()

        /** The most that can be cut from one edge. */
        const val MAX_EDGE = 0.45f

        /** The most that can be cut from two opposite edges together. */
        const val MAX_TOTAL = 0.9f
        private const val EPSILON = 0.0001f
    }
}

/** Placement presets; a layer can also be placed freely in the editor. */
enum class OverlayPosition(val displayName: String, val frame: LayerFrame) {
    FULL_FRAME("Full frame", LayerFrame(0f, 0f, 1f, 1f)),
    CENTER("Center", LayerFrame(0.25f, 0.25f, 0.5f, 0.5f)),
    TOP_LEFT("Top left", LayerFrame(0.03f, 0.04f, 0.3f, 0.3f)),
    TOP_RIGHT("Top right", LayerFrame(0.67f, 0.04f, 0.3f, 0.3f)),
    BOTTOM_LEFT("Bottom left", LayerFrame(0.03f, 0.66f, 0.3f, 0.3f)),
    BOTTOM_RIGHT("Bottom right", LayerFrame(0.67f, 0.66f, 0.3f, 0.3f)),
    TOP_BAR("Top bar", LayerFrame(0.05f, 0.04f, 0.9f, 0.12f)),
    BOTTOM_BAR("Bottom bar", LayerFrame(0.05f, 0.82f, 0.9f, 0.12f)),
    ;

    companion object {
        /** The preset matching [frame], or null for a frame placed some other way. */
        fun of(frame: LayerFrame): OverlayPosition? = entries.firstOrNull { it.frame == frame }
    }
}

/** Limits and validation for overlays. */
object SceneOverlays {
    /** Overlays per scene, above the base source, bounded so composition stays affordable. */
    const val MAX_PER_SCENE = 5
    const val MAX_TEXT_LENGTH = 80

    /** Returns an error message, or null when [text] can be shown. */
    fun validateText(text: String): String? {
        val trimmed = text.trim()
        return when {
            trimmed.isEmpty() -> "Enter some text"
            trimmed.length > MAX_TEXT_LENGTH -> "Use $MAX_TEXT_LENGTH characters or fewer"
            else -> null
        }
    }

    /** Whether [overlay] can be restored and drawn. */
    fun isValid(overlay: SceneOverlay): Boolean = overlay.id.isNotBlank() &&
        overlay.frame.isValid &&
        overlay.rotationDegrees.isFinite() && overlay.rotationDegrees >= 0f && overlay.rotationDegrees < 360f &&
        overlay.crop.isValid &&
        when (val content = overlay.content) {
            is OverlayContent.Image -> content.uri.isNotBlank()
            is OverlayContent.Text -> validateText(content.text) == null &&
                isColorHex(content.colorHex) &&
                overlay.crop.isNone
        }

    /**
     * Repairs the editing state of a restored [overlay] instead of dropping it:
     * the rotation is brought into 0–360° (0 when unusable), and a crop that is
     * invalid or applied to text is removed.
     */
    fun sanitize(overlay: SceneOverlay): SceneOverlay = overlay.copy(
        rotationDegrees = if (overlay.rotationDegrees.isFinite()) {
            LayerGeometry.normalizeRotation(overlay.rotationDegrees)
        } else {
            0f
        },
        crop = overlay.crop.takeIf { it.isValid && overlay.content is OverlayContent.Image } ?: LayerCrop.NONE,
    )

    private fun isColorHex(value: String): Boolean =
        value.length == 7 && value[0] == '#' && value.drop(1).all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }
}

/**
 * The user's scenes, in display order, and the one that is active.
 *
 * Always holds at least one scene, unique IDs, and an active scene that exists.
 * Every operation returns a new collection; an operation that does not apply
 * (an unknown ID, removing the last scene, moving past either end) returns
 * this collection unchanged.
 */
data class SceneCollection(
    val scenes: List<Scene>,
    val activeSceneId: String,
) {
    init {
        require(scenes.isNotEmpty()) { "At least one scene is required" }
        require(scenes.distinctBy(Scene::id).size == scenes.size) { "Scene IDs must be unique" }
        require(scenes.any { it.id == activeSceneId }) { "The active scene must exist" }
    }

    /** The scene whose source the pipeline publishes. */
    val active: Scene
        get() = scenes.first { it.id == activeSceneId }

    fun find(id: String): Scene? = scenes.firstOrNull { it.id == id }

    /** Appends [scene]; ignored when its ID is already used. */
    fun added(scene: Scene): SceneCollection =
        if (find(scene.id) != null) this else copy(scenes = scenes + scene)

    fun renamed(id: String, name: String): SceneCollection =
        if (find(id) == null) this else copy(scenes = scenes.map { if (it.id == id) it.copy(name = name) else it })

    /** Inserts a copy of [id] directly after it, with [newId] and an unused "… copy" name. */
    fun duplicated(id: String, newId: String): SceneCollection {
        val original = find(id) ?: return this
        if (find(newId) != null) return this
        val copy = original.copy(id = newId, name = SceneNames.copyName(original.name, scenes))
        val index = scenes.indexOf(original)
        return copy(scenes = scenes.toMutableList().apply { add(index + 1, copy) })
    }

    /** Moves [id] by [offset] positions; ignored when that would pass either end. */
    fun moved(id: String, offset: Int): SceneCollection {
        val from = scenes.indexOfFirst { it.id == id }
        val to = from + offset
        if (from < 0 || offset == 0 || to !in scenes.indices) return this
        return copy(scenes = scenes.toMutableList().apply { add(to, removeAt(from)) })
    }

    /** Removes [id] unless it is the last scene. Removing the active scene activates its neighbor. */
    fun removed(id: String): SceneCollection {
        val index = scenes.indexOfFirst { it.id == id }
        if (index < 0 || scenes.size == 1) return this
        val remaining = scenes.filterNot { it.id == id }
        val active = if (id == activeSceneId) remaining[minOf(index, remaining.lastIndex)].id else activeSceneId
        return SceneCollection(remaining, active)
    }

    fun selected(id: String): SceneCollection =
        if (find(id) == null) this else copy(activeSceneId = id)

    /** Changes the source of the active scene, for example from the Preview source controls. */
    fun withActiveSource(source: VideoSource): SceneCollection =
        copy(scenes = scenes.map { if (it.id == activeSceneId) it.copy(source = source) else it })

    // --- Overlays ---

    /** Adds [overlay] on top of scene [sceneId]; ignored at the limit or when its ID is used there. */
    fun overlayAdded(sceneId: String, overlay: SceneOverlay): SceneCollection = withScene(sceneId) { scene ->
        if (scene.overlays.size >= SceneOverlays.MAX_PER_SCENE ||
            scene.overlays.any { it.id == overlay.id }
        ) {
            scene
        } else {
            scene.copy(overlays = scene.overlays + overlay)
        }
    }

    fun overlayRemoved(sceneId: String, overlayId: String): SceneCollection = withScene(sceneId) { scene ->
        scene.copy(overlays = scene.overlays.filterNot { it.id == overlayId })
    }

    /** Moves an overlay toward the top (positive) or bottom (negative); ignored past either end. */
    fun overlayMoved(sceneId: String, overlayId: String, offset: Int): SceneCollection =
        withScene(sceneId) { scene ->
            val from = scene.overlays.indexOfFirst { it.id == overlayId }
            val to = from + offset
            if (from < 0 || offset == 0 || to !in scene.overlays.indices) {
                scene
            } else {
                scene.copy(overlays = scene.overlays.toMutableList().apply { add(to, removeAt(from)) })
            }
        }

    /** Replaces an overlay with the same ID, for example to show, hide, move, or edit it. */
    fun overlayUpdated(sceneId: String, overlay: SceneOverlay): SceneCollection = withScene(sceneId) { scene ->
        scene.copy(overlays = scene.overlays.map { if (it.id == overlay.id) overlay else it })
    }

    private fun withScene(sceneId: String, transform: (Scene) -> Scene): SceneCollection {
        val scene = find(sceneId) ?: return this
        val changed = transform(scene)
        return if (changed == scene) this else copy(scenes = scenes.map { if (it.id == sceneId) changed else it })
    }

    companion object {
        const val DEFAULT_SCENE_ID = "scene-main"
        const val DEFAULT_SCENE_NAME = "Main"

        /** The single scene every installation starts with. */
        fun default(source: VideoSource = VideoSource.SCREEN): SceneCollection = SceneCollection(
            scenes = listOf(Scene(DEFAULT_SCENE_ID, DEFAULT_SCENE_NAME, source)),
            activeSceneId = DEFAULT_SCENE_ID,
        )

        /**
         * Rebuilds a collection from persisted values that may be incomplete or
         * inconsistent, keeping every scene that has a usable ID:
         * - scenes with a blank or repeated ID, and invalid or surplus overlays, are dropped;
         * - an overlay's rotation and crop are repaired rather than dropping the overlay;
         * - names are trimmed, a blank name becomes "Scene", a long one is shortened,
         *   and a name equal to an earlier one ignoring case gets " 2", " 3", …
         *   so the same rules hold as for names entered by the user;
         * - a missing active scene falls back to the first one, and an empty
         *   result becomes the default scene using [fallbackSource].
         */
        fun restore(
            scenes: List<Scene>,
            activeSceneId: String?,
            fallbackSource: VideoSource,
        ): SceneCollection {
            val accepted = mutableListOf<Scene>()
            scenes
                .filter { it.id.isNotBlank() }
                .distinctBy(Scene::id)
                .forEach { scene ->
                    accepted += scene.copy(
                        name = SceneNames.unique(SceneNames.normalize(scene.name), accepted),
                        overlays = scene.overlays
                            .map(SceneOverlays::sanitize)
                            .filter(SceneOverlays::isValid)
                            .distinctBy(SceneOverlay::id)
                            .take(SceneOverlays.MAX_PER_SCENE),
                    )
                }
            val valid: List<Scene> = accepted
            if (valid.isEmpty()) return default(fallbackSource)
            val active = valid.firstOrNull { it.id == activeSceneId }?.id ?: valid.first().id
            return SceneCollection(valid, active)
        }
    }
}

/** Rules for user-entered scene names. */
object SceneNames {
    const val MAX_LENGTH = 32

    /**
     * Returns an error message, or null when [name] is acceptable. Names are
     * compared trimmed and case-insensitively; [editingId] is the scene being
     * renamed, which may keep its own name.
     */
    fun validate(
        name: String,
        scenes: List<Scene> = emptyList(),
        editingId: String? = null,
    ): String? {
        val trimmed = name.trim()
        return when {
            trimmed.isEmpty() -> "Enter a scene name"
            trimmed.length > MAX_LENGTH -> "Use $MAX_LENGTH characters or fewer"
            scenes.any { it.id != editingId && it.name.trim().equals(trimmed, ignoreCase = true) } ->
                "A scene with this name already exists"
            else -> null
        }
    }

    /** [name] trimmed and shortened to a valid length; a blank name becomes "Scene". */
    fun normalize(name: String): String =
        name.trim().take(MAX_LENGTH).trimEnd().ifEmpty { FALLBACK_NAME }

    /** [name] itself when no scene uses it, ignoring case; otherwise "Name 2", "Name 3", … */
    fun unique(name: String, scenes: List<Scene>): String {
        if (validate(name, scenes) == null) return name
        var number = 2
        while (true) {
            val suffix = " $number"
            val candidate = name.take(MAX_LENGTH - suffix.length).trimEnd() + suffix
            if (validate(candidate, scenes) == null) return candidate
            number++
        }
    }

    private const val FALLBACK_NAME = "Scene"

    /** "Name copy", then "Name copy 2", … — shortened so the result stays a valid name. */
    fun copyName(name: String, scenes: List<Scene>): String {
        var number = 1
        while (true) {
            val suffix = if (number == 1) " copy" else " copy $number"
            val candidate = name.trim().take(MAX_LENGTH - suffix.length).trimEnd() + suffix
            if (validate(candidate, scenes) == null) return candidate
            number++
        }
    }
}
