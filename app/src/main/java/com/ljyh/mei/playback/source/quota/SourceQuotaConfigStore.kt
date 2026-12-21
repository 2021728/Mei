package com.ljyh.mei.playback.source.quota

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.ljyh.mei.utils.preferences.dataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

interface SourceQuotaRulesSource {
    suspend fun rules(): Map<String, Int>
}

val SourceQuotaRulesKey = stringPreferencesKey("sourceQuotaRules")

/** `key=perMinute` pairs joined by commas; an absent key or zero means unlimited. */
internal fun Map<String, Int>.encodeQuotaRules(): String =
    entries.filter { it.value > 0 }.joinToString(",") { "${it.key}=${it.value}" }

internal fun String?.decodeQuotaRules(): Map<String, Int> =
    this?.split(',')?.mapNotNull { entry ->
        val separator = entry.indexOf('=')
        if (separator <= 0) return@mapNotNull null
        val key = entry.substring(0, separator).trim()
        val limit = entry.substring(separator + 1).trim().toIntOrNull()
        if (key.isBlank() || limit == null || limit <= 0) null else key to limit
    }?.toMap() ?: emptyMap()

@Singleton
class SourceQuotaConfigStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : SourceQuotaRulesSource {
    val rulesFlow: Flow<Map<String, Int>> =
        context.dataStore.data.map { it[SourceQuotaRulesKey].decodeQuotaRules() }.distinctUntilChanged()

    override suspend fun rules(): Map<String, Int> = rulesFlow.first()

    suspend fun setPerMinute(key: String, perMinute: Int) {
        context.dataStore.edit { preferences ->
            val updated = preferences[SourceQuotaRulesKey].decodeQuotaRules().toMutableMap()
            if (perMinute <= 0) updated.remove(key) else updated[key] = perMinute
            preferences[SourceQuotaRulesKey] = updated.encodeQuotaRules()
        }
    }
}
