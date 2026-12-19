package com.vantagecontrol.app

import android.app.Application
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

enum class Kind { LIGHT, BLIND, SCENE, CLIMATE }

/**
 * Thermostat state, in °C (Vantage works in Celsius). Enum values follow aiovantage:
 * mode 0 Off, 1 Cool, 2 Heat, 3 Auto; fan 0 Auto, 1 On; status 0 Idle, 1 Cooling, 2 Heating, 3 Offline.
 */
data class Climate(
    val indoor: Float? = null,
    val heat: Float? = null,
    val cool: Float? = null,
    val mode: Int? = null,
    val fan: Int? = null,
    val status: Int? = null,
)

data class Device(
    val vid: Int,
    val name: String,
    val area: String,
    val kind: Kind,
    val type: String,
    val isRelay: Boolean = false,
    val level: Float? = null, // 0..100 for loads / blind position
    val climate: Climate? = null,
)

sealed interface ConnState {
    data object Idle : ConnState
    /** [lastError]: why the previous attempt failed, kept on screen while this one runs. */
    data class Connecting(val step: String, val lastError: String? = null) : ConnState
    data object Connected : ConnState
    /** [retrying] is false when the app has given up (bad login) until the user acts. */
    data class Error(val message: String, val retrying: Boolean) : ConnState
}

private val LOAD_TYPES = listOf("Load", "LoadGroup")
/** Same set as aiovantage's thermostats controller: wall thermostats and HVAC gateway zones. */
private val CLIMATE_TYPES = listOf(
    "Thermostat", "Vantage.Generic_HVAC_RS485_Zone_CHILD", "Vantage.Generic_HVAC_RS485_Zone_without_FanSpeed_CHILD",
    "Vantage.HVAC-IU-Zone_CHILD", "Vantage.VirtualThermostat_PORT",
)

/** Parses a reply value that may be a number ("2") or a name ("Heat"), as aiovantage accepts both. */
internal fun parseEnum(v: String?, names: List<String>): Int? {
    val s = v?.trim() ?: return null
    s.toIntOrNull()?.let { return it.takeIf { it in names.indices } }
    return names.indexOfFirst { it.equals(s, ignoreCase = true) }.takeIf { it >= 0 }
}

internal val MODE_NAMES = listOf("Off", "Cool", "Heat", "Auto")
internal val FAN_NAMES = listOf("Off", "On") // Off means "Auto": the fan runs only with heating/cooling
internal val STATUS_NAMES = listOf("Off", "Cooling", "Heating", "Offline")

/** "R:INVOKE <vid> <value> <method>" -> value, or null if the reply isn't that (for this object and method). */
internal fun invokeResult(reply: String, vid: Int, method: String): String? {
    val t = reply.trim().split(Regex("\\s+"))
    return if (t.size >= 4 && t[0] == "R:INVOKE" && t[1] == vid.toString() && t[3].equals(method, true)) t[2] else null
}

/** Classic "R:GETTHERMxx <vid> [type] <value>" -> value (the last field). */
internal fun classicResult(reply: String, vid: Int): String? {
    val t = reply.trim().split(Regex("\\s+"))
    return if (t.size >= 3 && t[0].startsWith("R:GET") && t[1] == vid.toString()) t.last() else null
}

/**
 * A temperature in °C. Accepts "23.000" and the fixed-point form "23000" some status messages use
 * (aiovantage's DecimalConverter); rejects values no room or set point can have.
 */
internal fun parseTemp(v: String?): Float? {
    val s = v?.trim() ?: return null
    var f = s.toFloatOrNull() ?: return null
    if ('.' !in s && kotlin.math.abs(f) >= 1000f) f /= 1000f
    return f.takeIf { it in -50f..100f }
}

/** Fan mode: aiovantage's 0 Off (auto) / 1 On, or the classic AUTO / ON. */
internal fun parseFan(v: String?): Int? = when (v?.trim()?.uppercase()) {
    "ON", "1" -> 1
    "AUTO", "OFF", "0" -> 0
    else -> null
}
private val BLIND_TYPES = listOf(
    "QISBlind", "QubeBlind", "RelayBlind", "Somfy.RS-485_Shade_CHILD", "Somfy.URTSI_2_Shade_CHILD",
    "BlindGroup", "Somfy.RS-485_Group_CHILD", "Somfy.URTSI_2_Group_CHILD",
)

/** Accepts "192.168.1.2", " https://host:3010/x " etc. and returns just the host. */
fun normalizeHost(input: String): String {
    var h = input.trim().substringAfter("://")
    h = h.substringBefore('/').substringBefore('?')
    if (h.startsWith("[")) return h.substringAfter('[').substringBefore(']') // [v6]:port
    // Strip a port unless this is a bare IPv6 address.
    if (h.count { it == ':' } == 1) h = h.substringBefore(':')
    return h.removePrefix("[").removeSuffix("]")
}

/** Undoes [after]'s changes to [cur] field by field, where [cur] still shows the value from [after]. */
internal fun revertChange(cur: Climate, before: Climate, after: Climate): Climate {
    fun <T> pick(c: T, b: T, a: T) = if (a != b && c == a) b else c
    return cur.copy(
        indoor = pick(cur.indoor, before.indoor, after.indoor),
        heat = pick(cur.heat, before.heat, after.heat),
        cool = pick(cur.cool, before.cool, after.cool),
        mode = pick(cur.mode, before.mode, after.mode),
        fan = pick(cur.fan, before.fan, after.fan),
        status = pick(cur.status, before.status, after.status),
    )
}

/** Where the current session is connected: [away] means over the internet (the remote address). */
/** [equinox]: control goes through the Equinox port (41101) because the command ports don't answer. */
data class Route(val host: String, val tls: Boolean, val away: Boolean, val equinox: Boolean = false)

