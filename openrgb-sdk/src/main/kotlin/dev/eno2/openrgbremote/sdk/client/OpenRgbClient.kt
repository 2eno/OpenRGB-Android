package dev.eno2.openrgbremote.sdk.client

import dev.eno2.openrgbremote.sdk.model.ColorArray
import dev.eno2.openrgbremote.sdk.model.DeviceMode
import dev.eno2.openrgbremote.sdk.model.OpenRgbDevice
import dev.eno2.openrgbremote.sdk.protocol.AckStatus
import dev.eno2.openrgbremote.sdk.protocol.ClientFlags
import dev.eno2.openrgbremote.sdk.protocol.DeviceCodec
import dev.eno2.openrgbremote.sdk.protocol.Packet
import dev.eno2.openrgbremote.sdk.protocol.PacketId
import dev.eno2.openrgbremote.sdk.protocol.ProtocolConstants
import dev.eno2.openrgbremote.sdk.protocol.ProtocolException
import dev.eno2.openrgbremote.sdk.protocol.ProtocolFeatures
import dev.eno2.openrgbremote.sdk.protocol.Requests
import dev.eno2.openrgbremote.sdk.protocol.Responses
import dev.eno2.openrgbremote.sdk.protocol.ServerFlags
import dev.eno2.openrgbremote.sdk.protocol.SignalUpdate
import dev.eno2.openrgbremote.sdk.transport.PacketTransport
import dev.eno2.openrgbremote.sdk.transport.SocketTransport
import dev.eno2.openrgbremote.sdk.transport.TransportFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Client for one OpenRGB SDK server connection.
 *
 * Lifecycle: create, [connect] once, use, [close]. A dropped connection is final for an
 * instance; [OpenRgbConnection] wraps this class with automatic reconnects.
 *
 * Concurrency model:
 * - one reader coroutine consumes every incoming packet and dispatches it
 *   (replies, ACKs, DEVICE_LIST_UPDATED, SIGNALUPDATE, server info),
 * - request/reply exchanges are serialized by [requestMutex] because the protocol has no
 *   request ids; a reply is matched by packet id (and device id for controller data),
 * - fire-and-forget commands (LED updates, mode changes) bypass [requestMutex] and are only
 *   serialized at the socket level, so effect frames are never stuck behind a slow refresh.
 */
