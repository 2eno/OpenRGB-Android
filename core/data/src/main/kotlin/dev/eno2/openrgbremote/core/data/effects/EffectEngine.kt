package dev.eno2.openrgbremote.core.data.effects

import android.util.Log
import dev.eno2.openrgbremote.core.domain.model.DeviceKey
import dev.eno2.openrgbremote.core.domain.model.EffectConfig
import dev.eno2.openrgbremote.core.domain.model.EffectFrameRates
import dev.eno2.openrgbremote.core.domain.model.EffectState
import dev.eno2.openrgbremote.core.domain.model.RemoteDevice
import dev.eno2.openrgbremote.core.domain.repository.EffectController
import dev.eno2.openrgbremote.core.domain.repository.LightingRepository
import dev.eno2.openrgbremote.core.effects.AudioLevels
import dev.eno2.openrgbremote.core.effects.EffectId
import dev.eno2.openrgbremote.core.effects.EffectLoop
import dev.eno2.openrgbremote.core.effects.EffectParams
import dev.eno2.openrgbremote.core.effects.EffectSpec
import dev.eno2.openrgbremote.core.effects.LedLayout
import dev.eno2.openrgbremote.core.effects.RenderTarget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap

/** Microphone levels for the music effect. */
interface AudioLevelSource {
    /** False while the microphone permission is missing. */
    val isAvailable: Boolean

    /** Cold flow: collecting it records, cancelling stops the microphone. */
    fun levels(): Flow<AudioLevels>
}

/**
 * Runs the [EffectLoop] against all connected devices.
 *
 * - Frames go through [LightingRepository.setFrame], i.e. the conflating per-device streamer.
 * - While an effect runs, [keepAlive] keeps the connections open even if the app is in the
 *   background (the foreground service keeps the process alive).
 * - Device colors change with every frame, so targets are rebuilt only when the *structure*
 *   changes (devices appear or disappear, a zone is resized), not on each echoed frame.
 * - Starting while an effect runs updates the running loop: switching effects or moving a slider
 *   continues the animation instead of restarting it.
 * - Failures never leave the effect job: a broken microphone counts as unavailable and the effect
 *   goes on without audio, any other error stops the effect.
 * - An effect without any target device (PC shut down, connection lost) stops after
 *   [noTargetsTimeoutMillis]; a target returning before that resets the timer.
 */
