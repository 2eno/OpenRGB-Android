package dev.eno2.openrgbremote.core.domain.repository

import dev.eno2.openrgbremote.core.domain.model.AppSettings
import dev.eno2.openrgbremote.core.domain.model.EffectConfig
import dev.eno2.openrgbremote.core.domain.model.EffectState
import dev.eno2.openrgbremote.core.effects.EffectId
import dev.eno2.openrgbremote.sdk.model.DeviceMode
import dev.eno2.openrgbremote.core.domain.model.DeviceKey
import dev.eno2.openrgbremote.core.domain.model.ColorTarget
import dev.eno2.openrgbremote.core.domain.model.ConnectionStatus
import dev.eno2.openrgbremote.core.domain.model.ConnectionTestResult
import dev.eno2.openrgbremote.core.domain.model.Profile
import dev.eno2.openrgbremote.core.domain.model.QuickAction
import dev.eno2.openrgbremote.core.domain.model.Schedule
import dev.eno2.openrgbremote.core.domain.model.ScanUpdate
import dev.eno2.openrgbremote.core.domain.model.Server
import dev.eno2.openrgbremote.core.domain.model.JumpHost
import dev.eno2.openrgbremote.sdk.model.OpenRgbDevice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Saved servers. */
interface ServerRepository {
    fun observeServers(): Flow<List<Server>>
    suspend fun getServer(id: Long): Server?
    /** The server with this OpenRGB address behind the same jump host ([jumpHost] null: direct). */
    suspend fun findByAddress(host: String, port: Int, jumpHost: String? = null): Server?

    /** Inserts ([Server.id] == 0) or updates; returns the id. */
    suspend fun save(server: Server): Long
    suspend fun delete(id: Long)
}

/** Live connections to all saved servers. */
interface ConnectionRepository {
    val statuses: StateFlow<Map<Long, ConnectionStatus>>
    val devices: StateFlow<Map<Long, List<OpenRgbDevice>>>

    /** Connects now, even if auto-connect is off. */
    fun connect(serverId: Long)
    fun disconnect(serverId: Long)

    /** Skips the backoff delay / restarts after giving up. */
    fun retry(serverId: Long)

    /** Re-reads the device list of every connected server. */
    suspend fun refreshAll()

    /** Asks the server to re-detect its hardware (protocol 5+). Returns false if unsupported or offline. */
    suspend fun rescanHardware(serverId: Long): Boolean

    /**
     * One-off handshake with an unsaved address, used by the "test connection" button. Through a
     * [jumpHost], [password] is the one typed in the form (the saved one is used when null).
     */
    suspend fun testConnection(host: String, port: Int, jumpHost: JumpHost? = null, password: String? = null, serverId: Long = 0): ConnectionTestResult
}

/**
 * Android 17's local network permission. Without it, connections into the LAN do not fail but
 * time out, so the app checks first and asks instead of waiting.
 */
interface LocalNetworkPermission {
    val granted: StateFlow<Boolean>

    /** Always granted: older Android versions, and tests. */
    object Granted : LocalNetworkPermission {
        override val granted: StateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(true)
    }
}

/** Secrets for SSH jump hosts, kept encrypted on the device. */
interface SshCredentialRepository {
    /** The app's own public key in authorized_keys format; created on first use. */
    suspend fun appPublicKey(): String

    suspend fun password(serverId: Long): String?

    /** Stores the password of [serverId]; null removes it. */
    suspend fun setPassword(serverId: Long, password: String?)
}

/** Finds OpenRGB servers in the local network. */
interface DiscoveryRepository {
    fun scan(port: Int): Flow<ScanUpdate>
}

interface SettingsRepository {
    val settings: Flow<AppSettings>
    suspend fun setOnboardingCompleted(completed: Boolean)
    suspend fun setSecurityNoticeAccepted(accepted: Boolean)
    suspend fun setTargetFps(fps: Int)
}

