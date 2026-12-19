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
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToLong

/*
 * The Equinox "Ethernet bus" protocol, as the official Equinox app (com.vantage.EquinoxApp2, v1.6.13)
 * speaks it to an InFusion controller on TCP port 41101. Worked out from that app's native library
 * (libtptng): VEthernetBus::CommandWriter / CommandReader, VEthernetBusClient and the I<Device>
 * interface classes. Nothing here is from Vantage documentation, so every incoming and outgoing
 * message is logged to the Console tab.
 *
 * Messages are plain text, one per <...> envelope ('>' inside is escaped as '\>'):
 *   command  <0:DEST-SEQ:IFACE.METHOD(ARGS)>
 *   reply    <0:DEST-SEQ:IFACE.METHOD(OUT-ARGS)=RESULT[:EXTRA]>   (header and call echoed)
 *   alert    <0:DEST:IFACE.METHOD(ARGS)>                           (no sequence, no reply)
 * DEST is the object id (VID) or 0 for the controller itself; SEQ counts up per command.
 * IFACE and METHOD are numbers, #hex numbers or names ("Load"). Arguments: decimal integers,
 * byte arrays as [HEX] (uppercase), real numbers as integers times 1000.
 *
 * Sign-in (the controller drives it by calling the app's "Client" interface, id 1):
 *   1.3 find()                  -> after a short random delay the app sends alert <0:0:0.1(SERIAL)>
 *   1.1 challenge(bytes[20])    -> reply with HMAC-SHA1(passcode, AES-128-CBC-decrypt(first 16 bytes))
 *   1.11 authenticationResult(r)   0 = accepted, 4 = no passcode set up, else refused
 *   1.7 setId(id)               -> the app asks for a license: <0:0-SEQ:0.7(1)>
 *   1.12 licenseStatus(a, b)
 *   1.9 ping(), 1.4 getInfo(&,&,&), 1.5 getSerialNumber(), 1.10 getObjectType(&,n) ("EqUX")
 */

/** One parsed bus message. [seq] is null for alerts; [result] is null unless it's a reply. */
data class BusMessage(
    val dest: Long,
    val seq: Long?,
    val iface: String,
    val method: String,
    val args: List<String>,
    val result: String?,
) {
    val isReply get() = result != null
}

object EquinoxProtocol {
    const val PORT = 41101
    /** The app's own bus interface ("Client") and the controller's system interface. */
    const val CLIENT_IFACE = "1"
    const val SYSTEM_IFACE = "0"

    /** AES IV the Equinox app uses for the passcode challenge (libtptng, 0x7da020). */
    private val CHALLENGE_IV = hex("140CF8B6F5877D677619D6795346B755")

    private val HEX = "0123456789ABCDEF".toCharArray()

    fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    fun toHex(b: ByteArray): String = buildString(b.size * 2) {
        for (x in b) { append(HEX[(x.toInt() shr 4) and 15]); append(HEX[x.toInt() and 15]) }
    }

    fun bytesArg(b: ByteArray) = "[" + toHex(b) + "]"

    /** Text arguments are byte arrays with a terminating zero (CommandWriter::write_byte_array for QString). */
    fun stringArg(s: String) = "[" + toHex(s.toByteArray(Charsets.ISO_8859_1)) + "00]"

    /** "[0A1B]" -> bytes, or null if it isn't a byte array. */
    fun parseBytes(arg: String): ByteArray? {
        val t = arg.trim()
        if (!t.startsWith("[") || !t.endsWith("]")) return null
        val h = t.substring(1, t.length - 1).filterNot { it.isWhitespace() }
        if (h.length % 2 != 0 || h.any { Character.digit(it, 16) < 0 }) return null
        return hex(h)
    }