class VantageViewModel(app: Application) : AndroidViewModel(app) {
    /** Opened off the main thread (Keystore and decryption can be slow on some phones); see init. */
    @Volatile private var storeOrNull: SettingsStore? = null
    private val store: SettingsStore get() = checkNotNull(storeOrNull) { "Settings not loaded yet" }

    /** False until saved settings and the device cache are loaded. */
    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready

    private val _settings = MutableStateFlow<SavedSettings?>(null)
    val settings: StateFlow<SavedSettings?> = _settings

    private val _state = MutableStateFlow<ConnState>(ConnState.Idle)
    val state: StateFlow<ConnState> = _state

    private val _devices = MutableStateFlow<Map<Int, Device>>(emptyMap())
    val devices: StateFlow<Map<Int, Device>> = _devices

    private val _route = MutableStateFlow<Route?>(null)
    val route: StateFlow<Route?> = _route

    /** Settings has a "Forget certificates" button while any are remembered. */
    private val _hasPins = MutableStateFlow(false)
    val hasPins: StateFlow<Boolean> = _hasPins

    /** Over mobile data replies are slower: reads wait longer. */
    @Volatile private var slowLink = false
    private val readTimeoutMs: Long get() = if (slowLink) 6_000 else 3_000

    /** Password typed in Settings but not saved yet. Kept here, not in a Bundle, so it survives rotation without being written anywhere. */
    var draftPassword: String? = null

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log

