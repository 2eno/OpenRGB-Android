package dev.eno2.openrgbremote.quick

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.edit
import androidx.core.content.getSystemService
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.eno2.openrgbremote.core.domain.model.Schedule
import dev.eno2.openrgbremote.core.domain.repository.ScheduleRepository
import dev.eno2.openrgbremote.feature.quick.ScheduleAlarmCanceller
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZonedDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One inexact alarm per enabled schedule (10 minute window). Inexact alarms need no special
 * permission and are batched by Android, which is why schedules can run a little late.
 *
 * The planned occurrence of each schedule is stored until its alarm is delivered. Syncing happens
 * on every process start, so without it a sync inside the window would move a due but still
 * undelivered alarm to the next day. The last delivered occurrence is stored as well, because an
 * alarm that is re-armed while already on its way arrives twice.
 */
@Singleton
class ScheduleAlarms @Inject constructor(@ApplicationContext private val context: Context) : ScheduleAlarmCanceller {

    private val alarms = requireNotNull(context.getSystemService<AlarmManager>())

    /** Schedule id to planned occurrence in epoch milliseconds. */
    private val planned = context.getSharedPreferences(PLANNED_PREFS, Context.MODE_PRIVATE)

    /** Schedule id to last delivered occurrence in epoch milliseconds. */
    private val delivered = context.getSharedPreferences(DELIVERED_PREFS, Context.MODE_PRIVATE)

    /** Cleared here too: deleting a profile removes its schedules without calling [cancel]. */
    private val outcomes = ScheduleOutcomes(context)

    @Synchronized
    fun sync(schedules: List<Schedule>, now: ZonedDateTime = ZonedDateTime.now()) {
        val active = schedules.filter { it.nextTrigger(now) != null }
        (planned.all.keys.map { it.toLong() } - active.map { it.id }.toSet()).forEach(::disarm)
        outcomes.retain(schedules.map { it.id }.toSet())
        active.forEach { plan(it, now) }
    }

    /**
     * Records that the alarm of [schedule] for [occurrence] (epoch milliseconds) arrived and plans
     * the next one. Returns false only if that occurrence was already delivered. A sync may have
     * given it up in the meantime, as Doze can defer an alarm past its window; it still has to run.
     */
    @Synchronized
    fun deliver(schedule: Schedule, occurrence: Long?, now: ZonedDateTime = ZonedDateTime.now()): Boolean {
        // Alarms set by older versions name no occurrence, and one sent while a sync was moving it can
        // already name the next. The latter must not count as delivered, or it would be skipped later.
        val arrived = occurrence?.takeIf { it <= now.toInstant().toEpochMilli() }
            ?: dueOccurrence(schedule, now)?.toInstant()?.toEpochMilli()
        val duplicate = arrived != null && arrived == lastDelivered(schedule.id)
        if (arrived != null) delivered.edit { putLong(schedule.id.toString(), arrived) }
        plan(schedule, now)
        return !duplicate
    }

    /** For a deleted schedule: also forgets its last run. */
    @Synchronized
    override fun cancel(id: Long) {
        disarm(id)
        outcomes.remove(id)
    }

    /** Cancels the alarm; a disabled schedule keeps its last run. */
    private fun disarm(id: Long) {
        planned.edit { remove(id.toString()) }
        delivered.edit { remove(id.toString()) }
        alarms.cancel(pendingIntent(id))
    }

    private fun lastDelivered(id: Long): Long = delivered.getLong(id.toString(), 0)

    /** The planned occurrence if it is due but undelivered, and still fits the (maybe edited) schedule. */
    private fun dueOccurrence(schedule: Schedule, now: ZonedDateTime): ZonedDateTime? {
        val millis = planned.getLong(schedule.id.toString(), 0)
        if (now.toInstant().toEpochMilli() - millis !in 0..WINDOW_MILLIS || millis == lastDelivered(schedule.id)) return null
        val occurrence = Instant.ofEpochMilli(millis).atZone(now.zone)
        return occurrence.takeIf { schedule.nextTrigger(it.minusNanos(1)) == it }
    }

    private fun plan(schedule: Schedule, now: ZonedDateTime) {
        val occurrence = dueOccurrence(schedule, now) ?: schedule.nextTrigger(now) ?: return disarm(schedule.id)
        val millis = occurrence.toInstant().toEpochMilli()
        planned.edit { putLong(schedule.id.toString(), millis) }
        alarms.setWindow(AlarmManager.RTC_WAKEUP, millis, WINDOW_MILLIS, pendingIntent(schedule.id, millis))
    }

    /** An alarm that was already sent keeps its own extras: Android copies the intent when sending it. */
    private fun pendingIntent(id: Long, occurrence: Long? = null): PendingIntent = PendingIntent.getBroadcast(
        context,
        id.toInt(),
        Intent(context, ScheduleReceiver::class.java)
            .putExtra(ScheduleReceiver.EXTRA_ID, id)
            .apply { occurrence?.let { putExtra(ScheduleReceiver.EXTRA_OCCURRENCE, it) } },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private companion object {
        const val PLANNED_PREFS = "schedule_alarms"
        const val DELIVERED_PREFS = "schedule_alarms_delivered"
        const val WINDOW_MILLIS = 10 * 60 * 1000L
    }
}

/** Runs a due schedule and plans its next occurrence. */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(EXTRA_ID, -1)
        val occurrence = occurrence(intent)
        val entry = QuickEntryPoint.get(context)
        val pending = goAsync()
        entry.scope().launch {
            try {
                // goAsync() leaves about 10 s before Android considers the receiver hung.
                runDueSchedule(id, occurrence, RECEIVER_BUDGET_MILLIS, entry.schedules(), entry.scheduleAlarms(), entry.runner(), entry.scheduleOutcomes())
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val EXTRA_ID = "schedule_id"
        const val EXTRA_OCCURRENCE = "occurrence"
        private const val RECEIVER_BUDGET_MILLIS = 9_000L

        /** The occurrence an alarm was set for, or null if it was set by a version that did not record it. */
        fun occurrence(intent: Intent): Long? = intent.getLongExtra(EXTRA_OCCURRENCE, -1).takeIf { it >= 0 }
    }
}

/** Runs the schedule whose alarm arrived, if it is still due, and stores how that went. */
internal suspend fun runDueSchedule(
    id: Long,
    occurrence: Long?,
    budgetMillis: Long,
    schedules: ScheduleRepository,
    alarms: ScheduleAlarms,
    runner: QuickActionRunner,
    outcomes: ScheduleOutcomes,
    clock: () -> Long = System::currentTimeMillis,
) {
    val schedule = schedules.getSchedule(id)?.takeIf { it.enabled && alarms.deliver(it, occurrence) } ?: return
    val result = runner.runScheduled(schedule.action, budgetMillis)
    // It may have been deleted while it ran.
    if (schedules.getSchedule(id) != null) outcomes.record(id, ScheduleRun(clock(), scheduleOutcome(result)))
}

/** Alarms do not survive reboots, and time or zone changes shift every trigger. */
class ScheduleRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in RESTORE_ACTIONS) return
        val entry = QuickEntryPoint.get(context)
        val pending = goAsync()
        entry.scope().launch {
            try {
                entry.scheduleAlarms().sync(entry.schedules().observeSchedules().first())
            } finally {
                pending.finish()
            }
        }
    }
}

private val RESTORE_ACTIONS = setOf(
    Intent.ACTION_BOOT_COMPLETED,
    Intent.ACTION_TIME_CHANGED,
    Intent.ACTION_TIMEZONE_CHANGED,
    Intent.ACTION_MY_PACKAGE_REPLACED,
)