    /**
     * Answer to the controller's passcode challenge, as VEthernetBusClient::challenge computes it:
     * the first 16 of the 20 challenge bytes are AES-128-CBC decrypted (key: the passcode's first
     * 16 bytes, zero padded; fixed IV), then HMAC-SHA1 with the passcode as key gives the 20-byte answer.
     */
    fun challengeResponse(challenge: ByteArray, passcode: String): ByteArray {
        require(challenge.size == 20) { "challenge must be 20 bytes, got ${challenge.size}" }
        val k = passcode.toByteArray(Charsets.ISO_8859_1)
        val aesKey = ByteArray(16).also { System.arraycopy(k, 0, it, 0, minOf(16, k.size)) }
        val aes = Cipher.getInstance("AES/CBC/NoPadding")
        aes.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(CHALLENGE_IV))
        val plain = aes.doFinal(challenge, 0, 16)
        val mac = Mac.getInstance("HmacSHA1")
        // HMAC pads the key with zeros, so an empty passcode equals a single zero byte (SecretKeySpec refuses empty keys).
        mac.init(SecretKeySpec(if (k.isEmpty()) ByteArray(1) else k, "HmacSHA1"))
        return mac.doFinal(plain)
    }

    fun command(dest: Long, seq: Long, iface: String, method: String, args: List<String> = emptyList()) =
        "<0:$dest-$seq:$iface.$method(${args.joinToString(",")})>"

    fun alert(dest: Long, iface: String, method: String, args: List<String> = emptyList()) =
        "<0:$dest:$iface.$method(${args.joinToString(",")})>"

    fun reply(to: BusMessage, args: List<String> = to.args, result: Long = 0) =
        "<0:${to.dest}-${to.seq ?: 0}:${to.iface}.${to.method}(${args.joinToString(",")})=$result>"

    /** Real numbers travel as integers times 1000 (VAutomationObject::sendCommand). */
    fun fixed(v: Double): String = (v * 1000).roundToLong().toString()

    /** Parses the inside of one envelope, with or without the angle brackets. Null if it isn't a bus message. */
    fun parse(envelope: String): BusMessage? {
        var s = envelope.trim()
        if (s.startsWith("<")) s = s.substring(1)
        if (s.endsWith(">") && !s.endsWith("\\>")) s = s.substring(0, s.length - 1)
        s = s.replace("\\>", ">")
        var i = 0
        fun ws() { while (i < s.length && (s[i] == ' ' || s[i] == '\t')) i++ }
        fun num(): Long? {
            ws()
            val st = i
            while (i < s.length && s[i].isDigit()) i++
            return if (i == st) null else s.substring(st, i).toLongOrNull()
        }
        fun ident(): String? {
            ws()
            val st = i
            if (i < s.length && s[i] == '#') i++
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_')) i++
            return if (i == st) null else s.substring(st, i)
        }
        if (num() != 0L) return null
        ws(); if (i >= s.length || s[i] != ':') return null; i++
        val dest = num() ?: return null
        ws()
        var seq: Long? = null
        if (i < s.length && s[i] == '-') { i++; seq = num() ?: return null; ws() }
        if (i >= s.length || s[i] != ':') return null; i++
        val iface = ident() ?: return null
        if (i >= s.length || s[i] != '.') return null; i++
        val method = ident() ?: return null
        ws()
        if (i >= s.length || s[i] != '(') return null
        // Arguments up to the matching ')', split at top-level commas.
        val args = mutableListOf<String>()
        var depth = 0
        var quoted = false
        val cur = StringBuilder()
        i++
        while (i < s.length) {
            val c = s[i]
            if (quoted) { cur.append(c); if (c == '"') quoted = false; i++; continue }
            when (c) {
                '"' -> { quoted = true; cur.append(c) }
                '[', '{' -> { depth++; cur.append(c) }
                ']', '}' -> { depth--; cur.append(c) }
                ',' -> if (depth == 0) { args += cur.toString().trim(); cur.setLength(0) } else cur.append(c)
                ')' -> if (depth == 0) break else cur.append(c)
                else -> cur.append(c)
            }
            i++
        }
        if (i >= s.length) return null
        i++ // ')'
        if (cur.isNotBlank() || args.isNotEmpty()) args += cur.toString().trim()
        ws()
        val result = if (i < s.length && s[i] == '=') s.substring(i + 1).trim() else null
        return BusMessage(dest, seq, iface, method, args, result)
    }

    /** Result code of a reply ("=0", "=-3:2" -> 0, -3). */
    fun resultCode(m: BusMessage): Long? = m.result?.substringBefore(':')?.trim()?.toLongOrNull()

    /** Method numbers (the Equinox app's I<Interface>::MethodID enums). Getters carry flag bits 0xC0000000. */
    private const val GET = 0xC0000000L
    val LOAD = mapOf("SetLevel" to 0L, "GetLevel" to (GET or 1), "Ramp" to 3L)
    val BLIND = mapOf("Open" to 0L, "Close" to 1L, "Stop" to 2L, "SetPosition" to 3L, "GetPosition" to (GET or 4))
    val TASK = mapOf("Start" to 0L, "Stop" to 1L)
    val THERMOSTAT = mapOf(
        "GetIndoorTemperature" to (GET or 0), "GetOutdoorTemperature" to (GET or 1),
        "GetHeatSetPoint" to (GET or 2), "SetHeatSetPoint" to 3L,
        "GetCoolSetPoint" to (GET or 4), "SetCoolSetPoint" to 5L,
        "GetOperationMode" to (GET or 6), "SetOperationMode" to 7L,
        "GetFanMode" to (GET or 8), "SetFanMode" to 9L,
        "GetStatus" to (GET or 30),
    )
    /** Thermostat methods whose values are temperatures (fixed point). */
    val THERMO_TEMPS = setOf("GetIndoorTemperature", "GetOutdoorTemperature", "GetHeatSetPoint", "GetCoolSetPoint",
        "SetHeatSetPoint", "SetCoolSetPoint")
}

