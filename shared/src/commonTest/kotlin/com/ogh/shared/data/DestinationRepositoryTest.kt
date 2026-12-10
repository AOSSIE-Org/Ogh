package com.ogh.shared.data

import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationType
import com.ogh.shared.domain.StreamingProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DestinationRepositoryTest {

    @Test
    fun providerDestination_isUniqueAndRemovedByProvider() {
        val repository = DestinationRepository()

        repository.addProviderDestination(StreamingProvider.YOUTUBE)
        repository.addProviderDestination(StreamingProvider.YOUTUBE)
        repository.addProviderDestination(StreamingProvider.TWITCH)
        repository.removeProviderDestination(StreamingProvider.YOUTUBE)

        assertEquals(listOf("Twitch"), repository.destinations.value.map(Destination::name))
    }

    @Test
    fun restore_keepsOnlyManualDestinationsWithoutPersistingAgain() {
        val repository = DestinationRepository()
        var persisted: List<Destination>? = null
        repository.onChanged = { persisted = it }
        val manual = destination(id = "manual")
        val provider = destination(id = "provider", type = DestinationType.TWITCH_OAUTH)

        repository.restoreManualDestinations(listOf(manual, provider))

        assertEquals(listOf(manual), repository.destinations.value)
        assertNull(persisted)
    }

    @Test
    fun userMutation_updatesStateAndNotifiesPersistenceAdapter() {
        val repository = DestinationRepository()
        var persisted: List<Destination> = emptyList()
        repository.onChanged = { persisted = it }
        val destination = destination(id = "manual")

        repository.addDestination(destination)
        repository.toggleEnabled(destination.id)

        assertFalse(repository.getById(destination.id)!!.enabled)
        assertEquals(repository.destinations.value, persisted)
    }

    @Test
    fun disabledProvider_staysDisabledWhenRebuiltFromItsAccount() {
        val repository = DestinationRepository()
        repository.addProviderDestination(StreamingProvider.YOUTUBE)
        repository.toggleEnabled("provider-youtube")

        // What MainActivity does when the activity is created again.
        repository.restoreManualDestinations(emptyList())
        repository.addProviderDestination(StreamingProvider.YOUTUBE)

        assertFalse(repository.getById("provider-youtube")!!.enabled)
    }

    @Test
    fun savedChoice_appliesBeforeOrAfterTheProviderDestinationExists() {
        val repository = DestinationRepository()
        repository.addProviderDestination(StreamingProvider.YOUTUBE)

        repository.restoreDisabledProviderTypes(
            setOf(DestinationType.YOUTUBE_OAUTH, DestinationType.TWITCH_OAUTH),
        )
        repository.addProviderDestination(StreamingProvider.TWITCH)

        assertEquals(emptyList(), repository.getEnabledDestinations())
    }

    @Test
    fun reconnectedProvider_startsEnabledAgain() {
        val repository = DestinationRepository()
        repository.addProviderDestination(StreamingProvider.TWITCH)
        repository.toggleEnabled("provider-twitch")

        repository.removeProviderDestination(StreamingProvider.TWITCH)
        repository.addProviderDestination(StreamingProvider.TWITCH)

        assertTrue(repository.getById("provider-twitch")!!.enabled)
        assertEquals(emptySet(), repository.disabledProviderTypes)
    }

    private fun destination(
        id: String,
        type: DestinationType = DestinationType.RTMP_MANUAL,
    ) = Destination(
        id = id,
        name = id,
        rtmpUrl = "rtmps://example.com/live",
        streamKey = "key",
        type = type,
    )
}
