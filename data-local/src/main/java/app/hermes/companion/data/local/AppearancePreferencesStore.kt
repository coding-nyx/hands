package app.hermes.companion.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.hermes.companion.model.AppearanceMode
import app.hermes.companion.model.AppearancePreferences
import app.hermes.companion.model.InterfaceStyle
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

// One delegate per application process. The existing companion_appearance SharedPreferences
// file belongs exclusively to the legacy decorative-motion setting.
private val Context.companionThemeDataStore by preferencesDataStore(name = "companion_theme")

class AppearancePreferencesStore(private val dataStore: DataStore<Preferences>) {
    constructor(context: Context) : this(context.applicationContext.companionThemeDataStore)

    val preferences: Flow<AppearancePreferences> = dataStore.data
        .catch { error ->
            if (error is IOException) emit(emptyPreferences()) else throw error
        }
        .map { stored ->
            AppearancePreferences(
                mode = AppearanceMode.fromWireValue(stored[AppearanceModeKey]),
                interfaceStyle = InterfaceStyle.fromWireValue(stored[InterfaceStyleKey]),
                classicUnlocked = stored[ClassicUnlockedKey] ?: false,
            )
        }

    suspend fun setMode(mode: AppearanceMode) {
        dataStore.edit { it[AppearanceModeKey] = mode.wireValue }
    }

    suspend fun setInterfaceStyle(style: InterfaceStyle) {
        dataStore.edit { it[InterfaceStyleKey] = style.wireValue }
    }

    suspend fun unlockClassic() {
        dataStore.edit { it[ClassicUnlockedKey] = true }
    }

    private companion object {
        val AppearanceModeKey = stringPreferencesKey("appearance_mode")
        val InterfaceStyleKey = stringPreferencesKey("interface_style")
        val ClassicUnlockedKey = booleanPreferencesKey("classic_unlocked")
    }
}
