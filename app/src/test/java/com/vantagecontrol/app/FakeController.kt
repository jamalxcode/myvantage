package com.vantagecontrol.app

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** A scripted stand-in for one controller service: accepts connections and runs [handler] on each. */
class FakeController(private val handler: (Conn) -> Unit) : AutoCloseable {
    class Conn(val socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val writer = PrintWriter(socket.getOutputStream(), true)
        fun readLine(): String? = reader.readLine()
        fun send(s: String) { writer.print(s); writer.flush() }
    }

    private val server = ServerSocket(0)
    val port: Int get() = server.localPort
    val received = java.util.Collections.synchronizedList(mutableListOf<String>())

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching { handler(Conn(s)) }
                }
            }
        }
    }

    override fun close() { runCatching { server.close() } }
}