@OptIn(ExperimentalCoroutinesApi::class, kotlinx.coroutines.FlowPreview::class)
class EffectEngine(
    private val devices: Flow<List<RemoteDevice>>,
    private val lighting: LightingRepository,
    private val keepAlive: () -> Closeable,
    private val targetFps: Flow<Int>,
    private val audio: AudioLevelSource,
    private val scope: CoroutineScope,
    private val loop: EffectLoop<DeviceKey> = EffectLoop(),
    private val store: EffectParamsStore = EffectParamsStore.None,
    private val noTargetsTimeoutMillis: Long = NO_TARGETS_TIMEOUT_MILLIS,
) : EffectController {

    private val _state = MutableStateFlow<EffectState>(EffectState.Idle)
    override val state: StateFlow<EffectState> = _state.asStateFlow()

    private val spec = MutableStateFlow(EffectSpec(EffectId.RAINBOW_WAVE, EffectParams()))
    private val selection = MutableStateFlow<Set<DeviceKey>?>(null)
    private val config = MutableStateFlow<EffectConfig?>(null)
    private val remembered = ConcurrentHashMap<EffectId, EffectConfig>()
    private var job: Job? = null
    private var keepAliveHandle: Closeable? = null

    /** Latest parameters per effect, written with a delay: a slider drag changes them many times a second. */
    private val toSave = MutableStateFlow<Map<EffectId, EffectParams>>(emptyMap())

    init {
        scope.launch {
            // Remembered settings of this session win over the stored ones.
            store.load().forEach { (effect, params) -> remembered.putIfAbsent(effect, EffectConfig(effect, params)) }
        }
        scope.launch {
            var saved = emptyMap<EffectId, EffectParams>()
            toSave.debounce(SAVE_DELAY_MILLIS).collect { latest ->
                latest.forEach { (effect, params) -> if (saved[effect] != params) store.save(effect, params) }
                saved = latest
            }
        }
    }

    @Synchronized
    override fun start(config: EffectConfig) {
        remembered[config.effect] = config
        toSave.update { it + (config.effect to config.params) }
        spec.value = EffectSpec(config.effect, config.params)
        selection.value = config.targets
        this.config.value = config
        if (job?.isActive == true) return
        keepAliveHandle = keepAlive()
        _state.value = EffectState.Running(config)
        job = scope.launch {
            try {
                runEffect(currentCoroutineContext().job)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Effect failed, stopping it", e)
                stopRun(currentCoroutineContext().job)
            }
        }
    }

    /** Stops the effect unless [run] has already been replaced by a newer run. */
    @Synchronized
    private fun stopRun(run: Job) {
        if (job === run) stop()
    }

    @Synchronized
    override fun stop() {
        job?.cancel()
        job = null
        keepAliveHandle?.close()
        keepAliveHandle = null
        config.value = null
        _state.value = EffectState.Idle
    }

    override fun lastConfig(effect: EffectId): EffectConfig = remembered[effect] ?: EffectConfig(effect)

    private companion object {
        const val TAG = "EffectEngine"
        const val SAVE_DELAY_MILLIS = 1_000L
        const val NO_TARGETS_TIMEOUT_MILLIS = 5 * 60_000L
    }

    private suspend fun runEffect(run: Job) = coroutineScope {
        val targets: StateFlow<List<RenderTarget<DeviceKey>>> = combine(devices, selection) { list, selected ->
            list.filter { remote ->
                remote.device.ledCount > 0 && remote.device.directModeIndex() != null && (selected == null || remote.key in selected)
            }
        }
            .distinctUntilChangedBy { list -> list.map { Triple(it.key, it.device.ledCount, it.device.zones.map { z -> z.ledsCount }) } }
            .map { list -> list.map { RenderTarget(it.key, LedLayout.of(it.device)) } }
            .stateIn(this, SharingStarted.Eagerly, emptyList())
        val fps = targetFps
            .map { it.coerceIn(EffectLoop.MIN_FPS, EffectLoop.MAX_FPS) }
            .stateIn(this, SharingStarted.Eagerly, EffectFrameRates.DEFAULT)
        val audioLevels = MutableStateFlow(AudioLevels.SILENCE)
        val audioFailed = MutableStateFlow(false)

        launch {
            spec.map { it.effect.needsMicrophone }.distinctUntilChanged().collectLatest { needed ->
                audioLevels.value = AudioLevels.SILENCE
                audioFailed.value = false
                if (needed && audio.isAvailable) {
                    audio.levels()
                        .catch { e ->
                            Log.w(TAG, "Microphone failed", e)
                            audioLevels.value = AudioLevels.SILENCE
                            audioFailed.value = true
                        }
                        .collect { audioLevels.value = it }
                }
            }
        }
        launch {
            targets.map { it.isEmpty() }.distinctUntilChanged().collectLatest { empty ->
                if (empty) {
                    delay(noTargetsTimeoutMillis)
                    Log.i(TAG, "No target device left, stopping the effect")
                    stopRun(run)
                }
            }
        }
        launch {
            combine(config, loop.stats, targets, audioFailed) { current, stats, list, failed ->
                current?.let {
                    val microphoneMissing = it.effect.needsMicrophone && (failed || !audio.isAvailable)
                    EffectState.Running(it, stats, list.size, microphoneMissing)
                }
            }.collect { running -> if (running != null) _state.value = running }
        }
        loop.run(spec, targets, fps, audioLevels) { key, colors -> lighting.setFrame(key, colors) }
    }
}
