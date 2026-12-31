package io.rustray.app

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption

enum class VpnPhase { STOPPED, CONNECTING, CONNECTED, STOPPING, ERROR }

object VpnState {
    @Volatile var phase: VpnPhase = VpnPhase.STOPPED
    @Volatile var profileName: String = ""
    @Volatile var server: String = ""
    @Volatile var error: String? = null
    @Volatile var startedAtElapsed: Long = 0L
    @Volatile var profileId: String? = null
    @Volatile var uplinkBytes: Long = 0L
    @Volatile var downlinkBytes: Long = 0L
    @Volatile var activeConnections: Int = 0
    @Volatile var sshStats: String = ""

    @Volatile
    private var profileLogsLocked = false

    val isProfileLocked: Boolean get() = profileLogsLocked

    @Volatile
    private var stateFile: File? = null

    @Volatile
    private var ownerLockChannel: FileChannel? = null

    @Volatile
    private var ownerFileLock: FileLock? = null

    fun init(context: Context) {
        if (stateFile == null) {
            stateFile = File(context.applicationContext.cacheDir, "vpn_state.json")
        }
    }

    @Synchronized
    fun acquireServiceOwnership(context: Context): Boolean {
        init(context)
        if (ownerFileLock?.isValid == true) return true

        var channel: FileChannel? = null
        return try {
            val lockFile = File(context.applicationContext.filesDir, "vpn.owner.lock")
            channel = FileChannel.open(
                lockFile.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
            )
            val lock = channel.lock(0L, Long.MAX_VALUE, false)
            ownerLockChannel = channel
            ownerFileLock = lock
            true
        } catch (_: Exception) {
            runCatching { channel?.close() }
            false
        }
    }

    @Synchronized
    fun releaseServiceOwnership() {
        val lock = ownerFileLock
        ownerFileLock = null
        runCatching { lock?.release() }

        val channel = ownerLockChannel
        ownerLockChannel = null
        runCatching { channel?.close() }
    }

    @Synchronized
    fun reset() {
        phase = VpnPhase.STOPPED
        error = null
        startedAtElapsed = 0L
        profileId = null
        profileName = ""
        server = ""
        profileLogsLocked = false
        uplinkBytes = 0L
        downlinkBytes = 0L
        activeConnections = 0
        sshStats = ""
        persist()
    }

    @Synchronized
    fun connecting(profile: Profile) {
        phase = VpnPhase.CONNECTING
        profileId = profile.id
        profileName = profile.name
        server = profile.endpoint()
        profileLogsLocked = profile.isRrLocked
        error = null
        startedAtElapsed = 0L
        uplinkBytes = 0L
        downlinkBytes = 0L
        activeConnections = 0
        sshStats = ""
        persist()
    }

    @Synchronized
    fun connected() {
        phase = VpnPhase.CONNECTED
        error = null
        startedAtElapsed = SystemClock.elapsedRealtime()
        persist()
    }

    @Synchronized
    fun stopping() {
        phase = VpnPhase.STOPPING
        persist()
    }

    @Synchronized
    fun stopped() {
        phase = VpnPhase.STOPPED
        error = null
        startedAtElapsed = 0L
        profileId = null
        profileName = ""
        server = ""
        profileLogsLocked = false
        uplinkBytes = 0L
        downlinkBytes = 0L
        activeConnections = 0
        sshStats = ""
        persist()
    }

    @Synchronized
    fun failed(message: String) {
        phase = VpnPhase.ERROR
        error = if (profileLogsLocked) "Connection failed" else message
        startedAtElapsed = 0L
        uplinkBytes = 0L
        downlinkBytes = 0L
        activeConnections = 0
        persist()
    }

    @Synchronized
    fun updateTraffic(up: Long, down: Long, connections: Int, sshSummary: String) {
        uplinkBytes = up
        downlinkBytes = down
        activeConnections = connections
        sshStats = sshSummary
        persist()
    }

    @Synchronized
    fun syncFromDisk(context: Context) {
        init(context)
        if (ownerFileLock?.isValid == true) return

        var readerChannel: FileChannel? = null
        var readerLock: FileLock? = null
        try {
            val lockFile = File(context.applicationContext.filesDir, "vpn.owner.lock")
            readerChannel = FileChannel.open(
                lockFile.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
            )
            readerLock = readerChannel.tryLock(0L, Long.MAX_VALUE, true)
            if (readerLock == null) {
                readerChannel.close()
                readerChannel = null
            }
        } catch (_: Exception) {
            runCatching { readerChannel?.close() }
            return
        }

        try {
            val file = stateFile ?: return
            if (!file.exists()) {
                if (readerLock != null) clearStateInMemory()
                return
            }

            val json = JSONObject(file.readText())
            val parsedPhase = runCatching { VpnPhase.valueOf(json.optString("phase", "STOPPED")) }
                .getOrDefault(VpnPhase.STOPPED)

            // A shared lock means no VPN service owns the state; active disk state is stale.
            if (readerLock != null &&
                (parsedPhase == VpnPhase.CONNECTING ||
                    parsedPhase == VpnPhase.CONNECTED ||
                    parsedPhase == VpnPhase.STOPPING)
            ) {
                clearStateInMemory()
                return
            }

            phase = parsedPhase
            profileId = json.optString("profileId").takeIf { it.isNotEmpty() }
            profileName = json.optString("profileName")
            server = json.optString("server")
            error = json.optString("error").takeIf { it.isNotEmpty() }
            startedAtElapsed = json.optLong("startedAtElapsed", 0L)
            uplinkBytes = json.optLong("uplinkBytes", 0L)
            downlinkBytes = json.optLong("downlinkBytes", 0L)
            activeConnections = json.optInt("activeConnections", 0)
            sshStats = json.optString("sshStats")
        } catch (_: Exception) {
            // A read or parse failure must not be treated as proof of a stale VPN state.
        } finally {
            runCatching { readerLock?.release() }
            runCatching { readerChannel?.close() }
        }
    }

    private fun clearStateInMemory() {
        phase = VpnPhase.STOPPED
        error = null
        startedAtElapsed = 0L
        profileId = null
        profileName = ""
        server = ""
        profileLogsLocked = false
        uplinkBytes = 0L
        downlinkBytes = 0L
        activeConnections = 0
        sshStats = ""
    }

    private fun persist() {
        val file = stateFile ?: return
        runCatching {
            val json = JSONObject()
                .put("phase", phase.name)
                .put("profileId", profileId.orEmpty())
                .put("profileName", profileName)
                .put("server", server)
                .put("error", error.orEmpty())
                .put("startedAtElapsed", startedAtElapsed)
                .put("uplinkBytes", uplinkBytes)
                .put("downlinkBytes", downlinkBytes)
                .put("activeConnections", activeConnections)
                .put("sshStats", sshStats)
            val tmp = File(file.parentFile, "vpn_state.json.tmp")
            tmp.writeText(json.toString())
            if (!tmp.renameTo(file)) {
                file.writeText(json.toString())
                tmp.delete()
            }
        }
    }
}
