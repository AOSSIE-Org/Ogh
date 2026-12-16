package org.aossie.ogh.desktop

import com.ogh.shared.data.DestinationStore
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationType

/**
 * Fail-closed session store for manual RTMP destinations on desktop.
 *
 * Until an OS keyring / credential vault backend is integrated by platform-specific
 * issues, manual RTMP stream keys remain strictly in memory and are never written
 * to plaintext files on disk.
 */
class DesktopDestinationStore : DestinationStore {

    override val persistsAcrossRestarts: Boolean = false

    private var sessionManualDestinations: List<Destination> = emptyList()

    override fun load(): List<Destination> = sessionManualDestinations

    override fun save(destinations: List<Destination>) {
        sessionManualDestinations = destinations.filter { it.type == DestinationType.RTMP_MANUAL }
    }
}
