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

    private fun sysInfo(peers: String) = "<IIntrospection><GetSysInfo><return><SysInfo><MasterNumber>1</MasterNumber>" +
        "<SerialNumber>5607848</SerialNumber><Peers>$peers</Peers></SysInfo></return></GetSysInfo></IIntrospection>\n"

    private val getFilterLines = java.util.Collections.synchronizedList(mutableListOf<String>())

    /** Answers like a real controller: login, one page of objects, then an empty page. */
    private fun controller(loginOk: Boolean = true) = FakeController { c ->
        var pages = 0
        while (true) {
            val line = c.readLine() ?: break
            when {
                line.startsWith("<ILogin>") ->
                    c.send("<ILogin><Login><return>$loginOk</return></Login></ILogin>\n")
                line.contains("<GetSysInfo>") -> c.send(sysInfo(""))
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
        } catch (e: ConfigPortUnreachableException) {
            // A distinct type, so loading stops at once instead of timing out on every object type.
            assertTrue(e.message, e.message!!.contains("port $port doesn't answer (connection refused)") && e.message!!.contains("forward"))
        }
    }

    @Test fun credentialsAreXmlEscaped() = runBlocking {
        var loginLine = ""
        FakeController { c ->
            loginLine = c.readLine() ?: ""
            c.send("<ILogin><Login><return>true</return></Login></ILogin>\n")
            while (true) {
                val line = c.readLine() ?: break
                c.send(if (line.contains("<GetSysInfo>")) sysInfo("") else "<IConfiguration><OpenFilter><return>0</return></OpenFilter></IConfiguration>\n")
            }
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

    @Test fun peersAreParsed() {
        assertEquals(listOf(2, 4), ConfigClient.parsePeers(sysInfo("<App>2</App><Boot>3</Boot><App>4</App>")))
        assertEquals(emptyList<Int>(), ConfigClient.parsePeers(sysInfo("")))
        assertEquals(emptyList<Int>(), ConfigClient.parsePeers("<SysInfo><MasterNumber>1</MasterNumber></SysInfo>"))
    }

    @Test fun pageOfOnlyMalformedObjectsDoesNotEndTheListing() = runBlocking {
        var pages = 0
        FakeController { c ->
            while (true) {
                val line = c.readLine() ?: break
                when {
                    line.startsWith("<ILogin>") -> c.send("<ILogin><Login><return>true</return></Login></ILogin>\n")
                    line.contains("<GetSysInfo>") -> c.send(sysInfo(""))
                    line.contains("<OpenFilter>") -> c.send("<IConfiguration><OpenFilter><return>7</return></OpenFilter></IConfiguration>\n")
                    line.contains("<GetFilterResults>") -> c.send(when (pages++) {
                        0 -> "<IConfiguration><GetFilterResults><return><Object VID=\"12\"><Load VID=\"12\"><Name>Broken <b></Name></Load></Object></return></GetFilterResults></IConfiguration>\n"
                        1 -> "<IConfiguration><GetFilterResults><return><Object VID=\"13\"><Load VID=\"13\"><Name>Good</Name></Load></Object></return></GetFilterResults></IConfiguration>\n"
                        else -> "<IConfiguration><GetFilterResults><return></return></GetFilterResults></IConfiguration>\n"
                    })
                    line.contains("<CloseFilter>") -> c.send("<IConfiguration><CloseFilter><return>true</return></CloseFilter></IConfiguration>\n")
                }
            }
        }.use { fake ->
            ConfigClient(settings(fake.port)).use { cfg ->
                assertEquals(listOf(13), cfg.fetchObjects(listOf("Load")).map { it.vid })
            }
        }
    }

    private val peerOpens = java.util.concurrent.atomic.AtomicInteger()

    @Test fun failingPeerControllerKeepsTheOthersObjects() = runBlocking {
        FakeController { c ->
            while (true) {
                val line = c.readLine() ?: break
                val peer = line.startsWith("<?Master 2?>")
                var page = 0
                when {
                    line.startsWith("<ILogin>") -> c.send("<ILogin><Login><return>true</return></Login></ILogin>\n")
                    line.contains("<GetSysInfo>") -> c.send(sysInfo("<App>2</App>"))
                    // Controller 2 misbehaves: no filter handle.
                    line.contains("<OpenFilter>") -> {
                        if (peer) peerOpens.incrementAndGet()
                        c.send(if (peer) "<IConfiguration><OpenFilter><return></return></OpenFilter></IConfiguration>\n"
                            else "<IConfiguration><OpenFilter><return>7</return></OpenFilter></IConfiguration>\n")
                    }
                    line.contains("<GetFilterResults>") -> c.send(if (getFilterLines.size == 0)
                        "<IConfiguration><GetFilterResults><return><Object VID=\"10\"><Load VID=\"10\"><Name>L10</Name></Load></Object></return></GetFilterResults></IConfiguration>\n"
                        else "<IConfiguration><GetFilterResults><return></return></GetFilterResults></IConfiguration>\n").also { getFilterLines += line; page++ }
                    line.contains("<CloseFilter>") -> c.send("<IConfiguration><CloseFilter><return>true</return></CloseFilter></IConfiguration>\n")
                }
            }
        }.use { fake ->
            ConfigClient(settings(fake.port)).use { cfg ->
                assertEquals(listOf(10), cfg.fetchObjects(listOf("Load")).map { it.vid })
                // The failed controller isn't asked again for the next object type.
                peerOpens.set(0)
                cfg.fetchObjects(listOf("Task"))
                assertEquals(0, peerOpens.get())
            }
        }
    }

    @Test fun objectsAreFetchedFromEveryControllerWithoutDuplicates() = runBlocking {
        val sent = java.util.Collections.synchronizedList(mutableListOf<String>())
        FakeController { c ->
            val pages = mutableMapOf<String, Int>()
            while (true) {
                val line = c.readLine() ?: break
                sent += line
                val master = Regex("^<\\?Master (\\d+)\\?>").find(line)?.groupValues?.get(1) ?: "1"
                // A controller names itself at the top of its reply (aiovantage #369).
                val head = if (master == "1") "" else "<?Master $master?>\n"
                when {
                    line.startsWith("<ILogin>") -> c.send("<ILogin><Login><return>true</return></Login></ILogin>\n")
                    line.contains("<GetSysInfo>") -> c.send(sysInfo("<App>2</App><Boot>3</Boot>"))
                    line.contains("<OpenFilter>") -> c.send("$head<IConfiguration><OpenFilter><return>$master</return></OpenFilter></IConfiguration>\n")
                    line.contains("<GetFilterResults>") -> {
                        val n = pages.merge(master, 1, Int::plus)!!
                        val vids = if (n > 1) emptyList() else if (master == "1") listOf(10, 11) else listOf(11, 20)
                        val objs = vids.joinToString("") { """<Object VID="$it"><Load VID="$it"><Name>L$it m$master</Name></Load></Object>""" }
                        c.send("$head<IConfiguration><GetFilterResults><return>$objs</return></GetFilterResults></IConfiguration>\n")
                    }
                    line.contains("<CloseFilter>") -> c.send("$head<IConfiguration><CloseFilter><return>true</return></CloseFilter></IConfiguration>\n")
                }
            }
        }.use { fake ->
            ConfigClient(settings(fake.port)).use { cfg ->
                val objs = cfg.fetchObjects(listOf("Load"))
                assertEquals(listOf(10, 11, 20), objs.map { it.vid })
                assertEquals("L11 m1", objs[1].name) // shared object: first copy kept
                assertEquals(listOf(2), cfg.peers) // master 3 is still in its bootloader
                assertTrue(sent.any { it.startsWith("<?Master 2?><IConfiguration><OpenFilter>") })
                assertTrue(sent.none { it.startsWith("<?Master 3?>") })
            }
        }
    }

    @Test fun sysInfoHangUpWithoutCredentialsIsRetriedNotABadLogin() = runBlocking {
        // The command port already showed no login is needed; a hang-up here (e.g. no free connection)
        // must not stop the app with "requires a username and password".
        FakeController { c -> c.readLine(); c.socket.close() }.use { fake ->
            val e = runCatching {
                ConfigClient(settings(fake.port, user = "", pass = "")).use { it.fetchObjects(listOf("Load")) }
            }.exceptionOrNull()
            assertTrue("$e", e is VantageException && e !is LoginException)
        }
    }

    @Test fun sysInfoHangUpAfterLoginIsNotFatal() = runBlocking {
        val connections = java.util.concurrent.atomic.AtomicInteger()
        FakeController { c ->
            val first = connections.incrementAndGet() == 1
            var pages = 0
            while (true) {
                val line = c.readLine() ?: break
                when {
                    line.startsWith("<ILogin>") -> c.send("<ILogin><Login><return>true</return></Login></ILogin>\n")
                    line.contains("<GetSysInfo>") -> if (first) { c.socket.close(); break }
                    line.contains("<OpenFilter>") -> c.send("<IConfiguration><OpenFilter><return>7</return></OpenFilter></IConfiguration>\n")
                    line.contains("<GetFilterResults>") ->
                        c.send(if (pages++ == 0) page1 else "<IConfiguration><GetFilterResults><return></return></GetFilterResults></IConfiguration>\n")
                    line.contains("<CloseFilter>") -> c.send("<IConfiguration><CloseFilter><return>true</return></CloseFilter></IConfiguration>\n")
                }
            }
        }.use { fake ->
            ConfigClient(settings(fake.port)).use { cfg ->
                assertEquals(listOf(10, 11), cfg.fetchObjects(listOf("Load")).map { it.vid })
                assertEquals(2, connections.get()) // reconnected and logged in again, without asking again
            }
        }
    }
}
