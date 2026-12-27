package com.stavros.graham

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.ByteBuffer
import java.util.concurrent.BlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory as JavaxSocketFactory
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.java_websocket.WebSocketImpl
import org.java_websocket.client.WebSocketClient
import org.java_websocket.drafts.Draft
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.exceptions.WebsocketNotConnectedException
import org.java_websocket.framing.CloseFrame
import org.java_websocket.handshake.Handshakedata
import org.java_websocket.handshake.ServerHandshake

private const val CONNECT_TIMEOUT_MILLIS = 10_000
private const val HANDSHAKE_TIMEOUT_MILLIS = 10_000
private const val MAXIMUM_OUTBOUND_FRAMES = 64
private const val MAXIMUM_OUTBOUND_BYTES = 4L * 1024 * 1024
private const val CONNECTION_LOST_TIMEOUT_SECONDS = 10
private const val FRAME_OVERHEAD_BYTES = 14

private val abortExecutor: ExecutorService =
    Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "ColloquyAbort").apply { isDaemon = true }
    }

/**
 * A WebSocket connection through the maintained Java-WebSocket library.
 *
 * Java-WebSocket opens one connection per `connect()` call and never retries the handshake, so a
 * `503` with `Retry-After: 0` cannot be repeated the way OkHttp's RetryAndFollowUpInterceptor
 * does. It echoes a peer close, detects a dead peer with its ping/pong connection-lost timer and
 * validates the server hostname when TLS is used.
 *
 * The draft subclass only records the HTTP status line before Java-WebSocket rejects a non-101
 * response, because Java-WebSocket 1.6.1 throws the response away for rejected handshakes. The
 * library still parses and validates the whole handshake and all frames.
 *
 * [testSocketFactory] exists only for the synthetic plain-socket tests. The production path uses
 * [SecureSocketFactory], which connects with TLS, sets SNI and requires the default HTTPS
 * hostname verification.
 */
internal class JavaWebSocketColloquyTransport(
    private val testSocketFactory: JavaxSocketFactory? = null,
    private val maximumOutboundFrames: Int = MAXIMUM_OUTBOUND_FRAMES,
    private val maximumOutboundBytes: Long = MAXIMUM_OUTBOUND_BYTES,
    private val connectionLostTimeoutSeconds: Int = CONNECTION_LOST_TIMEOUT_SECONDS,
    private val createRawSocket: () -> Socket = { Socket() },
    private val sslSocketFactory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory,
) : ColloquyTransport {
    override fun open(
        request: ColloquyConnectionRequest,
        listener: ColloquyTransportListener,
    ): ColloquyTransportConnection = JavaWebSocketConnection(
        request = request,
        listener = listener,
        testSocketFactory = testSocketFactory,
        maximumOutboundFrames = maximumOutboundFrames,
        maximumOutboundBytes = maximumOutboundBytes,
        connectionLostTimeoutSeconds = connectionLostTimeoutSeconds,
        createRawSocket = createRawSocket,
        sslSocketFactory = sslSocketFactory,
    )
}

