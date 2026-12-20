package com.vantagecontrol.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import javax.xml.parsers.SAXParserFactory

/*
 * Vantage InFusion local protocol, modelled on loopj/aiovantage:
 *  - ACI / "config" service: XML RPC on port 2001 (plain) / 2010 (TLS)
 *  - Host Command service: line based text on port 3001 (plain) / 3010 (TLS)
 * Controllers use self-signed certificates, so TLS is used without certificate
 * verification (same as aiovantage's default context).
 *
 * This file is plain JVM code (no Android APIs) so it can be unit tested.
 */

open class VantageException(msg: String, cause: Throwable? = null) : Exception(msg, cause)

/** The controller closed the connection (end of stream). */
class ClosedByControllerException : VantageException("Connection closed by controller")

/** Bad or missing credentials. Retrying won't help, so the session stops. */
class LoginException(
    msg: String = "Login failed: wrong username or password. The user also needs Read State, " +
        "Write State and Read Config permissions in Design Center.",
) : VantageException(msg)

/**
 * The controller's TLS certificate isn't the one seen before. Controllers use self-signed
 * certificates, so the app remembers the first one (trust on first use) and refuses a different
 * one: it could be someone intercepting the connection. Retrying won't help, so the session stops.
 */
/**
 * The config (device list) port couldn't be opened at all, as opposed to failing mid-request:
 * retrying the other object types on it would only repeat the same timeout.
 */
class ConfigPortUnreachableException(msg: String, cause: Throwable?) : VantageException(msg, cause)

/** The command was never sent (no connection): always safe to send again on a new connection. */
class NotSentException(msg: String = "Not connected") : VantageException(msg)

/** The command was sent but no reply came in time. It may or may not have been carried out. */
class NoReplyException(msg: String) : VantageException(msg)

class CertificateChangedException(host: String, port: Int) : VantageException(
    "The controller at $host:$port presented a different security certificate than before. " +
        "If the controller was replaced or reset, tap Forget certificates in Settings. " +
        "Otherwise someone may be intercepting the connection.",
)

/** Remembered certificate fingerprints, keyed by port (the app talks to one controller). */
interface CertPins {
    fun get(key: String): String?
    fun put(key: String, fingerprint: String)
}

/**
 * Certificates first seen in this session are held back until [commit], which the app calls once
 * login has succeeded. Otherwise a device that merely answers on the right port (someone else's
 * Wi-Fi using the same home address) would get its certificate remembered, and the real controller
 * would then be refused as "certificate changed". After [commit], new ones are stored at once.
 */
class PendingPins(private val base: CertPins) : CertPins {
    private val pending = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var committed = false
    override fun get(key: String): String? = base.get(key) ?: pending[key]
    override fun put(key: String, fingerprint: String) {
        if (committed) base.put(key, fingerprint) else pending[key] = fingerprint
    }
    fun commit() {
        committed = true
        pending.forEach { (k, v) -> if (base.get(k) == null) base.put(k, v) }
        pending.clear()
    }
}

/** SHA-256 of a certificate, as hex. */
internal fun fingerprint(der: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }

/**
 * Trust on first use: remembers [fp] the first time, and afterwards accepts only the same one.
 * Returns normally when the certificate is accepted.
 */
internal fun checkPin(pins: CertPins, host: String, port: Int, fp: String) {
    val key = port.toString()
    val known = pins.get(key)
    if (known == null) pins.put(key, fp)
    else if (!known.equals(fp, ignoreCase = true)) throw CertificateChangedException(host, port)
}

/** Host command error codes, from aiovantage's errors.py. */
private val COMMAND_ERRORS = mapOf(
    4 to "invalid parameter",
    5 to "wrong number of parameters",
    6 to "syntax error",
    7 to "invalid object",
    8 to "not implemented",
    12 to "failed",
    14 to "not configured",
    16 to "not initialized",
    17 to "not supported",
    20 to "object is offline",
    21 to "login required",
    23 to "login failed",
)

