package io.rustray.app

import android.content.Context
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.SNIHostName

data class LivePingSession(val configJson: String, val port: Int, val username: String, val password: String)

object LivePingConfig {
    fun inject(json: String): LivePingSession {
        val root = JSONObject(json)
        val outbounds = root.optJSONArray("outbounds") ?: error("Missing outbounds")
        var tag: String? = null
        for (i in 0 until outbounds.length()) {
            val item = outbounds.optJSONObject(i) ?: continue
            val protocol = item.optString("protocol").lowercase()
            val candidate = item.optString("tag")
            if (candidate == "proxy" || (candidate.isNotBlank() && protocol !in setOf("freedom", "blackhole", "dns", "direct"))) {
                tag = candidate
                if (candidate == "proxy") break
            }
        }
        val outboundTag = tag ?: error("Missing proxy outbound")
        val port = ServerSocket(0).use { it.localPort }
        val random = SecureRandom()
        fun secret() = ByteArray(20).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val user = secret(); val pass = secret()
        val inbounds = root.optJSONArray("inbounds") ?: JSONArray().also { root.put("inbounds", it) }
        inbounds.put(JSONObject().put("tag", "ping-in").put("protocol", "socks").put("listen", "127.0.0.1").put("port", port)
            .put("settings", JSONObject().put("auth", "password").put("accounts", JSONArray().put(JSONObject().put("user", user).put("pass", pass))).put("udp", false)))
        val routing = root.optJSONObject("routing") ?: JSONObject().also { root.put("routing", it) }
        val rules = routing.optJSONArray("rules") ?: JSONArray().also { routing.put("rules", it) }
        val ordered = JSONArray().put(JSONObject().put("type", "field").put("inboundTag", JSONArray().put("ping-in")).put("outboundTag", outboundTag))
        for (i in 0 until rules.length()) ordered.put(rules.get(i))
        routing.put("rules", ordered)
        return LivePingSession(root.toString(), port, user, pass)
    }
}

class LivePingRunner(private val context: Context, private val session: LivePingSession, private val url: String) {
    private data class PingConnection(val socket: Socket, val reader: BufferedReader, val output: OutputStream)
    private data class PingResult(val code: Int, val elapsedMs: Long, val close: Boolean)

    @Volatile private var active = false
    @Volatile private var connection: PingConnection? = null
    @Volatile private var activeSocket: Socket? = null
    private var thread: Thread? = null

    fun start() {
        if (active) return
        active = true
        thread = Thread({
            try {
                while (active) {
                    if (context.getSystemService(PowerManager::class.java)?.isInteractive != false) {
                        val result = runCatching { head(url) }.getOrNull()
                        if (active) {
                            if (result == null) EventLog.warning("PING", "Ping failed")
                            else EventLog.info(
                                "PING",
                                "Ping: ${result.elapsedMs} ms" + if (result.code != 204) " · HTTP ${result.code}" else "",
                            )
                        }
                    }
                    try { Thread.sleep(5_000) } catch (_: InterruptedException) { break }
                }
            } finally {
                closeConnection()
            }
        }, "live-ping").apply { isDaemon = true; start() }
    }

    fun stop() {
        active = false
        thread?.interrupt()
        thread = null
        closeConnection()
    }

    private fun head(raw: String): PingResult {
        val uri = URI(raw)
        val host = uri.host ?: error("Bad URL")
        val tls = uri.scheme.equals("https", true)
        val port = if (uri.port > 0) uri.port else if (tls) 443 else 80
        val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")

        val current = connection
        if (current == null || current.socket.isClosed) {
            val fresh = openConnection(host, port, tls)
            if (!active) { fresh.socket.close(); error("Stopped") }
            connection = fresh
            try {
                val warmup = exchange(fresh, host, port, path, measure = false)
                if (warmup.close) error("Keep-alive unavailable")
            } catch (error: Exception) {
                closeConnection()
                throw error
            }
            return try {
                val result = exchange(fresh, host, port, path, measure = true)
                if (result.close) closeConnection()
                result
            } catch (error: Exception) {
                reconnectAndPing(host, port, tls, path)
            }
        }

        return try {
            val result = exchange(current, host, port, path, measure = true)
            if (result.close) closeConnection()
            result
        } catch (error: Exception) {
            reconnectAndPing(host, port, tls, path)
        }
    }

