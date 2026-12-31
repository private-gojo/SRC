package io.rustray.app

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

object RustSshBridge {

    private val logDrainActive = AtomicBoolean(false)
    private val drainLock = Any()

    @Volatile
    private var lockedProfile = false

    @Volatile
    private var lastLockedNativeLine: String? = null

    @Volatile
    private var logDrainThread: Thread? = null

    private fun startLogDrain(redactProfile: Boolean) {
        lockedProfile = redactProfile
        lastLockedNativeLine = null
        if (!logDrainActive.compareAndSet(false, true)) return
        val thread = Thread({
            while (logDrainActive.get()) {
                drainNativeLogsToEventLog()
                try {
                    Thread.sleep(if (VpnState.phase == VpnPhase.CONNECTED) 1000L else 200L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "rustray-ssh-log-drain").apply { isDaemon = true }
        logDrainThread = thread
        thread.start()
    }

    private fun stopLogDrain() {
        logDrainActive.set(false)
        val thread = logDrainThread
        thread?.interrupt()
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(300L) }
        }
        logDrainThread = null
        drainNativeLogsToEventLog()
    }

    private fun drainNativeLogsToEventLog(redactProfile: Boolean = lockedProfile) {
        synchronized(drainLock) {
            val batch = runCatching { nativeDrainLogs() }.getOrDefault("")
            if (batch.isBlank()) return
            for (line in batch.lineSequence()) {
                val fields = line.split('|', limit = 3)
                if (fields.size != 3) continue
                val level = fields[0]
                val message = fields[2].trim()
                if (redactProfile) {
                    val safeStatus = safeLockedStatus(message)
                    val output = when {
                        safeStatus != null -> "INFO|$safeStatus"
                        level == "WARN" -> "WARN|SSH bridge warning"
                        level == "ERROR" -> "ERROR|SSH bridge error"
                        else -> null
                    } ?: continue
                    if (output == lastLockedNativeLine) continue
                    lastLockedNativeLine = output
                    val parts = output.split('|', limit = 2)
                    when (parts[0]) {
                        "INFO" -> EventLog.info("SSH", parts[1])
                        "WARN" -> EventLog.warning("SSH", parts[1])
                        "ERROR" -> EventLog.error("SSH", parts[1])
                    }
                    continue
                }
                val lower = message.lowercase()
                if (lower.contains("socks forwarding on") ||
                    lower.contains("handshake attempts") ||
                    lower.contains("transport failure detail")
                ) continue
                when (level) {
                    "INFO" -> EventLog.info("SSH", message)
                    "WARN" -> EventLog.warning("SSH", message)
                    "ERROR" -> EventLog.error("SSH", message)
                    "DEBUG" -> EventLog.debug("SSH", message)
                }
            }
        }
    }

    private fun safeLockedStatus(message: String): String? {
        val status = message.lowercase()
        return when {
            Regex("""\bconnecting\b""").containsMatchIn(status) -> "Connecting"
            Regex("""\btcp connected\b""").containsMatchIn(status) -> "TCP connected"
            Regex("""\bauth(?:entication)? success(?:ful)?\b|\bauthenticated\b""").containsMatchIn(status) ->
                "Authentication successful"
            Regex("""\bauthenticating\b""").containsMatchIn(status) -> "Authenticating"
            Regex("""\bsession ready\b""").containsMatchIn(status) -> "Session ready"
            Regex("""\budpgw\b""").containsMatchIn(status) -> "UDPGW"
            else -> null
        }
    }

    @Volatile
    private var libraryLoaded = false

    @Volatile
    private var loadError: Throwable? = null

    private fun ensureLoaded() {
        if (libraryLoaded) return
        synchronized(this) {
            if (libraryLoaded) return
            try {
                System.loadLibrary("rustray_ssh")
                libraryLoaded = true
                loadError = null
            } catch (error: Throwable) {
                loadError = error
                throw IllegalStateException(
                    "Native SSH engine (librustray_ssh.so) is not bundled in this build",
                    error,
                )
            }
        }
    }

    fun start(profile: Profile, settings: AppSettings, vpnService: AppVpnService): Int {
        ensureLoaded()
        val payload = JSONObject()
            .put("host", profile.server)
            .put("port", profile.port)
            .put("username", profile.sshUsername)
            .put("password", profile.credential)
            .put("transportMode", profile.sshTransport.wire)
            .put("payload", profile.sshPayload)
            .put("proxy", profile.sshProxy)
            .put("sni", profile.sni)
            .put("wsHost", profile.host)
            .put("wsPath", profile.path.ifBlank { "/" })
            .put("udpgwPort", profile.sshUdpgwPort)
            .put("poolSize", profile.sshPoolSize)
            .put("udpMtu", settings.tunMtu)
            .put("enhanced", profile.sshEnhanced)
            .put("rrBlobBase64", profile.rrBlobBase64)
            .toString()

        startLogDrain(profile.isRrLocked)
        try {
            val port = nativeStart(payload, vpnService)
            drainNativeLogsToEventLog(profile.isRrLocked)
            check(port in 1..65535) { "SSH bridge returned invalid local SOCKS port: $port" }
            return port
        } catch (error: Throwable) {
            stopLogDrain()
            throw error
        }
    }

    fun startPayloadBridge(profile: Profile, vpnService: AppVpnService): Int {
        ensureLoaded()
        val transportMode = if (profile.security == Security.TLS) "v2ray_ssl_payload" else "v2ray_payload"
        val payload = JSONObject()
            .put("host", profile.server)
            .put("port", profile.port)
            .put("username", "")
            .put("password", "")
            .put("transportMode", transportMode)
            .put("payload", profile.sshPayload)
            .put("proxy", profile.sshProxy)
            .put("sni", profile.sni.ifBlank { profile.host.ifBlank { profile.server } })
            .put("wsHost", profile.host.ifBlank { profile.server })
            .put("wsPath", profile.path.ifBlank { "/" })
            .put("enhanced", false)
            .toString()

        startLogDrain(profile.isRrLocked)
        try {
            val port = nativeStartPayloadBridge(payload, vpnService)
            drainNativeLogsToEventLog(profile.isRrLocked)
            check(port in 1..65535) { "Payload bridge returned invalid local TCP port: $port" }
            return port
        } catch (error: Throwable) {
            stopLogDrain()
            throw error
        }
    }

    fun stop() {
        if (!libraryLoaded) return
        stopLogDrain()
        runCatching { nativeStop() }
    }

    fun rebind() {
        if (!libraryLoaded) return
        runCatching { nativeRebind() }
    }

    fun statsSummary(): String {
        if (!libraryLoaded) return ""
        return runCatching { nativeGetStats() }.getOrDefault("")
    }

    fun encryptRr(plainJson: String): ByteArray {
        ensureLoaded()
        return nativeEncryptRr(plainJson)
    }

    fun decryptRr(blob: ByteArray): String {
        ensureLoaded()
        return nativeDecryptRr(blob)
    }

    @JvmStatic
    private external fun nativeStart(configJson: String, vpnService: AppVpnService): Int

    @JvmStatic
    private external fun nativeStartPayloadBridge(configJson: String, vpnService: AppVpnService): Int

    @JvmStatic
    private external fun nativeDrainLogs(): String

    @JvmStatic
    private external fun nativeStop()

    @JvmStatic
    private external fun nativeRebind()

    @JvmStatic
    private external fun nativeGetStats(): String

    @JvmStatic
    private external fun nativeEncryptRr(plainJson: String): ByteArray

    @JvmStatic
    private external fun nativeDecryptRr(blob: ByteArray): String
}