/** Error code from an "R:ERROR:<code> <command>" reply, or null if the line isn't an error. */
fun commandErrorCode(line: String): Int? =
    if (!line.startsWith("R:ERROR")) null
    else Regex("^R:ERROR:(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: -1

/** Human-readable explanation of an "R:ERROR" reply. */
fun describeCommandError(line: String): String {
    val code = commandErrorCode(line) ?: return line
    return COMMAND_ERRORS[code]?.let { "Controller: $it" } ?: "Controller error ${if (code >= 0) code else ""}".trim()
}

data class ConnectionSettings(
    val host: String,
    val username: String,
    val password: String,
    val useTls: Boolean = true,
    val configPort: Int = if (useTls) 2010 else 2001,
    val commandPort: Int = if (useTls) 3010 else 3001,
    /** Remembered TLS certificates; null skips the check. */
    val pins: CertPins? = null,
    /** Connect and TLS handshake timeout. Longer over mobile data. */
    val connectTimeoutMs: Int = 10_000,
) {
    // Never let the password end up in logs or crash reports.
    override fun toString() = "ConnectionSettings(host=$host, user=$username, tls=$useTls)"
}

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

/** Turns low-level socket errors into messages a person can act on. */
internal fun friendlyError(e: Throwable, host: String, port: Int): Throwable = when (e) {
    is VantageException -> e
    is UnknownHostException -> VantageException("Unknown host \"$host\"", e)
    is NoRouteToHostException -> VantageException("No route to $host. Is the phone on the home network?", e)
    is ConnectException -> VantageException("Can't connect to $host:$port (${socketReason(e)})", e)
    is SocketTimeoutException -> VantageException("Timed out talking to $host:$port", e)
    is SSLException -> VantageException("Encrypted connection to $host:$port failed (${socketReason(e)})", e)
    is IOException -> VantageException("Network error with $host:$port (${socketReason(e)})", e)
    else -> e
}

/** Short reason from a socket error; Android's messages embed long errno text. */
/** [socketReason]s that mean the other side dropped the connection. */
internal val HANG_UP_REASONS = setOf("connection reset", "connection closed")

internal fun socketReason(e: Throwable): String {
    val m = e.message.orEmpty()
    return when {
        e is SocketTimeoutException -> "timed out"
        e is UnknownHostException -> "unknown host: check the address"
        "ECONNREFUSED" in m || "refused" in m.lowercase() -> "connection refused"
        "EHOSTUNREACH" in m -> "host unreachable"
        "ENETUNREACH" in m -> "network unreachable"
        "ETIMEDOUT" in m || "timed out" in m.lowercase() -> "timed out"
        "ECONNRESET" in m || "reset" in m.lowercase() -> "connection reset"
        "EPIPE" in m || "broken pipe" in m.lowercase() -> "connection closed"
        m.isNotBlank() && m.length <= 60 -> m
        else -> e.javaClass.simpleName
    }
}

/**
 * Looks up [host] with a time limit: the system lookup has none, and a slow or broken DNS server
 * (common on mobile data, or for a dynamic DNS name) would otherwise hang the connection attempt.
 */
internal fun resolveHost(host: String, timeoutMs: Int): List<InetAddress> {
    val f = inThread { InetAddress.getAllByName(host).toList() }
    val r = try {
        f.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
    } catch (e: TimeoutException) {
        throw VantageException("Couldn't look up \"$host\" (DNS timed out). Check the phone's internet connection.", e)
    }
    return orderAddresses(r.getOrElse { throw it })
}

/**
 * IPv4 first: routers forward ports for IPv4, and a name with both kinds of address often has an
 * IPv6 one that doesn't reach the controller. At most 3 addresses are tried.
 */
internal fun orderAddresses(all: List<InetAddress>): List<InetAddress> =
    (all.filterIsInstance<Inet4Address>() + all.filter { it !is Inet4Address }).distinct().take(3)

/** Connects to the first address of [host] that answers. */
private fun connectAny(host: String, port: Int, timeoutMs: Int): Socket {
    val addrs = resolveHost(host, minOf(timeoutMs, 10_000))
    var last: Throwable? = null
    for (a in addrs) {
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(a, port), timeoutMs)
            return raw
        } catch (e: Throwable) {
            runCatching { raw.close() }
            last = e
        }
    }
    throw last ?: UnknownHostException(host)
}

