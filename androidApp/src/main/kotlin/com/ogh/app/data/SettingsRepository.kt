package org.aossie.ogh.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.ogh.shared.domain.AppSettings
import com.ogh.shared.domain.AudioSettings
import com.ogh.shared.domain.LayerFrame
import com.ogh.shared.domain.LayerCrop
import com.ogh.shared.domain.OverlayContent
import com.ogh.shared.domain.SceneOverlay
import com.ogh.shared.domain.Scene
import com.ogh.shared.domain.SceneCollection
import com.ogh.shared.domain.StreamMetadata
import com.ogh.shared.domain.VideoSettings
import com.ogh.shared.domain.VideoSource
import java.io.IOException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.settingsDataStore by preferencesDataStore(name = "app_settings")

/** Durable owner for the user's non-secret application settings. */
interface AppSettingsStore {
    suspend fun load(): AppSettings
    suspend fun save(settings: AppSettings)
}

/** Stores the complete immutable settings snapshot transactionally in DataStore. */
class SettingsRepository(context: Context) : AppSettingsStore {
    private val dataStore = context.applicationContext.settingsDataStore

    override suspend fun load(): AppSettings = dataStore.data
        .catch { error ->
            if (error is IOException) emit(androidx.datastore.preferences.core.emptyPreferences())
            else throw error
        }
        .map { preferences ->
            preferences[SETTINGS_JSON]?.let(SettingsJsonCodec::decode) ?: AppSettings()
        }
        .first()

    override suspend fun save(settings: AppSettings) {
        dataStore.edit { preferences ->
            preferences[SETTINGS_JSON] = SettingsJsonCodec.encode(settings)
        }
    }

    private companion object {
        val SETTINGS_JSON: Preferences.Key<String> = stringPreferencesKey("settings_json_v1")
    }
}

/**
 * Versioned codec kept separate from DataStore so migrations remain testable.
 *
 * Version 2 adds `scenes`. A version 1 document has none, so it is restored as
 * the single default scene using the stored `video.source`. `video.source` is
 * still written and always equals the active scene's source. Version 3 adds
 * each scene's `overlays`; a scene without them has none. An overlay's
 * `rotation`, `crop` and `locked` are optional: without them it is upright,
 * uncropped and unlocked, so they need no new version.
 */
internal object SettingsJsonCodec {
    const val SCHEMA_VERSION = 3

    fun encode(settings: AppSettings): String = JSONObject().apply {
        put("schemaVersion", SCHEMA_VERSION)
        put("video", JSONObject().apply {
            put("source", settings.videoSettings.source.name)
            put("resolution", settings.videoSettings.resolution.name)
            put("fps", settings.videoSettings.fps)
            put("bitrate", settings.videoSettings.bitrate)
            put("lockOrientation", settings.videoSettings.lockOrientation)
            put("keepScreenAwake", settings.videoSettings.keepScreenAwake)
            put("pauseImageUri", settings.videoSettings.pauseImageUri)
        })
        put("audio", JSONObject().apply {
            put("enableMicrophone", settings.audioSettings.enableMicrophone)
            put("enableSystemAudio", settings.audioSettings.enableSystemAudio)
            put("bitrate", settings.audioSettings.bitrate)
            put("sampleRate", settings.audioSettings.sampleRate)
            put("stereo", settings.audioSettings.stereo)
        })
        put("metadata", JSONObject().apply {
            put("title", settings.streamMetadata.title)
            put("description", settings.streamMetadata.description)
            put("privacyStatus", settings.streamMetadata.privacyStatus.name)
            put("latencyMode", settings.streamMetadata.latencyMode.name)
        })
        put("scenes", JSONObject().apply {
            put("active", settings.scenes.activeSceneId)
            put("items", JSONArray().apply {
                settings.scenes.scenes.forEach { scene ->
                    put(JSONObject().apply {
                        put("id", scene.id)
                        put("name", scene.name)
                        put("source", scene.source.name)
                        put("overlays", JSONArray().apply {
                            scene.overlays.forEach { overlay -> put(encodeOverlay(overlay)) }
                        })
                    })
                }
            })
        })
    }.toString()