public class OpenRgbClient(
    public val host: String,
    public val port: Int = ProtocolConstants.DEFAULT_PORT,
    private val config: OpenRgbClientConfig = OpenRgbClientConfig(),
    private val transportFactory: TransportFactory = SocketTransport.Factory,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Closeable {

    private enum class Lifecycle { NEW, CONNECTING, CONNECTED, CLOSED }

    private class PendingReply(
        val packetId: Int,
        val deviceId: Int?,
        val accepts: (Packet) -> Boolean,
        val deferred: CompletableDeferred<Packet>,
    )

    /** Server facts that can arrive before [ServerInfo] exists (SET_SERVER_NAME follows the version reply immediately). */
    private data class ServerExtras(val name: String? = null, val hostname: String? = null, val flags: Int? = null)

    private val lifecycle = AtomicReference(Lifecycle.NEW)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + CoroutineName("OpenRgbClient[$host:$port]"))

    @Volatile
    private var transport: PacketTransport? = null
    private val requestMutex = Mutex()
    private val pending = AtomicReference<PendingReply?>(null)
    private val closedSignal = CompletableDeferred<ConnectionError?>()
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)

    /** Known devices whose local state missed a change; the next list reload fetches them again. */
    private val staleDevices: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    /** Listed devices whose latest description could not be decoded; guarded by [requestMutex]. */
    private val undecodableDevices = HashSet<Int>()
    /**
     * What the heartbeat compares the server's id list with: the last loaded list without devices
     * that still need a retry. Null while a load is incomplete. Guarded by [requestMutex].
     */
    private var syncedIds: List<Int>? = null
    private val ackWindows = ConcurrentHashMap<Int, MutableStateFlow<Int>>()
    private val serverExtras = AtomicReference(ServerExtras())

    private val _devices = MutableStateFlow<List<OpenRgbDevice>>(emptyList())
    private val _serverInfo = MutableStateFlow<ServerInfo?>(null)
    private val _events = MutableSharedFlow<ClientEvent>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Current device list; empty while (re)loading with protocol < 6. */
    public val devices: StateFlow<List<OpenRgbDevice>> = _devices.asStateFlow()

    /** Handshake results; null before [connect] finished. */
    public val serverInfo: StateFlow<ServerInfo?> = _serverInfo.asStateFlow()

    public val events: SharedFlow<ClientEvent> = _events.asSharedFlow()

    /** Negotiated protocol version (valid after [connect]). */
    @Volatile
    public var protocolVersion: Int = 0
        private set

    /**
     * For protocol < 6 device ids are list indices. After DEVICE_LIST_UPDATED they must not be
     * used until the list was reloaded (see "Device IDs" in the SDK docs).
     */
    @Volatile
    private var indicesValid: Boolean = false

    public val isConnected: Boolean get() = lifecycle.get() == Lifecycle.CONNECTED

    /**
     * Opens the TCP connection, negotiates the protocol version, announces the client and loads
     * the device list.
     *
     * @throws OpenRgbException with a classified [ConnectionError] on failure.
     */
    public suspend fun connect(): ServerInfo {
        check(lifecycle.compareAndSet(Lifecycle.NEW, Lifecycle.CONNECTING)) { "connect() may only be called once per client" }
        try {
            val t = try {
                transportFactory.connect(host, port, config.connectTimeoutMillis)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw OpenRgbException(ConnectionError.from(e))
            }
            transport = t
            if (lifecycle.get() == Lifecycle.CLOSED) {
                t.close()
                throw OpenRgbException(ConnectionErrorReason.CONNECTION_LOST, "Client was closed while connecting")
            }
            scope.launch { readLoop(t) }

            val serverVersion = negotiateProtocolVersion()
            val version = minOf(serverVersion, config.maxProtocolVersion)
            protocolVersion = version
            _serverInfo.value = ServerInfo(host, port, serverVersion, version)
            applyServerExtras()

            send(Requests.setClientName(config.clientName))
            if (version >= 6) {
                config.clientHostname?.let { send(Requests.setClientHostname(it)) }
                send(Requests.setClientFlags(ClientFlags.SUPPORTS_RGBCONTROLLER))
            }

            requestMutex.withLock { reloadDeviceList() }

            if (!lifecycle.compareAndSet(Lifecycle.CONNECTING, Lifecycle.CONNECTED)) {
                throw OpenRgbException(ConnectionErrorReason.CONNECTION_LOST, "Connection closed during handshake")
            }
            scope.launch { refreshLoop() }
            if (config.heartbeatIntervalMillis > 0) scope.launch { heartbeatLoop() }
            return checkNotNull(_serverInfo.value)
        } catch (e: Throwable) {
            val error = when (e) {
                is OpenRgbException -> e.error
                is CancellationException -> ConnectionError(ConnectionErrorReason.CONNECTION_LOST, "Connect cancelled", e)
                else -> ConnectionError.from(e)
            }
            shutdown(error)
            if (e is CancellationException) throw e
            throw (e as? OpenRgbException) ?: OpenRgbException(error)
        }
    }

    /** Suspends until the connection ended; returns the error, or null after a regular [close]. */
    public suspend fun awaitClosed(): ConnectionError? = closedSignal.await()

    override fun close() {
        shutdown(null)
    }

    // ------------------------------------------------------------------------------------
    // Device list
    // ------------------------------------------------------------------------------------

    /** Re-synchronizes the device list and the state of every device with the server and returns it. */
    public suspend fun refreshDevices(): List<OpenRgbDevice> {
        ensureConnected()
        return requestMutex.withLock { reloadDeviceList(refetchKnown = true) }
    }

    /** Re-requests the description of one device (e.g. after a mode change on protocol < 6). */
    public suspend fun refreshDevice(deviceId: Int): OpenRgbDevice? {
        ensureConnected()
        return requestMutex.withLock {
            val current = _devices.value.firstOrNull { it.id == deviceId } ?: return@withLock null
            val updated = fetchDevice(deviceId, current.index) ?: return@withLock null
            replaceDevice(updated)
            updated
        }
    }

    public fun device(deviceId: Int): OpenRgbDevice? = _devices.value.firstOrNull { it.id == deviceId }

    /**
     * Loads the device list; the caller must hold [requestMutex].
     *
     * Protocol 6+: ids are stable and SIGNALUPDATE keeps known devices fresh, so only new and
     * [staleDevices] are fetched unless [refetchKnown] is set. Fetching suspends while updates for
     * known devices keep arriving, so the result is built from their entries at the end.
     */
    private suspend fun reloadDeviceList(refetchKnown: Boolean = false): List<OpenRgbDevice> {
        val version = protocolVersion
        syncedIds = null
        if (!ProtocolFeatures.hasUniqueIds(version)) {
            indicesValid = false
            _devices.value = emptyList()
            undecodableDevices.clear() // ids are list indices, they may name other devices now
        }
        val countReply = exchange(Requests.requestControllerCount(), PacketId.REQUEST_CONTROLLER_COUNT, null, config.requestTimeoutMillis)
        val ids = Responses.controllerIds(countReply, version)
        val added = HashMap<Int, OpenRgbDevice>()
        ids.forEachIndexed { index, id ->
            if (device(id) == null) {
                fetchDevice(id, index)?.let { added[id] = it }
            } else if (refetchKnown || id in staleDevices) {
                refetchDevice(id, index)
            }
        }
        val result = _devices.updateAndGet { list ->
            val known = list.associateBy { it.id }
            ids.mapIndexedNotNull { index, id -> (known[id] ?: added[id])?.copy(index = index) }
        }
        indicesValid = true
        val currentIds = result.map { it.id }.toSet()
        ackWindows.keys.retainAll(currentIds)
        staleDevices.retainAll(currentIds)
        undecodableDevices.retainAll(ids.toSet())
        // A skipped device would not decode on a retry either; an unanswered one may.
        syncedIds = ids.filter { it in currentIds || it in undecodableDevices }
        _events.tryEmit(ClientEvent.DevicesRefreshed(result.size))
        return result
    }

    /** Replaces a known device right away, so later updates apply to the new entry. Without a reply it stays stale. */
    private suspend fun refetchDevice(id: Int, index: Int) {
        staleDevices.remove(id) // before the request: an update missed from now on marks it again
        var synced = false
        try {
            fetchDevice(id, index)?.let {
                replaceDevice(it)
                synced = true
            }
        } finally {
            if (!synced) staleDevices.add(id)
        }
    }

    private suspend fun fetchDevice(id: Int, index: Int): OpenRgbDevice? {
        val reply = exchangeOrNull(
            Requests.requestControllerData(id, protocolVersion),
            PacketId.REQUEST_CONTROLLER_DATA,
            id,
            config.requestTimeoutMillis,
        ) ?: return null // device vanished between count and data request
        return try {
            DeviceCodec.decodeControllerData(reply.payload, protocolVersion, id, index).also { undecodableDevices.remove(id) }
        } catch (e: ProtocolException) {
            // One odd controller must not take the others down with it.
            undecodableDevices.add(id)
            _events.tryEmit(ClientEvent.DeviceSkipped(id, e.message.orEmpty()))
            null
        }
    }

    private fun replaceDevice(device: OpenRgbDevice) {
        _devices.update { list -> list.map { if (it.id == device.id) device else it } }
    }

    /**
     * Applies a sent command to the current entry of [target], the device it was addressed to.
     * Sending suspends, so [target] may be outdated by now: [transform] gets the current entry,
     * must only change what the command affects and must check indices against that entry.
     * Does nothing if a reload removed the device or put a different one at its index.
     */
    private fun applyToDevice(target: OpenRgbDevice, transform: (OpenRgbDevice) -> OpenRgbDevice) {
        _devices.update { list -> list.map { if (isSameDevice(it, target)) transform(it) else it } }
    }

    private fun isSameDevice(a: OpenRgbDevice, b: OpenRgbDevice): Boolean {
        if (a.id != b.id) return false
        if (ProtocolFeatures.hasUniqueIds(protocolVersion)) return true
        // Ids are only list indices here, so compare what identifies the hardware as well.
        return a.rawType == b.rawType && a.name == b.name && a.vendor == b.vendor &&
            a.serial == b.serial && a.location == b.location
    }

    private fun applyMode(target: OpenRgbDevice, modeIndex: Int, mode: DeviceMode) {
        val replaced = target.modes[modeIndex]
        applyToDevice(target) { current ->
            val existing = current.modes.getOrNull(modeIndex)
            if (existing == null || existing.name != replaced.name || existing.value != replaced.value) {
                current
            } else {
                current.copy(activeModeIndex = modeIndex, modes = current.modes.replaceAt(modeIndex, mode))
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // Commands
    // ------------------------------------------------------------------------------------

    /**
     * Sets all LEDs of a device (`UpdateLEDs`). [colors] (`0xRRGGBB`) is fitted to the device's
     * LED count: surplus entries are dropped, missing ones keep their current color. Old servers
     * (< 1.0) do not validate the count, so sending more colors than LEDs must be avoided.
     *
     * @return false if the device is unknown or ids are currently invalid (list reload pending).
     */
    public suspend fun updateLeds(deviceId: Int, colors: IntArray): Boolean {
        val device = usableDevice(deviceId) ?: return false
        val fitted = fitToSize(colors, device.colors)
        trackAck(deviceId)
        send(Requests.updateLeds(deviceId, fitted))
        if (!ProtocolFeatures.hasSignalUpdate(protocolVersion)) {
            // Protocol 6+ servers echo the new colors via SIGNALUPDATE; older ones do not.
            val sent = ColorArray.of(fitted)
            applyToDevice(device) { if (it.colors.size == sent.size) it.copy(colors = sent) else it }
        }
        return true
    }

    /** Sets every LED of one zone (`UpdateZoneLEDs`). */
    public suspend fun updateZoneLeds(deviceId: Int, zoneIndex: Int, colors: IntArray): Boolean {
        val device = usableDevice(deviceId) ?: return false
        val zone = device.zones.getOrNull(zoneIndex) ?: return false
        val current = IntArray(zone.ledsCount) { i -> device.colors.rgbAtOrBlack(zone.startIndex + i) }
        val fitted = fitToSize(colors, ColorArray.of(current))
        send(Requests.updateZoneLeds(deviceId, zoneIndex, fitted))
        if (!ProtocolFeatures.hasSignalUpdate(protocolVersion)) {
            applyToDevice(device) { current ->
                val currentZone = current.zones.getOrNull(zoneIndex)
                if (currentZone == null || currentZone.ledsCount != fitted.size || currentZone.startIndex > current.colors.size) {
                    current
                } else {
                    val all = current.colors.toIntArray()
                    fitted.copyInto(all, currentZone.startIndex, 0, minOf(fitted.size, all.size - currentZone.startIndex))
                    current.copy(colors = ColorArray.of(all))
                }
            }
        }
        return true
    }

    /** Sets a single LED (`UpdateSingleLED`). */
    public suspend fun updateSingleLed(deviceId: Int, ledIndex: Int, color: Int): Boolean {
        val device = usableDevice(deviceId) ?: return false
        if (ledIndex !in 0 until device.ledCount) return false
        send(Requests.updateSingleLed(deviceId, ledIndex, color))
        if (!ProtocolFeatures.hasSignalUpdate(protocolVersion)) {
            applyToDevice(device) { current ->
                if (ledIndex !in 0 until current.ledCount) {
                    current
                } else {
                    current.copy(colors = ColorArray.of(current.colors.toIntArray().also { it[ledIndex] = color }))
                }
            }
        }
        return true
    }

    /**
     * Switches the device into its software-controlled mode (`SetCustomMode`) and reloads its
     * description so [devices] reflects the newly active mode, like the reference client does.
     */
    public suspend fun setCustomMode(deviceId: Int): Boolean {
        usableDevice(deviceId) ?: return false
        send(Requests.setCustomMode(deviceId))
        refreshDevice(deviceId)
        return true
    }

    /**
     * Activates [modeIndex] with the given parameters (`UpdateMode`). For protocol < 6 the mode's
     * internal `value` must be the one received from the server, which is the case for modes
     * taken from [devices] and modified with `copy()`.
     */
    public suspend fun updateMode(deviceId: Int, modeIndex: Int, mode: DeviceMode): Boolean {
        val device = usableDevice(deviceId) ?: return false
        if (modeIndex !in device.modes.indices) return false
        send(Requests.updateMode(deviceId, modeIndex, mode, protocolVersion))
        applyMode(device, modeIndex, mode)
        return true
    }

    /** Persists a mode in the device's flash (`SaveMode`, protocol 3+). */
    public suspend fun saveMode(deviceId: Int, modeIndex: Int, mode: DeviceMode): Boolean {
        if (!ProtocolFeatures.hasSaveMode(protocolVersion)) return false
        val device = usableDevice(deviceId) ?: return false
        if (modeIndex !in device.modes.indices) return false
        send(Requests.saveMode(deviceId, modeIndex, mode, protocolVersion))
        applyMode(device, modeIndex, mode)
        return true
    }

    /** Per-zone mode (`UpdateZoneMode`, protocol 6+). [modeIndex] -1 returns to the device mode. */
    public suspend fun updateZoneMode(deviceId: Int, zoneIndex: Int, modeIndex: Int, mode: DeviceMode?): Boolean {
        if (!ProtocolFeatures.hasZoneModes(protocolVersion)) return false
        val device = usableDevice(deviceId) ?: return false
        val zone = device.zones.getOrNull(zoneIndex) ?: return false
        if (modeIndex >= 0 && modeIndex !in zone.modes.indices) return false
        send(Requests.updateZoneMode(deviceId, zoneIndex, modeIndex, mode, protocolVersion))
        return true
    }

    /** Resizes a resizable zone (`ResizeZone`), e.g. an ARGB header, then reloads the device. */
    public suspend fun resizeZone(deviceId: Int, zoneIndex: Int, newSize: Int): Boolean {
        val device = usableDevice(deviceId) ?: return false
        val zone = device.zones.getOrNull(zoneIndex) ?: return false
        if (newSize < zone.ledsMin || newSize > zone.ledsMax) return false
        send(Requests.resizeZone(deviceId, zoneIndex, newSize))
        refreshDevice(deviceId)
        return true
    }

    /** Asks the server to rescan its hardware (protocol 5+); DEVICE_LIST_UPDATED follows. */
    public suspend fun rescanDevices(): Boolean {
        ensureConnected()
        if (!ProtocolFeatures.hasRescan(protocolVersion)) return false
        send(Requests.requestRescanDevices())
        return true
    }

    // ------------------------------------------------------------------------------------
    // Profiles (protocol 2+)
    // ------------------------------------------------------------------------------------

    /**
     * Names of the profiles saved on the server (`PROFILEMANAGER_GET_PROFILE_LIST`).
     *
     * @return null if the server does not support profiles: protocol < 2, or a protocol 6 server
     *   without `SUPPORTS_PROFILEMANAGER`.
     */
    public suspend fun listProfiles(): List<String>? {
        ensureConnected()
        if (!supportsProfiles()) return null
        val reply = requestMutex.withLock {
            exchange(Requests.requestProfileList(), PacketId.PROFILEMANAGER_GET_PROFILE_LIST, null, config.requestTimeoutMillis)
        }
        return Responses.profileList(reply)
    }

    /**
     * Loads a profile saved on the server (`PROFILEMANAGER_LOAD_PROFILE`). As required by
     * `Documentation/OpenRGBSDK.md` (section "NET_PACKET_ID_PROFILEMANAGER_LOAD_PROFILE"), all
     * device states are then re-requested and `UpdateMode` is sent for every device to apply them.
     *
     * A protocol 6 server is waited for until it acknowledged the load. Older servers do not
     * answer, so an unknown [name] goes unnoticed there.
     *
     * @return false if the server does not support profiles (see [listProfiles]) or rejected the
     *   load; a rejection is also reported as [ClientEvent.CommandRejected].
     */
    public suspend fun loadProfile(name: String): Boolean {
        ensureConnected()
        if (!supportsProfiles()) return false
        val request = Requests.loadProfile(name)
        return requestMutex.withLock {
            if (supportsAcks) {
                // Protocol 6 servers load on a separate thread, so re-reading right away could
                // return the old state. Other commands are acknowledged with device id 0 too.
                val reply = exchange(request, PacketId.ACK, 0, config.requestTimeoutMillis) {
                    Responses.ack(it).ackedPacketId == request.packetId
                }
                val ack = Responses.ack(reply)
                if (ack.status != AckStatus.OK) {
                    _events.tryEmit(ClientEvent.CommandRejected(ack))
                    return@withLock false
                }
            } else {
                send(request)
            }
            reloadDeviceList(refetchKnown = true).forEach { device ->
                // A device that could not be re-read still has its old mode, which must not be sent back.
                val mode = device.modes.getOrNull(device.activeModeIndex)
                if (mode != null && device.id !in staleDevices) updateMode(device.id, device.activeModeIndex, mode)
            }
            true
        }
    }

    private fun supportsProfiles(): Boolean =
        ProtocolFeatures.hasProfiles(protocolVersion) &&
            // Sent right after our SET_CLIENT_FLAGS, so it has arrived before connect() returns.
            (protocolVersion < 6 || (serverExtras.get().flags ?: 0) and ServerFlags.SUPPORTS_PROFILEMANAGER != 0)

    // ------------------------------------------------------------------------------------
    // Backpressure support (protocol 6+ ACKs)
    // ------------------------------------------------------------------------------------

    /** True if the server acknowledges LED updates, enabling ACK-based flow control. */
    public val supportsAcks: Boolean get() = ProtocolFeatures.hasAcks(protocolVersion)

    /**
     * Suspends until fewer than [maxInFlight] `UpdateLEDs` packets for [deviceId] are
     * unacknowledged. Returns false on timeout (the window is then reset, so a lost ACK can never
     * stall a stream forever). Without ACK support this returns true immediately.
     */
    public suspend fun awaitLedWindow(deviceId: Int, maxInFlight: Int, timeoutMillis: Long): Boolean {
        if (!supportsAcks) return true
        val window = ackWindows.getOrPut(deviceId) { MutableStateFlow(0) }
        val ok = withTimeoutOrNull(timeoutMillis) { window.first { it < maxInFlight } } != null
        if (!ok) window.value = 0
        return ok
    }

    private fun trackAck(deviceId: Int) {
        if (supportsAcks) ackWindows.getOrPut(deviceId) { MutableStateFlow(0) }.update { it + 1 }
    }

    // ------------------------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------------------------

    private suspend fun negotiateProtocolVersion(): Int {
        if (config.maxProtocolVersion == 0) return 0
        val reply = exchangeOrNull(
            Requests.requestProtocolVersion(config.maxProtocolVersion),
            PacketId.REQUEST_PROTOCOL_VERSION,
            null,
            config.protocolVersionTimeoutMillis,
        )
        // No reply: protocol 0 server (OpenRGB 0.3/0.4), as documented for REQUEST_PROTOCOL_VERSION.
        return reply?.let { Responses.protocolVersion(it) } ?: 0
    }

    private suspend fun readLoop(t: PacketTransport) {
        try {
            while (true) {
                dispatch(t.receive())
            }
        } catch (e: CancellationException) {
            shutdown(null)
        } catch (e: Throwable) {
            val error = ConnectionError.from(e).let {
                if (it.reason == ConnectionErrorReason.UNKNOWN || it.reason == ConnectionErrorReason.TIMEOUT) {
                    it.copy(reason = ConnectionErrorReason.CONNECTION_LOST)
                } else {
                    it
                }
            }
            shutdown(error)
        }
    }

    private fun dispatch(packet: Packet) {
        val waiting = pending.get()
        if (waiting != null && waiting.packetId == packet.packetId &&
            (waiting.deviceId == null || waiting.deviceId == packet.deviceId) &&
            waiting.accepts(packet)
        ) {
            if (pending.compareAndSet(waiting, null)) waiting.deferred.complete(packet)
            return
        }
        when (packet.packetId) {
            PacketId.DEVICE_LIST_UPDATED -> {
                if (!ProtocolFeatures.hasUniqueIds(protocolVersion)) indicesValid = false
                _events.tryEmit(ClientEvent.DeviceListChanged)
                refreshRequests.trySend(Unit)
            }
            PacketId.RGBCONTROLLER_SIGNALUPDATE -> handleSignalUpdate(packet)
            PacketId.ACK -> {
                val ack = Responses.ack(packet)
                if (ack.ackedPacketId == PacketId.RGBCONTROLLER_UPDATELEDS) {
                    ackWindows[ack.deviceId]?.update { (it - 1).coerceAtLeast(0) }
                }
                if (ack.status != AckStatus.OK) _events.tryEmit(ClientEvent.CommandRejected(ack))
            }
            PacketId.SET_SERVER_NAME -> updateServerExtras { it.copy(name = Responses.string(packet)) }
            PacketId.SET_SERVER_HOSTNAME -> updateServerExtras { it.copy(hostname = Responses.string(packet)) }
            PacketId.SET_SERVER_FLAGS -> updateServerExtras { it.copy(flags = Responses.serverFlags(packet)) }
            PacketId.REQUEST_PROTOCOL_VERSION -> {
                // A version reply after we already fell back to protocol 0 means the network was
                // slower than the timeout. The server now expects a newer protocol than we speak
                // (e.g. unique ids instead of indices), so restart the connection instead of guessing.
                if (protocolVersion == 0 && config.maxProtocolVersion > 0) {
                    shutdown(ConnectionError(ConnectionErrorReason.PROTOCOL_ERROR, "Protocol version reply arrived too late"))
                }
            }
            PacketId.DETECTION_STARTED -> _events.tryEmit(ClientEvent.DetectionStarted)
            PacketId.DETECTION_COMPLETE -> _events.tryEmit(ClientEvent.DetectionCompleted)
            else -> Unit // late replies after a timeout and packets for APIs we do not use
        }
    }

    private fun updateServerExtras(transform: (ServerExtras) -> ServerExtras) {
        serverExtras.updateAndGet(transform)
        applyServerExtras()
    }

    /** Copies [serverExtras] into [serverInfo]; called by both sides, so whichever runs last wins with complete data. */
    private fun applyServerExtras() {
        val extras = serverExtras.get()
        _serverInfo.update { it?.copy(serverName = extras.name, serverHostname = extras.hostname, serverFlags = extras.flags) }
    }

    private fun handleSignalUpdate(packet: Packet) {
        val index = _devices.value.indexOfFirst { it.id == packet.deviceId }
        if (index < 0) return // unknown device: a DEVICE_LIST_UPDATED will follow
        val update = try {
            Responses.signalUpdate(packet, protocolVersion, index)
        } catch (e: ProtocolException) {
            // Do not kill the connection for one bad notification; re-fetch the device instead.
            staleDevices.add(packet.deviceId)
            refreshRequests.trySend(Unit)
            return
        }
        _devices.update { list ->
            list.map { device ->
                if (device.id != update.deviceId) {
                    device
                } else {
                    when (update) {
                        is SignalUpdate.Colors -> device.copy(colors = update.colors)
                        is SignalUpdate.Description -> update.device.copy(index = device.index)
                    }
                }
            }
        }
    }

    private suspend fun refreshLoop() {
        for (signal in refreshRequests) {
            delay(config.deviceListDebounceMillis)
            refreshRequests.tryReceive() // coalesce bursts that arrived during the debounce
            try {
                requestMutex.withLock { reloadDeviceList() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                shutdown(ConnectionError.from(e))
                return
            }
        }
    }

    private suspend fun heartbeatLoop() {
        while (true) {
            delay(config.heartbeatIntervalMillis)
            try {
                requestMutex.withLock {
                    val reply = exchange(Requests.requestControllerCount(), PacketId.REQUEST_CONTROLLER_COUNT, null, config.requestTimeoutMillis)
                    val ids = Responses.controllerIds(reply, protocolVersion)
                    // A missed DEVICE_LIST_UPDATED (or a server without that packet) still converges.
                    if (ids != syncedIds) refreshRequests.trySend(Unit)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                shutdown(ConnectionError(ConnectionErrorReason.CONNECTION_LOST, "Server stopped responding", e))
                return
            }
        }
    }

    /** Sends [request] and waits for the reply; caller must hold [requestMutex] (except during connect). */
    private suspend fun exchange(
        request: Packet,
        replyId: Int,
        replyDeviceId: Int?,
        timeoutMillis: Long,
        accepts: (Packet) -> Boolean = { true },
    ): Packet =
        exchangeOrNull(request, replyId, replyDeviceId, timeoutMillis, accepts)
            ?: throw OpenRgbException(ConnectionErrorReason.TIMEOUT, "No reply to ${PacketId.nameOf(request.packetId)} within $timeoutMillis ms")

    private suspend fun exchangeOrNull(
        request: Packet,
        replyId: Int,
        replyDeviceId: Int?,
        timeoutMillis: Long,
        accepts: (Packet) -> Boolean = { true },
    ): Packet? {
        val entry = PendingReply(replyId, replyDeviceId, accepts, CompletableDeferred())
        check(pending.compareAndSet(null, entry)) { "Concurrent request/reply exchange" }
        try {
            send(request)
            return withTimeoutOrNull(timeoutMillis) { entry.deferred.await() }
        } finally {
            pending.compareAndSet(entry, null)
        }
    }

    private suspend fun send(packet: Packet) {
        val t = transport ?: throw OpenRgbException(ConnectionErrorReason.CONNECTION_LOST, "Not connected")
        try {
            // A peer that stops reading would block the write forever; the transport closes on cancel.
            // Shielded from caller cancellation: only the timeout may abort a write (and drop the connection).
            withContext(NonCancellable) { withTimeout(config.requestTimeoutMillis) { t.send(packet) } }
        } catch (e: TimeoutCancellationException) {
            val error = ConnectionError(ConnectionErrorReason.CONNECTION_LOST, "Send timed out after ${config.requestTimeoutMillis} ms", e)
            shutdown(error)
            throw OpenRgbException(firstError() ?: error)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val error = ConnectionError(ConnectionErrorReason.CONNECTION_LOST, e.message ?: "Send failed", e)
            shutdown(error)
            // If the reader already closed the connection for a more specific reason (e.g. "not an
            // OpenRGB server"), this write failure is only a consequence: report the original cause.
            throw OpenRgbException(firstError() ?: error)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun firstError(): ConnectionError? = if (closedSignal.isCompleted) closedSignal.getCompleted() else null

    private fun ensureConnected() {
        if (lifecycle.get() != Lifecycle.CONNECTED) {
            throw OpenRgbException(ConnectionErrorReason.CONNECTION_LOST, "Not connected")
        }
    }

    private fun usableDevice(deviceId: Int): OpenRgbDevice? {
        ensureConnected()
        if (!ProtocolFeatures.hasUniqueIds(protocolVersion) && !indicesValid) return null
        return device(deviceId)
    }

    private fun shutdown(error: ConnectionError?) {
        val previous = lifecycle.getAndSet(Lifecycle.CLOSED)
        if (previous == Lifecycle.CLOSED) return
        transport?.close()
        pending.getAndSet(null)?.deferred?.completeExceptionally(
            OpenRgbException(error ?: ConnectionError(ConnectionErrorReason.CONNECTION_LOST, "Client closed")),
        )
        refreshRequests.close()
        indicesValid = false
        closedSignal.complete(error)
        scope.cancel()
    }

    private companion object {
        fun fitToSize(colors: IntArray, current: ColorArray): IntArray =
            when {
                colors.size == current.size -> colors
                colors.size > current.size -> colors.copyOf(current.size)
                else -> current.toIntArray().also { colors.copyInto(it) }
            }

        fun ColorArray.rgbAtOrBlack(index: Int): Int = if (index in 0 until size) rgbAt(index) else 0

        fun <T> List<T>.replaceAt(index: Int, value: T): List<T> = mapIndexed { i, v -> if (i == index) value else v }
    }
}