internal fun openSocket(host: String, port: Int, tls: Boolean, timeoutMs: Int = 10_000, pins: CertPins? = null): Socket {
    val raw = try { connectAny(host, port, timeoutMs) } catch (e: Throwable) { throw friendlyError(e, host, port) }
    try {
        raw.keepAlive = true
        raw.tcpNoDelay = true
        raw.soTimeout = timeoutMs // bounds the TLS handshake; callers set their own read timeout after
        if (!tls) return raw
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(TrustAll), SecureRandom())
        val ssl = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        // Older controller firmware may only speak TLS 1.0/1.1, which Android leaves disabled by
        // default. Certificates aren't verified anyway (self-signed), so enable all the phone supports.
        runCatching { ssl.enabledProtocols = ssl.supportedProtocols.filter { it.startsWith("TLS") }.toTypedArray() }
        ssl.soTimeout = timeoutMs
        ssl.startHandshake()
        if (pins != null) {
            val cert = ssl.session.peerCertificates.firstOrNull()
                ?: throw VantageException("The controller at $host:$port sent no certificate")
            checkPin(pins, host, port, fingerprint(cert.encoded))
        }
        return ssl
    } catch (e: Throwable) {
        runCatching { raw.close() }
        throw friendlyError(e, host, port)
    }
}

/** Reads until [terminator] is seen (inclusive). Throws on EOF or when [limit] bytes are exceeded. */
internal fun InputStream.readUntil(terminator: ByteArray, limit: Int = 16 shl 20): String {
    var buf = ByteArray(4096)
    var n = 0
    val t = terminator.size
    while (true) {
        val b = read()
        if (b < 0) throw ClosedByControllerException()
        if (n == buf.size) {
            if (n >= limit) throw VantageException("Response from controller is too large")
            buf = buf.copyOf(minOf(n * 2, limit))
        }
        buf[n++] = b.toByte()
        if (n >= t && buf[n - 1] == terminator[t - 1]) {
            var match = true
            for (i in 0 until t) if (buf[n - t + i] != terminator[i]) { match = false; break }
            if (match) return String(buf, 0, n, Charsets.UTF_8)
        }
    }
}

internal fun xmlEscape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;")
    .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

/** Characters XML 1.0 forbids; controllers sometimes have them in names. */
private val INVALID_XML_CHARS = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]")

