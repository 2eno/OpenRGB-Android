package dev.eno2.openrgbremote.quick

import android.util.Log
import java.time.LocalTime
import java.time.DayOfWeek
import org.robolectric.annotation.Config
import dev.eno2.openrgbremote.core.domain.testing.FakeScheduleRepository
import dev.eno2.openrgbremote.core.domain.repository.ScheduleRepository
import dev.eno2.openrgbremote.core.domain.model.Schedule
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import android.app.Application
import dev.eno2.openrgbremote.core.data.connection.ConnectionKeepAlive
import dev.eno2.openrgbremote.core.domain.model.ConnectionStatus
import dev.eno2.openrgbremote.core.domain.model.EffectConfig
import dev.eno2.openrgbremote.core.domain.model.Profile
import dev.eno2.openrgbremote.core.domain.model.ProfileAnimation
import dev.eno2.openrgbremote.core.domain.model.ProfileRenderer
import dev.eno2.openrgbremote.core.domain.model.QuickAction
import dev.eno2.openrgbremote.core.domain.model.Server
import dev.eno2.openrgbremote.core.domain.repository.EffectLauncher
import dev.eno2.openrgbremote.core.domain.repository.ProfileRepository
import dev.eno2.openrgbremote.core.domain.testing.FakeConnectionRepository
import dev.eno2.openrgbremote.core.domain.testing.FakeEffectController
import dev.eno2.openrgbremote.core.domain.testing.FakeLightingRepository
import dev.eno2.openrgbremote.core.domain.testing.FakeProfileRepository
import dev.eno2.openrgbremote.core.domain.testing.FakeServerRepository
import dev.eno2.openrgbremote.core.domain.usecase.ApplyProfile
import dev.eno2.openrgbremote.core.domain.usecase.GetProfile
import dev.eno2.openrgbremote.core.domain.usecase.ObserveServerOverviews
import dev.eno2.openrgbremote.core.effects.EffectId
import dev.eno2.openrgbremote.sdk.testing.RealDevices
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import java.io.Closeable
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Scheduled actions have to finish within the time Android gives a broadcast receiver. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
// The real application syncs its empty database in the background, which would drop the stored outcomes.
@Config(application = Application::class)
class ScheduledRunTest {

    private val connections = FakeConnectionRepository().apply {
        devices.value = mapOf(1L to RealDevices.all().take(3))
        statuses.value = mapOf(1L to ConnectionStatus.Offline)
    }
    private val lighting = FakeLightingRepository()
    private val effects = FakeEffectController()
    private var released = 0

    /** How long loading a profile takes, to make a run exceed its budget. */
    private var loadMillis = 0L
    private var refuseService = false
    private var refuseStop = false
    private val dynamic = Profile(2, "Waves", listOf(0xFF0000, 0x0000FF), animation = ProfileAnimation(EffectId.BREATHING))
    // As "Save as profile" stores it: the rainbow has no palette, so the colors are a white placeholder.
    private val rainbow = Profile(3, "Rainbow", listOf(0xFFFFFF), animation = ProfileAnimation(EffectId.RAINBOW_WAVE))
    private val stored = FakeProfileRepository(listOf(Profile(1, "Desk", listOf(0xFF0000)), dynamic, rainbow))
    private val profiles = object : ProfileRepository by stored {
        override suspend fun getProfile(id: Long): Profile? {
            delay(loadMillis)
            return stored.getProfile(id)
        }
    }
    private val launcher = object : EffectLauncher {
        override fun start(config: EffectConfig) {
            effects.start(config)
            // Like ServiceEffectLauncher: the engine starts, then Android refuses the service.
            check(!refuseService) { "startForegroundService() not allowed" }
        }
        override fun stop() {
            check(!refuseStop) { "not allowed from the background" }
            effects.stop()
        }
    }
    private val runner = QuickActionRunner(
        connections,
        ConnectionKeepAlive { Closeable { released++ } },
        GetProfile(profiles),
        ApplyProfile(ObserveServerOverviews(FakeServerRepository(listOf(Server(1, "PC", "h"))), connections), lighting, launcher),
        effects,
        launcher,
    )

    private fun warnings() = ShadowLog.getLogs().filter { it.tag == "QuickActionRunner" && it.type == Log.WARN }.map { it.msg }

