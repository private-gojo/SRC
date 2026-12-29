package io.rustray.app

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

object SubscriptionFetcher {
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 15_000
    private const val MAX_RESPONSE_BYTES = 1_048_576

    fun fetch(subscriptionUrl: String): List<Profile> {
        val parsedUrl = URL(subscriptionUrl)
        require(parsedUrl.protocol.equals("https", ignoreCase = true)) {
            "Subscription URL must use HTTPS"
        }

        val connection = parsedUrl.openConnection() as? HttpsURLConnection
            ?: throw IllegalArgumentException("Invalid HTTPS subscription URL")
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = false
        connection.requestMethod = "GET"
        connection.setRequestProperty("Accept", "text/plain, application/octet-stream")
        connection.setRequestProperty("User-Agent", "RustRay")

        val body = try {
            val status = connection.responseCode
            if (status !in 200..299) {
                throw IllegalStateException("Subscription server returned HTTP $status")
            }
            val declaredLength = connection.contentLengthLong
            if (declaredLength > MAX_RESPONSE_BYTES) {
                throw IllegalStateException("Subscription response is too large")
            }
            connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_RESPONSE_BYTES) {
                        throw IllegalStateException("Subscription response is too large")
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray().toString(Charsets.UTF_8)
            }
        } finally {
            connection.disconnect()
        }

        val content = body.removePrefix("\uFEFF").trim()
        if (content.isEmpty()) throw IllegalStateException("Subscription response is empty")

        val plainLines = content.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        val directLinks = plainLines.filter(::isSupportedLink)
        val lines = if (directLinks.isNotEmpty()) {
            plainLines
        } else {
            val compact = content.filterNot(Char::isWhitespace)
            val decoded = runCatching {
                String(Base64.decode(compact, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull()
            if (decoded.isNullOrBlank() || !decoded.lineSequence().any { isSupportedLink(it.trim()) }) {
                throw IllegalStateException("Subscription contains no supported links")
            }
            decoded.lineSequence().map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toList()
        }

        val profiles = lines.mapNotNull { line ->
            if (!isSupportedLink(line)) return@mapNotNull null
            runCatching { ShareLinkParser.parse(line) }.getOrNull()
        }
        if (profiles.isEmpty()) {
            throw IllegalStateException("Subscription contains no valid profiles")
        }
        return profiles
    }

    private fun isSupportedLink(line: String): Boolean =
        line.startsWith("vless://", true) ||
            line.startsWith("vmess://", true) ||
            line.startsWith("trojan://", true)
}