/** Client for the ACI (configuration) service. Used to enumerate objects. Not thread-safe. */
class ConfigClient(
    private val s: ConnectionSettings,
    private val readTimeoutMs: Int = 30_000,
) : Closeable {
    @Volatile private var socket: Socket? = null
    @Volatile private var closed = false
    /**
     * Other controllers ("masters") in a multi-controller system, from GetSysInfo's <Peers><App>.
     * Each one is asked for its own objects, as aiovantage does (`<?Master n?>` request prefix).
     */
    @Volatile var peers: List<Int> = emptyList()
        private set
    private var askSysInfo = true
    private val deadPeers = mutableSetOf<Int>()
    private var input: InputStream? = null
    private var output: OutputStream? = null

    private fun ensureConnected() {
        if (closed) throw VantageException("Config connection is closed")
        if (socket != null) return
        val sock = try {
            openSocket(s.host, s.configPort, s.useTls, s.connectTimeoutMs, s.pins)
        } catch (e: CertificateChangedException) {
            throw e
        } catch (e: VantageException) {
            throw ConfigPortUnreachableException(
                "Connected, but the controller's device list on port ${s.configPort} doesn't answer " +
                    "(${socketReason(e.cause ?: e)}). From outside the home, your router must also forward " +
                    "port ${s.configPort} to the controller.", e)
        }
        if (closed) { runCatching { sock.close() }; throw VantageException("Config connection is closed") }
        sock.soTimeout = readTimeoutMs
        socket = sock
        input = sock.getInputStream().buffered()
        output = sock.getOutputStream()
        if (s.username.isNotEmpty()) {
            val resp = request(
                "<ILogin><Login><call><User>${xmlEscape(s.username)}</User>" +
                    "<Password>${xmlEscape(s.password)}</Password></call></Login></ILogin>\n",
                "</ILogin>",
            )
            val ok = Regex("<return>\\s*(true|false)\\s*</return>", RegexOption.IGNORE_CASE)
                .find(resp)?.groupValues?.get(1)?.lowercase()
            if (ok != "true") { reset(); throw LoginException() }
        }
        val sysInfo = "<IIntrospection><GetSysInfo><call></call></GetSysInfo></IIntrospection>\n"
        if (s.username.isEmpty()) {
            // Same check aiovantage uses: GetSysInfo only answers with <SysInfo> when no login is needed.
            val resp = try {
                request(sysInfo, "</IIntrospection>")
            } catch (e: ClosedByControllerException) {
                // aiovantage notes that unauthorized requests can make the controller hang up, but the
                // command port has already said no login is needed; more likely the controller has no free
                // connection, which clears by itself. So this is retried rather than reported as a bad login.
                throw VantageException("The controller's device list service closed the connection. It may have " +
                    "no free connections right now; the app keeps trying.", e)
            }
            if (!resp.contains("<SysInfo", ignoreCase = true)) {
                reset()
                throw LoginException("This controller requires a username and password")
            }
            peers = parsePeers(resp)
        } else if (askSysInfo) {
            // Only to find other controllers; optional, and asked once per client.
            askSysInfo = false
            try {
                peers = parsePeers(request(sysInfo, "</IIntrospection>"))
            } catch (e: Exception) {
                peers = emptyList()
                if (socket == null) ensureConnected() // the failed request dropped the connection: log in again
            }
        }
    }

    private fun request(xml: String, terminator: String): String {
        val out = output ?: throw VantageException("Config connection is closed")
        val inp = input ?: throw VantageException("Config connection is closed")
        try {
            out.write(xml.toByteArray(Charsets.UTF_8))
            out.flush()
            // Replies end with "</Interface>\n". Matching without the newline also copes with
            // "\r\n"; the leftover newline just precedes the next reply, which is harmless.
            return inp.readUntil(terminator.toByteArray())
        } catch (e: Throwable) {
            reset() // the stream position is unknown now; never reuse it
            throw friendlyError(e, s.host, s.configPort)
        }
    }

    /** [master] addresses another controller of a multi-controller system; null = the connected one. */
    private fun rpc(body: String, master: Int? = null): String {
        val prefix = master?.let { "<?Master $it?>" }.orEmpty()
        val resp = request("$prefix<IConfiguration>$body</IConfiguration>\n", "</IConfiguration>")
        if (!resp.contains("<return", ignoreCase = true)) {
            throw VantageException("Controller rejected the configuration request")
        }
        return resp
    }

    /**
     * Fetch every object of the given types (OpenFilter / GetFilterResults / CloseFilter), from the
     * connected controller and then from each other controller in the system. Objects shared between
     * controllers come back from each; the first copy is kept.
     */
    suspend fun fetchObjects(types: List<String>): List<VObject> = withContext(Dispatchers.IO) {
        ensureConnected()
        val out = LinkedHashMap<Int, VObject>()
        fetchFrom(types, null, out)
        for (master in peers) {
            if (master in deadPeers) continue
            try {
                fetchFrom(types, master, out)
            } catch (e: LoginException) {
                throw e
            } catch (e: CertificateChangedException) {
                throw e
            } catch (e: ConfigPortUnreachableException) {
                throw e
            } catch (e: Exception) {
                // One misbehaving controller shouldn't lose the others' objects, and isn't asked again
                // for the other object types (each attempt could cost a full read timeout).
                deadPeers += master
                reset()
            }
        }
        out.values.toList()
    }

    private fun fetchFrom(types: List<String>, master: Int?, out: MutableMap<Int, VObject>) {
        ensureConnected()
        val typeXml = types.joinToString("") { "<ObjectType>${xmlEscape(it)}</ObjectType>" }
        val openResp = rpc("<OpenFilter><call><Objects>$typeXml</Objects></call></OpenFilter>", master)
        val handle = Regex("<return>\\s*(\\d+)\\s*</return>").find(openResp)?.groupValues?.get(1)
            ?: throw VantageException("Controller did not open an object filter")
        try {
            var pages = 0
            while (true) {
                if (++pages > 2_000) throw VantageException("Controller returned too many object pages")
                val resp = rpc(
                    "<GetFilterResults><call><hFilter>$handle</hFilter><Count>50</Count>" +
                        "<WholeObject>true</WholeObject></call></GetFilterResults>",
                    master,
                )
                if (!resp.contains("<Object", ignoreCase = false)) break // no more objects
                val batch = parseObjects(resp)
                batch.forEach { out.putIfAbsent(it.vid, it) }
            }
        } finally {
            if (socket != null) runCatching { rpc("<CloseFilter><call>$handle</call></CloseFilter>", master) }
        }
    }

    /** Closes for good. Safe to call from any thread; unblocks a pending read. */
    override fun close() {
        closed = true
        reset()
    }

    /** Drops the current connection; the next fetch opens a new one. */
    fun reset() {
        val sock = socket
        socket = null
        input = null
        output = null
        runCatching { sock?.close() }
    }

    companion object {
        /** `<Peers><App>2</App><Boot>3</Boot></Peers>` -> [2]: only peers running the application answer. */
        internal fun parsePeers(sysInfo: String): List<Int> {
            val block = Regex("<Peers>(.*?)</Peers>", RegexOption.DOT_MATCHES_ALL).find(sysInfo)?.groupValues?.get(1)
                ?: return emptyList()
            return Regex("<App>\\s*(\\d+)\\s*</App>").findAll(block).mapNotNull { it.groupValues[1].toIntOrNull() }
                .distinct().toList()
        }

        private val OBJECT_RE = Regex("<Object\\b[^>]*>.*?</Object>", RegexOption.DOT_MATCHES_ALL)
        private val saxFactory: SAXParserFactory = SAXParserFactory.newInstance()

        /**
         * Parses `<Object VID="n"><Type VID="n"><Name>..</Name>...</Type></Object>` entries.
         * Each object is parsed on its own, so one malformed object is skipped instead of
         * failing the whole page.
         */
        fun parseObjects(xml: String): List<VObject> {
            val clean = xml.replace(INVALID_XML_CHARS, "")
            return OBJECT_RE.findAll(clean).mapNotNull { m -> runCatching { parseOne(m.value) }.getOrNull() }.toList()
        }

        private fun parseOne(chunk: String): VObject? {
            var depth = 0
            var vid = 0
            var type: String? = null
            val fields = mutableMapOf<String, String>()
            var field: String? = null
            val text = StringBuilder()
            val handler = object : DefaultHandler() {
                override fun startElement(uri: String?, local: String?, qName: String, attrs: Attributes) {
                    depth++
                    when (depth) {
                        1 -> vid = attrs.getValue("VID")?.trim()?.toIntOrNull() ?: 0
                        2 -> {
                            type = qName
                            attrs.getValue("VID")?.trim()?.toIntOrNull()?.let { vid = it }
                        }
                        3 -> {
                            field = qName
                            text.setLength(0)
                            // Keeps attributes such as <Parent Position="1">, stored as "Parent.Position".
                            for (i in 0 until attrs.length) fields["$qName.${attrs.getQName(i)}"] = attrs.getValue(i).trim()
                        }
                    }
                }

                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (field != null) text.append(ch, start, length)
                }

                override fun endElement(uri: String?, local: String?, qName: String) {
                    if (depth == 3) field?.let { fields[it] = text.toString().trim() }
                    if (depth == 3) field = null
                    depth--
                }
            }
            synchronized(saxFactory) { saxFactory.newSAXParser() }.parse(InputSource(StringReader(chunk)), handler)
            val t = type ?: return null
            return if (vid > 0) VObject(vid, t, fields) else null
        }
    }
}

