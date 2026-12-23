package dev.eno2.openrgbremote.core.data.settings

import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import java.io.File
import java.io.IOException

/** Creates the preferences store behind the settings, quick actions and effect parameters. */
fun settingsDataStore(
    scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    produceFile: () -> File,
): DataStore<Preferences> = PreferenceDataStoreFactory.create(
    // A corrupt file cannot be read anyway: start over instead of crashing on every launch.
    corruptionHandler = ReplaceFileCorruptionHandler { e ->
        Log.w(TAG, "Settings file is corrupt, settings were reset", e)
        emptyPreferences()
    },
    scope = scope,
    produceFile = produceFile,
)

/** [DataStore.data], but empty preferences (so: defaults) instead of a crash if the file cannot be read. */
internal val DataStore<Preferences>.dataOrEmpty: Flow<Preferences>
    get() = data.catch { e ->
        if (e !is IOException) throw e
        Log.w(TAG, "Settings cannot be read, using defaults", e)
        emit(emptyPreferences())
    }

private const val TAG = "SettingsDataStore"
