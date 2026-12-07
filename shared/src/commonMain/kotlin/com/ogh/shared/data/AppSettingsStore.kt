package com.ogh.shared.data

import com.ogh.shared.domain.AppSettings

interface AppSettingsStore {
    suspend fun load(): AppSettings
    suspend fun save(settings: AppSettings)
}