/**
 * A live control connection that takes host commands ("INVOKE 12 Load.SetLevel 50") and returns
 * host-style replies ("R:INVOKE ..."). [CommandClient] is the controller's own host command service;
 * [EquinoxLink] translates the same commands for the Equinox port (41101), for routers that forward
 * only that one.
 */
interface HostLink : Closeable {
    val events: SharedFlow<String>
    val disconnected: CompletableDeferred<Throwable>
    val isOpen: Boolean
    val lastReceivedMs: Long
    suspend fun connect()
    /** [timeoutMs] below 0 means the link's own default. */
    suspend fun send(cmd: String, timeoutMs: Long = -1, background: Boolean = false): String
}

/**
 * Client for the Host Command service. Supports request/response commands and
 * pushes unsolicited lines ("S:...", "EL:...", stray "R:...") to [events].
 */
class CommandClient(
    private val s: ConnectionSettings,
    private val scope: CoroutineScope,
    private val readTimeoutMs: Int = 120_000,
    private val replyTimeoutMs: Long = 10_000,
) : HostLink {
    @Volatile private var socket: Socket? = null
    @Volatile private var output: OutputStream? = null
    private var readerJob: Job? = null
    private val mutex = Mutex()
    @Volatile private var pending: Pair<String, CompletableDeferred<String>>? = null
    /**
     * Deadlines of commands that timed out and may still be answered. The controller answers in
     * order, so a late R:ERROR (which doesn't say what it answers) belongs to one of these, not to
     * the command now waiting. A normal reply to the waiting command means the late ones were lost.
     */
    private val orphans = ArrayDeque<Long>()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val events: SharedFlow<String> = _events

    /** Completes once, with the cause, when the connection is gone (including after [close]). */
    override val disconnected = CompletableDeferred<Throwable>()

    override val isOpen: Boolean get() = socket != null && !disconnected.isCompleted

    /**
     * When the controller last sent anything (ms, monotonic). A slow link answers late but keeps
     * sending; a dead one sends nothing. Liveness checks use this, not just whether one reply came in time.
     */
    @Volatile override var lastReceivedMs: Long = nowMs()
        private set

    /** Whether the controller has sent anything on this connection yet. */
    @Volatile private var gotData = false

    override suspend fun connect() {
        val sock = withContext(Dispatchers.IO) {
            openSocket(s.host, s.commandPort, s.useTls, s.connectTimeoutMs, s.pins).also {
                // Stored before withContext returns: if the caller is cancelled now, close() still finds it.
                socket = it
                if (disconnected.isCompleted) { runCatching { it.close() }; throw VantageException("Closed") }
            }
        }
        // The keepalive gets a reply every 60s, so this much silence means the link is dead.
        sock.soTimeout = readTimeoutMs
        output = sock.getOutputStream()
        val input = sock.getInputStream().buffered()
        readerJob = scope.launch(Dispatchers.IO) {
            val cause: Throwable = try {
                while (true) {
                    // Status lines are short; a megabyte without a newline is a broken stream, not a reply.
                    val line = input.readUntil(NL, limit = 1 shl 20).trim()
                    lastReceivedMs = nowMs()
                    gotData = true
                    if (line.isEmpty()) continue
                    if (line.startsWith("R:")) {
                        // Under the same lock as a timing-out send, so a reply is either delivered or the
                        // command is marked timed out, never both.
                        val taken = synchronized(orphans) {
                            val p = pending
                            val matches = p != null && responseMatches(line, p.first)
                            when {
                                takenByOrphan(line, matches) -> false
                                matches -> p!!.second.complete(line)
                                else -> false
                            }
                        }
                        if (taken) continue
                    }
                    _events.tryEmit(line)
                }
                @Suppress("UNREACHABLE_CODE") VantageException("unreachable")
            } catch (t: SocketTimeoutException) {
                VantageException("No data from controller for ${readTimeoutMs / 1000}s", t)
            } catch (t: Throwable) {
                friendlyError(t, s.host, s.commandPort)
            }
            disconnected.complete(cause)
            pending?.second?.completeExceptionally(cause)
            runCatching { sock.close() }
        }
        try {
            login()
        } catch (e: VantageException) {
            if (e is LoginException) throw e
            val why = if (disconnected.isCompleted) disconnected.getCompleted() else e
            // A controller that drops the connection before saying anything: a clean close, or a reset when
            // our first command crossed its close.
            val hungUp = why is ClosedByControllerException ||
                (!gotData && why?.cause is IOException && socketReason(why.cause!!) in HANG_UP_REASONS)
            if (hungUp) throw VantageException(
                "The controller hung up as soon as the app connected. It may have reached its limit of open " +
                    "connections, for example ones left over after a phone lost its network; it frees them after " +
                    "a while. The app keeps trying.", e)
            throw e
        }
    }

    private suspend fun login() {
        if (s.username.isNotEmpty()) {
            val r = send("LOGIN ${quote(s.username)} ${quote(s.password)}")
            // 23 = login failed, 21 = login required. Other errors (e.g. a controller still booting) are retried.
            when (commandErrorCode(r)) {
                null -> {}
                21, 23 -> throw LoginException()
                else -> throw VantageException("Login refused: ${describeCommandError(r)}")
            }
        } else {
            // Same check aiovantage uses: VERSION fails with code 21 when a login is required.
            val r = send("VERSION")
            if (commandErrorCode(r) == 21) throw LoginException("This controller requires a username and password")
        }
    }

    /** True if [line] is a late reply to a timed-out command (see [orphans]). */
    private fun takenByOrphan(line: String, matchesPending: Boolean): Boolean = synchronized(orphans) {
        val now = System.nanoTime() / 1_000_000
        while (orphans.isNotEmpty() && orphans.first() < now) orphans.removeFirst()
        if (orphans.isEmpty()) return false
        when {
            line.startsWith("R:ERROR") || !matchesPending -> { orphans.removeFirst(); true }
            else -> { orphans.clear(); false } // the waiting command's own reply: earlier ones were lost
        }
    }

    private fun responseMatches(line: String, cmd: String): Boolean {
        val c = cmd.trim().split(' ')
        val verb = c[0].uppercase()
        // "R:ERROR:<code> <description>" doesn't say which command failed (aiovantage treats it as
        // the reply to the command in flight), so it always answers the pending command.
        if (line.startsWith("R:ERROR")) return true
        val r = line.substring(2).split(' ')
        // Older firmware answers some INVOKE calls with a legacy verb (aiovantage's _LEGACY_REPLIES).
        val accepted = if (verb == "INVOKE") setOfNotNull("INVOKE", LEGACY_REPLIES[c.getOrNull(2)]) else setOf(verb)
        val rVerb = r[0].uppercase()
        if (rVerb !in accepted) return false
        // These replies echo the object id; compare it when both sides have one.
        if (verb in ID_VERBS && c.size >= 2 && r.size >= 2 && r[1] != c[1]) return false
        // "R:INVOKE <vid> <result> <method> ..." also names the method: without this check a late reply to
        // a timed-out Thermostat.GetHeatSetPoint could be taken as the answer to GetCoolSetPoint.
        if (rVerb == "INVOKE" && c.size >= 3 && r.size >= 4 && !r[3].equals(c[2], ignoreCase = true)) return false
        // "GETTHERMTEMP <vid> INDOOR|HEAT|COOL": compare the reading type when the reply repeats it.
        if (verb == "GETTHERMTEMP" && c.size >= 3 && r.size >= 4 && !r[2].equals(c[2], ignoreCase = true)) return false
        return true
    }

    private suspend fun write(line: String) = withContext(Dispatchers.IO) {
        val out = output ?: throw NotSentException()
        // A write blocks (ignoring cancellation) when the send buffer is full on a dead link, and the
        // command lock is held meanwhile. If it doesn't finish in time the link is dead: close it.
        val sock = socket
        val guard = scope.launch { delay(replyTimeoutMs); runCatching { sock?.close() } }
        try {
            out.write("$line\n".toByteArray(Charsets.UTF_8))
            out.flush()
        } catch (e: IOException) {
            // The reader saw why first (e.g. the controller hung up): that's the useful reason, not "Socket closed".
            val why = if (disconnected.isCompleted) disconnected.getCompleted() else null
            throw (why as? VantageException) ?: friendlyError(e, s.host, s.commandPort)
        } finally {
            guard.cancel()
        }
    }

    /** User commands waiting to be sent; background reads wait for them, so a tap isn't stuck behind polling. */
    private val urgentWaiting = AtomicInteger()

    /**
     * Sends a command and waits for its "R:" response line (an "R:ERROR..." line is returned, not thrown).
     * [background] commands (status polling, keepalives) let user commands go first.
     * Throws [NotSentException] if there is no connection, [NoReplyException] if no reply came in time.
     */
    override suspend fun send(cmd: String, timeoutMs: Long, background: Boolean): String {
        val line = sanitize(cmd)
        val wait = if (timeoutMs < 0) replyTimeoutMs else timeoutMs
        if (!background) urgentWaiting.incrementAndGet()
        try {
            // A background command never queues on the lock (the lock is first come, first served, so a
            // queued poll would still go before a later tap): it takes the lock only when it's free and
            // no user command is waiting.
            if (background) {
                while (true) {
                    if (!isOpen) throw NotSentException()
                    if (urgentWaiting.get() == 0 && mutex.tryLock()) break
                    delay(20)
                }
            } else mutex.lock()
            return try {
                if (!isOpen) throw NotSentException()
                val d = CompletableDeferred<String>()
                pending = line to d
                try {
                    // The reader may have died between the check above and publishing `pending`.
                    if (disconnected.isCompleted) throw NotSentException()
                    write(line)
                    withTimeoutOrNull(wait) { d.await() }
                        ?: synchronized(orphans) {
                            // The reply may have landed just as the wait ended: then it's not late.
                            if (d.isCompleted && !d.isCancelled) return@synchronized d.getCompleted()
                            pending = null
                            orphans.addLast(System.nanoTime() / 1_000_000 + ORPHAN_MS)
                            null
                        }
                        ?: throw NoReplyException("No reply to ${line.substringBefore(' ')}")
                } finally {
                    if (pending?.second === d) pending = null
                }
            } finally {
                mutex.unlock()
            }
        } finally {
            if (!background) urgentWaiting.decrementAndGet()
        }
    }


    /** Safe to call from any thread, any number of times. */
    override fun close() {
        val sock = socket
        socket = null
        output = null
        disconnected.complete(VantageException("Closed"))
        pending?.second?.completeExceptionally(VantageException("Closed"))
        runCatching { sock?.close() }
        readerJob?.cancel()
    }

    companion object {
        private val NL = "\n".toByteArray()
        /** How long a late reply to a timed-out command is still expected. */
        private const val ORPHAN_MS = 10_000L
        /** Legacy replies some older firmware sends instead of R:INVOKE, keyed by method. */
        private val LEGACY_REPLIES = mapOf(
            "Load.GetLevel" to "GETLOAD",
            "Load.SetLevel" to "LOAD",
            "Task.GetState" to "GETTASK",
        )
        /** Commands whose reply repeats the object id as its first argument. */
        private val ID_VERBS = setOf(
            "LOAD", "GETLOAD", "BLIND", "GETBLIND", "INVOKE", "TASK", "RAMPLOAD",
            "THERMOP", "GETTHERMOP", "THERMFAN", "GETTHERMFAN", "THERMTEMP", "GETTHERMTEMP", "GETTEMP",
        )
        fun quote(v: String) = "\"" + v.replace("\"", "\"\"") + "\""

        /** A newline inside a command would let it inject a second command. */
        internal fun sanitize(cmd: String) = cmd.replace('\r', ' ').replace('\n', ' ').trim()
    }
}