    @Test
    fun `a server connecting just before the deadline still gets the profile within the budget`() = runTest {
        val result = async { runner.runScheduled(QuickAction.ApplyProfile(1), 9_000) }
        advanceTimeBy(1_400)
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connecting(1))
        advanceTimeBy(6_000)
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connected(6, null, null))

        assertEquals(QuickActionResult.Applied(3), result.await())
        assertTrue(currentTime <= 9_000, "took $currentTime ms")
        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `the connect wait leaves room for apply and flush`() = runTest {
        val result = async { runner.runScheduled(QuickAction.ApplyProfile(1), 9_000) }
        advanceTimeBy(1_400)
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connecting(1))

        assertEquals(QuickActionResult.NoDevices, result.await())
        assertEquals(8_500, currentTime, "7.5 s of waiting plus 1 s flush")
        assertTrue(warnings().single().contains("no PC"), warnings().toString())
    }

    @Test
    fun `one server still connecting at the deadline does not hold back the others`() = runTest {
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connected(6, null, null), 2L to ConnectionStatus.Connecting(1))
        loadMillis = 400 // apply time

        assertEquals(QuickActionResult.Applied(3), runner.runScheduled(QuickAction.ApplyProfile(1), 9_000))
        assertTrue(currentTime <= 9_000, "took $currentTime ms")
    }

    @Test
    fun `a run that exceeds the budget is logged and has no other side effects`() = runTest {
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connected(6, null, null))
        loadMillis = 20_000

        assertNull(runner.runScheduled(QuickAction.ApplyProfile(1), 9_000))
        assertTrue(warnings().single().contains("9000 ms"), warnings().toString())
        assertEquals(emptyList(), effects.calls, "a timeout is not a refused foreground service")
        assertEquals(1, released)
    }

    @Test
    fun `a scheduled dynamic profile is applied as static colors`() = runTest {
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connected(6, null, null))
        refuseService = true
        val perLed = connections.devices.value.getValue(1L).first { it.directModeIndex() != null && it.ledCount > 0 }

        assertEquals(QuickActionResult.Applied(3), runner.runScheduled(QuickAction.ApplyProfile(2), 9_000))
        assertContentEquals(ProfileRenderer.renderDevice(dynamic, perLed), lighting.frames[perLed.name])
        assertEquals(listOf("stop"), effects.calls, "no effect is started, a running one would paint over the colors")
        assertEquals(emptyList(), warnings())
    }

    @Test
    fun `a scheduled rainbow profile paints a rainbow, not its placeholder color`() = runTest {
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connected(6, null, null))
        val perLed = connections.devices.value.getValue(1L).first { it.directModeIndex() != null && it.ledCount > 1 }

        assertEquals(QuickActionResult.Applied(3), runner.runScheduled(QuickAction.ApplyProfile(3), 9_000))
        val frame = lighting.frames.getValue(perLed.name)
        assertTrue(0xFFFFFF !in frame, "white LEDs in ${frame.toList()}")
        assertTrue(frame.distinct().size > 1, "one color only: ${frame.toList()}")
    }

    @Test
    fun `a refused foreground service is logged`() = runTest {
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connected(6, null, null))
        refuseService = true

        assertEquals(QuickActionResult.NeedsForeground, runner.runScheduled(QuickAction.StartEffect(EffectId.BREATHING), 9_000))
        assertTrue(warnings().single().contains("foreground"), warnings().toString())
    }

    @Test
    fun `a missing profile is logged`() = runTest {
        connections.statuses.value = mapOf(1L to ConnectionStatus.Connected(6, null, null))

        assertEquals(QuickActionResult.Missing, runner.runScheduled(QuickAction.ApplyProfile(99), 9_000))
        assertTrue(warnings().single().contains("deleted"), warnings().toString())
    }

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val outcomes = ScheduleOutcomes(context)
    private val alarms = ScheduleAlarms(context)
    private val connected = mapOf(1L to ConnectionStatus.Connected(6, null, null))

    private fun schedule(action: QuickAction) = Schedule(1, LocalTime.of(22, 0), DayOfWeek.entries.toSet(), action)

    private suspend fun runDue(schedules: ScheduleRepository, at: Long) =
        runDueSchedule(1, null, 9_000, schedules, alarms, runner, outcomes) { at }

    private suspend fun storedAfter(action: QuickAction, at: Long = 1_000): ScheduleRun? {
        runDue(FakeScheduleRepository(listOf(schedule(action))), at)
        return outcomes.all()[1]
    }

    @Test
    fun `a successful run is stored with its time`() = runTest {
        connections.statuses.value = connected
        assertEquals(ScheduleRun(1_000, ScheduleOutcome.APPLIED), storedAfter(QuickAction.ApplyProfile(1)))
    }

    @Test
    fun `a run that reached no PC is stored`() = runTest {
        assertEquals(ScheduleRun(1_000, ScheduleOutcome.NO_PC), storedAfter(QuickAction.Off))
    }

    @Test
    fun `a run that timed out is stored`() = runTest {
        connections.statuses.value = connected
        loadMillis = 20_000
        assertEquals(ScheduleRun(1_000, ScheduleOutcome.TIMED_OUT), storedAfter(QuickAction.ApplyProfile(1)))
    }

    @Test
    fun `a refused run is stored`() = runTest {
        connections.statuses.value = connected
        refuseStop = true // schedules start no effects, but applying colors stops a running one
        assertEquals(ScheduleRun(1_000, ScheduleOutcome.REFUSED), storedAfter(QuickAction.Off))
    }

    @Test
    fun `a run with a missing profile is stored`() = runTest {
        connections.statuses.value = connected
        assertEquals(ScheduleRun(1_000, ScheduleOutcome.PROFILE_MISSING), storedAfter(QuickAction.ApplyProfile(99)))
    }

    @Test
    fun `a later success replaces an earlier failure`() = runTest {
        assertEquals(ScheduleRun(1_000, ScheduleOutcome.NO_PC), storedAfter(QuickAction.Off, at = 1_000))
        connections.statuses.value = connected
        assertEquals(ScheduleRun(2_000, ScheduleOutcome.APPLIED), storedAfter(QuickAction.Off, at = 2_000))
    }

    @Test
    fun `nothing is stored for a schedule deleted while it ran`() = runTest {
        connections.statuses.value = connected
        loadMillis = 400
        val schedules = FakeScheduleRepository(listOf(schedule(QuickAction.ApplyProfile(1))))
        val run = async { runDue(schedules, 1_000) }
        advanceTimeBy(100)
        schedules.delete(1)
        run.await()

        assertEquals(emptyMap(), outcomes.all())
    }
}
