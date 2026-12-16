package com.ogh.shared.data

import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.Destination
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.VideoSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Durable owner for the user's non-secret application settings. */
interface AppSettingsStore {
    suspend fun load(): AppSettings
    suspend fun save(settings: AppSettings)
}

/** Storage contract for user-configured manual RTMP destinations. */
interface DestinationStore {
    val persistsAcrossRestarts: Boolean
    fun load(): List<Destination>
    fun save(destinations: List<Destination>)
}

/** Versioned JSON codec shared by Android DataStore and Desktop file persistence. */
object SettingsJsonCodec {
    fun encode(settings: AppSettings): String = buildJsonObject {
        put("schemaVersion", 1)
        put(
            "video",
            buildJsonObject {
                put("source", settings.videoSettings.source.name)
                put("resolution", settings.videoSettings.resolution.name)
                put("fps", settings.videoSettings.fps)
                put("bitrate", settings.videoSettings.bitrate)
                put("lockOrientation", settings.videoSettings.lockOrientation)
                put("keepScreenAwake", settings.videoSettings.keepScreenAwake)
                put(
                    "pauseImageUri",
                    settings.videoSettings.pauseImageUri?.let(::JsonPrimitive) ?: JsonNull,
                )
            },
        )
        put(
            "audio",
            buildJsonObject {
                put("enableMicrophone", settings.audioSettings.enableMicrophone)
                put("enableSystemAudio", settings.audioSettings.enableSystemAudio)
                put("bitrate", settings.audioSettings.bitrate)
                put("sampleRate", settings.audioSettings.sampleRate)
                put("stereo", settings.audioSettings.stereo)
            },
        )
        put(
            "metadata",
            buildJsonObject {
                put("title", settings.streamMetadata.title)
                put("description", settings.streamMetadata.description)
                put("privacyStatus", settings.streamMetadata.privacyStatus.name)
                put("latencyMode", settings.streamMetadata.latencyMode.name)
            },
        )
    }.toString()

    fun decode(encoded: String): AppSettings = runCatching {
        val json = Json.parseToJsonElement(encoded).jsonObject
        val defaults = AppSettings()
        val video = json.optObject("video")
        val audio = json.optObject("audio")
        val metadata = json.optObject("metadata")

        AppSettings(
            videoSettings = VideoSettings(
                source = enumValue(video?.optString("source"), defaults.videoSettings.source),
                resolution = enumValue(
                    video?.optString("resolution"),
                    defaults.videoSettings.resolution,
                ),
                fps = video?.optInt("fps") ?: defaults.videoSettings.fps,
                bitrate = video?.optInt("bitrate") ?: defaults.videoSettings.bitrate,
                lockOrientation = video?.optBoolean("lockOrientation")
                    ?: defaults.videoSettings.lockOrientation,
                keepScreenAwake = video?.optBoolean("keepScreenAwake")
                    ?: defaults.videoSettings.keepScreenAwake,
                pauseImageUri = video?.optNonBlankString("pauseImageUri"),
            ),
            audioSettings = AudioSettings(
                enableMicrophone = audio?.optBoolean("enableMicrophone")
                    ?: defaults.audioSettings.enableMicrophone,
                enableSystemAudio = audio?.optBoolean("enableSystemAudio")
                    ?: defaults.audioSettings.enableSystemAudio,
                bitrate = audio?.optInt("bitrate") ?: defaults.audioSettings.bitrate,
                sampleRate = audio?.optInt("sampleRate") ?: defaults.audioSettings.sampleRate,
                stereo = audio?.optBoolean("stereo") ?: defaults.audioSettings.stereo,
            ),
            streamMetadata = StreamMetadata(
                title = metadata?.optString("title") ?: defaults.streamMetadata.title,
                description = metadata?.optString("description")
                    ?: defaults.streamMetadata.description,
                privacyStatus = enumValue(
                    metadata?.optString("privacyStatus"),
                    defaults.streamMetadata.privacyStatus,
                ),
                latencyMode = enumValue(
                    metadata?.optString("latencyMode"),
                    defaults.streamMetadata.latencyMode,
                ),
            ),
        )
    }.getOrDefault(AppSettings())

    private inline fun <reified T : Enum<T>> enumValue(value: String?, default: T): T =
        value?.let { candidate -> enumValues<T>().firstOrNull { it.name == candidate } } ?: default
}

/** JSON codec for manual RTMP destination records. */
object DestinationJsonCodec {
    fun encode(destinations: List<Destination>): String = buildJsonArray {
        destinations.forEach { destination ->
            add(
                buildJsonObject {
                    put("id", destination.id)
                    put("name", destination.name)
                    put("rtmpUrl", destination.rtmpUrl)
                    put("streamKey", destination.streamKey)
                    put("enabled", destination.enabled)
                    put("colorHex", destination.colorHex)
                },
            )
        }
    }.toString()

    fun decode(value: String): List<Destination> {
        val array: JsonArray = Json.parseToJsonElement(value).jsonArray
        return buildList(array.size) {
            array.forEach { element ->
                val item = element.jsonObject
                add(
                    Destination(
                        id = item.requireString("id"),
                        name = item.requireString("name"),
                        rtmpUrl = item.requireString("rtmpUrl"),
                        streamKey = item.requireString("streamKey"),
                        enabled = item.optBoolean("enabled") ?: true,
                        colorHex = item.optNonBlankString("colorHex")
                            ?: Destination.DEFAULT_COLOR_HEX,
                    ),
                )
            }
        }
    }
}

private fun JsonObject.optObject(key: String): JsonObject? =
    (this[key] as? JsonObject)

private fun JsonObject.optPrimitive(key: String): JsonPrimitive? =
    (this[key] as? JsonPrimitive)?.takeUnless { it is JsonNull }

private fun JsonObject.optString(key: String): String? =
    optPrimitive(key)?.takeIf { it.isString }?.content

private fun JsonObject.optNonBlankString(key: String): String? =
    optString(key)?.takeIf(String::isNotBlank)

private fun JsonObject.requireString(key: String): String =
    optString(key) ?: error("Missing required string field: $key")

private fun JsonObject.optInt(key: String): Int? =
    optPrimitive(key)?.intOrNull

private fun JsonObject.optBoolean(key: String): Boolean? =
    optPrimitive(key)?.booleanOrNull
