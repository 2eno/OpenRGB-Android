package dev.eno2.openrgbremote.core.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.eno2.openrgbremote.core.domain.model.AppSettings
import dev.eno2.openrgbremote.core.domain.model.EffectFrameRates
import dev.eno2.openrgbremote.core.domain.model.QuickAction
import dev.eno2.openrgbremote.core.effects.EffectId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The DataStore-backed settings and quick-action repositories against a real temp-file store. */
class DataStoreRepositoriesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + Job())
    private lateinit var store: DataStore<Preferences>
    private lateinit var settings: DataStoreSettingsRepository
    private lateinit var quick: DataStoreQuickActionRepository

    @Before
    fun setUp() {
        store = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "test.preferences_pb") }
        settings = DataStoreSettingsRepository(store)
        quick = DataStoreQuickActionRepository(store)
    }

    @After
    fun tearDown() = scope.cancel()

    // --- settings ---

    @Test
    fun `empty store yields default settings`() = runTest {
        assertEquals(AppSettings(), settings.settings.first())
        assertEquals(EffectFrameRates.DEFAULT, settings.settings.first().targetFps)
    }

    @Test
    fun `settings round trip`() = runTest {
        settings.setOnboardingCompleted(true)
        settings.setSecurityNoticeAccepted(true)
        settings.setTargetFps(60)
        assertEquals(AppSettings(onboardingCompleted = true, securityNoticeAccepted = true, targetFps = 60), settings.settings.first())
    }

    @Test
    fun `updating one setting leaves the others untouched`() = runTest {
        settings.setTargetFps(45)
        settings.setOnboardingCompleted(true)
        assertEquals(AppSettings(onboardingCompleted = true, securityNoticeAccepted = false, targetFps = 45), settings.settings.first())
        settings.setOnboardingCompleted(false)
        assertEquals(AppSettings(targetFps = 45), settings.settings.first())
    }

    @Test
    fun `stored frame rate outside the options falls back to the default`() = runTest {
        store.edit { it[intPreferencesKey("target_fps")] = 999 }
        assertEquals(EffectFrameRates.DEFAULT, settings.settings.first().targetFps)
        store.edit { it[intPreferencesKey("target_fps")] = -1 }
        assertEquals(EffectFrameRates.DEFAULT, settings.settings.first().targetFps)
    }

    @Test
    fun `setting an unsupported frame rate is rejected and not stored`() = runTest {
        assertFailsWith<IllegalArgumentException> { settings.setTargetFps(120) }
        assertEquals(EffectFrameRates.DEFAULT, settings.settings.first().targetFps)
    }

    @Test
    fun `settings flow emits on change and skips unrelated writes`() = runBlocking {
        settings.setOnboardingCompleted(true)
        val emissions = Channel<AppSettings>(Channel.UNLIMITED)
        val job = scope.launch { settings.settings.collect { emissions.send(it) } }
        assertEquals(AppSettings(onboardingCompleted = true), withTimeout(5_000) { emissions.receive() })
        // Unrelated key: distinctUntilChanged must swallow it.
        store.edit { it[booleanPreferencesKey("unrelated")] = true }
        settings.setSecurityNoticeAccepted(true)
        assertEquals(
            AppSettings(onboardingCompleted = true, securityNoticeAccepted = true),
            withTimeout(5_000) { emissions.receive() },
        )
        settings.setTargetFps(60)
        assertEquals(
            AppSettings(onboardingCompleted = true, securityNoticeAccepted = true, targetFps = 60),
            withTimeout(5_000) { emissions.receive() },
        )
        job.cancel()
    }

    // --- quick actions ---

    @Test
    fun `empty store yields empty quick action slots`() = runTest {
        assertEquals(List(QuickAction.SLOTS) { null }, quick.observeSlots().first())
    }

    @Test
    fun `quick action slots round trip`() = runTest {
        quick.setSlot(0, QuickAction.ApplyProfile(-1))
        quick.setSlot(2, QuickAction.StartEffect(EffectId.entries.first()))
        quick.setSlot(3, QuickAction.Off)
        assertEquals(
            listOf(QuickAction.ApplyProfile(-1), null, QuickAction.StartEffect(EffectId.entries.first()), QuickAction.Off),
            quick.observeSlots().first(),
        )
    }

    @Test
    fun `setting one slot leaves the others and clearing removes only it`() = runTest {
        quick.setSlot(0, QuickAction.Off)
        quick.setSlot(1, QuickAction.ApplyProfile(7))
        quick.setSlot(1, QuickAction.ApplyProfile(8))
        assertEquals(listOf(QuickAction.Off, QuickAction.ApplyProfile(8), null, null), quick.observeSlots().first())
        quick.setSlot(1, null)
        assertEquals(listOf(QuickAction.Off, null, null, null), quick.observeSlots().first())
    }

    @Test
    fun `invalid stored quick actions decode to empty slots`() = runTest {
        store.edit {
            it[stringPreferencesKey("quick_action_0")] = "garbage"
            it[stringPreferencesKey("quick_action_1")] = "profile:abc"
            it[stringPreferencesKey("quick_action_2")] = "effect:NO_SUCH_EFFECT"
            it[stringPreferencesKey("quick_action_3")] = ""
        }
        assertEquals(List(QuickAction.SLOTS) { null }, quick.observeSlots().first())
    }

    @Test
    fun `quick action slot outside the range is rejected`() = runTest {
        assertFailsWith<IllegalArgumentException> { quick.setSlot(-1, QuickAction.Off) }
        assertFailsWith<IllegalArgumentException> { quick.setSlot(QuickAction.SLOTS, QuickAction.Off) }
        assertNull(quick.observeSlots().first().firstOrNull { it != null })
    }

    @Test
    fun `quick action flow emits on change and skips unrelated writes`() = runBlocking {
        val emissions = Channel<List<QuickAction?>>(Channel.UNLIMITED)
        val job = scope.launch { quick.observeSlots().collect { emissions.send(it) } }
        assertEquals(List(QuickAction.SLOTS) { null }, withTimeout(5_000) { emissions.receive() })
        // Unrelated key: distinctUntilChanged must swallow it.
        store.edit { it[booleanPreferencesKey("unrelated")] = true }
        quick.setSlot(0, QuickAction.Off)
        assertEquals(listOf(QuickAction.Off, null, null, null), withTimeout(5_000) { emissions.receive() })
        quick.setSlot(1, QuickAction.ApplyProfile(3))
        assertEquals(
            listOf(QuickAction.Off, QuickAction.ApplyProfile(3), null, null),
            withTimeout(5_000) { emissions.receive() },
        )
        job.cancel()
    }

    // --- unreadable storage ---

    @Test
    fun `corrupt settings file is reset to defaults and can be written again`() = runTest {
        val file = File(tmp.root, "corrupt.preferences_pb").apply { writeBytes(ByteArray(64) { 0xFF.toByte() }) }
        val corrupt = settingsDataStore(scope) { file }
        val repository = DataStoreSettingsRepository(corrupt)

        assertEquals(AppSettings(), repository.settings.first())
        assertEquals(List(QuickAction.SLOTS) { null }, DataStoreQuickActionRepository(corrupt).observeSlots().first())

        repository.setOnboardingCompleted(true)
        assertEquals(AppSettings(onboardingCompleted = true), repository.settings.first())
    }

    @Test
    fun `read errors yield default settings and empty quick action slots`() = runTest {
        val unreadable = failingStore(IOException("disk gone"))
        assertEquals(AppSettings(), DataStoreSettingsRepository(unreadable).settings.first())
        assertEquals(List(QuickAction.SLOTS) { null }, DataStoreQuickActionRepository(unreadable).observeSlots().first())
    }

    @Test
    fun `errors other than IOException are not swallowed`() = runTest {
        val broken = failingStore(IllegalStateException("bug"))
        assertFailsWith<IllegalStateException> { DataStoreSettingsRepository(broken).settings.first() }
        assertFailsWith<IllegalStateException> { DataStoreQuickActionRepository(broken).observeSlots().first() }
    }

    private fun failingStore(error: Exception) = object : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw error }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw error
    }
}
