package com.ogh.shared.data

import com.ogh.shared.domain.Destination
import org.json.JSONArray
import org.json.JSONObject

/** Manual-destination JSON codec shared across JVM and Android targets. */
object DestinationJsonCodec {
    fun encode(destinations: List<Destination>): String = JSONArray().apply {
        destinations.forEach { destination ->
            put(JSONObject().apply {
                put("id", destination.id)
                put("name", destination.name)
                put("rtmpUrl", destination.rtmpUrl)
                put("streamKey", destination.streamKey)
                put("enabled", destination.enabled)
                put("colorHex", destination.colorHex)
            })
        }
    }.toString()

    fun decode(value: String): List<Destination> {
        val array = JSONArray(value)
        return buildList(array.length()) {
            repeat(array.length()) { index ->
                val item = array.getJSONObject(index)
                add(
                    Destination(
                        id = item.getString("id"),
                        name = item.getString("name"),
                        rtmpUrl = item.getString("rtmpUrl"),
                        streamKey = item.getString("streamKey"),
                        enabled = item.optBoolean("enabled", true),
                        colorHex = item.optString("colorHex", Destination.DEFAULT_COLOR_HEX),
                    ),
                )
            }
        }
    }
}