/** Changes colors and modes on connected devices. All calls are no-ops for unreachable devices. */
interface LightingRepository {
    /**
     * Sets [rgb] (`0xRRGGBB`) on the targets and returns how many devices were reached.
     * Devices are switched to their per-LED ("Direct") mode first. With [preview] = true the call
     * is a cheap, droppable frame for live dragging; devices that can only take a color through a
     * mode change are skipped until the final call with [preview] = false.
     */
    suspend fun setColor(targets: List<ColorTarget>, rgb: Int, preview: Boolean): Int

    /** Sets one color per LED, e.g. to restore a snapshot. */
    suspend fun setFrame(key: DeviceKey, colors: IntArray): Boolean

    /** Activates a hardware mode with the given parameters. */
    suspend fun setMode(key: DeviceKey, modeIndex: Int, mode: DeviceMode): Boolean

    /** Stores the mode in the device's own memory (only modes with manual save, protocol 3+). */
    suspend fun saveMode(key: DeviceKey, modeIndex: Int, mode: DeviceMode): Boolean

    /**
     * Changes the LED count of a resizable zone, e.g. an ARGB header. Returns false without sending
     * anything if [newSize] is outside what the zone allows.
     */
    suspend fun resizeZone(key: DeviceKey, zoneIndex: Int, newSize: Int): Boolean
}

/** Colors the user saved as favorites, newest first. */
interface FavoriteColorRepository {
    fun observeFavorites(): Flow<List<Int>>
    suspend fun add(rgb: Int)
    suspend fun remove(rgb: Int)
}

/** Profiles created by the user (built-in profiles live in code). */
interface ProfileRepository {
    fun observeProfiles(): Flow<List<Profile>>
    suspend fun getProfile(id: Long): Profile?

    /** Inserts ([Profile.id] == 0) or updates; returns the id. */
    suspend fun save(profile: Profile): Long
    suspend fun delete(id: Long)
}

/** Why an import was rejected. */
enum class ProfileImportError { NOT_JSON, WRONG_FORMAT, NEWER_VERSION, NO_PROFILES }

/** JSON exchange format for profiles. */
interface ProfileCodec {
    fun encode(profiles: List<Profile>): String

    /** Returns the valid profiles of [json] or the reason it could not be read. */
    fun decode(json: String): ProfileDecodeResult
}

sealed interface ProfileDecodeResult {
    /** [skipped] counts the entries of the file that are not in [profiles] because they cannot be used. */
    data class Success(val profiles: List<Profile>, val skipped: Int = 0) : ProfileDecodeResult
    data class Failure(val error: ProfileImportError) : ProfileDecodeResult
}

/**
 * Runs one app-rendered effect at a time. Starting another effect, or starting the same one with
 * new parameters, takes over seamlessly (the animation does not restart).
 */
interface EffectController {
    val state: StateFlow<EffectState>

    fun start(config: EffectConfig)

    /** Stops the effect; the devices keep their last frame. */
    fun stop()

    /** The configuration last used for [effect] in this process, or its defaults. */
    fun lastConfig(effect: EffectId): EffectConfig
}

/**
 * Starts effects together with whatever keeps them running in the background (on Android the
 * foreground service). May throw [IllegalStateException] when the platform refuses that from the
 * background; callers that can run in the background handle it.
 */
interface EffectLauncher {
    fun start(config: EffectConfig)
    fun stop()
}

/** The four favorite slots shared by the widget and the Quick Settings tiles. */
interface QuickActionRepository {
    /** Always [QuickAction.SLOTS] entries; null for an empty slot. */
    fun observeSlots(): Flow<List<QuickAction?>>
    suspend fun setSlot(index: Int, action: QuickAction?)
}

interface ScheduleRepository {
    fun observeSchedules(): Flow<List<Schedule>>
    suspend fun getSchedule(id: Long): Schedule?
    suspend fun save(schedule: Schedule): Long
    suspend fun delete(id: Long)
}
