package com.vantagecontrol.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CommandClientTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @After fun tearDown() { scope.cancel() }

    private fun settings(port: Int, user: String = "admin", pass: String = "secret") =
        ConnectionSettings("127.0.0.1", user, pass, useTls = false, configPort = port, commandPort = port)

    /** A host-command service that understands a few commands and pushes a status line. */
    private fun controller(requireLogin: Boolean = true, loginOk: Boolean = true, loginReply: String? = null) = FakeController { c ->
        var authed = !requireLogin
        while (true) {
            val line = c.readLine() ?: break
            val verb = line.substringBefore(' ')
            when {
                verb == "LOGIN" && loginReply != null -> c.send("$loginReply\r\n")
                verb == "LOGIN" -> if (loginOk) { authed = true; c.send("R:LOGIN SUCCESSFUL\r\n") } else c.send("R:ERROR:23 Login Failed\r\n")
                !authed -> c.send("R:ERROR:21 Login Required\r\n")
                verb == "VERSION" -> c.send("R:VERSION 3.6.0.7\r\n")
                verb == "GETLOAD" -> {
                    // Unsolicited status interleaved before the reply, as a busy controller does.
                    c.send("S:LOAD 99 25.000\r\n")
                    c.send("R:GETLOAD ${line.split(' ')[1]} 50.000\r\n")
                }
                verb == "LOAD" -> c.send("R:LOAD ${line.substringAfter(' ')}\r\n")
                verb == "SILENT" -> { /* never replies */ }
                verb == "INVOKE" -> {
                    val t = line.split(' ')
                    when (t[2]) {
                        // Older firmware: legacy reply verb, no method name.
                        "Load.SetLevel" -> c.send("R:LOAD ${t[1]} ${t[3]}\r\n")
                        "Blind.GetPosition" -> c.send("R:INVOKE ${t[1]} 42.000 Blind.GetPosition\r\n")
                        // Answers late, so the reply lands while the next INVOKE on the same object waits.
                        "Thermostat.GetHeatSetPoint" -> { Thread.sleep(400); c.send("R:INVOKE ${t[1]} 5.000 Thermostat.GetHeatSetPoint\r\n") }
                        "Thermostat.GetCoolSetPoint" -> { Thread.sleep(600); c.send("R:INVOKE ${t[1]} 25.000 Thermostat.GetCoolSetPoint\r\n") }
                        else -> c.send("R:INVOKE ${t[1]} 0 ${t[2]}\r\n")
                    }
                }
                // Answers GETLOAD late: the reply arrives only after the next command is sent.
                verb == "SLOWLOAD" -> { Thread.sleep(400); c.send("R:GETLOAD ${line.split(' ')[1]} 11.000\r\n") }
                verb == "BAD" -> c.send("R:ERROR:7 Invalid Object\r\n")
                // Errors only after a delay, so the error arrives while the next command waits.
                verb == "SLOWBAD" -> { Thread.sleep(400); c.send("R:ERROR:20 Object Offline\r\n") }
                verb == "DROP" -> { c.socket.close(); break }
                // A broken stream: two megabytes without a newline.
                verb == "FLOOD" -> c.send("S:" + "x".repeat(2 shl 20))
                else -> c.send("R:$verb\r\n")
            }
        }
    }

    @Test fun loginCommandsAndStatusEvents() = runBlocking {
        controller().use { fake ->
            val c = CommandClient(settings(fake.port), scope)
            c.connect()
            val event = scope.async { c.events.first { it.startsWith("S:LOAD") } }
            delay(50)
            assertEquals("R:GETLOAD 12 50.000", c.send("GETLOAD 12"))
            assertEquals("S:LOAD 99 25.000", withTimeout(2_000) { event.await() })
            assertEquals("R:LOAD 12 75.0", c.send("LOAD 12 75.0"))
            c.close()
        }
    }

    @Test fun wrongPasswordIsLoginException() = runBlocking {
        controller(loginOk = false).use { fake ->
            try { CommandClient(settings(fake.port), scope).connect(); fail() } catch (e: LoginException) { }
        }
    }

    @Test fun loginErrorOtherThanCredentialsIsRetryable() = runBlocking {
        // e.g. a controller still starting up after a power cut: not a wrong password, so not a LoginException.
        controller(loginReply = "R:ERROR:16 Not Initialized").use { fake ->
            try {
                CommandClient(settings(fake.port), scope).connect(); fail()
            } catch (e: LoginException) {
                fail("must be retryable, got LoginException")
            } catch (e: VantageException) {
                assertTrue(e.message!!, e.message!!.contains("not initialized"))
            }
        }
    }

    @Test fun loginRequiredWithoutCredentialsIsLoginException() = runBlocking {
        controller(requireLogin = true).use { fake ->
            try {
                CommandClient(settings(fake.port, user = "", pass = ""), scope).connect(); fail()
            } catch (e: LoginException) { assertTrue(e.message!!.contains("requires")) }
        }
    }

    @Test fun noLoginNeededWorksWithoutCredentials() = runBlocking {
        controller(requireLogin = false).use { fake ->
            val c = CommandClient(settings(fake.port, user = "", pass = ""), scope)
            c.connect()
            assertEquals("R:GETLOAD 5 50.000", c.send("GETLOAD 5"))
            c.close()
        }
    }

    @Test fun errorRepliesAreReturnedAndDescribed() = runBlocking {
        controller().use { fake ->
            val c = CommandClient(settings(fake.port), scope); c.connect()
            val r = c.send("BAD 1")
            assertEquals(7, commandErrorCode(r))
            assertEquals("Controller: invalid object", describeCommandError(r))
            c.close()
        }
    }

    @Test fun timeoutDoesNotBreakLaterCommands() = runBlocking {
        controller().use { fake ->
            val c = CommandClient(settings(fake.port), scope, replyTimeoutMs = 300); c.connect()
            // NoReplyException: sent, so the app must not blindly send it again.
            try { c.send("SILENT"); fail() } catch (e: NoReplyException) { assertTrue(e.message!!.contains("No reply")) }
            assertEquals("R:GETLOAD 3 50.000", c.send("GETLOAD 3"))
            c.close()
        }
    }

    @Test fun droppedConnectionFailsFastAndSignals() = runBlocking {
        controller().use { fake ->
            val c = CommandClient(settings(fake.port), scope); c.connect()
            val start = System.currentTimeMillis()
            try { c.send("DROP"); fail() } catch (e: Exception) { /* closed */ }
            assertTrue("should fail well before the 10s timeout", System.currentTimeMillis() - start < 3_000)
            withTimeout(2_000) { c.disconnected.await() }
            assertFalse(c.isOpen)
            // NotSentException: nothing went out, so it's safe to send again after reconnecting.
            try { c.send("GETLOAD 1"); fail() } catch (e: NotSentException) { assertTrue(e.message!!.contains("Not connected")) }
        }
    }

    @Test fun silenceTriggersReadTimeout() = runBlocking {
        controller().use { fake ->
            val c = CommandClient(settings(fake.port), scope, readTimeoutMs = 500); c.connect()
            val cause = withTimeout(3_000) { c.disconnected.await() }
            assertTrue(cause.message!!.contains("No data"))
        }
    }

    @Test fun closeUnblocksPendingSend() = runBlocking {
        controller().use { fake ->
            val c = CommandClient(settings(fake.port), scope); c.connect()
            val pending = scope.async { runCatching { c.send("SILENT") } }
            delay(200)
            c.close()
            val r = withTimeout(2_000) { pending.await() }
            assertTrue(r.isFailure)
        }
    }

    @Test fun newlinesCannotInjectCommands() = runBlocking {
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        FakeController { c ->
            while (true) {
                val l = c.readLine() ?: break
                seen += l
                c.send("R:${l.substringBefore(' ')}\r\n")
            }
        }.use { fake ->
            val c = CommandClient(settings(fake.port, user = "", pass = ""), scope); c.connect()
            c.send("LOAD 1 100\nLOAD 2 100")
            delay(100)
            assertEquals(listOf("VERSION", "LOAD 1 100 LOAD 2 100"), seen.toList())
            c.close()
        }
    }

    @Test fun passwordQuoting() {
        assertEquals("\"pa\"\"ss word\"", CommandClient.quote("pa\"ss word"))
    }

    @Test fun lateReplyIsNotTakenAsAnswerToTheNextCommand() = runBlocking {
        controller().use { fake ->
            val c = CommandClient(settings(fake.port), scope, replyTimeoutMs = 200); c.connect()
            // Sent as SLOWLOAD so the fake answers late, but awaited as a GETLOAD for object 1.
            try { c.send("SLOWLOAD 1"); fail() } catch (e: VantageException) { }
            // The late "R:GETLOAD 1 ..." arrives while we wait for object 2's reply; it must be ignored.
            assertEquals("R:GETLOAD 2 50.000", c.send("GETLOAD 2", timeoutMs = 2_000))
            c.close()
        }
    }

    @Test fun invokeAcceptsLegacyReplyVerb() = runBlocking {
        controller().use { fake ->
            val c = CommandClient(settings(fake.port), scope, replyTimeoutMs = 1_000); c.connect()
            assertEquals("R:LOAD 20 50.0", c.send("INVOKE 20 Load.SetLevel 50.0"))
            assertEquals("R:INVOKE 30 42.000 Blind.GetPosition", c.send("INVOKE 30 Blind.GetPosition"))
            assertEquals("R:INVOKE 30 0 Blind.Open", c.send("INVOKE 30 Blind.Open"))
            c.close()
        }
    }

    @Test fun lateInvokeReplyForAnotherMethodIsIgnored() = runBlocking {
        controller().use { fake ->
            val c = CommandClient(settings(fake.port), scope, replyTimeoutMs = 200); c.connect()
            try { c.send("INVOKE 50 Thermostat.GetHeatSetPoint"); fail() } catch (e: VantageException) { }
            // The late heat set point reply (same object, other method) must not answer this one.
            assertEquals("R:INVOKE 50 25.000 Thermostat.GetCoolSetPoint",
                c.send("INVOKE 50 Thermostat.GetCoolSetPoint", timeoutMs = 2_000))
            c.close()
        }
    }

    @Test fun lateErrorIsNotTakenAsAnswerToTheNextCommand() = runBlocking {
        controller().use { fake ->
            val c = CommandClient(settings(fake.port), scope, replyTimeoutMs = 200); c.connect()
            try { c.send("SLOWBAD 1"); fail() } catch (e: VantageException) { }
            // The fake handles commands in order: SLOWBAD's R:ERROR arrives first, while GETLOAD waits.
            // It belongs to the timed-out command, so GETLOAD must get its own reply.
            assertEquals("R:GETLOAD 2 50.000", c.send("GETLOAD 2", timeoutMs = 2_000))
            c.close()
        }
    }

    @Test fun backgroundReadsLetUserCommandsGoFirst() = runBlocking {
        controller().use { fake ->
            val c = CommandClient(settings(fake.port), scope); c.connect()
            val order = java.util.Collections.synchronizedList(mutableListOf<String>())
            // Two polling loops, each sending slow reads one after another (400 ms per reply).
            val pollers = (1..2).map { n ->
                scope.async { repeat(3) { c.send("INVOKE $n Thermostat.GetHeatSetPoint", background = true); order += "bg$n" } }
            }
            delay(100)
            c.send("GETLOAD 5"); order += "user"
            pollers.forEach { it.await() }
            // Only the read already in progress when the user tapped goes first; without priority the
            // other poller's read, already queued, would go first too.
            assertTrue("user command waited too long: $order", order.indexOf("user") <= 1)
            assertEquals(7, order.size)
            c.close()
        }
    }

    @Test fun endlessLineEndsTheConnectionInsteadOfFillingMemory() = runBlocking {
        controller().use { fake ->
            val c = CommandClient(settings(fake.port), scope, replyTimeoutMs = 5_000); c.connect()
            runCatching { c.send("FLOOD") }
            val cause = withTimeout(5_000) { c.disconnected.await() }
            assertTrue("${cause.message}", cause.message!!.contains("too large"))
        }
    }

    @Test fun lateRepliesStillCountAsSignsOfLife() = runBlocking {
        controller().use { fake ->
            val c = CommandClient(settings(fake.port), scope); c.connect()
            val before = nowMs()
            // Times out on our side, but the late reply (400 ms) shows the link is alive.
            try { c.send("INVOKE 1 Thermostat.GetHeatSetPoint", timeoutMs = 100); fail() } catch (e: NoReplyException) {}
            delay(700)
            assertTrue(c.lastReceivedMs >= before)
            c.close()
        }
    }

    @Test fun controllerHangingUpAtOnceIsExplained() = runBlocking {
        // Like a controller that has no free connection slots: accepts, then closes straight away.
        FakeController { c -> c.socket.close() }.use { fake ->
            val c = CommandClient(settings(fake.port), scope)
            val e = runCatching { c.connect() }.exceptionOrNull()
            assertTrue("$e", e is VantageException && e !is LoginException && e.message!!.contains("hung up"))
            c.close()
        }
    }

    @Test fun controllerResettingAtOnceIsExplained() = runBlocking {
        // Same, but the controller resets the connection (RST) instead of closing it cleanly.
        FakeController { c -> c.socket.setSoLinger(true, 0); c.socket.close() }.use { fake ->
            val c = CommandClient(settings(fake.port), scope)
            val e = runCatching { c.connect() }.exceptionOrNull()
            assertTrue("$e", e is VantageException && e !is LoginException && e.message!!.contains("hung up"))
            c.close()
        }
    }
}
