package com.vantagecontrol.app

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

enum class Kind { LIGHT, BLIND, SCENE }

data class Device(
    val vid: Int,
    val name: String,
    val area: String,
    val kind: Kind,
    val type: String,
    val isRelay: Boolean = false,
    val level: Float? = null, // 0..100 for loads / blind position
)

sealed interface ConnState {
    data object Idle : ConnState
    data class Connecting(val step: String) : ConnState
    data object Connected : ConnState
    /** [retrying] is false when the app has given up (bad login) until the user acts. */
    data class Error(val message: String, val retrying: Boolean) : ConnState
}

private val LOAD_TYPES = listOf("Load", "LoadGroup")
private val BLIND_TYPES = listOf(
    "QISBlind", "QubeBlind", "RelayBlind", "Somfy.RS-485_Shade_CHILD", "Somfy.URTSI_2_Shade_CHILD",
    "BlindGroup", "Somfy.RS-485_Group_CHILD", "Somfy.URTSI_2_Group_CHILD",
)

/** Accepts "192.168.1.2", " https://host:3010/x " etc. and returns just the host. */
fun normalizeHost(input: String): String {
    var h = input.trim().substringAfter("://")
    h = h.substringBefore('/').substringBefore('?')
    // Strip a port unless this is a bare IPv6 address.
    if (h.count { it == ':' } == 1) h = h.substringBefore(':')
    return h.removePrefix("[").removeSuffix("]")
}

class VantageViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SettingsStore(app)

    private val _settings = MutableStateFlow(store.load())
    val settings: StateFlow<SavedSettings?> = _settings

    private val _state = MutableStateFlow<ConnState>(ConnState.Idle)
    val state: StateFlow<ConnState> = _state

    private val _devices = MutableStateFlow(_settings.value?.let { store.loadDevices(it.host) } ?: emptyMap())
    val devices: StateFlow<Map<Int, Device>> = _devices

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log

    /** One-off messages for a snackbar. */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val messages: SharedFlow<String> = _messages

    @Volatile private var cmd: CommandClient? = null
    private var session: Job? = null
    private var inForeground = false
    /** Wakes the reconnect backoff early (network came back, user tapped retry). */
    private val kick = Channel<Unit>(Channel.CONFLATED)

    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) { inForeground = true; connect() }
        override fun onStop(owner: LifecycleOwner) { inForeground = false; disconnect() }
    }

    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { kick.trySend(Unit) }
        // The LAN is gone; drop the socket now instead of waiting for the read timeout.
        override fun onLost(network: Network) { cmd?.close() }
    }

    init {
        if (!store.persistent) notify("Secure storage unavailable: settings won't be kept after the app closes")
        // Sessions run only while the app is visible: no battery drain or stale sockets in the background.
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        runCatching { connectivity?.registerDefaultNetworkCallback(networkCallback) }
            .onFailure { Log.w(TAG, "No network callback", it) }
    }

    private fun notify(msg: String) { _messages.tryEmit(msg) }

    private fun appendLog(line: String) = _log.update { (it + line).takeLast(500) }

    fun save(s: SavedSettings) {
        val clean = s.copy(host = normalizeHost(s.host), username = s.username.trim())
        if (clean.host.isEmpty()) { notify("Enter the controller's IP address"); return }
        val hostChanged = clean.host != _settings.value?.host
        store.save(clean)
        _settings.value = clean
        if (hostChanged) _devices.value = store.loadDevices(clean.host)
        connect(force = true)
    }

    /** Starts a session if none is running. [force] restarts it (e.g. the user tapped retry). */
    fun connect(force: Boolean = false) {
        val s = _settings.value ?: return
        if (!inForeground) return
        if (!force && session?.isActive == true) { kick.trySend(Unit); return }
        session?.cancel()
        cmd?.close()
        session = viewModelScope.launch { sessionLoop(s) }
    }

    private fun disconnect() {
        session?.cancel()
        session = null
        cmd?.close()
        _state.value = ConnState.Idle
    }

    private suspend fun sessionLoop(s: SavedSettings) {
        var backoff = 1_000L
        while (true) {
            kick.tryReceive() // drop stale wake-ups
            var reachedConnected = false
            try {
                runSession(s) { reachedConnected = true }
            } catch (e: CancellationException) {
                throw e
            } catch (e: LoginException) {
                _state.value = ConnState.Error(e.message ?: "Login failed", retrying = false)
                appendLog("! ${e.message}")
                return
            } catch (e: Throwable) {
                Log.w(TAG, "Session ended", e)
                _state.value = ConnState.Error(e.message ?: e.javaClass.simpleName, retrying = true)
                appendLog("! ${e.message ?: e}")
            }
            if (reachedConnected) backoff = 1_000L
            withTimeoutOrNull(backoff) { kick.receive() }
            backoff = (backoff * 2).coerceAtMost(30_000)
        }
    }

    private suspend fun runSession(saved: SavedSettings, onConnected: () -> Unit) = coroutineScope {
        _state.value = ConnState.Connecting("Finding controller…")
        val useTls = when (saved.tlsMode) {
            TlsMode.ON -> true
            TlsMode.OFF -> false
            TlsMode.AUTO -> withContext(Dispatchers.IO) { detectTls(saved.host) }
        }
        val s = ConnectionSettings(saved.host, saved.username, saved.password, useTls)
        appendLog("Connecting to ${s.host} (${if (useTls) "TLS" else "plain"})")

        val cfg = ConfigClient(s)
        var client: CommandClient? = null
        // Blocking socket reads ignore coroutine cancellation; closing the sockets unblocks them,
        // so a settings change or backgrounding stops the old session immediately.
        val closer = launch { try { awaitCancellation() } finally { cfg.close(); client?.close() } }
        try {
            _state.value = ConnState.Connecting("Reading configuration…")
            val objects = loadConfig(cfg, s.host)
            cfg.close()
            // Keep levels we already know so the UI doesn't flicker back to "—".
            val known = _devices.value
            _devices.value = objects.mapValues { (vid, d) -> d.copy(level = known[vid]?.level) }
            appendLog("Loaded ${objects.size} objects")

            _state.value = ConnState.Connecting("Connecting to host commands…")
            val c = CommandClient(s, this)
            client = c
            launch { c.events.collect { handleEvent(it) } }
            c.connect()
            cmd = c
            for (cat in listOf("LOAD", "BLIND")) {
                val r = c.send("STATUS $cat")
                if (r.startsWith("R:ERROR")) appendLog("! STATUS $cat: ${describeCommandError(r)}")
            }
            _state.value = ConnState.Connected
            onConnected()
            launch { readInitialLevels(c, objects.values) }

            // Keepalive, like aiovantage: ECHO every 60s. The reader's 120s timeout catches dead links.
            while (true) {
                val lost = withTimeoutOrNull(60_000) { c.disconnected.await() }
                if (lost != null) throw VantageException("Connection lost: ${lost.message ?: lost.javaClass.simpleName}")
                runCatching { c.sendNoReply("ECHO") }
            }
        } finally {
            if (cmd === client) cmd = null
            closer.cancel()
            cfg.close()
            client?.close()
        }
    }

    /**
     * Fetches the device list. Each category is fetched on its own so one failure doesn't lose the
     * rest; a failed category falls back to the cached list. Login errors are never swallowed.
     */
    private suspend fun loadConfig(cfg: ConfigClient, host: String): Map<Int, Device> {
        val cached = store.loadDevices(host)
        var failure: Throwable? = null
        suspend fun fetch(types: List<String>): List<VObject>? = try {
            cfg.fetchObjects(types)
        } catch (e: LoginException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "Fetching $types failed", e)
            failure = failure ?: e
            cfg.close() // reconnects on the next fetch
            null
        }

        val areaList = fetch(listOf("Area"))
        val areas = areaList?.associate { it.vid to it.name } ?: emptyMap()
        fun areaOf(o: VObject) = o.areaVid?.let { areas[it] } ?: cached[o.vid]?.area ?: "Other"

        val result = LinkedHashMap<Int, Device>()
        fun addCategory(kind: Kind, objs: List<VObject>?, build: (VObject) -> Device) {
            if (objs == null) cached.values.filter { it.kind == kind }.forEach { result[it.vid] = it }
            else objs.forEach { result[it.vid] = build(it) }
        }
        addCategory(Kind.LIGHT, fetch(LOAD_TYPES)) {
            val lt = it.fields["LoadType"].orEmpty()
            val relay = lt.contains("Relay", true) || lt.contains("Motor", true)
            Device(it.vid, it.name, areaOf(it), Kind.LIGHT, it.type, relay)
        }
        addCategory(Kind.BLIND, fetch(BLIND_TYPES)) { Device(it.vid, it.name, areaOf(it), Kind.BLIND, it.type) }
        addCategory(Kind.SCENE, fetch(listOf("Task"))) { Device(it.vid, it.name, areaOf(it), Kind.SCENE, it.type) }

        val err = failure
        when {
            err == null -> store.saveDevices(host, result.values)
            result.isEmpty() -> throw err
            else -> {
                appendLog("! Config partly unavailable (${err.message}); using saved devices where needed")
                notify("Couldn't read the full configuration; showing saved devices")
            }
        }
        return result
    }

    /** Reads current levels. Short timeouts; gives up on a category after repeated silence. */
    private suspend fun readInitialLevels(c: CommandClient, devices: Collection<Device>) {
        suspend fun readAll(list: List<Device>, verb: String) {
            var misses = 0
            for (d in list) {
                if (misses >= 3 || !c.isOpen) return
                val r = try { c.send("$verb ${d.vid}", timeoutMs = 3_000) } catch (e: VantageException) { null }
                if (r == null) { misses++; continue }
                misses = 0
                val t = r.split(' ')
                if (t.size >= 3 && t[0] == "R:$verb") setLevel(t[1].toIntOrNull(), t[2].toFloatOrNull())
            }
        }
        readAll(devices.filter { it.kind == Kind.LIGHT && it.type == "Load" }, "GETLOAD")
        readAll(devices.filter { it.kind == Kind.BLIND && !it.type.contains("Group") }, "GETBLIND")
    }

    private fun setLevel(vid: Int?, level: Float?) {
        if (vid == null || level == null || level.isNaN()) return
        val v = level.coerceIn(0f, 100f)
        _devices.update { m -> m[vid]?.let { m + (vid to it.copy(level = v)) } ?: m }
    }

    private fun restoreLevel(vid: Int, level: Float?) {
        _devices.update { m -> m[vid]?.let { m + (vid to it.copy(level = level)) } ?: m }
    }

    private fun handleEvent(line: String) {
        if (line.startsWith("R:ECHO")) return // keepalive noise
        appendLog(line)
        val t = line.split(' ')
        when (t.getOrNull(0)) {
            "S:LOAD", "S:BLIND" -> setLevel(t.getOrNull(1)?.toIntOrNull(), t.getOrNull(2)?.toFloatOrNull())
        }
    }

    /** Sends a command; reports failures to the user and runs [onFail] (e.g. to undo an optimistic update). */
    private fun command(c: String, onFail: () -> Unit = {}) {
        val client = cmd
        if (client == null || !client.isOpen || _state.value != ConnState.Connected) {
            notify("Not connected to the controller")
            onFail()
            connect()
            return
        }
        viewModelScope.launch {
            appendLog("> $c")
            try {
                val r = client.send(c)
                appendLog(r)
                if (r.startsWith("R:ERROR")) {
                    notify(describeCommandError(r))
                    onFail()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                appendLog("! ${e.message}")
                notify("Command failed: ${e.message ?: e.javaClass.simpleName}")
                onFail()
            }
        }
    }

    fun setLoad(vid: Int, level: Float) {
        val d = _devices.value[vid] ?: return
        val lvl = String.format(Locale.US, "%.1f", level.coerceIn(0f, 100f))
        if (d.type == "Load") {
            val before = d.level
            setLevel(vid, level) // optimistic; S:LOAD confirms
            command("LOAD $vid $lvl") { restoreLevel(vid, before) }
        } else {
            command("INVOKE $vid Load.SetLevel $lvl")
        }
    }

    fun blind(vid: Int, action: String) = command("BLIND $vid $action")
    fun runScene(vid: Int) = command("INVOKE $vid Task.Start")

    fun raw(line: String) {
        val l = line.trim()
        if (l.isEmpty()) return
        if (l.startsWith("LOGIN", ignoreCase = true)) { notify("Set credentials in Settings instead"); return }
        command(l)
    }

    override fun onCleared() {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        runCatching { connectivity?.unregisterNetworkCallback(networkCallback) }
        session?.cancel()
        cmd?.close()
    }

    private companion object { const val TAG = "VantageVM" }
}