private class JavaWebSocketConnection(
    request: ColloquyConnectionRequest,
    private val listener: ColloquyTransportListener,
    private val testSocketFactory: JavaxSocketFactory?,
    private val maximumOutboundFrames: Int,
    private val maximumOutboundBytes: Long,
    private val connectionLostTimeoutSeconds: Int,
    private val createRawSocket: () -> Socket,
    private val sslSocketFactory: SSLSocketFactory,
) : ColloquyTransportConnection {
    private val lock = Any()
    private val rejectedHttpStatus = AtomicInteger(0)
    private var started = false
    private var stopped = false
    private var opened = false
    private var closingNotified = false
    private var failureReported = false
    private var closedNotified = false
    private var rawSocket: Socket? = null
    private var tlsSocket: Socket? = null

    private val client: WebSocketClient = object : WebSocketClient(
        URI(request.url),
        RejectedStatusDraft(rejectedHttpStatus),
        mapOf("Authorization" to request.authorizationHeader()),
        CONNECT_TIMEOUT_MILLIS,
    ) {
        init {
            setSocketFactory(createSocketFactory(request))
        }

        override fun onOpen(handshake: ServerHandshake) {
            handleOpen()
        }

        override fun onMessage(message: String) {
            if (!isStopped()) listener.onMessage(message)
        }

        override fun onMessage(bytes: ByteBuffer) {
            if (isStopped()) return
            val copy = ByteArray(bytes.remaining())
            bytes.get(copy)
            listener.onBinary(copy)
        }

        override fun onClosing(code: Int, reason: String, remote: Boolean) {
            val notify = synchronized(lock) {
                if (stopped || !opened || closingNotified || failureReported) {
                    false
                } else {
                    closingNotified = true
                    true
                }
            }
            if (notify) listener.onClosing(code, reason)
        }

        override fun onClose(code: Int, reason: String, remote: Boolean) {
            val action = synchronized(lock) {
                if (stopped) {
                    null
                } else if (!opened) {
                    if (failureReported) {
                        null
                    } else {
                        failureReported = true
                        Failure(rejectionStatus())
                    }
                } else if (failureReported) {
                    null
                } else if (closedNotified) {
                    null
                } else {
                    closedNotified = true
                    Closed(code, reason)
                }
            }
            when (action) {
                is Failure -> {
                    abortCurrentSocketAsync()
                    listener.onFailure(action.statusCode)
                }
                is Closed -> {
                    if (action.code == CloseFrame.ABNORMAL_CLOSE) {
                        abortCurrentSocketAsync()
                    }
                    listener.onClosed(action.code, action.reason)
                }
                null -> Unit
            }
        }

        override fun onError(exception: Exception) {
            var statusCode: Int? = null
            val notify = synchronized(lock) {
                if (stopped || failureReported) {
                    false
                } else {
                    failureReported = true
                    statusCode = if (opened) null else rejectionStatus()
                    true
                }
            }
            if (notify) {
                abortCurrentSocketAsync()
                listener.onFailure(statusCode)
            }
        }
    }

    override fun start() {
        synchronized(lock) {
            if (stopped || started) return
            started = true
        }
        client.setDaemon(true)
        client.setConnectionLostTimeout(connectionLostTimeoutSeconds)
        client.connect()
    }

    override fun sendText(text: String): Boolean {
        val payloadSize = text.toByteArray(Charsets.UTF_8).size
        return send(payloadSize) {
            client.send(text)
        }
    }

    override fun sendBinary(bytes: ByteArray): Boolean = send(bytes.size) {
        client.send(bytes)
    }

    override fun close() {
        revokeAndScheduleAbort()
    }

    override fun cancel() {
        revokeAndScheduleAbort()
    }

    override fun acknowledgeClose(code: Int, reason: String) {
        // Java-WebSocket's Draft_6455 echoes the peer's close code before onClosing is called.
    }

    private fun isStopped(): Boolean = synchronized(lock) { stopped }

    private fun handleOpen() {
        val abort = synchronized(lock) {
            if (stopped) {
                true
            } else {
                opened = true
                false
            }
        }
        if (abort) abortCurrentSocketAsync()
    }

    private fun rejectionStatus(): Int? = rejectedHttpStatus.get().takeIf { code -> code != 0 }

    private fun send(payloadSize: Int, action: () -> Unit): Boolean {
        synchronized(lock) {
            if (stopped || !opened || failureReported) return false
            if (!hasOutboundCapacity(payloadSize)) return false
            try {
                action()
                return true
            } catch (exception: WebsocketNotConnectedException) {
                return false
            }
        }
    }

    private fun hasOutboundCapacity(payloadSize: Int): Boolean {
        val queue = outboundQueue() ?: return true
        if (queue.size >= maximumOutboundFrames) return false
        var queuedBytes = 0L
        for (buffer in queue) {
            queuedBytes += buffer.remaining()
        }
        return queuedBytes + payloadSize + FRAME_OVERHEAD_BYTES <= maximumOutboundBytes
    }

    private fun createSocketFactory(request: ColloquyConnectionRequest): JavaxSocketFactory {
        if (testSocketFactory != null) {
            return CancellationAwareSocketFactory(
                delegate = testSocketFactory,
                isStopped = { isStopped() },
                trackSocket = { socket -> trackRawSocket(socket) },
            )
        }
        val uri = URI(request.url)
        val host = (uri.host ?: throw IllegalArgumentException("Colloquy address has no host"))
            .removePrefix("[")
            .removeSuffix("]")
        val port = if (uri.port == -1) 443 else uri.port
        return SecureSocketFactory(
            host = host,
            port = port,
            isStopped = { isStopped() },
            createRawSocket = createRawSocket,
            sslSocketFactory = sslSocketFactory,
            trackRawSocket = { socket -> trackRawSocket(socket) },
            trackTlsSocket = { socket -> trackTlsSocket(socket) },
        )
    }

    private fun trackRawSocket(socket: Socket): Boolean = synchronized(lock) {
        if (stopped) {
            false
        } else {
            rawSocket = socket
            true
        }
    }

    private fun trackTlsSocket(socket: Socket): Boolean = synchronized(lock) {
        if (stopped) {
            false
        } else {
            tlsSocket = socket
            true
        }
    }

    private fun revokeAndScheduleAbort() {
        val sockets: List<Socket>
        synchronized(lock) {
            if (stopped) return
            stopped = true
            outboundQueue()?.clear()
            sockets = currentSocketsLocked()
        }
        abortSocketAsync(sockets)
    }

    private fun abortCurrentSocketAsync() {
        val sockets = synchronized(lock) { currentSocketsLocked() }
        abortSocketAsync(sockets)
    }

    // The raw socket comes first so closing it unblocks stalled TLS writes before the TLS socket
    // tries to send close_notify.
    private fun currentSocketsLocked(): List<Socket> =
        listOfNotNull(rawSocket, tlsSocket, client.socket).distinct()

    private fun abortSocketAsync(sockets: List<Socket>) {
        abortExecutor.execute {
            for (socket in sockets) {
                socket.closeQuietly()
            }
            client.closeConnection(CloseFrame.NORMAL, "")
        }
    }

    private fun outboundQueue(): BlockingQueue<ByteBuffer>? =
        (client.getConnection() as? WebSocketImpl)?.outQueue

    private sealed interface CloseAction

    private class Failure(val statusCode: Int?) : CloseAction

    private class Closed(val code: Int, val reason: String) : CloseAction
}

