package com.crush.mobile.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

/**
 * Dismissed recovered-run records (one UUID per execution row).
 *
 * Deliberately separate from the execution row itself: acknowledging a
 * recovered outcome is a UI decision ("stop telling me"), not evidence that the
 * run completed. The Room row stays untouched for diagnosis; only its
 * presentation is suppressed.
 *
 * A separate preferences file, so the settings schema and its tests do not grow
 * a set that has nothing to do with user preferences. The ids are execution
 * UUIDs; rows are never deleted by this path, so an id cannot be recycled.
 */
private val Context.recoveredAckDataStore: DataStore<Preferences> by
    preferencesDataStore(name = "recovered_acks")

class RecoveredAckStore(private val dataStore: DataStore<Preferences>) {

    constructor(context: Context) : this(context.applicationContext.recoveredAckDataStore)

    val acknowledged: Flow<Set<String>> = dataStore.data
        // A corrupt or unreadable file must degrade to "nothing dismissed",
        // never crash the chat list.
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { prefs -> prefs[KEY] ?: emptySet() }

    suspend fun acknowledge(ids: Set<String>) {
        if (ids.isEmpty()) return
        dataStore.edit { prefs ->
            prefs[KEY] = (prefs[KEY] ?: emptySet()) + ids
        }
    }

    private companion object {
        val KEY = stringSetPreferencesKey("dismissed_execution_ids")
    }
}
