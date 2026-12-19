package com.vantagecontrol.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HelpersTest {
    @Test fun normalizeHostStripsSchemePortAndPath() {
        assertEquals("192.168.1.2", normalizeHost(" 192.168.1.2 "))
        assertEquals("192.168.1.2", normalizeHost("https://192.168.1.2:3010/foo"))
        assertEquals("vantage.local", normalizeHost("vantage.local:2001"))
        assertEquals("fe80::1", normalizeHost("fe80::1"))
        assertEquals("fe80::1", normalizeHost("[fe80::1]:3010"))
        assertEquals("", normalizeHost("   "))
    }

    @Test fun errorCodes() {
        assertEquals(21, commandErrorCode("R:ERROR:21 GETLOAD"))
        assertEquals(-1, commandErrorCode("R:ERROR"))
        assertNull(commandErrorCode("R:GETLOAD 1 2"))
        assertEquals("Controller: object is offline", describeCommandError("R:ERROR:20 LOAD 5 100"))
        assertEquals("Controller error 99", describeCommandError("R:ERROR:99 X"))
    }

    @Test fun settingsToStringHidesPassword() {
        assertFalse(ConnectionSettings("h", "u", "hunter2").toString().contains("hunter2"))
    }
}

class FriendlyErrorTest {
    @Test fun androidStyleRefusalIsShortened() {
        val raw = java.net.ConnectException("failed to connect to /10.0.2.2 (port 3010) from /10.0.2.16 (port 40900) after 5000ms: isConnected failed: ECONNREFUSED (Connection refused)")
        assertEquals("Can't connect to 10.0.2.2:3010 (connection refused)", friendlyError(raw, "10.0.2.2", 3010).message)
    }

    @Test fun androidStyleTimeoutIsShortened() {
        val raw = java.net.SocketTimeoutException("failed to connect to /203.0.113.5 (port 3001) from /10.0.2.16 (port 40900) after 15000ms")
        assertEquals("Timed out talking to h:3001", friendlyError(raw, "h", 3001).message)
        assertEquals("timed out", socketReason(raw))
    }

    @Test fun onlyConfigPortOpenSaysWhichPortToForward() {
        // A server on the "config" port only, like a router forwarding 2001 but not 3001/3010.
        java.net.ServerSocket(0).use { cfg ->
            val closed = java.net.ServerSocket(0).let { val p = it.localPort; it.close(); p }
            val msg = try {
                detectTls("127.0.0.1", 2_000, tlsPort = closed, plainPort = closed, configPorts = listOf(cfg.localPort)); null
            } catch (e: VantageException) { e.message }
            assertTrue(msg!!, msg.contains("answers at 127.0.0.1 on port ${cfg.localPort}") && msg.contains("forward"))
        }
    }

    @Test fun plainIsUsedWhenTlsPortHangs() {
        // The TLS port accepts but never answers (handshake times out); plain works: Auto picks plain.
        java.net.ServerSocket(0).use { hang -> java.net.ServerSocket(0).use { plain ->
            val start = System.nanoTime()
            assertEquals(false, detectTls("127.0.0.1", 1_500, tlsPort = hang.localPort, plainPort = plain.localPort, configPorts = emptyList()))
            assertTrue((System.nanoTime() - start) / 1_000_000 < 4_000)
        } }
    }

    @Test fun nothingOpenSaysCheckAddress() {
        val closed = java.net.ServerSocket(0).let { val p = it.localPort; it.close(); p }
        val msg = try {
            detectTls("127.0.0.1", 2_000, tlsPort = closed, plainPort = closed, configPorts = listOf(closed)); null
        } catch (e: VantageException) { e.message }
        assertTrue(msg!!, msg.startsWith("Can't reach the controller") && msg.contains("connection refused"))
    }

    @Test fun ipv4AddressesAreTriedFirst() {
        val v6 = java.net.InetAddress.getByName("2001:db8::1")
        val v4a = java.net.InetAddress.getByName("192.0.2.1")
        val v4b = java.net.InetAddress.getByName("192.0.2.2")
        val v6b = java.net.InetAddress.getByName("2001:db8::2")
        assertEquals(listOf(v4a, v4b, v6), orderAddresses(listOf(v6, v4a, v6b, v4b)))
    }

    @Test fun unknownHostNameIsAFriendlyErrorNotAHang() {
        val start = System.currentTimeMillis()
        val e = runCatching { openSocket("no-such-host.invalid", 3010, tls = false, timeoutMs = 2_000) }.exceptionOrNull()
        assertTrue("$e", e is VantageException && (e.message!!.contains("Unknown host") || e.message!!.contains("DNS")))
        assertTrue(System.currentTimeMillis() - start < 5_000)
    }

