package dev.eno2.openrgbremote

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import dev.eno2.openrgbremote.core.domain.model.QuickAction
import dev.eno2.openrgbremote.core.domain.model.Schedule
import dev.eno2.openrgbremote.feature.quick.SchedulesScreen
import dev.eno2.openrgbremote.feature.quick.SchedulesUiState
import dev.eno2.openrgbremote.quick.ScheduleOutcome
import dev.eno2.openrgbremote.quick.ScheduleRun
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** A schedule row says when its last run failed. The row merges its texts into one description. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "en-w411dp-h891dp")
class ScheduleFailureLineTest {

    @get:Rule val compose = createComposeRule()

    private val today = LocalDate.now().atTime(22, 3).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun show(run: ScheduleRun) = compose.setContent {
        val schedule = Schedule(1, LocalTime.of(22, 0), DayOfWeek.entries.toSet(), QuickAction.Off)
        SchedulesScreen(SchedulesUiState(false, listOf(schedule), lastRuns = mapOf(1L to run)), {}, {}, { _, _ -> })
    }

    private fun assertRow(part: String, count: Int = 1) {
        val nodes = compose.onAllNodes(androidx.compose.ui.test.hasContentDescription(part, substring = true), useUnmergedTree = true)
        kotlin.test.assertEquals(count, nodes.fetchSemanticsNodes().size, part)
    }

    @Test
    fun `no PC reached`() {
        show(ScheduleRun(today, ScheduleOutcome.NO_PC))
        compose.onNodeWithContentDescription("no PC reached", substring = true, useUnmergedTree = true).assertExists()
        // Time only for a run of today.
        assertRow("Last run 10:03")
    }

    @Test
    fun `timed out`() {
        show(ScheduleRun(today, ScheduleOutcome.TIMED_OUT))
        assertRow("timed out")
    }

    @Test
    fun `refused`() {
        show(ScheduleRun(today, ScheduleOutcome.REFUSED))
        assertRow("refused by Android")
    }

    @Test
    fun `profile missing`() {
        show(ScheduleRun(today, ScheduleOutcome.PROFILE_MISSING))
        assertRow("profile missing")
    }

    @Test
    fun `an older failure names its date`() {
        show(ScheduleRun(LocalDate.of(2025, 3, 4).atTime(22, 3).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(), ScheduleOutcome.NO_PC))
        assertRow("Last run 3/4/25")
    }

    @Test
    fun `a successful run shows no line`() {
        show(ScheduleRun(today, ScheduleOutcome.APPLIED))
        assertRow("Last run", count = 0)
    }
}
