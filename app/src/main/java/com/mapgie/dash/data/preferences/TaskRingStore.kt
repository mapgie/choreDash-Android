package com.mapgie.dash.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.mapgie.dash.data.model.withRing
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton

private val Context.taskRingDataStore: DataStore<Preferences> by preferencesDataStore(name = "dash_task_rings")

/**
 * When this phone last rang for each task, so a restart or an app update does
 * not ring for it again. Kept on-device and never synced: `todos.reminded` in
 * Supabase tells the push sender that nothing is left to send, so one phone's
 * alarm must not set it (LESSONS #72).
 */
@Singleton
class TaskRingStore @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private object Keys {
        val RINGS = stringPreferencesKey("rings")
    }

    private val json = Json { ignoreUnknownKeys = true }

    /** Task id to the last time this phone rang for it. */
    suspend fun current(): Map<String, Instant> = context.taskRingDataStore.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { prefs -> decode(prefs[Keys.RINGS]) }
        .first()

    suspend fun record(taskId: String, at: Instant = Instant.now()) {
        context.taskRingDataStore.edit { prefs ->
            val next = decode(prefs[Keys.RINGS]).withRing(taskId, at)
            prefs[Keys.RINGS] = json.encodeToString(next.mapValues { it.value.toString() })
        }
    }

    private fun decode(raw: String?): Map<String, Instant> =
        raw?.let { runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull() }
            .orEmpty()
            .mapNotNull { (id, at) -> runCatching { Instant.parse(at) }.getOrNull()?.let { id to it } }
            .toMap()
}
