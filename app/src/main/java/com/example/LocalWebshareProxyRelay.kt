package com.example.data.remote

import okhttp3.Credentials
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class UpstreamProxyTarget(
    val host: String,
    val port: Int,
    val username: String,
    val password: String
)

/**
 * Lightweight loopback HTTP/HTTPS CONNECT proxy relay bound strictly to 127.0.0.1.
 * Allows Android WebView to connect to localhost without triggering WebView's
 * per-socket onReceivedHttpAuthRequest limits or failing on subresource auth,
 * while authenticating every upstream tunnel against the selected US Webshare proxy.
 */
object LocalWebshareProxyRelay {

    private const val UPSTREAM_CONNECT_TIMEOUT_MS = 8_000
    private const val UPSTREAM_HANDSHAKE_TIMEOUT_MS = 12_000
    private const val CLIENT_READ_TIMEOUT_MS = 15_000
    private const val BUFFER_SIZE = 16_384

    private val lock = Any()
    private val activeSockets = CopyOnWriteArraySet<Socket>()
    private val running = AtomicBoolean(false)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var executor: ExecutorService? = null

    @Volatile
    private var currentUpstream: UpstreamProxyTarget? = null

    @Volatile
    private var failureListener: ((String) -> Unit)? = null

    fun setFailureListener(listener: ((String) -> Unit)?) {
        failureListener = listener
    }

    fun startOrUpdate(
        upstreamHost: String,
        upstreamPort: Int,
        username: String,
        password: String
    ): Int {
        val cleanHost = upstreamHost.trim()
        require(cleanHost.isNotEmpty() && upstreamPort > 0) {
            "Upstream proxy host/port tidak valid"
        }

        val nextTarget = UpstreamProxyTarget(
            host = cleanHost,
            port = upstreamPort,
            username = username,
            password = password
        )

        synchronized(lock) {
            val prev = currentUpstream
            currentUpstream = nextTarget
            if (prev != null && (prev.host != nextTarget.host || prev.port != nextTarget.port)) {
                closeActiveClientSockets()
            }

            val existing = serverSocket
            if (existing != null && !existing.isClosed && running.get()) {
                return existing.localPort
            }

            val loopback = InetAddress.getByName("127.0.0.1")
            val srv = ServerSocket(0, 64, loopback)
            val pool = Executors.newCachedThreadPool { r ->
                Thread(r, "vdroid-proxy-relay").apply { isDaemon = true }
            }
            serverSocket = srv
            executor = pool
            running.set(true)

            pool.execute { acceptLoop(srv, pool) }
            return srv.localPort
        }
    }

    fun currentLocalPort(): Int? {
        val srv = serverSocket
        return if (srv != null && !srv.isClosed && running.get()) srv.localPort else null
    }

    fun currentUpstreamTarget(): UpstreamProxyTarget? = currentUpstream

    fun stop() {
        synchronized(lock) {
            running.set(false)
            currentUpstream = null
            failureListener = null
            closeActiveClientSockets()
            runCatching { serverSocket?.close() }
            serverSocket = null
            runCatching { executor?.shutdownNow() }
            executor = null
        }
    }

    private fun closeActiveClientSockets() {
        activeSockets.forEach { sock ->
            runCatching { sock.close() }
        }
        activeSockets.clear()
    }

    private fun acceptLoop(srv: ServerSocket, pool: ExecutorService) {
        while (running.get() && !srv.isClosed) {
            try {
                val client = srv.accept()
                activeSockets.add(client)
                pool.execute { handleClient(client, pool) }
            } catch (_: Exception) {
                if (!running.get() || srv.isClosed) break
            }
        }
    }

