package dev.eno2.openrgbremote.quick

import android.app.Application
import android.content.Context
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import dev.eno2.openrgbremote.core.domain.model.QuickAction
import dev.eno2.openrgbremote.core.domain.model.Schedule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.DayOfWeek
import java.time.LocalTime
import kotlin.test.assertEquals

/** The last outcome per schedule, kept in SharedPreferences. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
// The real application syncs its empty database in the background, which would drop the stored outcomes.
@Config(application = Application::class)
class ScheduleOutcomesTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val outcomes = ScheduleOutcomes(context)
    private val failed = ScheduleRun(1_000, ScheduleOutcome.NO_PC)

    private fun schedule(id: Long, enabled: Boolean = true) =
        Schedule(id, LocalTime.of(22, 0), DayOfWeek.entries.toSet(), QuickAction.Off, enabled)

    @Test
    fun `an unreadable stored value is ignored`() {
        outcomes.record(1, failed)
        context.getSharedPreferences(ScheduleOutcomes.PREFS, Context.MODE_PRIVATE).edit {
            putString("2", "garbage")
            putString("3", "soon:NO_PC")
            putString("4", "1000:EXPLODED")
            putString("5", "1000")
            putLong("6", 1_000)
            putString("seven", "1000:NO_PC")
        }

        assertEquals(mapOf(1L to failed), outcomes.all())
    }

    @Test
    fun `deleting a schedule removes its entry`() {
        outcomes.record(1, failed)
        outcomes.record(2, failed)

        ScheduleAlarms(context).cancel(1)

        assertEquals(mapOf(2L to failed), outcomes.all())
    }

    /** Deleting a profile removes its schedules without cancelling them one by one. */
    @Test
    fun `sync drops entries of schedules that no longer exist and keeps disabled ones`() {
        val alarms = ScheduleAlarms(context)
        alarms.sync(listOf(schedule(1), schedule(2)))
        outcomes.record(1, failed)
        outcomes.record(2, failed)

        alarms.sync(listOf(schedule(1, enabled = false)))

        assertEquals(mapOf(1L to failed), outcomes.all())
    }

    @Test
    fun `observers see a run recorded while they watch`() = runTest {
        val seen = mutableListOf<Map<Long, ScheduleRun>>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { outcomes.observe().collect { seen += it } }
        ScheduleOutcomes(context).record(1, failed)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()

        assertEquals(mapOf(1L to failed), seen.last())
        assertEquals(mapOf(1L to failed), outcomes.observe().first())
        job.cancel()
    }
}
