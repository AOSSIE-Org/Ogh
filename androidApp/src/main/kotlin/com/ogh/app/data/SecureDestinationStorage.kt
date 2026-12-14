package org.aossie.ogh.data

import android.content.Context
import android.util.Log
import com.ogh.shared.data.DestinationJsonCodec as SharedDestinationJsonCodec
import com.ogh.shared.data.DestinationStore
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.DestinationType
import org.aossie.ogh.oauth.AndroidKeystoreTokenStorage

/** Persists manual destinations as one Android Keystore-encrypted document. */
class SecureDestinationStorage(context: Context) : DestinationStore {

    override val persistsAcrossRestarts: Boolean = true

    private val storage = runCatching { AndroidKeystoreTokenStorage(context) }
        .onFailure { Log.e(TAG, "Secure destination storage is unavailable", it) }
        .getOrNull()

    override fun load(): List<Destination> = runCatching {
        storage?.read(STORAGE_KEY)?.let(DestinationJsonCodec::decode).orEmpty()
    }.onFailure {
        Log.e(TAG, "Stored destinations could not be decrypted", it)
        storage?.remove(STORAGE_KEY)
    }.getOrDefault(emptyList())

    override fun save(destinations: List<Destination>) {
        val manual = destinations.filter { it.type == DestinationType.RTMP_MANUAL }
        runCatching { storage?.write(STORAGE_KEY, DestinationJsonCodec.encode(manual)) }
            .onFailure { Log.e(TAG, "Destinations could not be stored securely", it) }
    }

    private companion object {
        const val TAG = "DestinationStorage"
        const val STORAGE_KEY = "manual_destinations_v1"
    }
}

internal object DestinationJsonCodec {
    fun encode(destinations: List<Destination>): String =
        SharedDestinationJsonCodec.encode(destinations)

    fun decode(value: String): List<Destination> =
        SharedDestinationJsonCodec.decode(value)
}
