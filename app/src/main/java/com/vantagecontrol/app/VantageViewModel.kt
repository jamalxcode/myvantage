package com.vantagecontrol.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
    data class Error(val message: String) : ConnState
}

private val LOAD_TYPES = listOf("Load", "LoadGroup")
private val BLIND_TYPES = listOf(
    "QISBlind", "QubeBlind", "RelayBlind", "Somfy.RS-485_Shade_CHILD", "Somfy.URTSI_2_Shade_CHILD",
    "BlindGroup", "Somfy.RS-485_Group_CHILD", "Somfy.URTSI_2_Group_CHILD",
)

class VantageViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = run {
        val key = MasterKey.Builder(app).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            app, "vantage_secure", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<ConnectionSettings?> = _settings

    private val _state = MutableStateFlow<ConnState>(ConnState.Idle)
    val state: StateFlow<ConnState> = _state

    private val _devices = MutableStateFlow<Map<Int, Device>>(emptyMap())
    val devices: StateFlow<Map<Int, Device>> = _devices

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log

    private var cmd: CommandClient? = null
    private var session: Job? = null

    init { _settings.value?.let { connect(it) } }

    private fun loadSettings(): ConnectionSettings? {
        val host = prefs.getString("host", null) ?: return null
        return ConnectionSettings(
            host, prefs.getString("user", "") ?: "", prefs.getString("pass", "") ?: "",
            prefs.getBoolean("tls", true),
        )
    }

    fun save(s: ConnectionSettings) {
        prefs.edit().putString("host", s.host.trim()).putString("user", s.username)
            .putString("pass", s.password).putBoolean("tls", s.useTls).apply()
        _settings.value = s.copy(host = s.host.trim())
        connect(_settings.value!!)
    }

    private fun appendLog(line: String) = _log.update { (it + line).takeLast(300) }

    fun connect() { _settings.value?.let { connect(it) } }

    fun connect(s: ConnectionSettings) {
        session?.cancel()
        cmd?.close()
        session = viewModelScope.launch {
            var backoff = 2_000L
            while (true) {
                try {
                    runSession(s)
                    backoff = 2_000L
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    _state.value = ConnState.Error(e.message ?: e.javaClass.simpleName)
                    appendLog("! ${e.message ?: e}")
                    if (e is VantageException && e.message?.startsWith("Login failed") == true) {
                        cmd?.close(); return@launch
                    }
                }
                cmd?.close()
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000)
            }
        }
    }

    private suspend fun runSession(s: ConnectionSettings) {
        _state.value = ConnState.Connecting("Reading configuration…")
        val cfg = ConfigClient(s)
        val objects = try {
            val areas = cfg.fetchObjects(listOf("Area")).associate { it.vid to it.name }
            val loads = cfg.fetchObjects(LOAD_TYPES)
            val blinds = cfg.fetchObjects(BLIND_TYPES)
            val tasks = cfg.fetchObjects(listOf("Task"))
            fun area(o: VObject) = o.areaVid?.let { areas[it] } ?: "Other"
            buildMap {
                loads.forEach {
                    val relay = it.fields["LoadType"]?.contains("Relay", true) == true ||
                        it.fields["LoadType"]?.contains("Motor", true) == true
                    put(it.vid, Device(it.vid, it.name, area(it), Kind.LIGHT, it.type, relay))
                }
                blinds.forEach { put(it.vid, Device(it.vid, it.name, area(it), Kind.BLIND, it.type)) }
                tasks.forEach { put(it.vid, Device(it.vid, it.name, area(it), Kind.SCENE, it.type)) }
            }
        } finally { cfg.close() }
        _devices.value = objects
        appendLog("Loaded ${objects.size} objects")

        _state.value = ConnState.Connecting("Connecting to host commands…")
        val c = CommandClient(s, viewModelScope)
        cmd = c
        val eventJob = viewModelScope.launch { c.events.collect { handleEvent(it) } }
        try {
            c.connect()
            c.send("STATUS LOAD")
            c.send("STATUS BLIND")
            _state.value = ConnState.Connected
            // Initial levels
            for (d in objects.values) {
                when {
                    d.kind == Kind.LIGHT && d.type == "Load" ->
                        runCatching { c.send("GETLOAD ${d.vid}") }.getOrNull()?.let { parseLevelReply(it, "R:GETLOAD") }
                    d.kind == Kind.BLIND && !d.type.contains("Group") ->
                        runCatching { c.send("GETBLIND ${d.vid}") }.getOrNull()?.let { parseLevelReply(it, "R:GETBLIND") }
                }
            }
            // Keep-alive: detects dead sockets and stops idle timeouts.
            while (true) {
                val lost = withTimeoutOrNull(60_000) { c.disconnected.await() }
                if (lost != null) throw VantageException("Connection lost: ${lost.message ?: lost.javaClass.simpleName}")
                runCatching { c.send("ECHO", timeoutMs = 5_000) }
            }
        } finally {
            eventJob.cancel()
        }
    }

    private fun parseLevelReply(line: String, prefix: String) {
        val t = line.split(' ')
        if (t.size >= 3 && t[0] == prefix) setLevel(t[1].toIntOrNull(), t[2].toFloatOrNull())
    }

    private fun setLevel(vid: Int?, level: Float?) {
        if (vid == null || level == null) return
        _devices.update { m -> m[vid]?.let { m + (vid to it.copy(level = level)) } ?: m }
    }

    private fun handleEvent(line: String) {
        appendLog(line)
        val t = line.split(' ')
        when (t.getOrNull(0)) {
            "S:LOAD", "S:BLIND" -> setLevel(t.getOrNull(1)?.toIntOrNull(), t.getOrNull(2)?.toFloatOrNull())
        }
    }

    private fun command(c: String, onReply: (String) -> Unit = {}) {
        val client = cmd ?: return
        viewModelScope.launch {
            try {
                appendLog("> $c")
                val r = client.send(c)
                appendLog(r)
                onReply(r)
            } catch (e: Throwable) {
                appendLog("! ${e.message}")
            }
        }
    }

    fun setLoad(vid: Int, level: Float) {
        val d = _devices.value[vid] ?: return
        val lvl = "%.1f".format(java.util.Locale.US, level.coerceIn(0f, 100f))
        if (d.type == "Load") {
            setLevel(vid, level) // optimistic; S:LOAD confirms
            command("LOAD $vid $lvl")
        } else {
            command("INVOKE $vid Load.SetLevel $lvl")
        }
    }

    fun blind(vid: Int, action: String) = command("BLIND $vid $action")
    fun runScene(vid: Int) = command("INVOKE $vid Task.Start")
    fun raw(line: String) { if (line.isNotBlank()) command(line.trim()) }

    override fun onCleared() {
        session?.cancel()
        cmd?.close()
    }
}
