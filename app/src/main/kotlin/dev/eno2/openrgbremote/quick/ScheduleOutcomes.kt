package dev.eno2.openrgbremote.quick

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import javax.inject.Inject
import javax.inject.Singleton

/** How a scheduled run ended. Stored by name, so do not rename. */
enum class ScheduleOutcome { APPLIED, NO_PC, TIMED_OUT, REFUSED, PROFILE_MISSING }

/** The last run of a schedule: when it ended (epoch milliseconds) and how. */
data class ScheduleRun(val atMillis: Long, val outcome: ScheduleOutcome)

/** The outcome of a [QuickActionRunner.runScheduled] result; null means the time budget ran out. */
fun scheduleOutcome(result: QuickActionResult?): ScheduleOutcome = when (result) {
    null -> ScheduleOutcome.TIMED_OUT
    QuickActionResult.NoDevices -> ScheduleOutcome.NO_PC
    QuickActionResult.NeedsForeground -> ScheduleOutcome.REFUSED
    QuickActionResult.Missing -> ScheduleOutcome.PROFILE_MISSING
    is QuickActionResult.Applied, QuickActionResult.EffectStarted, QuickActionResult.EffectStopped -> ScheduleOutcome.APPLIED
}

/** The last run per schedule id, so that the schedule list can say that it failed. */
@Singleton
class ScheduleOutcomes @Inject constructor(@ApplicationContext context: Context) {

    /** Schedule id to "epochMillis:OUTCOME". */
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun record(id: Long, run: ScheduleRun) = prefs.edit { putString(id.toString(), "${run.atMillis}:${run.outcome.name}") }

    fun remove(id: Long) = prefs.edit { remove(id.toString()) }

    /** Drops the entries of all schedules but [ids]. */
    fun retain(ids: Set<Long>) = prefs.edit {
        val keep = ids.map { it.toString() }.toSet()
        (prefs.all.keys - keep).forEach(::remove)
    }

    /** Entries that cannot be read are left out. */
    fun all(): Map<Long, ScheduleRun> = prefs.all.mapNotNull { (key, value) ->
        val id = key.toLongOrNull() ?: return@mapNotNull null
        val run = parse(value as? String ?: return@mapNotNull null) ?: return@mapNotNull null
        id to run
    }.toMap()

    /** [all], again after every change. */
    fun observe(): Flow<Map<Long, ScheduleRun>> = callbackFlow {
        // The preferences hold their listeners weakly; awaitClose keeps this one referenced.
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(all()) }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(all())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate()

    private fun parse(value: String): ScheduleRun? {
        val millis = value.substringBefore(':').toLongOrNull() ?: return null
        val name = value.substringAfter(':', "")
        val outcome = ScheduleOutcome.entries.firstOrNull { it.name == name } ?: return null
        return ScheduleRun(millis, outcome)
    }

    companion object {
        const val PREFS = "schedule_outcomes"
    }
}
