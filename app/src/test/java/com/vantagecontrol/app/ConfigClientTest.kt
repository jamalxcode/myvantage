package com.vantagecontrol.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ConfigClientTest {
    private fun settings(port: Int, user: String = "admin", pass: String = "secret") =
        ConnectionSettings("127.0.0.1", user, pass, useTls = false, configPort = port, commandPort = port)

    private val page1 = """
        <IConfiguration><GetFilterResults><return>
        <Object VID="10"><Load VID="10"><Name>Kitchen Pendants</Name><DName>Pendants</DName><Area>5</Area><LoadType>Incandescent</LoadType></Load></Object>
        <Object VID="11"><Load VID="11"><Name>Fan &amp; Light${'\u0001'}</Name><Area>5</Area><LoadType>High Voltage Relay</LoadType></Load></Object>
        <Object VID="12"><Load VID="12"><Name>Broken <b></Name></Load></Object>
        </return></GetFilterResults></IConfiguration>
    """.trimIndent() + "\n"

    private val getFilterLines = java.util.Collections.synchronizedList(mutableListOf<String>())

    /** Answers like a real controller: login, one page of objects, then an empty page. */
    private fun controller(loginOk: Boolean = true) = FakeController { c ->
        var pages = 0
        while (true) {
            val line = c.readLine() ?: break
            when {
                line.startsWith("<ILogin>") ->
                    c.send("<ILogin><Login><return>$loginOk</return></Login></ILogin>\n")
                line.contains("<OpenFilter>") ->
                    c.send("<IConfiguration><OpenFilter><return>7</return></OpenFilter></IConfiguration>\n")
                line.contains("<GetFilterResults>") -> {
                    getFilterLines += line
                    c.send(if (pages++ == 0) page1 else "<IConfiguration><GetFilterResults><return></return></GetFilterResults></IConfiguration>\n")
                }
                line.contains("<CloseFilter>") ->
                    c.send("<IConfiguration><CloseFilter><return>true</return></CloseFilter></IConfiguration>\n")
            }
        }
    }

    @Test fun fetchesPagesAndSkipsMalformedObjects() = runBlocking {
        controller().use { fake ->
            ConfigClient(settings(fake.port)).use { cfg ->
                val objs = cfg.fetchObjects(listOf("Load"))
                assertEquals(listOf(10, 11), objs.map { it.vid })
                assertEquals("Pendants", objs[0].name) // DName preferred
                assertEquals("Fan & Light", objs[1].name) // entity decoded, control char removed
                assertEquals(5, objs[0].areaVid)
                assertEquals("High Voltage Relay", objs[1].fields["LoadType"])
                // Same element order as aiovantage sends.
                assertTrue(getFilterLines[0], getFilterLines[0].contains(
                    "<call><hFilter>7</hFilter><Count>50</Count><WholeObject>true</WholeObject></call>"))
            }
        }
    }

    @Test fun clientCanBeReusedForSeveralFetches() = runBlocking {
        controller().use { fake ->
            ConfigClient(settings(fake.port)).use { cfg ->
                assertEquals(2, cfg.fetchObjects(listOf("Load")).size)
                // Second filter: the fake has run out of pages, so it returns nothing, without error.
                assertEquals(0, cfg.fetchObjects(listOf("Task")).size)
            }
        }
    }

    @Test fun badPasswordIsLoginException() = runBlocking {
        controller(loginOk = false).use { fake ->
            try {
                ConfigClient(settings(fake.port)).use { it.fetchObjects(listOf("Load")) }
                fail("expected LoginException")
            } catch (e: LoginException) { /* ok */ }
        }
    }

    @Test fun missingCredentialsWhenRequiredIsLoginException() = runBlocking {
        FakeController { c ->
            // Without a login, GetSysInfo answers with no <SysInfo>.
            while (c.readLine() != null) c.send("<IIntrospection><GetSysInfo><return></return></GetSysInfo></IIntrospection>\n")
        }.use { fake ->
            try {
                ConfigClient(settings(fake.port, user = "", pass = "")).use { it.fetchObjects(listOf("Load")) }
                fail("expected LoginException")
            } catch (e: LoginException) {
                assertTrue(e.message!!.contains("requires"))
            }
        }
    }

    @Test fun connectionDroppedMidReplyIsVantageException() = runBlocking {
        FakeController { c ->
            c.readLine(); c.send("<ILogin><Login><return>true</return></Login></ILogin>\n")
            c.readLine(); c.send("<IConfiguration><OpenFi"); c.socket.close()
        }.use { fake ->
            try {
                ConfigClient(settings(fake.port)).use { it.fetchObjects(listOf("Load")) }
                fail("expected VantageException")
            } catch (e: VantageException) {
                assertTrue(e !is LoginException)
            }
        }
    }

    @Test fun silentControllerTimesOut() = runBlocking {
        FakeController { c -> while (c.readLine() != null) { /* never answer */ } }.use { fake ->
            val start = System.currentTimeMillis()
            try {
                ConfigClient(settings(fake.port), readTimeoutMs = 500).use { it.fetchObjects(listOf("Load")) }
                fail("expected timeout")
            } catch (e: VantageException) {
                assertTrue(e.message!!.contains("Timed out"))
            }
            assertTrue(System.currentTimeMillis() - start < 5_000)
        }
    }

    @Test fun unreachableHostIsFriendlyError() = runBlocking {
        val port = java.net.ServerSocket(0).use { it.localPort } // closed now: connection refused
        try {
            ConfigClient(settings(port)).use { it.fetchObjects(listOf("Load")) }
            fail("expected VantageException")
        } catch (e: VantageException) {
            assertTrue(e.message, e.message!!.contains("Can't connect"))
        }
    }

    @Test fun credentialsAreXmlEscaped() = runBlocking {
        var loginLine = ""
        FakeController { c ->
            loginLine = c.readLine() ?: ""
            c.send("<ILogin><Login><return>true</return></Login></ILogin>\n")
            while (c.readLine() != null) c.send("<IConfiguration><OpenFilter><return>0</return></OpenFilter></IConfiguration>\n")
        }.use { fake ->
            runCatching { ConfigClient(settings(fake.port, pass = "a<b>&\"c")).use { it.fetchObjects(listOf("Load")) } }
            assertTrue(loginLine, loginLine.contains("<Password>a&lt;b&gt;&amp;&quot;c</Password>"))
        }
    }

    @Test fun noLoginControllerWorksWithoutCredentials() = runBlocking {
        FakeController { c ->
            var pages = 0
            while (true) {
                val line = c.readLine() ?: break
                when {
                    line.startsWith("<IIntrospection>") ->
                        c.send("<IIntrospection><GetSysInfo><return><SysInfo><MasterNumber>1</MasterNumber></SysInfo></return></GetSysInfo></IIntrospection>\n")
                    line.contains("<OpenFilter>") ->
                        c.send("<IConfiguration><OpenFilter><return>3</return></OpenFilter></IConfiguration>\n")
                    line.contains("<GetFilterResults>") -> c.send(
                        if (pages++ == 0) "<IConfiguration><GetFilterResults><return><Object VID=\"1\"><Area VID=\"1\"><Name>Hall</Name></Area></Object></return></GetFilterResults></IConfiguration>\n"
                        else "<IConfiguration><GetFilterResults><return/></GetFilterResults></IConfiguration>\n",
                    )
                    else -> c.send("<IConfiguration><CloseFilter><return>true</return></CloseFilter></IConfiguration>\n")
                }
            }
        }.use { fake ->
            ConfigClient(settings(fake.port, user = "", pass = "")).use { cfg ->
                assertEquals(listOf("Hall"), cfg.fetchObjects(listOf("Area")).map { it.name })
            }
        }
    }

    @Test fun rejectedRequestIsNotMistakenForMissingLogin() = runBlocking {
        FakeController { c ->
            while (true) {
                val line = c.readLine() ?: break
                if (line.startsWith("<IIntrospection>"))
                    c.send("<IIntrospection><GetSysInfo><return><SysInfo/></return></GetSysInfo></IIntrospection>\n")
                else c.send("<IConfiguration><OpenFilter></OpenFilter></IConfiguration>\n")
            }
        }.use { fake ->
            try {
                ConfigClient(settings(fake.port, user = "", pass = "")).use { it.fetchObjects(listOf("Bogus")) }
                fail("expected VantageException")
            } catch (e: VantageException) {
                assertTrue("must not stop the app as a login problem", e !is LoginException)
            }
        }
    }

    @Test fun closedClientNeverReconnects() = runBlocking {
        controller().use { fake ->
            val cfg = ConfigClient(settings(fake.port))
            cfg.close()
            try { cfg.fetchObjects(listOf("Load")); fail("expected VantageException") } catch (e: VantageException) { }
        }
    }
}