/**
 * A request translated from a host command: what to send, and how to turn the bus reply back into
 * the host-command reply the rest of the app understands.
 */
internal data class Translated(
    val dest: Long,
    val iface: String,
    val method: Long,
    val args: List<String>,
    /** Builds the host reply from the bus reply's value (already scaled), or null for a plain OK. */
    val hostReply: (value: String?) -> String,
    /** True when the reply value is fixed point (divide by 1000). */
    val fixedPoint: Boolean,
)

/** Translates the host commands the app sends into Equinox bus requests. Null: not available on the bus. */
internal fun translateHostCommand(cmd: String): Translated? {
    val t = cmd.trim().split(Regex("\\s+"))
    val verb = t.getOrNull(0)?.uppercase() ?: return null
    val vid = t.getOrNull(1)?.toLongOrNull()
    fun real(i: Int) = t.getOrNull(i)?.toDoubleOrNull()
    return when (verb) {
        "LOAD" -> {
            val lvl = real(2) ?: return null
            return Translated(vid ?: return null, "Load", EquinoxProtocol.LOAD.getValue("SetLevel"),
                listOf(EquinoxProtocol.fixed(lvl)), { "R:LOAD $vid ${t[2]}" }, false)
        }
        "GETLOAD" -> return Translated(vid ?: return null, "Load", EquinoxProtocol.LOAD.getValue("GetLevel"),
            emptyList(), { v -> "R:GETLOAD $vid ${v ?: ""}".trim() }, true)
        "INVOKE" -> {
            val (iface, method) = t.getOrNull(2)?.split('.')?.takeIf { it.size == 2 } ?: return null
            vid ?: return null
            val table = when (iface) {
                "Load" -> EquinoxProtocol.LOAD
                "Blind" -> EquinoxProtocol.BLIND
                "Task" -> EquinoxProtocol.TASK
                "Thermostat" -> EquinoxProtocol.THERMOSTAT
                else -> return null
            }
            val mid = table[method] ?: return null
            val args = when {
                iface == "Task" && method == "Start" -> listOf("$vid", "0", "0", "0") // as the Equinox app: start(vid, 0, 0, 0)
                iface == "Thermostat" && method in EquinoxProtocol.THERMO_TEMPS ->
                    listOfNotNull(real(3)?.let { EquinoxProtocol.fixed(it) })
                iface == "Thermostat" -> listOfNotNull(t.getOrNull(3)?.toIntOrNull()?.toString())
                method == "SetLevel" || method == "SetPosition" -> listOfNotNull(real(3)?.let { EquinoxProtocol.fixed(it) })
                else -> emptyList()
            }
            val fixed = method == "GetLevel" || method == "GetPosition" ||
                (iface == "Thermostat" && method in EquinoxProtocol.THERMO_TEMPS)
            return Translated(vid, iface, mid, args, { v -> "R:INVOKE $vid ${v ?: "0"} $iface.$method" }, fixed)
        }
        else -> return null
    }
}

/**
 * Control link over the Equinox port, for when only that port reaches the controller. Accepts the
 * same host commands as [CommandClient] (the subset the app uses) and answers in host-command form.
 * There are no status events on this link: the session re-reads levels periodically instead.
 */
