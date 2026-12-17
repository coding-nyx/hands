package app.hermes.companion.data.local

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import app.hermes.companion.model.AppearanceMode
import app.hermes.companion.model.AppearancePreferences
import app.hermes.companion.model.InterfaceStyle
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Uses real Preferences DataStore disk IO; recreating the owner models a new process. */
class AppearancePreferencesStoreTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private fun file(): File = File(temporaryFolder.root, "appearance.preferences_pb")

    @Test fun firstInstallUsesSystemAndKeepsClassicHidden() = runBlocking {
        val job = SupervisorJob()
        try {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(job + Dispatchers.IO), produceFile = ::file,
            )
            assertEquals(AppearancePreferences(), AppearancePreferencesStore(dataStore).preferences.first())
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun selectionsAndUnlockSurviveDataStoreOwnerRecreation() = runBlocking {
        val firstJob = SupervisorJob()
        val first = AppearancePreferencesStore(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(firstJob + Dispatchers.IO), produceFile = ::file,
        ))
        try {
            first.setMode(AppearanceMode.DARK)
            first.unlockClassic()
            first.setInterfaceStyle(InterfaceStyle.CLASSIC)
        } finally {
            firstJob.cancelAndJoin()
        }

        val secondJob = SupervisorJob()
        try {
            val second = AppearancePreferencesStore(PreferenceDataStoreFactory.create(
                scope = CoroutineScope(secondJob + Dispatchers.IO), produceFile = ::file,
            ))
            assertEquals(
                AppearancePreferences(AppearanceMode.DARK, InterfaceStyle.CLASSIC, true),
                second.preferences.first(),
            )
            second.setMode(AppearanceMode.LIGHT)
            second.setInterfaceStyle(InterfaceStyle.DEFAULT)
            assertEquals(AppearanceMode.LIGHT, second.preferences.first().mode)
            assertEquals(InterfaceStyle.DEFAULT, second.preferences.first().interfaceStyle)
            assertTrue(second.preferences.first().classicUnlocked)
        } finally {
            secondJob.cancelAndJoin()
        }
    }

    @Test fun wireKeysAreStableAndUnknownChoicesFallBackIndependently() = runBlocking {
        val job = SupervisorJob()
        try {
            val dataStore = PreferenceDataStoreFactory.create(
                scope = CoroutineScope(job + Dispatchers.IO), produceFile = ::file,
            )
            val store = AppearancePreferencesStore(dataStore)
            store.setMode(AppearanceMode.LIGHT)
            store.setInterfaceStyle(InterfaceStyle.CLASSIC)
            store.unlockClassic()
            val stored = dataStore.data.first()
            assertEquals("light", stored[stringPreferencesKey("appearance_mode")])
            assertEquals("classic", stored[stringPreferencesKey("interface_style")])
            assertTrue(stored[booleanPreferencesKey("classic_unlocked")] == true)

            dataStore.edit {
                it[stringPreferencesKey("appearance_mode")] = "future-mode"
                it[stringPreferencesKey("interface_style")] = "future-style"
                it.remove(booleanPreferencesKey("classic_unlocked"))
            }
            assertEquals(AppearanceMode.SYSTEM, store.preferences.first().mode)
            assertEquals(InterfaceStyle.DEFAULT, store.preferences.first().interfaceStyle)
            assertFalse(store.preferences.first().classicUnlocked)
        } finally {
            job.cancelAndJoin()
        }
    }
}