    @Test fun hostNameIsResolvedAndConnected() {
        java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1")).use { srv ->
            openSocket("localhost", srv.localPort, tls = false, timeoutMs = 2_000).close()
        }
    }

    @Test fun unknownHostIsReadable() {
        assertEquals("unknown host: check the address", socketReason(java.net.UnknownHostException("10.0.2.210.0.2.2: No address associated with hostname")))
    }

    @Test fun unknownLongMessageFallsBackToType() {
        val raw = java.io.IOException("x".repeat(200))
        assertEquals("Network error with h:1 (IOException)", friendlyError(raw, "h", 1).message)
    }

    @Test fun thermostatValues() {
        assertEquals(2, parseEnum("Heat", MODE_NAMES))
        assertEquals(2, parseEnum("2", MODE_NAMES))
        assertEquals(3, parseEnum("AUTO", MODE_NAMES))
        assertEquals(null, parseEnum("9", MODE_NAMES))
        assertEquals(null, parseEnum("Unknown", MODE_NAMES))
        assertEquals(1, parseEnum("Cooling", STATUS_NAMES))
        val m = "Thermostat.GetIndoorTemperature"
        assertEquals("23.000", invokeResult("R:INVOKE 42 23.000 Thermostat.GetIndoorTemperature", 42, m))
        assertEquals(null, invokeResult("R:INVOKE 43 23.000 Thermostat.GetIndoorTemperature", 42, m))
        assertEquals(null, invokeResult("R:INVOKE 42 5.000 Thermostat.GetHeatSetPoint", 42, m))
        assertEquals(null, invokeResult("R:ERROR:4 Invalid parameter", 42, m))
        assertEquals("22.5", classicResult("R:GETTHERMTEMP 42 HEAT 22.5", 42))
        assertEquals("COOL", classicResult("R:GETTHERMOP 42 COOL", 42))
        assertEquals(null, classicResult("R:GETTHERMOP 7 COOL", 42))
        assertEquals(23f, parseTemp("23.000"))
        assertEquals(23.5f, parseTemp("23500")) // fixed-point form
        assertEquals(null, parseTemp("-273.000"))
        assertEquals(null, parseTemp("x"))
        assertEquals(1, parseFan("ON")); assertEquals(0, parseFan("AUTO")); assertEquals(1, parseFan("1"))
        assertEquals(null, parseFan("2"))
    }

    @Test fun thermostatChildTemperatureKeepsParentPosition() {
        val xml = """<GetFilterResults><return><Object VID="51"><Temperature VID="51"><Name>Heat</Name>""" +
            """<Parent Position="4">50</Parent></Temperature></Object></return></GetFilterResults>"""
        val o = ConfigClient.parseObjects(xml).single()
        assertEquals("50", o.fields["Parent"])
        assertEquals("4", o.fields["Parent.Position"])
    }
}

class CertPinTest {
    private class MemPins : CertPins {
        val map = HashMap<String, String>()
        override fun get(key: String) = map[key]
        override fun put(key: String, fingerprint: String) { map[key] = fingerprint }
    }

    @Test fun firstCertificateIsRemembered() {
        val pins = MemPins()
        checkPin(pins, "h", 3010, "aa11")
        assertEquals("aa11", pins.map["3010"])
        checkPin(pins, "h", 3010, "AA11") // same certificate, any case: accepted
    }

    @Test fun differentCertificateIsRefused() {
        val pins = MemPins()
        checkPin(pins, "h", 3010, "aa11")
        try {
            checkPin(pins, "h", 3010, "bb22")
            org.junit.Assert.fail("expected CertificateChangedException")
        } catch (e: CertificateChangedException) {
            assertEquals("aa11", pins.map["3010"]) // the remembered one is kept
        }
    }

    @Test fun eachPortHasItsOwnCertificate() {
        val pins = MemPins()
        checkPin(pins, "h", 2010, "aa11")
        checkPin(pins, "h", 3010, "bb22")
        assertEquals(2, pins.map.size)
    }

    @Test fun fingerprintIsSha256Hex() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", fingerprint(ByteArray(0)))
    }
}

class PendingPinsTest {
    private class MemPins : CertPins {
        val m = mutableMapOf<String, String>()
        override fun get(key: String) = m[key]
        override fun put(key: String, fingerprint: String) { m[key] = fingerprint }
    }

    @Test fun certificateIsRememberedOnlyAfterLogin() {
        val base = MemPins()
        val p = PendingPins(base)
        checkPin(p, "h", 3010, "aa")
        assertTrue("not stored before login", base.m.isEmpty())
        checkPin(p, "h", 3010, "aa") // same session: still checked against the pending one
        p.commit()
        assertEquals("aa", base.m["3010"])
        checkPin(p, "h", 2010, "bb") // after login, new ones are stored straight away
        assertEquals("bb", base.m["2010"])
    }

    @Test fun abandonedSessionLeavesNothingBehind() {
        val base = MemPins()
        checkPin(PendingPins(base), "h", 3010, "foreign")
        // The next session (e.g. the real controller) starts clean.
        checkPin(PendingPins(base), "h", 3010, "real")
        assertTrue(base.m.isEmpty())
    }
}

class RevertChangeTest {
    @Test fun onlyTheChangedFieldIsRestored() {
        val before = Climate(indoor = 22f, heat = 20f, mode = 1)
        val after = before.copy(heat = 21f)
        val now = after.copy(indoor = 22.5f) // the room temperature changed meanwhile
        assertEquals(now.copy(heat = 20f), revertChange(now, before, after))
    }

    @Test fun aNewerValueIsKept() {
        val before = Climate(mode = 1)
        val after = before.copy(mode = 2)
        val now = after.copy(mode = 3) // a status event set another mode since
        assertEquals(now, revertChange(now, before, after))
    }
}