class EquinoxLink(
    private val host: String,
    private val passcode: String,
    /** This phone's bus serial number, kept across sessions (the controller's license is per device). */
    private val serial: Int,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit,
    private val connectTimeoutMs: Int = 20_000,
    private val readTimeoutMs: Int = 180_000,
    private val replyTimeoutMs: Long = 15_000,
    private val signInTimeoutMs: Long = 25_000,
    /** How long to wait for the controller to start the passcode sign-in before going on without it. */
    private val quietSignInMs: Long = 8_000,
    /** A load to read as a keepalive (any reply proves the link works); null: judge by received data. */
    private val keepaliveVid: () -> Int? = { null },
    private val port: Int = EquinoxProtocol.PORT,
) : HostLink {
    @Volatile private var socket: Socket? = null
    @Volatile private var output: OutputStream? = null
    private var reader: Job? = null
    private val writeLock = Any()
    private val seq = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<BusMessage>>()
    private val busy = Mutex()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val events: SharedFlow<String> = _events
    override val disconnected = CompletableDeferred<Throwable>()
    override val isOpen: Boolean get() = socket != null && !disconnected.isCompleted
    @Volatile override var lastReceivedMs: Long = nowMs()
        private set

    /** Bus id the controller gave this phone (setId); 0 until then. */
    @Volatile var busId = 0
        private set
    private val signedIn = CompletableDeferred<Unit>()
    /** The controller sent a passcode challenge: sign-in is in progress, wait for it to finish. */
    @Volatile private var challenged = false
    /** Anything at all came from the controller (a reply, a call, an alert). */
    @Volatile private var heardAnything = false
    /** Interface ids the controller reported for "Load", "Blind", ... (interface lookup). */
    private val ifaceIds = ConcurrentHashMap<String, Long>()
    @Volatile private var announced = false
    @Volatile private var authResult: Int? = null

    override suspend fun connect() {
        val sock = withContext(Dispatchers.IO) {
            openSocket(host, port, tls = false, timeoutMs = connectTimeoutMs).also {
                socket = it
                if (disconnected.isCompleted) { runCatching { it.close() }; throw VantageException("Closed") }
            }
        }
        sock.soTimeout = readTimeoutMs
        output = sock.getOutputStream()
        val input = sock.getInputStream()
        log("Equinox: connected to $host:$port; serial $serial")
        reader = scope.launch(Dispatchers.IO) {
            val cause: Throwable = try {
                while (true) {
                    val env = readEnvelope(input)
                    lastReceivedMs = nowMs()
                    log("EQ< $env")
                    val m = EquinoxProtocol.parse(env)
                    if (m == null) { _events.tryEmit("EQ? $env"); continue }
                    try { onMessage(m) } catch (e: Exception) { log("! Equinox: couldn't handle $env: ${e.message}") }
                }
                @Suppress("UNREACHABLE_CODE") VantageException("unreachable")
            } catch (t: SocketTimeoutException) {
                VantageException("No data from the controller for ${readTimeoutMs / 1000}s", t)
            } catch (t: Throwable) {
                friendlyError(t, host, port)
            }
            disconnected.complete(cause)
            signedIn.completeExceptionally(cause)
            pending.values.forEach { it.completeExceptionally(cause) }
            runCatching { sock.close() }
        }
        // Like the Equinox app on connect (VEthernetBusStatusClient::onConnected): look up the interface
        // ids. This also gets a quiet controller talking, and tells us whether it answers at all.
        lookupInterfaces()
        // Some controllers may wait for the device to announce itself before calling find(): if nothing
        // arrives soon, announce once (the same alerts the Equinox app sends from found()).
        scope.launch(Dispatchers.IO) {
            delay(1_000)
            if (!announced && isOpen) { log("Equinox: announcing this device"); announce() }
        }
        // A controller that answers but never asks for the passcode doesn't use sign-in on this port:
        // carry on after a short wait instead of failing. Only total silence is an error.
        val gotSignIn = withTimeoutOrNull(quietSignInMs) {
            while (!challenged && !signedIn.isCompleted) delay(100)
            true
        } ?: false
        if (!gotSignIn && !signedIn.isCompleted) {
            if (!heardAnything) throw VantageException(
                "Connected to the Equinox port ($port), but the controller sent nothing back. The router may " +
                    "forward this port to a different device, or the controller may not accept Equinox connections.")
            log("Equinox: the controller answers but didn't ask for a passcode; sending commands without sign-in")
            return
        }
        val done = withTimeoutOrNull(signInTimeoutMs) {
            try {
                signedIn.await(); true
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e // includes the timeout itself
            } catch (e: Throwable) {
                throw (e as? VantageException) ?: VantageException(e.message ?: "Closed", e)
            }
        }
        when {
            authResult != null && authResult != 0 && authResult != 4 -> throw LoginException(
                "The controller refused the Equinox passcode. Enter the same passcode the Equinox app uses " +
                    "(the Equinox Mobile Passcode set in Design Center).")
            done == null -> throw VantageException(
                "Connected to the Equinox port ($port), but the controller didn't finish signing this phone in " +
                    "within ${signInTimeoutMs / 1000}s. The Console tab shows what it sent.")
        }
    }

    /** Never ends the session: a failed write here shows up as a closed link anyway. */
    private fun announce() = runCatching {
        announced = true
        write(EquinoxProtocol.alert(0, EquinoxProtocol.SYSTEM_IFACE, "0", listOf("$serial"))) // sendSerialNumber
        write(EquinoxProtocol.alert(0, EquinoxProtocol.SYSTEM_IFACE, "1", listOf("$serial"))) // found
    }.onFailure { log("! Equinox: couldn't announce: ${it.message}") }

    /** Reads one "<...>" envelope; a '>' preceded by '\' is part of the message. */
    private fun readEnvelope(input: InputStream): String {
        val buf = ByteArrayOutputStream()
        var started = false
        var prev = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw ClosedByControllerException()
            if (!started) { if (b == '<'.code) { started = true; buf.write(b) }; continue }
            buf.write(b)
            if (buf.size() > 1 shl 20) throw VantageException("Message from controller is too large")
            if (b == '>'.code && prev != '\\'.code) return String(buf.toByteArray(), Charsets.ISO_8859_1)
            prev = b
        }
    }

    private fun write(line: String) {
        val out = output ?: throw NotSentException()
        synchronized(writeLock) {
            try {
                out.write(line.toByteArray(Charsets.ISO_8859_1))
                out.flush()
            } catch (e: Exception) {
                throw friendlyError(e, host, port)
            }
        }
        log("EQ> $line")
    }

    private fun onMessage(m: BusMessage) {
        heardAnything = true
        if (m.isReply) {
            m.seq?.let { pending.remove(it)?.complete(m) }
            return
        }
        val forClient = m.iface == EquinoxProtocol.CLIENT_IFACE || m.iface.equals("Client", ignoreCase = true)
        if (m.seq == null) {
            // The controller sends some Client calls as one-way alerts (seen: authenticationResult). Handle
            // them the same way, just without a reply.
            if (forClient) onClientCall(m, oneWay = true)
            else _events.tryEmit("EQ alert ${m.iface}.${m.method}(${m.args.joinToString(",")})")
            return
        }
        if (forClient) onClientCall(m)
        else write(EquinoxProtocol.reply(m, result = -1)) // a call for an interface this app doesn't have
    }

    /** The controller calling this phone's "Client" interface (VEthernetBusClient's MID_0..MID_12). */
    private fun onClientCall(m: BusMessage, oneWay: Boolean = false) {
        // Replies only to two-way calls; out-arguments keep the '&' the controller marked them with.
        fun write(line: String) { if (!oneWay) this.write(line) }
        fun out(i: Int, v: String) = if (m.args.getOrNull(i)?.trim()?.startsWith("&") == true) "&$v" else v
        val name = when (m.method) {
            "0" -> "assign"; "1" -> "challenge"; "2" -> "configure"; "3" -> "find"; "4" -> "getInfo"
            "5" -> "getSerialNumber"; "6" -> "setEncryptionLevel"; "7" -> "setId"; "8" -> "timeChanged"
            "9" -> "ping"; "10" -> "getObjectType"; "11" -> "authenticationResult"; "12" -> "licenseStatus"
            else -> m.method
        }
        when (name) {
            "find" -> {
                write(EquinoxProtocol.reply(m))
                // The Equinox app answers after a random delay (up to 2 s) so many devices don't collide.
                scope.launch(Dispatchers.IO) { delay((100L..1_500L).random()); announce() }
            }
            "challenge" -> {
                challenged = true
                val c = m.args.firstOrNull()?.let { EquinoxProtocol.parseBytes(it) }
                if (c == null || c.size != 20) {
                    log("! Equinox: unexpected challenge ${m.args}")
                    write(EquinoxProtocol.reply(m, result = -1))
                } else {
                    val r = EquinoxProtocol.challengeResponse(c, passcode)
                    write(EquinoxProtocol.reply(m, listOf(EquinoxProtocol.bytesArg(r))))
                }
            }
            "authenticationResult" -> {
                val r = m.args.firstOrNull()?.toIntOrNull() ?: -1
                authResult = r
                write(EquinoxProtocol.reply(m))
                log(when (r) {
                    0 -> "Equinox: passcode accepted"
                    4 -> "Equinox: the controller has no Equinox passcode set; continuing"
                    else -> "! Equinox: passcode refused (code $r)"
                })
                if (r != 0 && r != 4) signedIn.completeExceptionally(LoginException())
                else {
                    // Accepted: that's enough. Remote phones may never be given a bus id (setId).
                    requestLicenseOnce()
                    signedIn.complete(Unit)
                }
            }
            "setId" -> {
                busId = m.args.firstOrNull()?.toIntOrNull() ?: 0
                write(EquinoxProtocol.reply(m))
                log("Equinox: bus id $busId")
                if (busId != 0) {
                    requestLicenseOnce()
                    // Without a challenge the controller doesn't use passcodes: being given an id is enough.
                    if (authResult == null || authResult == 0 || authResult == 4) signedIn.complete(Unit)
                }
            }
            "licenseStatus" -> {
                write(EquinoxProtocol.reply(m))
                val a = m.args.getOrNull(0)?.toIntOrNull()
                log("Equinox: license status ${m.args.joinToString(",")}")
                if (a == 0) _events.tryEmit("EQ license: none available for this phone (${m.args.joinToString(",")})")
            }
            "getSerialNumber" -> write(EquinoxProtocol.reply(m, result = serial.toLong()))
            // getInfo(int&, int&, int&): the app's version, as the Equinox app reports its own.
            "getInfo" -> write(EquinoxProtocol.reply(m, listOf(out(0, "1"), out(1, "6"), out(2, "13"))))
            // getObjectType(QByteArray&, int): "EqUX" plus a terminating zero when the buffer has room.
            "getObjectType" -> {
                val n = m.args.getOrNull(1)?.toIntOrNull() ?: 5
                if (n >= 5) write(EquinoxProtocol.reply(m, listOf(out(0, EquinoxProtocol.bytesArg("EqUX".toByteArray() + 0.toByte())), "$n")))
                else write(EquinoxProtocol.reply(m, result = -1))
            }
            else -> write(EquinoxProtocol.reply(m)) // assign, configure, setEncryptionLevel, timeChanged, ping: acknowledge
        }
    }

    @Volatile private var licenseRequested = false
    private fun requestLicenseOnce() { if (!licenseRequested) { licenseRequested = true; requestLicense() } }

    private fun requestLicense() {
        val s = nextSeq()
        val d = CompletableDeferred<BusMessage>()
        pending[s] = d
        write(EquinoxProtocol.command(0, s, EquinoxProtocol.SYSTEM_IFACE, "7", listOf("1")))
        scope.launch(Dispatchers.IO) {
            val r = withTimeoutOrNull(replyTimeoutMs) { runCatching { d.await() }.getOrNull() }
            pending.remove(s)
            log(if (r == null) "Equinox: no reply to the license request" else "Equinox: license request answered ${r.result}")
        }
    }

    /**
     * Asks the controller for the numeric ids of the interfaces the app uses (system interface 0,
     * method 6, with the name as text, as VEthernetBusStatusClient does). The id is taken from the
     * reply's result (or its extra field) when positive; until then commands use the name.
     */
    private fun lookupInterfaces() {
        for (name in listOf("Load", "Blind", "Task", "Thermostat")) {
            val s = nextSeq()
            val d = CompletableDeferred<BusMessage>()
            pending[s] = d
            runCatching { write(EquinoxProtocol.command(0, s, EquinoxProtocol.SYSTEM_IFACE, "6", listOf(EquinoxProtocol.stringArg(name)))) }
                .onFailure { pending.remove(s); return }
            scope.launch(Dispatchers.IO) {
                val r = withTimeoutOrNull(replyTimeoutMs) { runCatching { d.await() }.getOrNull() }
                pending.remove(s)
                if (r == null) { log("Equinox: no answer to the $name lookup"); return@launch }
                val id = EquinoxProtocol.resultCode(r)?.takeIf { it > 0 }
                    ?: r.result?.substringAfter(':', "")?.trim()?.toLongOrNull()?.takeIf { it > 0 }
                if (id != null) { ifaceIds[name] = id; log("Equinox: interface $name = $id") }
                else log("Equinox: $name lookup answered ${r.result}; using the name")
            }
        }
    }

    private fun nextSeq(): Long = (seq.getAndIncrement() and 0x7fffffff).toLong()

    /** Sends one bus command and waits for its reply. */
    private suspend fun call(dest: Long, iface: String, method: Long, args: List<String>, timeoutMs: Long): BusMessage {
        if (!isOpen) throw NotSentException()
        val s = nextSeq()
        val d = CompletableDeferred<BusMessage>()
        pending[s] = d
        try {
            withContext(Dispatchers.IO) { write(EquinoxProtocol.command(dest, s, iface, "$method", args)) }
            return withTimeoutOrNull(timeoutMs) { d.await() } ?: throw NoReplyException("No reply to $iface.$method")
        } finally {
            pending.remove(s)
        }
    }

    override suspend fun send(cmd: String, timeoutMs: Long, background: Boolean): String {
        val wait = if (timeoutMs < 0) replyTimeoutMs else timeoutMs
        val line = cmd.trim()
        val verb = line.substringBefore(' ').uppercase()
        // Raw bus messages typed in the Console go out as they are; replies show in the log.
        if (line.startsWith("<")) { withContext(Dispatchers.IO) { write(line) }; return "R:SENT" }
        when (verb) {
            // No status subscriptions on this link: levels are re-read by the session instead.
            "STATUS", "ADDSTATUS", "DELSTATUS" -> return "R:$verb"
            // Keepalive and liveness checks: a real round trip, so a dead link is noticed.
            "ECHO", "VERSION" -> {
                val vid = keepaliveVid()
                if (vid == null) {
                    if (nowMs() - lastReceivedMs < readTimeoutMs / 2) return "R:$verb"
                    throw NoReplyException("No data from the controller")
                }
                // Any answer, even an error, proves the link and the controller are alive.
                busy.withLock { call(vid.toLong(), "Load", EquinoxProtocol.LOAD.getValue("GetLevel"), emptyList(), wait) }
                return "R:$verb"
            }
        }
        val tr = translateHostCommand(line) ?: return "R:ERROR:8 Not available over the Equinox connection"
        val byId = ifaceIds[tr.iface]?.toString()
        var r = busy.withLock { call(tr.dest, byId ?: tr.iface, tr.method, tr.args, wait) }
        // Refused by number: try the name once (and the other way round), then keep whichever worked.
        if ((EquinoxProtocol.resultCode(r) ?: 0) < 0 && r.args.isEmpty()) {
            val other = if (byId != null) tr.iface else null
            if (other != null) {
                val r2 = busy.withLock { call(tr.dest, other, tr.method, tr.args, wait) }
                if ((EquinoxProtocol.resultCode(r2) ?: 0) >= 0) { ifaceIds.remove(tr.iface); r = r2 }
            }
        }
        val code = EquinoxProtocol.resultCode(r)
        // Getters: the value is the first out-argument if there is one, else the result itself.
        val raw = r.args.firstOrNull()?.takeIf { it.isNotEmpty() } ?: r.result?.substringBefore(':')
        val isGetter = (tr.method and 0xC0000000L) != 0L
        if (!isGetter && code != null && code != 0L) return "R:ERROR:12 Controller returned $code"
        if (isGetter && r.args.isEmpty() && (code == null || code < 0)) return "R:ERROR:12 Controller returned ${r.result}"
        val value = if (!isGetter) null else raw?.toDoubleOrNull()?.let {
            if (tr.fixedPoint) String.format(Locale.US, "%.3f", it / 1000.0) else it.toLong().toString()
        }
        return tr.hostReply(value)
    }

    /** Safe to call from any thread, any number of times. */
    override fun close() {
        val sock = socket
        socket = null
        output = null
        disconnected.complete(VantageException("Closed"))
        signedIn.completeExceptionally(VantageException("Closed"))
        pending.values.forEach { it.completeExceptionally(VantageException("Closed")) }
        runCatching { sock?.close() }
        reader?.cancel()
    }
}