    /** One-off messages for a snackbar. */
    private val _messages = Channel<String>(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val messages: Flow<String> = _messages.receiveAsFlow()

    @Volatile private var cmd: HostLink? = null
    /** Child Temperature objects of thermostats: temperature vid -> (thermostat vid, Parent position). */
    @Volatile private var tempChildren: Map<Int, Pair<Int, Int>> = emptyMap()
    /**
     * "vid:Method" for thermostat INVOKE methods this controller refused but whose classic command
     * (GETTHERMTEMP, THERMOP, ...) worked; those go straight to the classic command next time.
     */
    private val useClassic: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Bumped on each local thermostat change, so a read that started before it doesn't overwrite it. */
    private val climateEpoch = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    private var session: Job? = null
    /** Set by a login or certificate error; only the user (Retry, Save, Forget) clears it. */
    @Volatile private var blocked = false
    private var inForeground = false
    /** Wakes the reconnect backoff early (network came back, user tapped retry). */
    private val kick = Channel<Unit>(Channel.CONFLATED)

    private val lifecycleObserver = object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) { inForeground = true; connect() }
        override fun onStop(owner: LifecycleOwner) { inForeground = false; disconnect() }
    }

    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    /** The default network the phone is on, as last reported. */
    @Volatile private var network: Network? = null
    /** Bumped on every default-network change, so a session that was still choosing its route notices. */
    @Volatile private var networkGen = 0
    /**
     * No connection attempt before this time (monotonic ms): set on each network change, so a flapping
     * network has settled before the app connects. Every connection opened on a network that then
     * vanishes stays open on the controller's side (it never hears it was closed) and uses up a slot.
     */
    @Volatile private var holdUntil = 0L
    /** True once the network has been lost, so the next onAvailable counts as a change. */
    @Volatile private var lostNetwork = false
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(n: Network) {
            val previous = network
            network = n
            // The default network changed (e.g. Wi-Fi to mobile data, often without an onLost first):
            // the socket is on the old network, so reconnect now rather than at the read timeout.
            if (previous != n && (previous != null || lostNetwork)) {
                lostNetwork = false
                networkGen++
                holdUntil = nowMs() + 2_000
                cmd?.close()
                // Start over on the new network: the session may be mid-login or reading the configuration
                // on the old one, and a fresh session also resets the backoff. It waits for holdUntil first.
                viewModelScope.launch(Dispatchers.Main) { if (session?.isActive == true) connect(force = true, user = false) }
                return
            }
            kick.trySend(Unit)
        }
        override fun onLost(n: Network) {
            // Only the network we're on matters; drop the socket now instead of waiting for the read timeout.
            if (n == network) { network = null; lostNetwork = true; networkGen++; cmd?.close() }
        }
    }

    init {
        viewModelScope.launch {
            val (st, saved, cached) = withContext(Dispatchers.IO) {
                val st = SettingsStore(app)
                val saved = st.load()
                Triple(st, saved, saved?.let { st.loadDevices(it.cacheKey) } ?: emptyMap())
            }
            storeOrNull = st
            _hasPins.value = st.hasPins()
            _settings.value = saved
            _devices.value = cached
            _ready.value = true
            if (!st.persistent) notify("Secure storage unavailable: settings won't be kept after the app closes")
            else if (st.wasReset) notify("Saved settings couldn't be read and were reset; please enter them again")
            connect()
        }
        // Sessions run only while the app is visible: no battery drain or stale sockets in the background.
        ProcessLifecycleOwner.get().lifecycle.addObserver(lifecycleObserver)
        runCatching { connectivity?.registerDefaultNetworkCallback(networkCallback) }
            .onFailure { Log.w(TAG, "No network callback", it) }
    }

    private fun notify(msg: String) { _messages.trySend(msg) }

    private fun appendLog(line: String) = _log.update { (it + line).takeLast(500) }

    fun save(s: SavedSettings) {
        if (storeOrNull == null) return
        val clean = s.copy(host = normalizeHost(s.host), username = s.username.trim(), remoteHost = normalizeHost(s.remoteHost))
        if (clean.host.isEmpty() && clean.remoteHost.isEmpty()) { notify("Enter the controller's IP address"); return }
        if (BuildConfig.REMOTE && clean.remoteHost.isEmpty()) { notify("Enter the remote address"); return }
        val old = _settings.value
        // A different controller has a different certificate: start trust on first use again.
        if (old != null && clean.cacheKey != old.cacheKey) { store.forgetCertificates(); _hasPins.value = false }
        store.save(clean)
        _settings.value = clean
        if (clean.cacheKey != old?.cacheKey) _devices.value = store.loadDevices(clean.cacheKey)
        connect(force = true)
    }

    /** The controller was replaced or reset: accept its new certificate on the next connection. */
    fun forgetCertificates() {
        if (storeOrNull == null) return
        store.forgetCertificates()
        _hasPins.value = false
        notify("Certificates forgotten; the next connection's certificate will be remembered")
        connect(force = true)
    }

    /** True on Wi-Fi or Ethernet, where the controller's home address may be reachable directly. */
    private fun onLocalNetwork(): Boolean = runCatching {
        val cm = connectivity ?: return false
        val caps = cm.getNetworkCapabilities(network ?: cm.activeNetwork) ?: return false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }.getOrDefault(false)

    /** TLS or plain for [host]. [probe] also checks the host answers, which detection does anyway. */
    private suspend fun pickTls(saved: SavedSettings, host: String, timeoutMs: Int, probe: Boolean, pins: CertPins): Boolean =
        withContext(Dispatchers.IO) {
            when (saved.tlsMode) {
                TlsMode.ON -> { if (probe) openSocket(host, 3010, true, timeoutMs, pins).close(); true }
                TlsMode.OFF -> { if (probe) openSocket(host, 3001, false, timeoutMs).close(); false }
                // TLS worked before: a failure now is an outage, not a reason to send the password in the clear.
                // Also when any certificate is remembered: the controller speaks TLS, so a plain answer at this
                // address (someone else's Wi-Fi, or a blocked TLS port on the way) must not get the password.
                TlsMode.AUTO -> if (store.tlsConfirmed(host) || store.hasPins()) {
                    if (probe) openSocket(host, 3010, true, timeoutMs, pins).close()
                    true
                } else {
                    detectTls(host, timeoutMs, pins).also { if (it) store.setTlsConfirmed(host) }
                }
            }.also { _hasPins.value = store.hasPins() }
        }

    /**
     * Home or away. With a remote address (RemoteVantage): on Wi-Fi the home address is tried first,
     * briefly; if it doesn't answer (or this is someone else's Wi-Fi) the remote address is used.
     */
    private suspend fun pickRoute(saved: SavedSettings, pins: CertPins): Route {
        val home = saved.host
        val remote = saved.remoteHost
        if (remote.isEmpty()) return Route(home, pickTls(saved, home, 5_000, probe = false, pins), away = false)
        if (home.isNotEmpty() && onLocalNetwork()) {
            _state.value = connecting("Looking for the controller at home…")
            try {
                return Route(home, pickTls(saved, home, 3_000, probe = true, pins), away = false)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                appendLog("Not reachable at home (${e.message}); using the remote address")
            }
        }
        _state.value = connecting("Connecting remotely…")
        // The Equinox port worked here before: try it first, so the command ports' timeout isn't paid every time.
        if (saved.equinoxEnabled && store.equinoxHost() == remote && equinoxAnswers(remote)) {
            return Route(remote, tls = equinoxConfigTls(remote), away = true, equinox = true)
        }
        return try {
            // With the Equinox fallback available, check the command port really answers (a remembered
            // certificate would otherwise skip the check and the session would fail later instead).
            Route(remote, pickTls(saved, remote, 15_000, probe = saved.equinoxEnabled, pins), away = true)
        } catch (e: CertificateChangedException) {
            throw e
        } catch (e: VantageException) {
            // The router forwards neither command port. The Equinox app's port may still be open: use it.
            if (saved.equinoxEnabled && equinoxAnswers(remote)) {
                appendLog("Command ports don't answer, but the Equinox port (${EquinoxProtocol.PORT}) does; using it")
                return Route(remote, tls = equinoxConfigTls(remote), away = true, equinox = true)
            }
            // At home, many routers can't reach their own internet address from inside (no "NAT loopback").
            if (home.isEmpty() && onLocalNetwork()) throw VantageException(
                "${e.message} If you're on your home Wi-Fi, also enter the controller's home address in " +
                    "Settings: many routers can't reach their own internet address from inside.", e)
            throw e
        }
    }

    /** The device list still comes from the config port: the encrypted one (2010) if the router forwards it. */
    private suspend fun equinoxConfigTls(host: String): Boolean = withContext(Dispatchers.IO) { portAnswers(host, 2010) }

    /** True if something accepts a connection on the Equinox port within 3 s (no data is sent). */
    private suspend fun equinoxAnswers(host: String): Boolean =
        withContext(Dispatchers.IO) { portAnswers(host, EquinoxProtocol.PORT) }

    /** Starts a session if none is running. [force] restarts it (e.g. the user tapped retry). */
    /** [user]: the user asked (Retry, Save, Forget), which also lifts a login or certificate block. */
    fun connect(force: Boolean = false, user: Boolean = force) {
        if (user) { blocked = false; retryError = null } else if (blocked) return
        val s = _settings.value ?: return
        if (!inForeground || storeOrNull == null) return
        if (!force && session?.isActive == true) { kick.trySend(Unit); return }
        session?.cancel()
        cmd?.close()
        session = viewModelScope.launch { sessionLoop(s) }
    }

    /**
     * Why the last attempt failed, while retrying. Each attempt can take 20 s or more over the internet,
     * and the error state itself only lasts for the short backoff pause, so without this the reason
     * would flash by and the screen would mostly say "Connecting…".
     */
    @Volatile private var retryError: String? = null
    private fun connecting(step: String) = ConnState.Connecting(step, retryError)

    private fun disconnect() {
        session?.cancel()
        session = null
        cmd?.close()
        // Keep a login or certificate error on screen: nothing retries it, so the user needs its Retry button.
        if (!blocked) _state.value = ConnState.Idle
    }

    /** True when the phone has no network at all, so an attempt can only fail. */
    private fun offline(): Boolean = runCatching {
        val cm = connectivity ?: return false
        cm.activeNetwork == null
    }.getOrDefault(false)

    private suspend fun sessionLoop(s: SavedSettings) {
        var backoff = 1_000L
        while (true) {
            // Let a network that just changed settle (see holdUntil); later changes extend the wait.
            while (true) { val wait = holdUntil - nowMs(); if (wait <= 0) break; delay(wait) }
            if (offline()) {
                // Trying now would only fail; the network callback wakes us as soon as one is back.
                _state.value = ConnState.Error("No network connection. Waiting for Wi-Fi or mobile data…", retrying = true)
                kick.tryReceive()
                withTimeoutOrNull(30_000) { kick.receive() }
                if (offline()) continue
                backoff = 1_000L
            }
            var connectedAt = 0L
            try {
                runSession(s) { connectedAt = System.currentTimeMillis() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: CertificateChangedException) {
                // A cancelled session's socket errors arrive as ordinary exceptions; this session is
                // over, and the one that replaced it owns the screen now.
                currentCoroutineContext().ensureActive()
                _hasPins.value = true
                blocked = true
                _state.value = ConnState.Error(e.message ?: "Certificate changed", retrying = false)
                appendLog("! ${e.message}")
                return
            } catch (e: LoginException) {
                currentCoroutineContext().ensureActive()
                blocked = true
                _state.value = ConnState.Error(e.message ?: "Login failed", retrying = false)
                appendLog("! ${e.message}")
                return
            } catch (e: Throwable) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Session ended", e)
                retryError = e.message ?: e.javaClass.simpleName
                _state.value = ConnState.Error(retryError!!, retrying = true)
                appendLog("! ${e.message ?: e}")
            }
            // A connection that held for a while: the next drop is a fresh problem, retry quickly. One that
            // drops right after connecting keeps backing off, so a flapping link isn't hammered.
            if (connectedAt > 0 && System.currentTimeMillis() - connectedAt >= 30_000) backoff = 1_000L
            kick.tryReceive() // ignore wake-ups sent while the session was running
            withTimeoutOrNull(backoff) { kick.receive() }
            // At most 15 s between attempts: a controller that comes back is found again quickly.
            backoff = (backoff * 2).coerceAtMost(15_000)
        }
    }

    private suspend fun runSession(saved: SavedSettings, onConnected: () -> Unit) = coroutineScope {
        _state.value = connecting("Finding controller…")
        _route.value = null
        val gen = networkGen
        fun checkNetwork() { if (networkGen != gen) throw VantageException("Network changed; reconnecting") }
        // Last line of defence: every step has its own timeout, but if connecting still takes this long
        // something unforeseen is stuck, so the attempt is abandoned and a fresh one starts.
        val watchdog = launch {
            delay(if (_devices.value.isEmpty()) 240_000 else 120_000)
            throw VantageException("Connecting took too long; starting over")
        }
        fun markConnected() { watchdog.cancel(); onConnected() }
        val pins = PendingPins(store.pins)
        val route = pickRoute(saved, pins)
        checkNetwork()
        val useTls = route.tls
        // Over the internet (mobile data): longer connect and reply timeouts, and keepalives often
        // enough that carrier NAT doesn't drop the idle connection.
        slowLink = route.away
        val s = ConnectionSettings(
            route.host, saved.username, saved.password, useTls, pins = pins,
            connectTimeoutMs = if (route.away) 20_000 else 10_000,
        )
        if (route.equinox) appendLog("Control through the Equinox port; device list through port ${s.configPort}")
        useClassic.clear()
        appendLog("Connecting to ${s.host} (${if (useTls) "TLS" else "plain"}${if (route.away) ", remote" else ""})")
        if (route.equinox) appendLog("! The Equinox port is unencrypted (the official Equinox app uses it the same way)")
        else if (route.away && !useTls) appendLog("! Remote connection is unencrypted: forward ports 2010/3010 to use TLS")

        val cfg = ConfigClient(s)
        var client: HostLink? = null
        // Blocking socket reads ignore coroutine cancellation; closing the sockets unblocks them,
        // so a settings change or backgrounding stops the old session immediately.
        val closer = launch { try { awaitCancellation() } finally { cfg.close(); client?.close() } }
        try {
            // Host commands first: with a saved device list the controls work as soon as we're logged
            // in, and the configuration is refreshed in the background. Without one, wait for it.
            _state.value = connecting("Logging in…")
            val c: HostLink = when {
                route.equinox -> EquinoxLink(
                    route.host, saved.equinoxPasscode, store.equinoxSerial(), this, ::appendLog,
                    keepaliveVid = { _devices.value.values.firstOrNull { it.kind == Kind.LIGHT && it.type == "Load" }?.vid },
                )
                route.away -> CommandClient(s, this, readTimeoutMs = 90_000, replyTimeoutMs = 15_000)
                else -> CommandClient(s, this)
            }
            client = c
            launch {
                c.events.collect { line ->
                    // An odd status line must never end the session (that would reconnect in a loop).
                    try { handleEvent(line) } catch (e: Exception) { Log.w(TAG, "Ignored status line: $line", e) }
                }
            }
            c.connect()
            if (route.equinox) store.setEquinoxHost(route.host)
            // Logged in: the certificates seen are the controller's, so remember them now.
            pins.commit()
            // From here every step has its own bound and progress is visible, and a big configuration
            // over mobile data can legitimately take minutes: the watchdog has done its job.
            watchdog.cancel()
            cmd = c
            _hasPins.value = store.hasPins()
            checkNetwork() // the network changed while connecting: start again so the route is chosen anew
            // THERMOP/THERMFAN/TEMP: thermostat mode, fan and temperatures (aiovantage category statuses).
            for (cat in listOf("LOAD", "BLIND", "THERMOP", "THERMFAN", "TEMP")) {
                val r = c.send("STATUS $cat")
                if (r.startsWith("R:ERROR")) appendLog("! STATUS $cat: ${describeCommandError(r)}")
            }

            /** Loads the configuration; returns the devices that weren't in the list before. */
            suspend fun refreshConfig(): List<Device> {
                val objects = loadConfig(cfg, saved.cacheKey)
                currentCoroutineContext().ensureActive() // never put an old session's list over a new one's
                cfg.close()
                // Keep levels we already know so the UI doesn't flicker back to "—".
                val known = _devices.value
                _devices.value = objects.mapValues { (vid, d) -> d.copy(level = known[vid]?.level, climate = known[vid]?.climate) }
                appendLog("Loaded ${objects.size} objects")
                return objects.values.filter { it.vid !in known }
            }

            _route.value = route
            val cached = _devices.value.values.toList()
            if (cached.isEmpty()) {
                _state.value = connecting("Reading configuration…")
                val all = refreshConfig()
                retryError = null
                _state.value = ConnState.Connected
                markConnected()
                launch { readInitialLevels(c, all) }
            } else {
                retryError = null
                _state.value = ConnState.Connected
                markConnected()
                launch {
                    readInitialLevels(c, cached)
                }
                launch {
                    val added = try {
                        refreshConfig()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: CertificateChangedException) {
                        throw e // ends the session: a different certificate is never just a refresh failure
                    } catch (e: Throwable) {
                        currentCoroutineContext().ensureActive()
                        // Controls keep working with the saved list; the next connection tries again.
                        Log.w(TAG, "Configuration refresh failed", e)
                        appendLog("! Couldn't refresh the configuration: ${e.message}")
                        notify("Couldn't refresh the device list; showing saved devices")
                        emptyList()
                    }
                    if (added.isNotEmpty()) readInitialLevels(c, added)
                }
            }
            // The Equinox link has no status events: re-read lights and blinds every so often instead.
            if (route.equinox) launch {
                while (true) {
                    delay(45_000)
                    if (c.isOpen) readInitialLevels(c, _devices.value.values.toList())
                }
            }
            // Heating/cooling status has no status event, so thermostats are also re-read periodically.
            // The list is taken each round, so thermostats found by the background refresh are included.
            launch {
                while (true) {
                    for (t in _devices.value.values.filter { it.kind == Kind.CLIMATE }) if (c.isOpen) readClimate(c, t.vid)
                    delay(30_000)
                }
            }

            // Keepalive, like aiovantage: ECHO every 60s. The reader's 120s timeout catches dead links.
            // If this firmware doesn't answer ECHO, switch to VERSION, which every firmware answers;
            // otherwise a quiet house would hit the read timeout and reconnect every two minutes.
            // Two keepalives in a row without a reply mean the link is dead (typically a mobile network
            // that dropped the connection without telling either side): reconnect now rather than wait
            // for the read timeout. After a miss the next check comes sooner.
            var keepalive = "ECHO"
            var misses = 0
            while (true) {
                val wait = if (misses > 0) 5_000L else if (route.away) 30_000L else 60_000L
                val lost = withTimeoutOrNull(wait) { c.disconnected.await() }
                if (lost != null) throw VantageException("Connection lost: ${lost.message ?: lost.javaClass.simpleName}")
                // Waits for the reply so a late reply can't be taken as another command's answer.
                val sentAt = nowMs()
                val r = try {
                    c.send(keepalive, timeoutMs = if (route.away) 10_000 else 5_000, background = true)
                } catch (e: NoReplyException) {
                    null
                } catch (e: VantageException) {
                    continue // the connection just closed: the check at the top of the loop reports it
                }
                when {
                    // No reply in time, but the controller sent something meanwhile: a slow link, not a dead one.
                    r == null && c.lastReceivedMs >= sentAt -> misses = 0
                    r == null -> {
                        misses++
                        if (misses >= 2) {
                            c.close()
                            throw VantageException("The controller stopped answering; reconnecting")
                        }
                        // Some firmware doesn't answer ECHO at all; VERSION is answered by every one.
                        if (keepalive == "ECHO") { appendLog("Controller didn't answer ECHO; using VERSION as keepalive"); keepalive = "VERSION" }
                    }
                    keepalive == "ECHO" && r.startsWith("R:ERROR") -> {
                        appendLog("Controller refused ECHO; using VERSION as keepalive")
                        keepalive = "VERSION"
                        misses = 0
                    }
                    else -> misses = 0
                }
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
        val cached = withContext(Dispatchers.IO) { store.loadDevices(host) }
        var failure: Throwable? = null
        var failures = 0
        suspend fun fetch(types: List<String>): List<VObject>? = if (failures >= 2) null else try {
            // After two failures the service is clearly not answering properly: use the saved list for
            // the rest instead of waiting a timeout for each remaining category.
            cfg.fetchObjects(types)
        } catch (e: LoginException) {
            throw e
        } catch (e: CertificateChangedException) {
            throw e
        } catch (e: ConfigPortUnreachableException) {
            throw e // the port doesn't answer at all: don't wait a timeout for every object type
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Fetching $types failed", e)
            failure = failure ?: e
            failures++
            cfg.reset() // reconnects on the next fetch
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
            // aiovantage's Load.is_relay list, plus motors: both are on/off only.
            val lt = it.fields["LoadType"].orEmpty().trim()
            val relay = lt in RELAY_LOAD_TYPES || lt == "Motor"
            Device(it.vid, it.name, areaOf(it), Kind.LIGHT, it.type, relay)
        }
        addCategory(Kind.BLIND, fetch(BLIND_TYPES)) { Device(it.vid, it.name, areaOf(it), Kind.BLIND, it.type) }
        addCategory(Kind.SCENE, fetch(listOf("Task"))) { Device(it.vid, it.name, areaOf(it), Kind.SCENE, it.type) }
        addCategory(Kind.CLIMATE, fetch(CLIMATE_TYPES)) { Device(it.vid, it.name, areaOf(it), Kind.CLIMATE, it.type) }
        // A thermostat's temperatures are also separate child objects; their S:TEMP updates are matched
        // through the parent (positions as in the Home Assistant integration: 1 indoor, 3 cool, 4 heat).
        // Optional: without it the thermostat is still read by polling, so a failure here doesn't
        // count as a partial configuration.
        val thermostatVids = result.values.filter { it.kind == Kind.CLIMATE }.map { it.vid }.toSet()
        tempChildren = if (thermostatVids.isEmpty() || failures >= 2) emptyMap() else try {
            cfg.fetchObjects(listOf("Temperature")).mapNotNull { o ->
                val parent = o.fields["Parent"]?.toIntOrNull() ?: return@mapNotNull null
                val pos = o.fields["Parent.Position"]?.toIntOrNull() ?: return@mapNotNull null
                if (parent in thermostatVids && pos in setOf(1, 3, 4)) o.vid to (parent to pos) else null
            }.toMap()
        } catch (e: LoginException) {
            throw e
        } catch (e: CertificateChangedException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            Log.w(TAG, "Fetching thermostat sensors failed", e)
            cfg.reset()
            emptyMap()
        }

        val err = failure
        when {
            err == null -> withContext(Dispatchers.IO) { store.saveDevices(host, result.values) }
            result.isEmpty() -> throw err
            else -> {
                appendLog("! Config partly unavailable (${err.message}); using saved devices where needed")
                notify("Couldn't read the full configuration; showing saved devices")
            }
        }
        return result
    }

    /** Reads current levels. Short timeouts; gives up on a category after repeated silence. */
    private suspend fun readInitialLevels(c: HostLink, devices: Collection<Device>) {
        // GETLOAD <vid>             -> R:GETLOAD <vid> <level>
        // INVOKE <vid> Blind.GetPosition -> R:INVOKE <vid> <position> Blind.GetPosition
        suspend fun readAll(list: List<Device>, request: (Int) -> String, replyVerb: String) {
            var misses = 0
            for (d in list) {
                if (misses >= 3 || !c.isOpen) return
                val r = try {
                    c.send(request(d.vid), timeoutMs = readTimeoutMs, background = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                if (r == null) { misses++; continue }
                misses = 0
                val t = r.split(' ')
                if (t.size >= 3 && t[0] == replyVerb && t[1] == d.vid.toString()) setLevel(d.vid, t[2].toFloatOrNull())
            }
        }
        readAll(devices.filter { it.kind == Kind.LIGHT && it.type == "Load" }, { "GETLOAD $it" }, "R:GETLOAD")
        readAll(devices.filter { it.kind == Kind.BLIND && !it.type.contains("Group") }, { "INVOKE $it Blind.GetPosition" }, "R:INVOKE")
    }

    /**
     * Reads one thermostat. Each value is optional: a method the firmware lacks just stays unknown.
     * If an INVOKE is refused, the classic command (GETTHERMTEMP etc.) is tried instead. If the
     * controller stops answering, the rest is skipped so the command channel isn't held up.
     */
    private suspend fun readClimate(c: HostLink, vid: Int) {
        val epoch = climateEpoch[vid]
        var silent = false
        /** null = refused/unknown; throws nothing. Sets [silent] on a timeout. */
        suspend fun ask(cmd: String, parse: (String) -> String?): String? {
            if (silent) return null
            return try {
                val r = c.send(cmd, timeoutMs = readTimeoutMs, background = true)
                if (r.startsWith("R:ERROR")) null else parse(r)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                silent = true
                null
            }
        }
        suspend fun get(method: String, classic: String?): String? {
            val key = "$vid:$method"
            if (key !in useClassic) {
                ask("INVOKE $vid Thermostat.$method") { invokeResult(it, vid, "Thermostat.$method") }?.let { return it }
            }
            if (classic == null) return null
            return ask(classic) { classicResult(it, vid) }?.also { useClassic += key }
        }
        val indoor = parseTemp(get("GetIndoorTemperature", "GETTHERMTEMP $vid INDOOR"))
        val heat = parseTemp(get("GetHeatSetPoint", "GETTHERMTEMP $vid HEAT"))
        val cool = parseTemp(get("GetCoolSetPoint", "GETTHERMTEMP $vid COOL"))
        val mode = parseEnum(get("GetOperationMode", "GETTHERMOP $vid"), MODE_NAMES)
        val fan = parseFan(get("GetFanMode", "GETTHERMFAN $vid"))
        val status = parseEnum(get("GetStatus", null), STATUS_NAMES)
        // The user changed something while we were reading: these values may predate it. The
        // read-back that follows every change brings the real values shortly.
        if (climateEpoch[vid] != epoch) return
        updateClimate(vid) {
            it.copy(
                indoor = indoor ?: it.indoor, heat = heat ?: it.heat, cool = cool ?: it.cool,
                mode = mode ?: it.mode, fan = fan ?: it.fan, status = status ?: it.status,
            )
        }
    }

    private fun updateClimate(vid: Int, f: (Climate) -> Climate) {
        _devices.update { m ->
            val d = m[vid]?.takeIf { it.kind == Kind.CLIMATE } ?: return@update m
            m + (vid to d.copy(climate = f(d.climate ?: Climate())))
        }
    }

    private fun setLevel(vid: Int?, level: Float?) {
        if (vid == null || level == null || level.isNaN()) return
        val v = level.coerceIn(0f, 100f)
        _devices.update { m -> m[vid]?.let { m + (vid to it.copy(level = v)) } ?: m }
    }

    /** Undoes an optimistic change, unless a real status update has replaced it since. */
    private fun restoreLevel(vid: Int, level: Float?, ifStill: Float) {
        _devices.update { m ->
            val d = m[vid] ?: return@update m
            if (d.level == ifStill) m + (vid to d.copy(level = level)) else m
        }
    }

    private fun handleEvent(line: String) {
        if (line.startsWith("R:ECHO")) return // keepalive noise
        appendLog(line)
        val t = line.split(' ')
        // A thermostat event is newer than any poll in progress: make that poll discard its results.
        when (t.getOrNull(0)) {
            "S:THERMOP", "S:THERMFAN" -> t.getOrNull(1)?.toIntOrNull()?.let { climateEpoch.merge(it, 1, Int::plus) }
            // Only set points (positions 3, 4): the room sensor reports often, and counting it would make
            // every poll discard its results, so heating/cooling status would never update.
            "S:TEMP" -> t.getOrNull(1)?.toIntOrNull()?.let { tempChildren[it] }?.takeIf { it.second != 1 }
                ?.let { climateEpoch.merge(it.first, 1, Int::plus) }
        }
        when (t.getOrNull(0)) {
            "S:LOAD", "S:BLIND" -> setLevel(t.getOrNull(1)?.toIntOrNull(), t.getOrNull(2)?.toFloatOrNull())
            // S:THERMOP <vid> OFF|COOL|HEAT|AUTO
            "S:THERMOP" -> t.getOrNull(1)?.toIntOrNull()?.let { vid ->
                parseEnum(t.getOrNull(2), MODE_NAMES)?.let { m -> updateClimate(vid) { it.copy(mode = m) } }
            }
            // S:THERMFAN <vid> ON|AUTO
            "S:THERMFAN" -> t.getOrNull(1)?.toIntOrNull()?.let { vid ->
                parseFan(t.getOrNull(2))?.let { f -> updateClimate(vid) { it.copy(fan = f) } }
            }
            // S:TEMP <temperature vid> <value>: a thermostat's child sensor or set point changed
            "S:TEMP" -> {
                val (thermo, pos) = t.getOrNull(1)?.toIntOrNull()?.let { tempChildren[it] } ?: return
                val v = parseTemp(t.getOrNull(2)) ?: return
                updateClimate(thermo) {
                    when (pos) { 1 -> it.copy(indoor = v); 3 -> it.copy(cool = v); else -> it.copy(heat = v) }
                }
            }
        }
    }

    /**
     * The live command connection. If there is none (the link just dropped), starts a reconnect and
     * waits up to [waitMs] for it, so a tap made during a short outage still goes through.
     */
    private suspend fun awaitClient(waitMs: Long = 20_000): HostLink? {
        fun live() = cmd?.takeIf { it.isOpen && _state.value == ConnState.Connected }
        live()?.let { return it }
        connect()
        if (blocked || !inForeground) return null
        notify("Reconnecting… the command will be sent once connected")
        return withTimeoutOrNull(waitMs) {
            while (true) {
                live()?.let { return@withTimeoutOrNull it }
                if (blocked) return@withTimeoutOrNull null
                delay(100)
            }
            @Suppress("UNREACHABLE_CODE") null
        }
    }

    /**
     * After a command got no reply: checks the connection with a quick VERSION. If that isn't answered
     * either, the link is dead, so it's closed at once and the session reconnects.
     */
    private suspend fun linkAlive(client: HostLink, since: Long): Boolean {
        if (!client.isOpen) return false
        if (client.lastReceivedMs >= since) return true // data kept coming: slow, not dead
        val ok = try {
            client.send("VERSION", timeoutMs = 4_000); true
        } catch (e: NoReplyException) {
            client.lastReceivedMs >= since
        } catch (e: VantageException) { false }
        if (!ok) { appendLog("! No reply from the controller; reconnecting"); client.close() }
        return ok
    }

    /**
     * Sends [line] and returns the reply. Survives a dropped connection: a command that was never sent
     * is sent on the new connection; one that got no reply is sent again only if [idempotent] (setting
     * a level twice is harmless; starting a scene twice may not be).
     */
    private suspend fun sendReliably(line: String, idempotent: Boolean): String {
        var attempt = 0
        while (true) {
            val client = awaitClient() ?: throw NotSentException("Not connected to the controller")
            appendLog("> $line")
            val sentAt = nowMs()
            try {
                return client.send(line).also { appendLog(it) }
            } catch (e: NotSentException) {
                if (++attempt > 2) throw e
            } catch (e: NoReplyException) {
                val alive = linkAlive(client, sentAt)
                // Alive but silent: its reply (often an R:ERROR, which doesn't say what it answers) may have
                // been taken as the late answer to an earlier timed-out command. Harmless commands get one
                // more try; a dead link is reconnected first (awaitClient).
                if (!idempotent || ++attempt > (if (alive) 1 else 2)) throw e
                appendLog(if (alive) "No reply; sending again: $line" else "Sending again after reconnecting: $line")
            } catch (e: VantageException) {
                // The connection broke while sending: it's unknown whether the controller got it.
                if (!idempotent || ++attempt > 2) throw e
            }
        }
    }

    /** Sends a command; reports failures to the user and runs [onFail] (e.g. to undo an optimistic update). */
    private fun command(c: String, idempotent: Boolean = true, onFail: () -> Unit = {}) {
        viewModelScope.launch {
            try {
                val r = sendReliably(c, idempotent)
                if (r.startsWith("R:ERROR")) {
                    notify(describeCommandError(r))
                    onFail()
                }
            } catch (e: CancellationException) {
                onFail()
                throw e
            } catch (e: Throwable) {
                appendLog("! ${e.message}")
                notify(if (e is NotSentException) "Not connected to the controller; nothing was sent"
                    else "Command failed: ${e.message ?: e.javaClass.simpleName}")
                onFail()
            }
        }
    }

    fun setLoad(vid: Int, level: Float) {
        val d = _devices.value[vid] ?: return
        val lvl = String.format(Locale.US, "%.1f", level.coerceIn(0f, 100f))
        if (d.type == "Load") {
            val before = d.level
            val optimistic = level.coerceIn(0f, 100f)
            setLevel(vid, optimistic) // optimistic; S:LOAD confirms
            command("LOAD $vid $lvl") { restoreLevel(vid, before, ifStill = optimistic) }
        } else {
            command("INVOKE $vid Load.SetLevel $lvl")
        }
    }

    /** [action] is Open, Close or Stop (aiovantage: INVOKE <vid> Blind.Open etc.). */
    fun blind(vid: Int, action: String) = command("INVOKE $vid Blind.$action")
    fun runScene(vid: Int) = command("INVOKE $vid Task.Start", idempotent = false)

    /** [mode] 0 Off, 1 Cool, 2 Heat, 3 Auto. */
    fun setClimateMode(vid: Int, mode: Int) {
        if (mode !in MODE_NAMES.indices) return
        climateCommand(vid, "SetOperationMode", "$mode", "THERMOP $vid ${MODE_NAMES[mode].uppercase()}") { it.copy(mode = mode) }
    }

    /** [on] true: fan always on; false: auto. */
    fun setFan(vid: Int, on: Boolean) = climateCommand(
        vid, "SetFanMode", if (on) "1" else "0", "THERMFAN $vid ${if (on) "ON" else "AUTO"}",
    ) { it.copy(fan = if (on) 1 else 0) }

    fun setSetPoint(vid: Int, heat: Boolean, celsius: Float) {
        val v = celsius.coerceIn(MIN_TEMP, MAX_TEMP)
        val which = if (heat) "HEAT" else "COOL"
        climateCommand(
            vid, if (heat) "SetHeatSetPoint" else "SetCoolSetPoint", String.format(Locale.US, "%.3f", v),
            "THERMTEMP $vid $which ${String.format(Locale.US, "%.1f", v)}",
        ) { if (heat) it.copy(heat = v) else it.copy(cool = v) }
    }

    /**
     * Optimistic update, undone if the controller refuses. Uses INVOKE Thermostat.<method> like
     * aiovantage, falling back to the classic command if INVOKE is refused. Re-reads the thermostat
     * shortly afterwards, because the controller may adjust things (e.g. the other set point).
     */
    private fun climateCommand(vid: Int, method: String, arg: String, classic: String, change: (Climate) -> Climate) {
        val before = _devices.value[vid]?.climate ?: Climate()
        val after = change(before)
        climateEpoch.merge(vid, 1, Int::plus)
        updateClimate(vid) { change(it) }
        // Put back only the field this command changed, and only if it still shows the optimistic value:
        // other fields (e.g. the room temperature) may have been updated meanwhile.
        val undo = { updateClimate(vid) { revertChange(it, before, after) } }
        viewModelScope.launch {
            suspend fun send(line: String): String = sendReliably(line, idempotent = true)
            try {
                val key = "$vid:$method"
                var r = if (key in useClassic) null else send("INVOKE $vid Thermostat.$method $arg")
                if (r == null || r.startsWith("R:ERROR")) {
                    val r2 = send(classic)
                    if (!r2.startsWith("R:ERROR")) useClassic += key
                    // Report the INVOKE error unless the classic command is the one in use.
                    if (r == null || !r2.startsWith("R:ERROR")) r = r2
                }
                if (r.startsWith("R:ERROR")) {
                    notify(describeCommandError(r))
                    undo()
                }
                delay(1_500) // give the thermostat a moment before reading back
                cmd?.takeIf { it.isOpen }?.let { readClimate(it, vid) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                appendLog("! ${e.message}")
                notify(if (e is NotSentException) "Not connected to the controller; nothing was sent"
                    else "Command failed: ${e.message ?: e.javaClass.simpleName}")
                undo()
            }
        }
    }

    fun raw(line: String) {
        val l = line.trim()
        if (l.isEmpty()) return
        if (l.startsWith("LOGIN", ignoreCase = true)) { notify("Set credentials in Settings instead"); return }
        command(l, idempotent = false)
    }

    override fun onCleared() {
        ProcessLifecycleOwner.get().lifecycle.removeObserver(lifecycleObserver)
        runCatching { connectivity?.unregisterNetworkCallback(networkCallback) }
        session?.cancel()
        cmd?.close()
    }

    companion object {
        private const val TAG = "VantageVM"
        /** Set point range, as in the Home Assistant integration. */
        val RELAY_LOAD_TYPES = setOf("High Voltage Relay", "Low Voltage Relay", "[MDR8RW101]")
        const val MIN_TEMP = 5f
        const val MAX_TEMP = 40f
    }
}
