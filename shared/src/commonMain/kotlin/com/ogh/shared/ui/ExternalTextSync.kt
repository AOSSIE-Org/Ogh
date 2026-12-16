package com.ogh.shared.ui

/**
 * Coordinates an imperative `TextFieldState` with an externally observed [String] value
 * (such as asynchronously loaded settings) so delayed echoes of local edits never reset
 * the field or its cursor/selection state.
 */
internal class ExternalTextSync(initialValue: String) {
    private var lastExternalValue = initialValue
    private val pendingLocalValues = ArrayDeque<String>()

    /** Records a local edit; returns true if the parent callback should be invoked. */
    fun onLocalChange(text: String): Boolean {
        if (text == lastExternalValue && pendingLocalValues.isEmpty()) return false
        if (pendingLocalValues.lastOrNull() == text) return false
        pendingLocalValues.addLast(text)
        return true
    }

    /**
     * Handles an external value update; returns true only when [text] did not originate
     * from a pending local edit and should replace the local text-field state.
     */
    fun onExternalValue(text: String): Boolean {
        lastExternalValue = text
        val matchIndex = pendingLocalValues.indexOf(text)
        if (matchIndex >= 0) {
            repeat(matchIndex + 1) { pendingLocalValues.removeFirst() }
            return false
        }
        pendingLocalValues.clear()
        return true
    }
}