    private fun handleClient(client: Socket, pool: ExecutorService) {
        var upstream: Socket? = null
        try {
            client.soTimeout = CLIENT_READ_TIMEOUT_MS
            client.tcpNoDelay = true
            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()

            val headerBytes = readHttpHeaderBytes(clientIn) ?: return
            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.trim().orEmpty()
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                writeSimpleError(clientOut, 400, "Bad Request")
                return
            }

            val targetUpstream = currentUpstream
            if (targetUpstream == null) {
                writeSimpleError(clientOut, 502, "No Upstream Proxy")
                return
            }

            val method = parts[0].uppercase()
            val requestTarget = parts[1]

            upstream = Socket().apply {
                tcpNoDelay = true
                connect(
                    InetSocketAddress(targetUpstream.host, targetUpstream.port),
                    UPSTREAM_CONNECT_TIMEOUT_MS
                )
                soTimeout = UPSTREAM_HANDSHAKE_TIMEOUT_MS
            }
            activeSockets.add(upstream)

            val upIn = upstream.getInputStream()
            val upOut = upstream.getOutputStream()

            val authHeaderValue = if (targetUpstream.username.isNotBlank()) {
                Credentials.basic(targetUpstream.username, targetUpstream.password)
            } else {
                null
            }

            if (method == "CONNECT") {
                val connectReq = buildString {
                    append("CONNECT ").append(requestTarget).append(" HTTP/1.1\r\n")
                    append("Host: ").append(requestTarget).append("\r\n")
                    append("Proxy-Connection: keep-alive\r\n")
                    if (authHeaderValue != null) {
                        append("Proxy-Authorization: ").append(authHeaderValue).append("\r\n")
                    }
                    append("\r\n")
                }
                upOut.write(connectReq.toByteArray(Charsets.ISO_8859_1))
                upOut.flush()

                val upRespBytes = readHttpHeaderBytes(upIn)
                if (upRespBytes == null) {
                    failureListener?.invoke("Proxy Amerika menutup koneksi tanpa respons")
                    writeSimpleError(clientOut, 502, "Upstream Closed")
                    return
                }
                val upRespText = String(upRespBytes, Charsets.ISO_8859_1)
                val statusLine = upRespText.substringBefore("\r\n").trim()
                val statusCode = statusLine.split(" ").getOrNull(1)?.toIntOrNull() ?: 0

                if (statusCode !in 200..299) {
                    if (statusCode == 407) {
                        failureListener?.invoke("Autentikasi proxy Amerika ditolak (407)")
                    } else {
                        failureListener?.invoke("Proxy Amerika gagal membuka jalur ($statusLine)")
                    }
                    clientOut.write(upRespBytes)
                    clientOut.flush()
                    return
                }

                clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                clientOut.flush()

                // Established tunnel: allow long-lived HTTP/2 and WebSocket connections
                client.soTimeout = 0
                upstream.soTimeout = 0

                val reverseFuture = pool.submit {
                    pumpStream(upIn, clientOut)
                    runCatching { client.shutdownOutput() }
                }
                pumpStream(clientIn, upOut)
                runCatching { upstream.shutdownOutput() }
                runCatching { reverseFuture.get() }
            } else {
                // Plain HTTP request forwarding
                val rewritten = rewritePlainHttpHeaders(lines, authHeaderValue)
                upOut.write(rewritten.toByteArray(Charsets.ISO_8859_1))
                upOut.flush()

                client.soTimeout = 0
                upstream.soTimeout = 0

                val reverseFuture = pool.submit {
                    pumpStream(upIn, clientOut)
                    runCatching { client.shutdownOutput() }
                }
                pumpStream(clientIn, upOut)
                runCatching { upstream.shutdownOutput() }
                runCatching { reverseFuture.get() }
            }
        } catch (e: Exception) {
            if (running.get()) {
                val msg = e.message.orEmpty()
                if (msg.contains("timed out", ignoreCase = true) ||
                    msg.contains("refused", ignoreCase = true) ||
                    msg.contains("reset", ignoreCase = true)
                ) {
                    failureListener?.invoke("Koneksi ke proxy Amerika terputus ($msg)")
                }
            }
        } finally {
            upstream?.let {
                activeSockets.remove(it)
                runCatching { it.close() }
            }
            activeSockets.remove(client)
            runCatching { client.close() }
        }
    }

    private fun readHttpHeaderBytes(input: InputStream): ByteArray? {
        val buffer = ByteArrayOutputStream(512)
        var matchState = 0
        while (buffer.size() < 32_768) {
            val b = input.read()
            if (b == -1) return null
            buffer.write(b)
            matchState = when {
                matchState == 0 && b == '\r'.code -> 1
                matchState == 1 && b == '\n'.code -> 2
                matchState == 2 && b == '\r'.code -> 3
                matchState == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (matchState == 4) {
                return buffer.toByteArray()
            }
        }
        return null
    }

    private fun rewritePlainHttpHeaders(lines: List<String>, authHeaderValue: String?): String {
        val out = StringBuilder()
        val requestLine = lines.firstOrNull().orEmpty()
        out.append(requestLine).append("\r\n")
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) continue
            val lower = line.lowercase()
            if (lower.startsWith("proxy-authorization:") ||
                lower.startsWith("proxy-connection:") ||
                lower.startsWith("connection:")
            ) {
                continue
            }
            out.append(line).append("\r\n")
        }
        if (authHeaderValue != null) {
            out.append("Proxy-Authorization: ").append(authHeaderValue).append("\r\n")
        }
        out.append("Connection: close\r\n")
        out.append("Proxy-Connection: close\r\n\r\n")
        return out.toString()
    }

    private fun pumpStream(input: InputStream, output: OutputStream) {
        val buf = ByteArray(BUFFER_SIZE)
        try {
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Exception) {
            // Connection closed normally on either side
        }
    }

    private fun writeSimpleError(output: OutputStream, code: Int, message: String) {
        runCatching {
            val resp = "HTTP/1.1 $code $message\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
            output.write(resp.toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }
    }
}
