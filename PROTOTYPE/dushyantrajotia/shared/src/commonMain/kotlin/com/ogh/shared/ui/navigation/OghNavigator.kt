package com.ogh.shared.ui.navigation

import com.ogh.shared.domain.StreamState

/**
 * Pure navigation state shared across Android and Desktop entry points.
 *
 * Fresh installs start on [Screen.SETTINGS] until at least one destination exists,
 * and configuration screens stay locked while a stream session is active.
 */
data class OghNavigationState(
    val currentScreen: Screen = Screen.PREVIEW,
    val previousRootScreen: Screen = Screen.PREVIEW,
    val editDestinationId: String? = null,
) {
    val showNavigationBar: Boolean
        get() = currentScreen in ROOT_SCREENS

    fun isBackEnabled(hasDestinations: Boolean): Boolean =
        currentScreen != Screen.PREVIEW &&
            !(currentScreen == Screen.SETTINGS && !hasDestinations)

    fun syncWithDestinations(
        hasDestinations: Boolean,
        settingsLoaded: Boolean,
    ): OghNavigationState {
        if (!settingsLoaded) return this
        return if (!hasDestinations && currentScreen == Screen.PREVIEW) {
            copy(currentScreen = Screen.SETTINGS)
        } else {
            this
        }
    }

    fun selectTab(
        tab: NavTab,
        streamState: StreamState,
        hasDestinations: Boolean,
    ): OghNavigationState {
        if (streamState.locksConfiguration) return this
        if (tab == NavTab.STREAM && !hasDestinations) return this
        val target = tab.screen
        if (target == currentScreen) return this
        val nextPreviousRoot = if (target == Screen.ABOUT) currentScreen else previousRootScreen
        return copy(
            currentScreen = target,
            previousRootScreen = nextPreviousRoot,
        )
    }

    fun navigateToConfiguration(
        screen: Screen,
        streamState: StreamState,
        editId: String? = editDestinationId,
    ): OghNavigationState {
        if (streamState.locksConfiguration) return this
        return copy(
            currentScreen = screen,
            editDestinationId = editId,
        )
    }

    fun openEditDestination(id: String, streamState: StreamState): OghNavigationState =
        navigateToConfiguration(Screen.EDIT_DESTINATION, streamState, editId = id)

    fun navigateBack(hasDestinations: Boolean): OghNavigationState {
        val nextScreen = when (currentScreen) {
            Screen.ADD_DESTINATION, Screen.EDIT_DESTINATION -> Screen.DESTINATIONS
            Screen.DESTINATIONS, Screen.ACCOUNTS -> Screen.SETTINGS
            Screen.ABOUT -> if (hasDestinations && previousRootScreen != Screen.ABOUT) {
                previousRootScreen
            } else {
                Screen.SETTINGS
            }
            Screen.SETTINGS -> if (hasDestinations) Screen.PREVIEW else Screen.SETTINGS
            Screen.PREVIEW -> Screen.PREVIEW
        }
        return copy(currentScreen = nextScreen)
    }

    private companion object {
        val ROOT_SCREENS = setOf(Screen.PREVIEW, Screen.SETTINGS, Screen.ABOUT)
    }
}
