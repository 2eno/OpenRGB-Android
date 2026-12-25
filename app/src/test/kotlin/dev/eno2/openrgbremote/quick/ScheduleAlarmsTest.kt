package dev.eno2.openrgbremote.quick

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.core.content.getSystemService
import androidx.test.core.app.ApplicationProvider
import dev.eno2.openrgbremote.core.domain.model.QuickAction
import dev.eno2.openrgbremote.core.domain.model.Schedule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Alarms against Robolectric's AlarmManager: one per enabled schedule, at the right time. */
@RunWith(RobolectricTestRunner::class)
// The real application syncs its empty database in the background, which would cancel the alarms of these tests.
@Config(application = Application::class)
class ScheduleAlarmsTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val shadow = shadowOf(context.getSystemService<AlarmManager>()!!)
    private val alarms = ScheduleAlarms(context)

    // Monday, 10 November 2025, 06:30 in Berlin.
    private val now = ZonedDateTime.of(2025, 11, 10, 6, 30, 0, 0, ZoneId.of("Europe/Berlin"))

    private fun schedule(id: Long, time: LocalTime, days: Set<DayOfWeek>, enabled: Boolean = true) =
        Schedule(id, time, days, QuickAction.Off, enabled)

    /** The schedule id an alarm fires for. Robolectric 4.16 exposes the PendingIntent only as a deprecated field. */
    @Suppress("DEPRECATION")
    private fun ShadowAlarmManager.ScheduledAlarm.scheduleId() = shadowOf(operation).savedIntent.getLongExtra(ScheduleReceiver.EXTRA_ID, -1)

    private fun scheduledIds() = shadow.scheduledAlarms.map { it.scheduleId() }.toSet()

    private fun at(hour: Int, minute: Int) = now.withHour(hour).withMinute(minute)

    private fun triggerOf(id: Long): ZonedDateTime =
        Instant.ofEpochMilli(shadow.scheduledAlarms.single { it.scheduleId() == id }.triggerAtMs).atZone(now.zone)

    /** The occurrence the pending alarm of a schedule would hand to the receiver. */
    @Suppress("DEPRECATION")
    private fun occurrenceOf(id: Long): Long {
        val intent = shadowOf(shadow.scheduledAlarms.single { it.scheduleId() == id }.operation).savedIntent
        return requireNotNull(ScheduleReceiver.occurrence(intent))
    }

    private fun millis(time: ZonedDateTime) = time.toInstant().toEpochMilli()

    @Test
    fun `one inexact wake-up alarm per enabled schedule at its next time`() {
        val morning = schedule(1, LocalTime.of(7, 0), setOf(DayOfWeek.MONDAY))
        val weekend = schedule(2, LocalTime.of(10, 0), setOf(DayOfWeek.SATURDAY))
        alarms.sync(listOf(morning, weekend, schedule(3, LocalTime.of(8, 0), setOf(DayOfWeek.MONDAY), enabled = false)), now)

        assertEquals(setOf(1L, 2L), scheduledIds())
        val first = shadow.scheduledAlarms.single { it.scheduleId() == 1L }
        assertEquals(AlarmManager.RTC_WAKEUP, first.getType())
        assertEquals(now.withHour(7).withMinute(0).toInstant().toEpochMilli(), first.triggerAtMs)
        assertEquals(10 * 60 * 1000L, first.windowLengthMs, "inexact: no exact-alarm permission needed")
        val saturday = now.plusDays(5).withHour(10).withMinute(0).toInstant().toEpochMilli()
        assertEquals(saturday, shadow.scheduledAlarms.first { it !== first }.triggerAtMs)
    }

    @Test
    fun `disabling or deleting a schedule cancels its alarm`() {
        val a = schedule(1, LocalTime.of(7, 0), setOf(DayOfWeek.MONDAY))
        val b = schedule(2, LocalTime.of(22, 0), DayOfWeek.entries.toSet())
        alarms.sync(listOf(a, b), now)
        assertEquals(setOf(1L, 2L), scheduledIds())

        alarms.sync(listOf(a.copy(enabled = false), b), now)
        assertEquals(setOf(2L), scheduledIds())
        alarms.sync(emptyList(), now)
        assertTrue(shadow.scheduledAlarms.isEmpty())
    }

    @Test
    fun `sync after a process restart keeps an undelivered occurrence inside its window`() {
        val daily = schedule(1, LocalTime.of(7, 0), DayOfWeek.entries.toSet())
        val sameTime = daily.copy(id = 2)
        alarms.sync(listOf(daily, sameTime), now)

        ScheduleAlarms(context).sync(listOf(daily, sameTime), at(7, 3))
        assertEquals(at(7, 0), triggerOf(1))
        assertEquals(at(7, 0), triggerOf(2))

        // Past the window the occurrence is given up.
        ScheduleAlarms(context).sync(listOf(daily, sameTime), at(7, 11))
        assertEquals(at(7, 0).plusDays(1), triggerOf(1))
    }

    @Test
    fun `a delivered occurrence is not run again`() {
        val daily = schedule(1, LocalTime.of(7, 0), DayOfWeek.entries.toSet())
        alarms.sync(listOf(daily), now)

        val occurrence = occurrenceOf(1)
        assertEquals(millis(at(7, 0)), occurrence)
        assertTrue(ScheduleAlarms(context).deliver(daily, occurrence, at(7, 2)))
        assertEquals(at(7, 0).plusDays(1), triggerOf(1))

        val restarted = ScheduleAlarms(context)
        restarted.sync(listOf(daily), at(7, 3))
        assertEquals(at(7, 0).plusDays(1), triggerOf(1))
        // A sync racing with the delivery may have re-armed the alarm, so it can fire twice.
        assertFalse(restarted.deliver(daily, occurrence, at(7, 3)))
        assertEquals(at(7, 0).plusDays(1), triggerOf(1))
        assertTrue(restarted.deliver(daily, occurrenceOf(1), at(7, 0).plusDays(1)))
    }

    @Test
    fun `an alarm delivered after a sync gave up its occurrence still runs once`() {
        val daily = schedule(1, LocalTime.of(7, 0), DayOfWeek.entries.toSet())
        alarms.sync(listOf(daily), now)
        val sent = occurrenceOf(1)

        // Doze can defer the alarm past its window; the sync of the process it starts may win the race.
        val restarted = ScheduleAlarms(context)
        restarted.sync(listOf(daily), at(7, 30))
        assertEquals(millis(at(7, 0).plusDays(1)), occurrenceOf(1))

        assertTrue(restarted.deliver(daily, sent, at(7, 30)))
        assertFalse(ScheduleAlarms(context).deliver(daily, sent, at(7, 30)))
        assertEquals(at(7, 0).plusDays(1), triggerOf(1))
        assertTrue(restarted.deliver(daily, occurrenceOf(1), at(7, 0).plusDays(1)))
    }

    @Test
    fun `an alarm without a usable occurrence runs and does not use up the next one`() {
        val daily = schedule(1, LocalTime.of(7, 0), DayOfWeek.entries.toSet())
        // Set by an app version that did not name the occurrence.
        assertTrue(alarms.deliver(daily, null, at(7, 2)))
        assertEquals(at(7, 0).plusDays(1), triggerOf(1))

        // Sent while a sync was moving the alarm: it already names tomorrow.
        val tomorrow = occurrenceOf(1)
        assertTrue(alarms.deliver(daily, tomorrow, at(7, 30)))
        assertTrue(alarms.deliver(daily, tomorrow, at(7, 0).plusDays(1)))
    }

    @Test
    fun `a late delivery keeps another occurrence that is due`() {
        val edited = schedule(1, LocalTime.of(7, 0), DayOfWeek.entries.toSet())
        alarms.sync(listOf(edited), now)
        val sent = occurrenceOf(1)
        val later = edited.copy(time = LocalTime.of(7, 30))
        alarms.sync(listOf(later), at(7, 20))

        assertTrue(alarms.deliver(later, sent, at(7, 32)))
        assertEquals(at(7, 30), triggerOf(1))
    }

    @Test
    fun `a new, edited or re-enabled schedule whose time has just passed waits for its next day`() {
        val everyDay = DayOfWeek.entries.toSet()
        val edited = schedule(1, LocalTime.of(7, 0), everyDay)
        val movedDay = schedule(2, LocalTime.of(7, 0), everyDay)
        val toggled = schedule(3, LocalTime.of(7, 0), everyDay)
        alarms.sync(listOf(edited, movedDay, toggled), now)
        alarms.sync(listOf(edited, movedDay, toggled.copy(enabled = false)), at(7, 1))

        ScheduleAlarms(context).sync(
            listOf(
                edited.copy(time = LocalTime.of(7, 2)),
                movedDay.copy(days = setOf(DayOfWeek.WEDNESDAY)),
                toggled,
                schedule(4, LocalTime.of(7, 1), everyDay),
            ),
            at(7, 3),
        )
        assertEquals(at(7, 2).plusDays(1), triggerOf(1))
        assertEquals(at(7, 0).plusDays(2), triggerOf(2))
        assertEquals(at(7, 0).plusDays(1), triggerOf(3))
        assertEquals(at(7, 1).plusDays(1), triggerOf(4))
    }

    @Test
    fun `disabling or deleting cancels an undelivered occurrence after a process restart`() {
        val a = schedule(1, LocalTime.of(7, 0), DayOfWeek.entries.toSet())
        val b = a.copy(id = 2)
        alarms.sync(listOf(a, b), now)

        ScheduleAlarms(context).sync(listOf(a.copy(enabled = false)), at(7, 3))
        assertTrue(shadow.scheduledAlarms.isEmpty())
    }

    @Test
    fun `receivers are registered for the alarm and for reboot or clock changes`() {
        val alarm = Intent(context, ScheduleReceiver::class.java)
        assertTrue(context.packageManager.queryBroadcastReceivers(alarm, 0).isNotEmpty())
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            val receivers = context.packageManager.queryBroadcastReceivers(Intent(action).setPackage(context.packageName), 0)
            assertTrue(receivers.any { it.activityInfo.name == ScheduleRestoreReceiver::class.java.name }, action)
        }
    }
}