/**
 * Wraps a test socket factory so a stopped connection never connects or leaks a socket created
 * after the stop. Production uses [SecureSocketFactory] instead.
 */
private class CancellationAwareSocketFactory(
    private val delegate: JavaxSocketFactory,
    private val isStopped: () -> Boolean,
    private val trackSocket: (Socket) -> Boolean,
) : JavaxSocketFactory() {
    override fun createSocket(): Socket = createTracked { delegate.createSocket() }

    override fun createSocket(host: String?, port: Int): Socket =
        createTracked { delegate.createSocket(host, port) }

    override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int,
    ): Socket = createTracked { delegate.createSocket(host, port, localHost, localPort) }

    override fun createSocket(host: InetAddress?, port: Int): Socket =
        createTracked { delegate.createSocket(host, port) }

    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int,
    ): Socket = createTracked { delegate.createSocket(address, port, localAddress, localPort) }

    private fun createTracked(create: () -> Socket): Socket {
        if (isStopped()) throw IOException("Colloquy connection stopped")
        val socket = create()
        if (!trackSocket(socket)) {
            socket.closeQuietly()
            throw IOException("Colloquy connection stopped")
        }
        return socket
    }
}

/**
 * The production socket factory. A custom Java-WebSocket socket factory skips Java-WebSocket's
 * own TLS upgrade, so this factory performs the same secure setup itself: connect the plain
 * socket with a timeout, wrap it with the default [SSLSocketFactory] for the URI host, require
 * HTTPS endpoint identification and complete the handshake before returning the socket.
 */
private class SecureSocketFactory(
    private val host: String,
    private val port: Int,
    private val isStopped: () -> Boolean,
    private val createRawSocket: () -> Socket,
    private val sslSocketFactory: SSLSocketFactory,
    private val trackRawSocket: (Socket) -> Boolean,
    private val trackTlsSocket: (Socket) -> Boolean,
) : JavaxSocketFactory() {
    override fun createSocket(): Socket {
        if (isStopped()) throw IOException("Colloquy connection stopped")
        val plain = createRawSocket()
        if (!trackRawSocket(plain)) {
            plain.closeQuietly()
            throw IOException("Colloquy connection stopped")
        }
        try {
            plain.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MILLIS)
        } catch (exception: IOException) {
            plain.closeQuietly()
            throw exception
        }
        val sslSocket = sslSocketFactory.createSocket(plain, host, port, true) as SSLSocket
        if (!trackTlsSocket(sslSocket)) {
            plain.closeQuietly()
            sslSocket.closeQuietly()
            throw IOException("Colloquy connection stopped")
        }
        val parameters = sslSocket.sslParameters
        parameters.endpointIdentificationAlgorithm = "HTTPS"
        sslSocket.sslParameters = parameters
        sslSocket.soTimeout = HANDSHAKE_TIMEOUT_MILLIS
        try {
            sslSocket.startHandshake()
        } catch (exception: IOException) {
            plain.closeQuietly()
            sslSocket.closeQuietly()
            throw exception
        }
        sslSocket.soTimeout = 0
        return sslSocket
    }

    override fun createSocket(host: String?, port: Int): Socket = createSocket()

    override fun createSocket(
        host: String?,
        port: Int,
        localHost: InetAddress?,
        localPort: Int,
    ): Socket = createSocket()

    override fun createSocket(host: InetAddress?, port: Int): Socket = createSocket()

    override fun createSocket(
        address: InetAddress?,
        port: Int,
        localAddress: InetAddress?,
        localPort: Int,
    ): Socket = createSocket()
}

private fun Socket.closeQuietly() {
    try {
        close()
    } catch (exception: IOException) {
        // The socket is already being discarded, so there is nothing useful to do with a close failure.
    }
}

/**
 * Records the HTTP status of a rejected handshake using Java-WebSocket's supported draft plugin
 * point. The superclass still performs the real translation, validation and rejection.
 */
private class RejectedStatusDraft(
    private val rejectedStatus: AtomicInteger,
) : Draft_6455() {
    override fun translateHandshake(buffer: ByteBuffer): Handshakedata {
        val statusLine = Draft.readStringLine(buffer.duplicate())
        if (statusLine != null) {
            val fields = statusLine.split(' ', limit = 3)
            if (fields.size >= 2 &&
                (fields[0].equals("HTTP/1.1", ignoreCase = true) ||
                    fields[0].equals("HTTP/1.0", ignoreCase = true))
            ) {
                val code = fields[1].toIntOrNull()
                if (code != null && code != 101) {
                    rejectedStatus.set(code)
                }
            }
        }
        return super.translateHandshake(buffer)
    }

    override fun copyInstance(): Draft = RejectedStatusDraft(rejectedStatus)
}
