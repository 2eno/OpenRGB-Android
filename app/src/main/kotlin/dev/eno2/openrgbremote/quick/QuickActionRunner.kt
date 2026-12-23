package dev.eno2.openrgbremote.quick

import android.util.Log
import dev.eno2.openrgbremote.core.data.connection.ConnectionKeepAlive
import dev.eno2.openrgbremote.core.domain.model.BuiltInProfiles
import dev.eno2.openrgbremote.core.domain.model.ConnectionStatus
import dev.eno2.openrgbremote.core.domain.model.EffectState
import dev.eno2.openrgbremote.core.domain.model.ProfileRenderer
import dev.eno2.openrgbremote.core.domain.model.QuickAction
import dev.eno2.openrgbremote.core.domain.repository.ConnectionRepository
import dev.eno2.openrgbremote.core.domain.repository.EffectController
import dev.eno2.openrgbremote.core.domain.usecase.ApplyProfile
import dev.eno2.openrgbremote.core.domain.usecase.GetProfile
import dev.eno2.openrgbremote.core.domain.repository.EffectLauncher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

sealed interface QuickActionResult {
    data class Applied(val devices: Int) : QuickActionResult
    data object EffectStarted : QuickActionResult
    data object EffectStopped : QuickActionResult

    /** No PC could be reached within the timeout. */
    data object NoDevices : QuickActionResult

    /** The profile behind the action was deleted. */
    data object Missing : QuickActionResult

    /** Android refused to start the effect service from the background; open the app instead. */
    data object NeedsForeground : QuickActionResult
}

/**
 * Runs favorite and schedule actions, also when the app is not open: it keeps the connections
 * alive for the duration, waits until the PCs connected (at most [CONNECT_TIMEOUT_MILLIS]) and then
 * applies the action. A short tail keeps the connection open so the last frame is delivered.
 */
@Singleton
class QuickActionRunner @Inject constructor(
    private val connections: ConnectionRepository,
    private val keepAlive: ConnectionKeepAlive,
    private val getProfile: GetProfile,
    private val applyProfile: ApplyProfile,
    private val effects: EffectController,
    private val launcher: EffectLauncher,
) {
    /**
     * With [toggle] a favorite effect or dynamic profile that is already running is stopped instead (tiles, widget).
     * [connectDeadlineMillis] caps the whole wait for the PCs, for callers with limited time.
     * With [staticColors] a dynamic profile paints its colors instead of starting its effect.
     */
    suspend fun run(
        action: QuickAction,
        toggle: Boolean = false,
        connectDeadlineMillis: Long = Long.MAX_VALUE,
        staticColors: Boolean = false,
    ): QuickActionResult {
        if (toggle && isRunning(action)) {
            effects.stop()
            return QuickActionResult.EffectStopped
        }
        val handle = keepAlive.acquireKeepAlive()
        try {
            if (!awaitConnections(connectDeadlineMillis)) return QuickActionResult.NoDevices
            return when (action) {
                is QuickAction.ApplyProfile -> {
                    val profile = getProfile(action.profileId) ?: return QuickActionResult.Missing
                    applied(applyProfile(if (staticColors) ProfileRenderer.still(profile) else profile))
                }
                QuickAction.Off -> applied(applyProfile(BuiltInProfiles.all.first { it.presetKey == "off" }))
                is QuickAction.StartEffect -> {
                    launcher.start(effects.lastConfig(action.effect))
                    QuickActionResult.EffectStarted
                }
            }
        } catch (e: CancellationException) {
            throw e // an IllegalStateException too, but not a refused service: leave the effects alone.
        } catch (_: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (Android 12+) is an IllegalStateException;
            // it comes from effects and dynamic profiles. The engine must not run without the service.
            effects.stop()
            return QuickActionResult.NeedsForeground
        } finally {
            // Let the streamers deliver the frame before connections may close. If the caller
            // cancels (e.g. a broadcast running out of time), the delay throws: close anyway, or
            // the keep-alive would hold every connection open for the rest of the process.
            try {
                delay(FLUSH_MILLIS)
            } finally {
                handle.close()
            }
        }
    }

    /**
     * [run] within [budgetMillis], with the connect wait shortened so that apply and flush still fit.
     * Nobody sees a schedule fail, so failures are logged. Null if the budget ran out.
     * Dynamic profiles are applied as static colors: an alarm may not start the effect service.
     */
    suspend fun runScheduled(action: QuickAction, budgetMillis: Long): QuickActionResult? {
        val connectDeadline = budgetMillis - APPLY_RESERVE_MILLIS - FLUSH_MILLIS
        val result = withTimeoutOrNull(budgetMillis) { run(action, connectDeadlineMillis = connectDeadline, staticColors = true) }
        when (result) {
            null -> Log.w(TAG, "Scheduled $action did not finish within $budgetMillis ms")
            QuickActionResult.NoDevices -> Log.w(TAG, "Scheduled $action reached no PC or device")
            QuickActionResult.NeedsForeground -> Log.w(TAG, "Scheduled $action was refused: no foreground service from the background")
            QuickActionResult.Missing -> Log.w(TAG, "Scheduled $action points to a deleted profile")
            else -> Unit
        }
        return result
    }

    /** The running effect is this favorite: the effect itself, or the dynamic profile with the same settings. */
    private suspend fun isRunning(action: QuickAction): Boolean {
        val running = (effects.state.value as? EffectState.Running)?.config ?: return false
        return when (action) {
            is QuickAction.StartEffect -> running.effect == action.effect
            is QuickAction.ApplyProfile -> {
                val profile = getProfile(action.profileId)
                val animation = profile?.animation
                animation != null && running.effect == animation.effect && running.params == profile.effectParams()
            }
            QuickAction.Off -> false
        }
    }

    private fun applied(devices: Int) = if (devices > 0) QuickActionResult.Applied(devices) else QuickActionResult.NoDevices

    /** True once no server is connecting any more and at least one is connected. */
    private suspend fun awaitConnections(deadlineMillis: Long): Boolean {
        val statuses = connections.statuses
        withTimeoutOrNull(deadlineMillis) {
            // The keep-alive takes a moment to start the connections.
            withTimeoutOrNull(START_TIMEOUT_MILLIS) { statuses.first { map -> map.values.any { it != ConnectionStatus.Offline } } }
                ?: return@withTimeoutOrNull
            withTimeoutOrNull(CONNECT_TIMEOUT_MILLIS) { statuses.first { map -> map.values.none { it is ConnectionStatus.Connecting } } }
        }
        return statuses.value.values.any { it is ConnectionStatus.Connected }
    }

    companion object {
        const val START_TIMEOUT_MILLIS = 1_500L
        const val CONNECT_TIMEOUT_MILLIS = 7_000L
        const val FLUSH_MILLIS = 1_000L

        /** Time [runScheduled] keeps free between the connect wait and the flush. */
        const val APPLY_RESERVE_MILLIS = 500L
        private const val TAG = "QuickActionRunner"
    }
}