/**
 * Works out whether the controller accepts TLS, the way aiovantage's discovery does:
 * try the TLS host-command port first, then fall back to the plain one.
 * Returns true for TLS, false for plain; throws if neither is reachable.
 */
fun detectTls(
    host: String,
    timeoutMs: Int = 5_000,
    pins: CertPins? = null,
    tlsPort: Int = 3010,
    plainPort: Int = 3001,
    configPorts: List<Int> = listOf(2010, 2001),
): Boolean {
    // Both ports are tried at once, so a router that silently drops them costs one timeout, not two.
    // TLS still wins whenever it works; the plain attempt only opens and closes a connection.
    val plain = inThread { openSocket(host, plainPort, tls = false, timeoutMs = timeoutMs) }
    fun dropPlain() { plain.thenAccept { r -> r.getOrNull()?.let { s -> runCatching { s.close() } } } }
    val tlsError = try {
        openSocket(host, tlsPort, tls = true, timeoutMs = timeoutMs, pins = pins).close()
        dropPlain()
        return true
    } catch (e: CertificateChangedException) {
        dropPlain()
        throw e // never fall back to plain text because a certificate looks wrong
    } catch (e: Throwable) { e }
    val plainResult = plain.get()
    plainResult.getOrNull()?.let { runCatching { it.close() }; return false }
    val plainError = plainResult.exceptionOrNull() ?: VantageException("No answer on port $plainPort")
    // Neither port worked. Port 3010 refusing but 3001 failing differently is still "unreachable".
    val reason = (plainError.cause ?: plainError).let { socketReason(it) }
    val open = configPorts.map { p -> inThread { portAnswers(host, p) } }.zip(configPorts)
        .filter { (f, _) -> f.get().getOrDefault(false) }.map { it.second }
    throw VantageException(unreachableMessage(host, tlsPort, plainPort, reason, open), tlsError)
}

