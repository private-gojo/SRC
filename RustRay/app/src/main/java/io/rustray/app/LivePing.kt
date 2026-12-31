package io.rustray.app

import android.content.Context
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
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
    @Volatile private var active = false
    private var thread: Thread? = null
    fun start() {
        if (active) return
        active = true
        thread = Thread({
            while (active) {
                if (context.getSystemService(PowerManager::class.java)?.isInteractive != false) {
                    val start = System.nanoTime()
                    val code = runCatching { head(url) }.getOrNull()
                    if (active) {
                        if (code == null) EventLog.warning("PING", "Ping failed")
                        else {
                            val ms = (System.nanoTime() - start) / 1_000_000L
                            EventLog.info("PING", "Ping: $ms ms" + if (code != 204) " · HTTP $code" else "")
                        }
                    }
                }
                try { Thread.sleep(5_000) } catch (_: InterruptedException) { break }
            }
        }, "live-ping").apply { isDaemon = true; start() }
    }
    fun stop() { active = false; thread?.interrupt(); thread = null }

    private fun head(raw: String): Int {
        val uri = URI(raw); val host = uri.host ?: error("Bad URL")
        val tls = uri.scheme.equals("https", true); val port = if (uri.port > 0) uri.port else if (tls) 443 else 80
        Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress("127.0.0.1", session.port), 5_000); socket.soTimeout = 5_000
            val input = socket.getInputStream(); val output = socket.getOutputStream()
            output.write(byteArrayOf(5, 1, 2)); output.flush()
            val greeting = exact(input, 2); if (greeting[1].toInt() != 2) error("SOCKS method")
            val u = session.username.toByteArray(StandardCharsets.UTF_8); val p = session.password.toByteArray(StandardCharsets.UTF_8)
            output.write(byteArrayOf(1, u.size.toByte())); output.write(u); output.write(p.size); output.write(p); output.flush()
            if (exact(input, 2)[1].toInt() != 0) error("SOCKS auth")
            val h = host.toByteArray(StandardCharsets.US_ASCII); if (h.size > 255) error("Host")
            output.write(byteArrayOf(5, 1, 0, 3, h.size.toByte())); output.write(h); output.write(byteArrayOf((port shr 8).toByte(), port.toByte())); output.flush()
            val reply = exact(input, 4); if (reply[1].toInt() != 0) error("SOCKS connect")
            when (reply[3].toInt()) { 1 -> exact(input, 6); 3 -> exact(input, exact(input, 1)[0].toInt() + 2); 4 -> exact(input, 18); else -> error("SOCKS reply") }
            val transport: Socket = if (tls) {
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(socket, host, port, true) as SSLSocket
                ssl.soTimeout = 5_000
                ssl.sslParameters = ssl.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                    if (!host.matches(Regex("""\\d+\\.\\d+\\.\\d+\\.\\d+"""))) serverNames = listOf(SNIHostName(host))
                }
                ssl.startHandshake(); ssl
            } else socket
            val path = (uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
            transport.getOutputStream().write("HEAD $path HTTP/1.1\\r\\nHost: $host\\r\\nConnection: close\\r\\n\\r\\n".toByteArray(StandardCharsets.US_ASCII))
            val status = BufferedReader(InputStreamReader(transport.getInputStream(), StandardCharsets.US_ASCII)).readLine()
            return status?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: error("HTTP status")
        }
    }
    private fun exact(input: java.io.InputStream, size: Int): ByteArray {
        val bytes = ByteArray(size); var offset = 0
        while (offset < size) { val n = input.read(bytes, offset, size - offset); if (n < 0) throw java.io.EOFException(); offset += n }
        return bytes
    }
}
