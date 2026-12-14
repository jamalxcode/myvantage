package com.vantagecontrol.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test fun unknownLongMessageFallsBackToType() {
        val raw = java.io.IOException("x".repeat(200))
        assertEquals("Network error with h:1 (IOException)", friendlyError(raw, "h", 1).message)
    }
}
