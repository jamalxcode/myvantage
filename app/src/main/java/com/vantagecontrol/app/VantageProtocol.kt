package com.vantagecontrol.app

import android.util.Xml
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/*
 * Vantage InFusion local protocol, modelled on loopj/aiovantage:
 *  - ACI / "config" service: XML RPC on port 2001 (plain) / 2010 (TLS)
 *  - Host Command service: line based text on port 3001 (plain) / 3010 (TLS)
 * Controllers use self-signed certificates, so TLS is used without certificate
 * verification (same as aiovantage's default context).
 */

class VantageException(msg: String) : Exception(msg)

data class ConnectionSettings(
    val host: String,
    val username: String,
    val password: String,
    val useTls: Boolean = true,
)

data class VObject(
    val vid: Int,
    val type: String,
    val fields: Map<String, String>,
) {
    val name: String get() = fields["DName"]?.takeIf { it.isNotBlank() }
        ?: fields["Name"]?.takeIf { it.isNotBlank() } ?: "$type $vid"
    val areaVid: Int? get() = fields["Area"]?.toIntOrNull()
}

private object TrustAll : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
}

private fun openSocket(host: String, port: Int, tls: Boolean): Socket {
    val raw = Socket()
    raw.connect(InetSocketAddress(host, port), 10_000)
    raw.keepAlive = true
    raw.tcpNoDelay = true
    if (!tls) return raw
    val ctx = SSLContext.getInstance("TLS")
    ctx.init(null, arrayOf(TrustAll), SecureRandom())
    val ssl = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
    ssl.startHandshake()
    return ssl
}

/** Reads from a stream until a terminator byte sequence is seen. */
private fun InputStream.readUntil(terminator: ByteArray, limit: Int = 8 shl 20): String {
    val buf = ByteArrayOutputStream()
    var match = 0
    while (true) {
        val b = read()
        if (b < 0) throw VantageException("Connection closed by controller")
        buf.write(b)
        match = if (b.toByte() == terminator[match]) match + 1
        else if (b.toByte() == terminator[0]) 1 else 0
        if (match == terminator.size) return buf.toString(Charsets.UTF_8.name())
        if (buf.size() > limit) throw VantageException("Response too large")
    }
}

private fun xmlEscape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
    .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

/** Client for the ACI (configuration) service. Used to enumerate objects. */
class ConfigClient(private val s: ConnectionSettings) {
    private var socket: Socket? = null
    private lateinit var input: InputStream
    private lateinit var output: OutputStream

    private fun connect() {
        val sock = openSocket(s.host, if (s.useTls) 2010 else 2001, s.useTls)
        sock.soTimeout = 60_000
        socket = sock
        input = sock.getInputStream().buffered()
        output = sock.getOutputStream()
        if (s.username.isNotEmpty()) {
            val resp = request(
                "<ILogin><Login><call><User>${xmlEscape(s.username)}</User>" +
                    "<Password>${xmlEscape(s.password)}</Password></call></Login></ILogin>\n",
                "</ILogin>\n",
            )
            val ok = Regex("<return>\\s*(true|false)\\s*</return>").find(resp)?.groupValues?.get(1)
            if (ok != "true") throw VantageException("Login failed: invalid username or password")
        }
    }

    private fun request(xml: String, terminator: String): String {
        output.write(xml.toByteArray(Charsets.UTF_8))
        output.flush()
        return input.readUntil(terminator.toByteArray())
    }

    private fun rpc(body: String): String {
        val resp = request("<IConfiguration>$body</IConfiguration>\n", "</IConfiguration>\n")
        if (resp.contains("<IConfiguration>") && !resp.contains("<return")) {
            throw VantageException("Controller rejected request (login required?)")
        }
        return resp
    }

    /** Fetch every object of the given types (OpenFilter / GetFilterResults / CloseFilter). */
    suspend fun fetchObjects(types: List<String>): List<VObject> = withContext(Dispatchers.IO) {
        if (socket == null) connect()
        val typeXml = types.joinToString("") { "<ObjectType>${xmlEscape(it)}</ObjectType>" }
        val openResp = rpc("<OpenFilter><call><Objects>$typeXml</Objects></call></OpenFilter>")
        val handle = Regex("<return>\\s*(\\d+)\\s*</return>").find(openResp)?.groupValues?.get(1)
            ?: throw VantageException("OpenFilter failed")
        val out = mutableListOf<VObject>()
        try {
            while (true) {
                val resp = rpc(
                    "<GetFilterResults><call><Count>50</Count><WholeObject>true</WholeObject>" +
                        "<hFilter>$handle</hFilter></call></GetFilterResults>",
                )
                val batch = parseObjects(resp)
                if (batch.isEmpty()) break
                out += batch
            }
        } finally {
            runCatching { rpc("<CloseFilter><call>$handle</call></CloseFilter>") }
        }
        out
    }

