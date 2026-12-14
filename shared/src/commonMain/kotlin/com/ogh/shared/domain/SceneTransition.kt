package com.ogh.shared.domain

/** How a live session changes from one scene to another. */
enum class SceneTransitionType(val displayName: String) {
    /** The next scene appears on the next frame (a switch of source still cuts through black). */
    CUT("Cut"),

    /** Layers crossfade; a change of source fades through black. */
    FADE("Fade"),
}

/**
 * The transition used when a scene is selected during a session. [durationMs]
 * is the whole transition: a crossfade takes all of it, and a fade through
 * black spends half fading out and half fading in.
 */
data class SceneTransition(
    val type: SceneTransitionType = SceneTransitionType.CUT,
    val durationMs: Int = DEFAULT_DURATION_MS,
) {
    init {
        require(durationMs in DURATIONS_MS) { "Unsupported transition duration $durationMs ms" }
    }

    companion object {
        /** The durations offered; short enough that a switch never feels unresponsive. */
        val DURATIONS_MS = listOf(250, 500, 1000)
        const val DEFAULT_DURATION_MS = 500

        /** A transition from persisted values; unknown values fall back to the defaults. */
        fun restore(type: String?, durationMs: Int?): SceneTransition = SceneTransition(
            type = SceneTransitionType.entries.firstOrNull { it.name == type } ?: SceneTransitionType.CUT,
            durationMs = durationMs?.takeIf { it in DURATIONS_MS } ?: DEFAULT_DURATION_MS,
        )
    }
}
