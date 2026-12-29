package com.rimaturus.screenshare

import org.conscrypt.Conscrypt
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

class NotPairedException(cause: Throwable) : IOException("non abbinato", cause)

/**
 * Collegamento ad adbd su questo stesso telefono (protocollo ADB con TLS, quello del debug wireless).
 * Un pacchetto è confermato solo quando viene letto: se chi legge rallenta, rallenta anche chi scrive.
 */
class AdbLink(port: Int, private val key: PrivateKey, private val certificate: X509Certificate) : Closeable {
    private class Message(val command: Int, val arg0: Int, val arg1: Int, val data: ByteArray)

    private var socket = Socket()
    private var input: DataInputStream
    private var output: OutputStream
    private val writing = Any()
    private val nextId = AtomicInteger()
    private val streams = ConcurrentHashMap<Int, Stream>()
    @Volatile var isOpen = true
        private set

    init {
        try {
            socket.connect(InetSocketAddress("127.0.0.1", port), 3000)
            socket.tcpNoDelay = true
            socket.soTimeout = TIMEOUT_MS
            input = DataInputStream(socket.getInputStream())
            output = socket.getOutputStream()
            send(CNXN, VERSION, MAX_DATA, "host::\u0000".toByteArray())
            var answer = receive()
            if (answer.command == STLS) {
                send(STLS, VERSION_TLS, 0, ByteArray(0))
                val tls = tls().socketFactory.createSocket(socket, "127.0.0.1", port, true) as SSLSocket
                try {
                    tls.startHandshake()
                    socket = tls
                    input = DataInputStream(tls.inputStream.buffered(1 shl 16))
                    output = tls.outputStream
                    answer = receive() // con TLS 1.3 il rifiuto della chiave arriva solo qui
                } catch (e: SSLException) {
                    throw NotPairedException(e)
                }
            }
            if (answer.command != CNXN) throw IOException("risposta inattesa da adbd: %x".format(answer.command))
            socket.soTimeout = 0
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
        thread(name = "AdbLink", isDaemon = true) { dispatch() }
    }

    fun open(service: String): Stream {
        val stream = Stream(nextId.incrementAndGet())
        streams[stream.id] = stream
        if (!isOpen) stream.closedByPeer()
        send(OPEN, stream.id, 0, "$service\u0000".toByteArray())
        try {
            stream.remote.get(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            streams.remove(stream.id)
            throw IOException("servizio non disponibile: ${service.take(40)}", (e as? ExecutionException)?.cause ?: e)
        }
        return stream
    }

    override fun close() {
        isOpen = false
        runCatching { socket.close() }
    }

    private fun dispatch() {
        try {
            while (isOpen) {
                val m = receive()
                val stream = streams[m.arg1] ?: continue
                when (m.command) {
                    OKAY -> { stream.remote.complete(m.arg0); stream.writable.release() }
                    WRTE -> stream.incoming.add(m.data)
                    CLSE -> { streams.remove(m.arg1); stream.closedByPeer() }
                }
            }
        } catch (e: IOException) {
            if (isOpen) Cast.log("adb: collegamento chiuso ($e)")
        } finally {
            close()
            streams.values.forEach { it.closedByPeer() }
            streams.clear()
        }
    }

    private fun send(command: Int, arg0: Int, arg1: Int, data: ByteArray) = synchronized(writing) {
        val packet = ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(command).putInt(arg0).putInt(arg1).putInt(data.size)
            .putInt(data.sumOf { it.toInt() and 255 }).putInt(command.inv()).put(data)
        output.write(packet.array())
        output.flush()
    }

    private fun receive(): Message {
        val header = ByteArray(24).also(input::readFully)
        val h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val command = h.getInt(0)
        val size = h.getInt(12)
        if (h.getInt(20) != command.inv() || size !in 0..MAX_DATA) throw IOException("pacchetto adb non valido")
        return Message(command, h.getInt(4), h.getInt(8), ByteArray(size).also(input::readFully))
    }

    inner class Stream internal constructor(internal val id: Int) : Closeable {
        internal val remote = CompletableFuture<Int>()
        internal val writable = Semaphore(0)
        internal val incoming = LinkedBlockingQueue<ByteArray>()
        @Volatile private var closed = false

        val input = object : InputStream() {
            private var chunk = ByteArray(0)
            private var position = 0

            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 255 }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (position == chunk.size) {
                    chunk = incoming.take()
                    position = 0
                    if (chunk === END) { chunk = ByteArray(0); incoming.add(END); return -1 }
                    if (!closed) runCatching { send(OKAY, id, remote.get(), ByteArray(0)) }
                }
                val n = minOf(len, chunk.size - position)
                chunk.copyInto(b, off, position, position + n)
                position += n
                return n
            }
        }

        val output = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()))

            override fun write(b: ByteArray, off: Int, len: Int) {
                writable.acquire()
                if (closed) { writable.release(); throw IOException("canale adb chiuso") }
                send(WRTE, id, remote.get(), b.copyOfRange(off, off + len))
            }
        }

        internal fun closedByPeer() {
            closed = true
            remote.completeExceptionally(IOException("rifiutato"))
            writable.release()
            incoming.add(END)
        }

        override fun close() {
            if (closed) return
            streams.remove(id)
            runCatching { send(CLSE, id, remote.get(), ByteArray(0)) }
            closedByPeer()
        }
    }

    private fun tls(): SSLContext = SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider()).apply {
        val keys = object : X509ExtendedKeyManager() {
            override fun chooseClientAlias(types: Array<String>, issuers: Array<Principal>?, s: Socket?) = "adb"
            override fun getClientAliases(type: String, issuers: Array<Principal>?) = arrayOf("adb")
            override fun getCertificateChain(alias: String) = arrayOf(certificate)
            override fun getPrivateKey(alias: String) = key
            override fun chooseServerAlias(type: String, issuers: Array<Principal>?, s: Socket?): String? = null
            override fun getServerAliases(type: String, issuers: Array<Principal>?): Array<String>? = null
        }
        // adbd usa un certificato generato al volo; è sempre 127.0.0.1, quindi è questo stesso telefono
        @Suppress("CustomX509TrustManager")
        val anyone = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, type: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, type: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        init(arrayOf(keys), arrayOf(anyone), null)
    }

    private companion object {
        const val TIMEOUT_MS = 8000
        const val VERSION = 0x01000001
        const val VERSION_TLS = 0x01000000
        const val MAX_DATA = 1 shl 18
        const val CNXN = 0x4e584e43
        const val STLS = 0x534c5453
        const val OPEN = 0x4e45504f
        const val OKAY = 0x59414b4f
        const val WRTE = 0x45545257
        const val CLSE = 0x45534c43
        val END = ByteArray(0)
    }
}