    fun close() {
        runCatching { socket?.close() }
        socket = null
    }

    companion object {
        /** Parses <Object VID="n"><Type VID="n"><Name>..</Name>...</Type></Object> entries. */
        fun parseObjects(xml: String): List<VObject> {
            val result = mutableListOf<VObject>()
            val p = Xml.newPullParser()
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            p.setInput(StringReader(xml))
            var depthObject = -1
            var type: String? = null
            var vid = 0
            var fields = mutableMapOf<String, String>()
            var currentField: String? = null
            val text = StringBuilder()
            while (true) {
                when (p.next()) {
                    XmlPullParser.END_DOCUMENT -> return result
                    XmlPullParser.START_TAG -> {
                        if (p.name == "Object" && depthObject < 0) {
                            depthObject = p.depth
                            vid = p.getAttributeValue(null, "VID")?.toIntOrNull() ?: 0
                        } else if (depthObject > 0 && p.depth == depthObject + 1) {
                            type = p.name
                            p.getAttributeValue(null, "VID")?.toIntOrNull()?.let { vid = it }
                            fields = mutableMapOf()
                        } else if (depthObject > 0 && p.depth == depthObject + 2) {
                            currentField = p.name
                            text.setLength(0)
                        }
                    }
                    XmlPullParser.TEXT -> if (currentField != null) text.append(p.text)
                    XmlPullParser.END_TAG -> {
                        if (depthObject > 0 && p.depth == depthObject + 2 && currentField != null) {
                            fields[currentField!!] = text.toString().trim()
                            currentField = null
                        } else if (p.name == "Object" && p.depth == depthObject) {
                            type?.let { if (vid > 0) result += VObject(vid, it, fields) }
                            depthObject = -1; type = null
                        }
                    }
                }
            }
        }
    }
}

/**
 * Client for the Host Command service. Supports request/response commands and
 * pushes unsolicited status lines ("S:...") to [events].
 */
class CommandClient(private val s: ConnectionSettings, private val scope: CoroutineScope) {
    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var readerJob: Job? = null
    private val mutex = Mutex()
    @Volatile private var pending: Pair<String, CompletableDeferred<String>>? = null

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<String> = _events

    /** Emits once if the connection drops. */
    val disconnected = CompletableDeferred<Throwable>()

    suspend fun connect() = withContext(Dispatchers.IO) {
        val sock = openSocket(s.host, if (s.useTls) 3010 else 3001, s.useTls)
        sock.soTimeout = 120_000 // ECHO keepalive every 60s; silence means a dead link
        socket = sock
        output = sock.getOutputStream()
        val input = sock.getInputStream().buffered()
        readerJob = scope.launch(Dispatchers.IO) {
            try {
                while (true) {
                    val line = input.readUntil("\n".toByteArray()).trimEnd('\r', '\n')
                    if (line.isEmpty()) continue
                    if (line.startsWith("R:")) {
                        val p = pending
                        if (p != null && responseMatches(line, p.first)) {
                            pending = null
                            p.second.complete(line)
                            continue
                        }
                    }
                    _events.tryEmit(line)
                }
            } catch (t: Throwable) {
                pending?.second?.completeExceptionally(t)
                disconnected.complete(t)
            }
        }
        if (s.username.isNotEmpty()) {
            val r = send("LOGIN ${quote(s.username)} ${quote(s.password)}")
            if (r.startsWith("R:ERROR")) throw VantageException("Login failed: invalid username or password")
        }
    }

    private fun responseMatches(line: String, cmd: String): Boolean {
        if (line.startsWith("R:ERROR")) return true
        val verb = cmd.substringBefore(' ').uppercase()
        return line.substring(2).substringBefore(' ').uppercase() == verb
    }

    /** Sends a command and waits for its "R:" response line. */
    suspend fun send(cmd: String, timeoutMs: Long = 10_000): String = mutex.withLock {
        val d = CompletableDeferred<String>()
        pending = cmd to d
        withContext(Dispatchers.IO) {
            val out = output ?: throw VantageException("Not connected")
            out.write("$cmd\n".toByteArray(Charsets.UTF_8))
            out.flush()
        }
        try {
            withTimeoutOrNull(timeoutMs) { d.await() }
                ?: throw VantageException("No reply to: ${cmd.substringBefore(' ')}")
        } finally {
            if (pending?.second === d) pending = null
        }
    }

    fun close() {
        readerJob?.cancel()
        runCatching { socket?.close() }
        socket = null
        output = null
    }

    companion object {
        fun quote(v: String) = "\"" + v.replace("\"", "\"\"") + "\""
    }
}