    fun decode(encoded: String): AppSettings = runCatching {
        val json = JSONObject(encoded)
        val defaults = AppSettings()
        val video = json.optJSONObject("video")
        val audio = json.optJSONObject("audio")
        val metadata = json.optJSONObject("metadata")
        val storedSource = enumValue(video?.optString("source"), defaults.videoSettings.source)
        val scenes = decodeScenes(json.optJSONObject("scenes"), storedSource)

        AppSettings(
            videoSettings = VideoSettings(
                source = scenes.active.source,
                resolution = enumValue(
                    video?.optString("resolution"),
                    defaults.videoSettings.resolution,
                ),
                fps = video?.optInt("fps", defaults.videoSettings.fps)
                    ?: defaults.videoSettings.fps,
                bitrate = video?.optInt("bitrate", defaults.videoSettings.bitrate)
                    ?: defaults.videoSettings.bitrate,
                lockOrientation = video?.optBoolean(
                    "lockOrientation",
                    defaults.videoSettings.lockOrientation,
                ) ?: defaults.videoSettings.lockOrientation,
                keepScreenAwake = video?.optBoolean(
                    "keepScreenAwake",
                    defaults.videoSettings.keepScreenAwake,
                ) ?: defaults.videoSettings.keepScreenAwake,
                pauseImageUri = video?.nullableString("pauseImageUri"),
            ),
            audioSettings = AudioSettings(
                enableMicrophone = audio?.optBoolean(
                    "enableMicrophone",
                    defaults.audioSettings.enableMicrophone,
                ) ?: defaults.audioSettings.enableMicrophone,
                enableSystemAudio = audio?.optBoolean(
                    "enableSystemAudio",
                    defaults.audioSettings.enableSystemAudio,
                ) ?: defaults.audioSettings.enableSystemAudio,
                bitrate = audio?.optInt("bitrate", defaults.audioSettings.bitrate)
                    ?: defaults.audioSettings.bitrate,
                sampleRate = audio?.optInt("sampleRate", defaults.audioSettings.sampleRate)
                    ?: defaults.audioSettings.sampleRate,
                stereo = audio?.optBoolean("stereo", defaults.audioSettings.stereo)
                    ?: defaults.audioSettings.stereo,
            ),
            streamMetadata = StreamMetadata(
                title = metadata?.optString("title", defaults.streamMetadata.title)
                    ?: defaults.streamMetadata.title,
                description = metadata?.optString(
                    "description",
                    defaults.streamMetadata.description,
                ) ?: defaults.streamMetadata.description,
                privacyStatus = enumValue(
                    metadata?.optString("privacyStatus"),
                    defaults.streamMetadata.privacyStatus,
                ),
                latencyMode = enumValue(
                    metadata?.optString("latencyMode"),
                    defaults.streamMetadata.latencyMode,
                ),
            ),
            scenes = scenes,
        )
    }.getOrDefault(AppSettings())

    /** Restores scenes, dropping malformed entries; a missing block yields the default scene. */
    private fun decodeScenes(json: JSONObject?, fallbackSource: VideoSource): SceneCollection {
        val items = json?.optJSONArray("items") ?: return SceneCollection.default(fallbackSource)
        val scenes = (0 until items.length()).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            val source = item.optString("source")
                .let { name -> VideoSource.entries.firstOrNull { it.name == name } }
                ?: return@mapNotNull null
            Scene(
                id = item.optString("id"),
                name = item.optString("name"),
                source = source,
                overlays = item.optJSONArray("overlays")?.let { overlays ->
                    (0 until overlays.length()).mapNotNull { overlays.optJSONObject(it)?.let(::decodeOverlay) }
                }.orEmpty(),
            )
        }
        return SceneCollection.restore(scenes, json.nullableString("active"), fallbackSource)
    }

    private fun encodeOverlay(overlay: SceneOverlay): JSONObject = JSONObject().apply {
        put("id", overlay.id)
        put("visible", overlay.visible)
        put("frame", JSONObject().apply {
            put("x", overlay.frame.x.toDouble())
            put("y", overlay.frame.y.toDouble())
            put("width", overlay.frame.width.toDouble())
            put("height", overlay.frame.height.toDouble())
        })
        put("rotation", overlay.rotationDegrees.toDouble())
        if (!overlay.crop.isNone) {
            put("crop", JSONObject().apply {
                put("left", overlay.crop.left.toDouble())
                put("top", overlay.crop.top.toDouble())
                put("right", overlay.crop.right.toDouble())
                put("bottom", overlay.crop.bottom.toDouble())
            })
        }
        put("locked", overlay.locked)
        when (val content = overlay.content) {
            is OverlayContent.Image -> {
                put("type", "image")
                put("uri", content.uri)
            }
            is OverlayContent.Text -> {
                put("type", "text")
                put("text", content.text)
                put("color", content.colorHex)
            }
        }
    }

    /** Returns null for an overlay of an unknown type or without a frame; validity is checked on restore. */
    private fun decodeOverlay(json: JSONObject): SceneOverlay? {
        val frame = json.optJSONObject("frame") ?: return null
        val content = when (json.optString("type")) {
            "image" -> OverlayContent.Image(json.optString("uri"))
            "text" -> OverlayContent.Text(json.optString("text"), json.optString("color"))
            else -> return null
        }
        return SceneOverlay(
            id = json.optString("id"),
            content = content,
            frame = LayerFrame(
                x = frame.optDouble("x", Double.NaN).toFloat(),
                y = frame.optDouble("y", Double.NaN).toFloat(),
                width = frame.optDouble("width", Double.NaN).toFloat(),
                height = frame.optDouble("height", Double.NaN).toFloat(),
            ),
            visible = json.optBoolean("visible", true),
            rotationDegrees = json.optDouble("rotation", 0.0).toFloat(),
            crop = json.optJSONObject("crop")?.let { crop ->
                LayerCrop(
                    left = crop.optDouble("left", 0.0).toFloat(),
                    top = crop.optDouble("top", 0.0).toFloat(),
                    right = crop.optDouble("right", 0.0).toFloat(),
                    bottom = crop.optDouble("bottom", 0.0).toFloat(),
                )
            } ?: LayerCrop.NONE,
            locked = json.optBoolean("locked", false),
        )
    }

    private inline fun <reified T : Enum<T>> enumValue(value: String?, default: T): T =
        value?.let { candidate -> enumValues<T>().firstOrNull { it.name == candidate } } ?: default

    private fun JSONObject.nullableString(key: String): String? =
        if (has(key) && !isNull(key)) getString(key).takeIf(String::isNotBlank) else null
}