/** Monotonic milliseconds (not affected by clock changes). */
internal fun nowMs(): Long = System.nanoTime() / 1_000_000

/** Runs a blocking network call on its own thread (not a shared pool, which may have one thread). */
private fun <T> inThread(block: () -> T): CompletableFuture<Result<T>> {
    val f = CompletableFuture<Result<T>>()
    thread(isDaemon = true, name = "vantage-probe") { f.complete(runCatching(block)) }
    return f
}

/** True if something accepts a TCP connection on [port] within 3 s (no data is sent). */
internal fun portAnswers(host: String, port: Int): Boolean = runCatching {
    connectAny(host, port, 3_000).close()
}.isSuccess

/**
 * Why the command ports can't be reached, and what to do. When a config port answers, the address
 * is right and only the command port isn't reachable: typically a router forwarding some ports only.
 */
internal fun unreachableMessage(host: String, tlsPort: Int, plainPort: Int, reason: String, openConfigPorts: List<Int>): String =
    if (openConfigPorts.isNotEmpty()) {
        "The controller answers at $host on port ${openConfigPorts.joinToString(" and ")}, but not on its command port " +
            "$tlsPort or $plainPort ($reason). If this is your home's internet address, set your router to also forward " +
            "port $tlsPort (encrypted, recommended) to the controller. Can't change the router? Use a VPN app such as " +
            "Tailscale on a device that stays at home, and enter the controller's home address instead (see the README)."
    } else {
        "Can't reach the controller at $host on port $tlsPort or $plainPort ($reason). Check the address. From outside " +
            "the home, your router must forward ports 2010 and 3010 to the controller."
    }
