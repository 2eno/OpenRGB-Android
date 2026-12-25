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
 * undelivered alarm to the next day.
 */
@Singleton
class ScheduleAlarms @Inject constructor(@ApplicationContext private val context: Context) : ScheduleAlarmCanceller {

    private val alarms = requireNotNull(context.getSystemService<AlarmManager>())

    /** Schedule id to planned occurrence in epoch milliseconds. */
    private val planned = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun sync(schedules: List<Schedule>, now: ZonedDateTime = ZonedDateTime.now()) {
        val active = schedules.filter { it.nextTrigger(now) != null }
        (planned.all.keys.map { it.toLong() } - active.map { it.id }.toSet()).forEach(::cancel)
        active.forEach { plan(it, dueOccurrence(it, now) ?: it.nextTrigger(now)) }
    }

    /**
     * Records that the alarm of [schedule] arrived and plans the next occurrence. Returns false if
     * there is nothing to run: a sync racing with the delivery can re-arm an alarm that was already
     * on its way, which then arrives twice.
     */
    @Synchronized
    fun deliver(schedule: Schedule, now: ZonedDateTime = ZonedDateTime.now()): Boolean {
        if (planned.getLong(schedule.id.toString(), 0) > now.toInstant().toEpochMilli()) return false
        plan(schedule, schedule.nextTrigger(now))
        return true
    }

    @Synchronized
    override fun cancel(id: Long) {
        planned.edit { remove(id.toString()) }
        alarms.cancel(pendingIntent(id))
    }

    /** The planned occurrence if it is due but undelivered, and still fits the (maybe edited) schedule. */
    private fun dueOccurrence(schedule: Schedule, now: ZonedDateTime): ZonedDateTime? {
        val millis = planned.getLong(schedule.id.toString(), 0)
        if (now.toInstant().toEpochMilli() - millis !in 0..WINDOW_MILLIS) return null
        val occurrence = Instant.ofEpochMilli(millis).atZone(now.zone)
        return occurrence.takeIf { schedule.nextTrigger(it.minusNanos(1)) == it }
    }

    private fun plan(schedule: Schedule, occurrence: ZonedDateTime?) {
        if (occurrence == null) return cancel(schedule.id)
        val millis = occurrence.toInstant().toEpochMilli()
        planned.edit { putLong(schedule.id.toString(), millis) }
        alarms.setWindow(AlarmManager.RTC_WAKEUP, millis, WINDOW_MILLIS, pendingIntent(schedule.id))
    }

    private fun pendingIntent(id: Long): PendingIntent = PendingIntent.getBroadcast(
        context,
        id.toInt(),
        Intent(context, ScheduleReceiver::class.java).putExtra(ScheduleReceiver.EXTRA_ID, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private companion object {
        const val PREFS = "schedule_alarms"
        const val WINDOW_MILLIS = 10 * 60 * 1000L
    }
}

/** Runs a due schedule and plans its next occurrence. */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getLongExtra(EXTRA_ID, -1)
        val entry = QuickEntryPoint.get(context)
        val pending = goAsync()
        entry.scope().launch {
            try {
                entry.schedules().getSchedule(id)?.takeIf { it.enabled && entry.scheduleAlarms().deliver(it) }?.let { schedule ->
                    // goAsync() leaves about 10 s before Android considers the receiver hung.
                    entry.runner().runScheduled(schedule.action, RECEIVER_BUDGET_MILLIS)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val EXTRA_ID = "schedule_id"
        private const val RECEIVER_BUDGET_MILLIS = 9_000L
    }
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
