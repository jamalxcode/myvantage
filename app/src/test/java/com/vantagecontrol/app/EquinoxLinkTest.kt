package com.vantagecontrol.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InputStream
import java.util.Collections

class EquinoxLinkTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @After fun tearDown() { scope.cancel() }

    // ---- Protocol ----

    @Test fun challengeMatchesReference() {
        // Reference values computed independently (Python: AES-128-CBC decrypt + HMAC-SHA1).
        assertEquals("CEE7458F854009E0C434F5A35E3A8571A957D2F0",
            EquinoxProtocol.toHex(EquinoxProtocol.challengeResponse(ByteArray(20) { it.toByte() }, "1234")))
        assertEquals("A620D7CE505310D9C4AD92C5A77B73A6DB50C822",
            EquinoxProtocol.toHex(EquinoxProtocol.challengeResponse(
                EquinoxProtocol.hex("A1B2C3D4E5F60718293A4B5C6D7E8F9011223344"), "MyHouse2026")))
        assertEquals("DA0F4E30DFC141C7A5B6095FB58F27588A25E147",
            EquinoxProtocol.toHex(EquinoxProtocol.challengeResponse(ByteArray(20) { it.toByte() }, "")))
    }

    @Test fun formatsMessages() {
        assertEquals("<0:123-7:Load.0(50000)>", EquinoxProtocol.command(123, 7, "Load", "0", listOf("50000")))
        assertEquals("<0:0:0.1(4242)>", EquinoxProtocol.alert(0, "0", "1", listOf("4242")))
        val m = EquinoxProtocol.parse("<0:5-9:1.1([0011AA])>")!!
        assertEquals("<0:5-9:1.1([FF])=0>", EquinoxProtocol.reply(m, listOf("[FF]")))
        assertEquals("50000", EquinoxProtocol.fixed(50.0))
        assertEquals("21500", EquinoxProtocol.fixed(21.5))
    }

    @Test fun parsesCommandsRepliesAndAlerts() {
        val c = EquinoxProtocol.parse("<0:12-34:Load.3221225473()>")!!
        assertEquals(12L, c.dest); assertEquals(34L, c.seq); assertEquals("Load", c.iface)
        assertEquals("3221225473", c.method); assertTrue(c.args.isEmpty()); assertNull(c.result)

        val r = EquinoxProtocol.parse("< 0 : 12 - 34 : 5.#C0000001 ( 50000 , [0A0B] ) = -3:7 >")!!
        assertEquals("#C0000001", r.method); assertEquals(listOf("50000", "[0A0B]"), r.args)
        assertEquals(-3L, EquinoxProtocol.resultCode(r)); assertTrue(r.isReply)

        val a = EquinoxProtocol.parse("<0:0:0.1(77)>")!!
        assertNull(a.seq); assertEquals(listOf("77"), a.args)

        val nested = EquinoxProtocol.parse("<0:1-2:3.4({1,2},[AB],\"x,y\")=0>")!!
        assertEquals(listOf("{1,2}", "[AB]", "\"x,y\""), nested.args)

        assertNull(EquinoxProtocol.parse("<1:2-3:4.5()>")) // version must be 0
        assertNull(EquinoxProtocol.parse("garbage"))
        assertTrue(EquinoxProtocol.parseBytes("[0a1B]")!!.contentEquals(byteArrayOf(0x0a, 0x1b)))
        assertNull(EquinoxProtocol.parseBytes("[ABC]"))
    }

    @Test fun translatesHostCommands() {
        fun tr(s: String) = translateHostCommand(s)!!
        tr("LOAD 12 50.0").let { assertEquals(12L, it.dest); assertEquals("Load", it.iface); assertEquals(0L, it.method); assertEquals(listOf("50000"), it.args) }
        tr("GETLOAD 12").let { assertEquals(0xC0000001L, it.method); assertTrue(it.fixedPoint) }
        tr("INVOKE 7 Blind.Close").let { assertEquals("Blind", it.iface); assertEquals(1L, it.method); assertTrue(it.args.isEmpty()) }
        tr("INVOKE 9 Task.Start").let { assertEquals(0L, it.method); assertEquals(listOf("9", "0", "0", "0"), it.args) }
        tr("INVOKE 3 Thermostat.SetHeatSetPoint 21.500").let { assertEquals(3L, it.method); assertEquals(listOf("21500"), it.args) }
        tr("INVOKE 3 Thermostat.SetOperationMode 1").let { assertEquals(7L, it.method); assertEquals(listOf("1"), it.args) }
        tr("INVOKE 3 Thermostat.GetIndoorTemperature").let { assertEquals(0xC0000000L, it.method); assertTrue(it.fixedPoint) }
        tr("INVOKE 3 Thermostat.GetOperationMode").let { assertEquals(0xC0000006L, it.method); assertTrue(!it.fixedPoint) }
        assertNull(translateHostCommand("GETTHERMTEMP 3 INDOOR"))
        assertNull(translateHostCommand("INVOKE 3 Fan.SetSpeed 2"))
    }

    // ---- Link against a simulated controller ----

    /** Reads one "<...>" envelope from the client. */
    private fun InputStream.envelope(): String? {
        val sb = StringBuilder()
        var started = false
        while (true) {
            val b = read()
            if (b < 0) return null
            if (!started) { if (b == '<'.code) { started = true; sb.append('<') }; continue }
            sb.append(b.toChar())
            if (b == '>'.code && sb[sb.length - 2] != '\\') return sb.toString()
        }
    }

    private val CHALLENGE = ByteArray(20) { (it * 7).toByte() }

    /**
     * A controller that signs the phone in the way the Equinox app's code expects: find, challenge,
     * authenticationResult, setId, then answers the license request and a few device calls.
     */
    private fun controller(
        passcode: String,
        received: MutableList<String> = Collections.synchronizedList(mutableListOf()),
        startWithFind: Boolean = true,
    ) = FakeController { c ->
        val inp = c.socket.getInputStream()
        fun next(): String = inp.envelope() ?: throw java.io.EOFException()
        fun expectAnnounce() {
            var m: BusMessage
            do { val e = next(); received += e; m = EquinoxProtocol.parse(e)!! } while (!(m.seq == null && m.iface == "0" && m.method == "1"))
        }
        /** Next message that is a reply to our call [method] on the Client interface (skips lookups, alerts). */
        fun replyTo(method: String): BusMessage {
            while (true) {
                val m = EquinoxProtocol.parse(next().also { received += it }) ?: continue
                if (m.isReply && m.iface == "1" && m.method == method) return m
            }
        }
        if (startWithFind) c.send("<0:0-1:1.3()>")
        expectAnnounce()
        c.send("<0:0-2:1.1(${EquinoxProtocol.bytesArg(CHALLENGE)})>")
        val ans = replyTo("1")
        val ok = EquinoxProtocol.parseBytes(ans.args[0])!!.contentEquals(EquinoxProtocol.challengeResponse(CHALLENGE, passcode))
        c.send("<0:0-3:1.11(${if (ok) 0 else 1})>")
        replyTo("11")
        if (!ok) { Thread.sleep(200); c.socket.close(); return@FakeController }
        c.send("<0:0-4:1.7(17)>")
        while (true) {
            val e = inp.envelope() ?: break
            received += e
            val m = EquinoxProtocol.parse(e) ?: continue
            if (m.isReply) continue
            when {
                m.iface == "0" && m.method == "7" -> { c.send(EquinoxProtocol.reply(m)); c.send("<0:0-5:1.12(1,1)>") }
                m.iface == "0" && m.method == "6" -> c.send(EquinoxProtocol.reply(m, result = -1)) // lookups: unknown
                m.iface == "Load" && m.method == "0" -> c.send(EquinoxProtocol.reply(m))
                m.iface == "Load" && m.method == "3221225473" -> c.send(EquinoxProtocol.reply(m, listOf("42500")))
                m.iface == "Blind" -> c.send(EquinoxProtocol.reply(m, result = if (m.dest == 666L) -7 else 0))
                m.iface == "Thermostat" && m.method == "3221225472" -> c.send(EquinoxProtocol.reply(m, emptyList(), 22750))
                m.iface == "Task" -> c.send(EquinoxProtocol.reply(m))
            }
        }
    }

    private fun link(port: Int, passcode: String, log: MutableList<String> = Collections.synchronizedList(mutableListOf())) =
        EquinoxLink("127.0.0.1", passcode, 4242, scope, { log += it }, port = port, signInTimeoutMs = 8_000,
            replyTimeoutMs = 3_000, quietSignInMs = 6_000)

    @Test fun signsInAndControls() = runBlocking {
        val got = Collections.synchronizedList(mutableListOf<String>())
        controller("1234", got).use { fc ->
            val l = link(fc.port, "1234")
            l.connect()
            run { val until = System.currentTimeMillis() + 3_000; while (l.busId != 17 && System.currentTimeMillis() < until) Thread.sleep(50) }
            assertEquals(17, l.busId) // sign-in finishes on acceptance; setId may follow
            // Announced with the serial number, and asked for a license after getting an id.
            assertTrue(got.any { it == "<0:0:0.1(4242)>" })
            Thread.sleep(300)
            assertTrue(got.any { Regex("<0:0-\\d+:0\\.7\\(1\\)>").matches(it) })

            assertEquals("R:LOAD 12 50.0", l.send("LOAD 12 50.0"))
            assertTrue(got.any { Regex("<0:12-\\d+:Load\\.0\\(50000\\)>").matches(it) })
            assertEquals("R:GETLOAD 12 42.500", l.send("GETLOAD 12"))
            assertEquals("R:INVOKE 3 22.750 Thermostat.GetIndoorTemperature", l.send("INVOKE 3 Thermostat.GetIndoorTemperature"))
            assertEquals("R:INVOKE 9 0 Task.Start", l.send("INVOKE 9 Task.Start"))
            assertTrue(got.any { Regex("<0:9-\\d+:Task\\.0\\(9,0,0,0\\)>").matches(it) })
            assertTrue(l.send("INVOKE 666 Blind.Open").startsWith("R:ERROR"))
            assertTrue(l.send("GETTHERMTEMP 3 INDOOR").startsWith("R:ERROR:8"))
            assertEquals("R:STATUS", l.send("STATUS LOAD"))
            l.close()
        }
    }

    @Test fun announcesItselfWhenTheControllerWaits() = runBlocking {
        val got = Collections.synchronizedList(mutableListOf<String>())
        controller("1234", got, startWithFind = false).use { fc ->
            val l = link(fc.port, "1234")
            l.connect()
            run { val until = System.currentTimeMillis() + 3_000; while (l.busId != 17 && System.currentTimeMillis() < until) Thread.sleep(50) }
            assertEquals(17, l.busId) // sign-in finishes on acceptance; setId may follow
            assertTrue(got.any { it == "<0:0:0.0(4242)>" })
            l.close()
        }
    }

    @Test fun wrongPasscodeIsALoginError() = runBlocking {
        controller("1234").use { fc ->
            val l = link(fc.port, "9999")
            try {
                l.connect()
                fail("expected a login error")
            } catch (e: LoginException) {
                assertNotNull(e.message)
            } finally {
                l.close()
            }
        }
    }

    /** A controller that answers lookups and commands but never asks for a passcode. */
    @Test fun worksWithoutSignIn() = runBlocking {
        val got = Collections.synchronizedList(mutableListOf<String>())
        FakeController { c ->
            val inp = c.socket.getInputStream()
            while (true) {
                val e = inp.envelope() ?: break
                got += e
                val m = EquinoxProtocol.parse(e) ?: continue
                if (m.isReply || m.seq == null) continue
                when {
                    m.iface == "0" && m.method == "6" ->
                        c.send(EquinoxProtocol.reply(m, result = if (m.args[0] == EquinoxProtocol.stringArg("Load")) 55 else -1))
                    m.iface == "55" -> c.send(EquinoxProtocol.reply(m))
                    else -> c.send(EquinoxProtocol.reply(m, result = -2))
                }
            }
        }.use { fc ->
            val logs = Collections.synchronizedList(mutableListOf<String>())
            val l = EquinoxLink("127.0.0.1", "", 4242, scope, { logs += it }, port = fc.port, quietSignInMs = 2_000, replyTimeoutMs = 3_000)
            l.connect()
            assertTrue(got.any { it.contains(":0.6(" + EquinoxProtocol.stringArg("Load") + ")") })
            assertTrue(logs.any { it.contains("without sign-in") })
            // Load was looked up as id 55: commands go by number.
            assertEquals("R:LOAD 12 25.0", l.send("LOAD 12 25.0"))
            assertTrue(got.any { Regex("<0:12-\\d+:55\\.0\\(25000\\)>").matches(it) })
            // Blind wasn't found: by name, and this controller refuses it.
            assertTrue(l.send("INVOKE 7 Blind.Open").startsWith("R:ERROR"))
            l.close()
        }
    }

    /**
     * The sequence seen from the owner's real controller (v1.0.32 Console): challenge with sequence 0,
     * authenticationResult as a one-way alert, then getSerialNumber and getInfo with &-marked out-args,
     * and never a setId.
     */
    @Test fun realControllerSequence() = runBlocking {
        val got = Collections.synchronizedList(mutableListOf<String>())
        FakeController { c ->
            val inp = c.socket.getInputStream()
            /** Waits for the phone's reply to our Client call [method], answering its own commands meanwhile. */
            fun replyTo(method: String): BusMessage {
                while (true) {
                    val e = inp.envelope() ?: throw java.io.EOFException()
                    got += e
                    val m = EquinoxProtocol.parse(e) ?: continue
                    if (m.isReply && m.iface == "1" && m.method == method) return m
                    if (!m.isReply && m.seq != null) c.send(EquinoxProtocol.reply(m, result = if (m.iface == "Load") 0 else -1))
                }
            }
            c.send("<0:0-0:1.1(${EquinoxProtocol.bytesArg(CHALLENGE)})>")
            val ans = replyTo("1")
            val ok = EquinoxProtocol.parseBytes(ans.args[0])!!.contentEquals(EquinoxProtocol.challengeResponse(CHALLENGE, "1234"))
            c.send("<0:0:1.11(${if (ok) 0 else 1})>")
            c.send("<0:0-1:1.5()>"); replyTo("5")
            c.send("<0:0-2:1.4(&0,&0,&0)>"); replyTo("4")
            while (true) {
                val e = inp.envelope() ?: break
                got += e
                val m = EquinoxProtocol.parse(e) ?: continue
                if (m.isReply || m.seq == null) continue
                c.send(EquinoxProtocol.reply(m, result = if (m.iface == "Load") 0 else -1))
            }
        }.use { fc ->
            val l = link(fc.port, "1234")
            l.connect()
            assertEquals("R:LOAD 5 100.0", l.send("LOAD 5 100.0"))
            assertTrue(got.any { it == "<0:0-1:1.5()=4242>" })
            assertTrue(got.any { it == "<0:0-2:1.4(&1,&6,&13)=0>" })
            assertTrue(got.none { it.startsWith("<0:0:1.11") }) // no reply to a one-way alert
            // License asked for after acceptance: give a slow machine up to 3 s.
            val license = Regex("<0:0-\\d+:0\\.7\\(1\\)>")
            val until = System.currentTimeMillis() + 3_000
            while (got.none { license.matches(it) } && System.currentTimeMillis() < until) Thread.sleep(20)
            assertTrue(got.any { license.matches(it) })
            l.close()
        }
    }

    @Test fun stringArgsEndWithZero() {
        assertEquals("[4C6F616400]", EquinoxProtocol.stringArg("Load"))
    }

    @Test fun silentControllerTimesOut() = runBlocking {
        FakeController { c -> while (c.socket.getInputStream().read() >= 0) { /* never answers */ } }.use { fc ->
            val l = EquinoxLink("127.0.0.1", "1234", 4242, scope, {}, port = fc.port, signInTimeoutMs = 4_500, quietSignInMs = 2_000)
            try {
                l.connect()
                fail("expected a timeout")
            } catch (e: LoginException) {
                fail("not a login problem")
            } catch (e: VantageException) {
                assertTrue(e.message!!.contains("sent nothing back"))
            } finally {
                l.close()
            }
        }
    }
}
