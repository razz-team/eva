package com.razz.eva.uow.func

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.time.Duration
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** Stands between a client and Postgres, and records which statements the client sends when. */
class PostgresProxy(host: String, port: Int) : Closeable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val connections = CopyOnWriteArrayList<ProxiedConnection>()
    @Volatile private var delay = Duration.ZERO

    val port: Int = server.localPort

    init {
        thread(isDaemon = true) {
            while (true) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                val backend = Socket(host, port)
                listOf(client, backend).forEach { it.tcpNoDelay = true }
                val connection = ProxiedConnection()
                connections += connection
                pump(client, backend, connection::fromClient, onWrite = {})
                pump(backend, client, onRead = {}, connection::toClient)
            }
        }
    }

    /** What the client sends while [block] runs, on any connection, with everything that passes [oneWay] later. */
    suspend fun recording(oneWay: Duration, block: suspend () -> Unit): List<Request> {
        connections.forEach { it.restart() }
        delay = oneWay
        block()
        delay = Duration.ZERO
        return connections.flatMap { it.requests() }
    }

    override fun close() = server.close()

    private class Chunk(val bytes: ByteArray, val dueNanos: Long)

    private fun pump(from: Socket, to: Socket, onRead: (ByteArray) -> Unit, onWrite: (ByteArray) -> Unit) {
        val passing = LinkedBlockingQueue<Chunk>()
        thread(isDaemon = true) {
            val buffer = ByteArray(BUFFER_SIZE)
            runCatching {
                while (true) {
                    val read = from.getInputStream().read(buffer)
                    if (read < 0) break
                    val bytes = buffer.copyOf(read)
                    onRead(bytes)
                    passing += Chunk(bytes, System.nanoTime() + delay.toNanos())
                }
            }
            passing += Chunk(byteArrayOf(), 0)
        }
        thread(isDaemon = true) {
            generateSequence { passing.take().takeIf { it.bytes.isNotEmpty() } }.forEach { chunk ->
                Thread.sleep(Duration.ofNanos((chunk.dueNanos - System.nanoTime()).coerceAtLeast(0)))
                onWrite(chunk.bytes)
                runCatching { to.getOutputStream().write(chunk.bytes) }
            }
            runCatching { to.close() }
            runCatching { from.close() }
        }
    }

    private companion object {
        private const val BUFFER_SIZE = 65_536
    }
}

/** A request with the statements it runs or prepares. [roundTrip] is one more than that of the last answer seen. */
data class Request(val roundTrip: Int, val statements: List<String>)

// Reads the messages of the Postgres protocol, each a type, a length and a body. The client's messages have no type
// until it has started, and a request for SSL before that is answered with one bare byte.
private class ProxiedConnection {
    private val clientBytes = ByteArrayOutputStream()
    private val backendBytes = ByteArrayOutputStream()
    private val prepared = mutableMapOf<String, String>()
    private val unanswered = ArrayDeque<Int>()
    private val requests = mutableListOf<Request>()
    private val statements = mutableListOf<String>()
    private var started = false
    private var sslAsked = false
    private var answered = 0
    private var startedAt = 0

    @Synchronized fun restart() {
        startedAt = answered
        requests.clear()
    }

    @Synchronized fun requests(): List<Request> = requests.map { it.copy(roundTrip = it.roundTrip - startedAt) }

    @Synchronized fun fromClient(bytes: ByteArray) = messages(clientBytes, bytes) { type, body ->
        when (type) {
            STARTUP -> unanswered += answered + 1
            'P' -> {
                val (name, sql) = body.split('\u0000')
                prepared[name] = sql
                statements += "prepare $sql"
            }
            'B' -> statements += prepared.getValue(body.split('\u0000')[1])
            'Q' -> {
                statements += body.trimEnd('\u0000')
                send()
            }
            'S' -> send()
            else -> Unit
        }
    }

    private fun send() {
        unanswered += answered + 1
        requests += Request(answered + 1, statements.toList())
        statements.clear()
    }

    @Synchronized fun toClient(bytes: ByteArray) {
        val answer = if (sslAsked) bytes.drop(1).toByteArray() else bytes
        sslAsked = false
        messages(backendBytes, answer) { type, _ ->
            if (type == 'Z') answered = maxOf(answered, unanswered.poll())
        }
    }

    private fun messages(held: ByteArrayOutputStream, bytes: ByteArray, onMessage: (Char, String) -> Unit) {
        held.write(bytes)
        val buffer = ByteBuffer.wrap(held.toByteArray())
        generateSequence { nextMessage(buffer, typed = held === backendBytes || started) }.forEach { (type, body) ->
            onMessage(type, String(body, Charsets.ISO_8859_1))
        }
        held.reset()
        held.write(ByteArray(buffer.remaining()).also { buffer.get(it) })
    }

    // null, and nothing taken from [buffer], when the message has not arrived in full
    private fun nextMessage(buffer: ByteBuffer, typed: Boolean): Pair<Char, ByteArray>? {
        val lengthAt = if (typed) 1 else 0
        val arrived = buffer.remaining()
        val length = if (arrived < lengthAt + Int.SIZE_BYTES) null else buffer.getInt(buffer.position() + lengthAt)
        if (length == null || arrived < lengthAt + length) return null
        val type = if (typed) buffer.get().toInt().toChar() else STARTUP
        val body = ByteArray(buffer.getInt() - Int.SIZE_BYTES).also { buffer.get(it) }
        if (typed) return type to body
        sslAsked = ByteBuffer.wrap(body).getInt() == SSL_REQUEST
        started = !sslAsked
        return if (sslAsked) SSL_ASKED to body else type to body
    }

    private companion object {
        private const val STARTUP = '-'
        private const val SSL_ASKED = '?'
        private const val SSL_REQUEST = 80877103
    }
}