    private fun reconnectAndPing(host: String, port: Int, tls: Boolean, path: String): PingResult {
        closeConnection()
        val fresh = openConnection(host, port, tls)
        if (!active) { fresh.socket.close(); error("Stopped") }
        connection = fresh
        return try {
            val warmup = exchange(fresh, host, port, path, measure = false)
            if (warmup.close) error("Keep-alive unavailable")
            val result = exchange(fresh, host, port, path, measure = true)
            if (result.close) closeConnection()
            result
        } catch (error: Exception) {
            closeConnection()
            throw error
        }
    }

    private fun openConnection(host: String, port: Int, tls: Boolean): PingConnection {
        if (!active) error("Stopped")
        val raw = Socket()
        activeSocket = raw
        try {
            raw.connect(java.net.InetSocketAddress("127.0.0.1", session.port), 5_000)
            raw.soTimeout = 5_000
            val input = raw.getInputStream()
            val output = raw.getOutputStream()
            output.write(byteArrayOf(5, 1, 2)); output.flush()
            val greeting = exact(input, 2)
            if (greeting[1].toInt() != 2) error("SOCKS method")
            val user = session.username.toByteArray(StandardCharsets.UTF_8)
            val pass = session.password.toByteArray(StandardCharsets.UTF_8)
            output.write(byteArrayOf(1, user.size.toByte())); output.write(user); output.write(pass.size); output.write(pass); output.flush()
            if (exact(input, 2)[1].toInt() != 0) error("SOCKS auth")
            val hostname = host.toByteArray(StandardCharsets.US_ASCII)
            if (hostname.size > 255) error("Host")
            output.write(byteArrayOf(5, 1, 0, 3, hostname.size.toByte()))
            output.write(hostname)
            output.write(byteArrayOf((port shr 8).toByte(), port.toByte()))
            output.flush()
            val reply = exact(input, 4)
            if (reply[1].toInt() != 0) error("SOCKS connect")
            when (reply[3].toInt()) {
                1 -> exact(input, 6)
                3 -> exact(input, exact(input, 1)[0].toInt() + 2)
                4 -> exact(input, 18)
                else -> error("SOCKS reply")
            }

            val transport: Socket = if (tls) {
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket
                ssl.soTimeout = 5_000
                ssl.sslParameters = ssl.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                    if (!host.matches(Regex("""\\d+\\.\\d+\\.\\d+\\.\\d+"""))) serverNames = listOf(SNIHostName(host))
                }
                ssl.startHandshake()
                ssl
            } else raw
            if (!active) { transport.close(); error("Stopped") }
            activeSocket = transport
            return PingConnection(
                transport,
                BufferedReader(InputStreamReader(transport.getInputStream(), StandardCharsets.US_ASCII)),
                transport.getOutputStream(),
            )
        } catch (error: Exception) {
            runCatching { raw.close() }
            if (activeSocket === raw) activeSocket = null
            throw error
        }
    }

    private fun exchange(
        connection: PingConnection,
        host: String,
        port: Int,
        path: String,
        measure: Boolean,
    ): PingResult {
        val started = if (measure) System.nanoTime() else 0L
        connection.output.write(
            "HEAD $path HTTP/1.1\r\nHost: $host\r\nConnection: keep-alive\r\n\r\n".toByteArray(StandardCharsets.US_ASCII),
        )
        connection.output.flush()
        val statusLine = connection.reader.readLine() ?: throw java.io.EOFException()
        val received = if (measure) System.nanoTime() else 0L
        val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: error("HTTP status")
        var close = false
        while (true) {
            val header = connection.reader.readLine() ?: throw java.io.EOFException()
            if (header.isEmpty()) break
            if (header.substringBefore(':').equals("Connection", true) &&
                header.substringAfter(':').trim().equals("close", true)
            ) close = true
        }
        return PingResult(code, if (measure) (received - started) / 1_000_000L else 0L, close)
    }

    private fun closeConnection() {
        val old = connection
        connection = null
        val socket = activeSocket
        activeSocket = null
        runCatching { old?.socket?.close() }
        if (socket !== old?.socket) runCatching { socket?.close() }
    }

    private fun exact(input: java.io.InputStream, size: Int): ByteArray {
        val bytes = ByteArray(size); var offset = 0
        while (offset < size) { val n = input.read(bytes, offset, size - offset); if (n < 0) throw java.io.EOFException(); offset += n }
        return bytes
    }
}
