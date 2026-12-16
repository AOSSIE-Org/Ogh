package org.aossie.ogh.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.ogh.shared.data.AppSettingsStore as SharedAppSettingsStore
import com.ogh.shared.data.SettingsJsonCodec as SharedSettingsJsonCodec
import com.ogh.shared.domain.AppSettings
import java.io.IOException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore by preferencesDataStore(name = "app_settings")

typealias AppSettingsStore = SharedAppSettingsStore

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

/** Delegates to the shared multiplatform codec while keeping Android test visibility. */
internal object SettingsJsonCodec {
    fun encode(settings: AppSettings): String = SharedSettingsJsonCodec.encode(settings)

    fun decode(encoded: String): AppSettings = SharedSettingsJsonCodec.decode(encoded)
}
