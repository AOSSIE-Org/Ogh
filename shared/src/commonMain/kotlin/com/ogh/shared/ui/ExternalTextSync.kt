package com.ogh.shared.ui

import com.ogh.shared.domain.LatencyMode
import com.ogh.shared.domain.PrivacyStatus
import com.ogh.shared.domain.StreamMetadata

/**
 * Coordinates an imperative local value with an externally observed value (such as
 * asynchronously loaded settings) so delayed echoes of local edits never reset local state.
 */
internal class ExternalValueSync<T>(initialValue: T) {
    private var lastExternalValue = initialValue
    private val pendingLocalValues = ArrayDeque<T>()

    /** Records a local edit; returns true if the parent callback should be invoked. */
    fun onLocalChange(value: T): Boolean {
        if (value == lastExternalValue && pendingLocalValues.isEmpty()) return false
        if (pendingLocalValues.lastOrNull() == value) return false
        pendingLocalValues.addLast(value)
        return true
    }

    /**
     * Handles an external value update; returns true only when [value] did not originate
     * from a pending local edit and should replace the local state.
     */
    fun onExternalValue(value: T): Boolean {
        lastExternalValue = value
        val matchIndex = pendingLocalValues.indexOf(value)
        if (matchIndex >= 0) {
            repeat(matchIndex + 1) { pendingLocalValues.removeFirst() }
            return false
        }
        pendingLocalValues.clear()
        return true
    }
}

/**
 * Coordinates an imperative `TextFieldState` with an externally observed [String] value
 * (such as asynchronously loaded settings) so delayed echoes of local edits never reset
 * the field or its cursor/selection state.
 */
internal class ExternalTextSync(initialValue: String) {
    private val sync = ExternalValueSync(initialValue)

    /** Records a local edit; returns true if the parent callback should be invoked. */
    fun onLocalChange(text: String): Boolean = sync.onLocalChange(text)

    /**
     * Handles an external value update; returns true only when [text] did not originate
     * from a pending local edit and should replace the local text-field state.
     */
    fun onExternalValue(text: String): Boolean = sync.onExternalValue(text)
}

/**
 * Coordinates Settings `Stream details` text fields and chip selections with external
 * [StreamMetadata] updates so neither delayed text-flow emissions nor intermediate external
 * echoes overwrite newer local text or chip choices, and pending text edits can be flushed
 * synchronously on disposal.
 */
internal class StreamDetailsSync(initialMetadata: StreamMetadata) {
    private val titleSync = ExternalTextSync(initialMetadata.title)
    private val descriptionSync = ExternalTextSync(initialMetadata.description)
    private val privacySync = ExternalValueSync(initialMetadata.privacyStatus)
    private val latencySync = ExternalValueSync(initialMetadata.latencyMode)
    private var currentMetadata = initialMetadata

    fun onExternalTitle(title: String): Boolean {
        val shouldApply = titleSync.onExternalValue(title)
        if (shouldApply) {
            currentMetadata = currentMetadata.copy(title = title)
        }
        return shouldApply
    }

    fun onExternalDescription(description: String): Boolean {
        val shouldApply = descriptionSync.onExternalValue(description)
        if (shouldApply) {
            currentMetadata = currentMetadata.copy(description = description)
        }
        return shouldApply
    }

    fun onExternalPrivacy(privacyStatus: PrivacyStatus) {
        if (privacySync.onExternalValue(privacyStatus)) {
            currentMetadata = currentMetadata.copy(privacyStatus = privacyStatus)
        }
    }

    fun onExternalLatency(latencyMode: LatencyMode) {
        if (latencySync.onExternalValue(latencyMode)) {
            currentMetadata = currentMetadata.copy(latencyMode = latencyMode)
        }
    }

    fun onLocalTextChanged(title: String, description: String): StreamMetadata? {
        val titleChanged = titleSync.onLocalChange(title)
        val descriptionChanged = descriptionSync.onLocalChange(description)
        if (!titleChanged && !descriptionChanged) return null
        val updated = currentMetadata.copy(title = title, description = description)
        currentMetadata = updated
        return updated
    }

    fun onPrivacySelected(
        title: String,
        description: String,
        privacyStatus: PrivacyStatus,
    ): StreamMetadata? {
        val titleChanged = titleSync.onLocalChange(title)
        val descriptionChanged = descriptionSync.onLocalChange(description)
        val privacyChanged = privacySync.onLocalChange(privacyStatus)
        if (!titleChanged && !descriptionChanged && !privacyChanged) return null
        val updated = currentMetadata.copy(
            title = title,
            description = description,
            privacyStatus = privacyStatus,
        )
        currentMetadata = updated
        return updated
    }

    fun onLatencySelected(
        title: String,
        description: String,
        latencyMode: LatencyMode,
    ): StreamMetadata? {
        val titleChanged = titleSync.onLocalChange(title)
        val descriptionChanged = descriptionSync.onLocalChange(description)
        val latencyChanged = latencySync.onLocalChange(latencyMode)
        if (!titleChanged && !descriptionChanged && !latencyChanged) return null
        val updated = currentMetadata.copy(
            title = title,
            description = description,
            latencyMode = latencyMode,
        )
        currentMetadata = updated
        return updated
    }
}
