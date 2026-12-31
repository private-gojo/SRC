package io.rustray.app

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object EventLog {
    private const val MAX_BYTES = 512 * 1024
    private const val MAX_FALLBACK_ENTRIES = 1000

    private val processLock = Any()
    private val memoryFallback = ArrayDeque<String>()

    @Volatile
    private var logFile: File? = null

    private val secretAssignment = Regex(
        """(?i)\b(password|passwd|secret|token|uuid|private[_-]?key|credential)(\s*[=:]\s*)(?:"[^"]*"|'[^']*'|[^\s,;]+)""",
    )
    private val bearerToken = Regex("""(?i)\b(Bearer\s+)[A-Za-z0-9._~+/=-]+""")
    private val uriCredentials = Regex("""(?i)\b([a-z][a-z0-9+.-]*://)[^/@\s:]+:[^/@\s]+@""")

    fun init(context: Context) {
        synchronized(processLock) {
            if (logFile == null) {
                logFile = File(context.applicationContext.cacheDir, "event_log.txt")
            }
        }
    }

    fun add(message: String) = info("APP", message)

    fun info(tag: String, message: String) = write("INFO", tag, message)

    fun warning(tag: String, message: String) = write("WARN", tag, message)

    fun error(tag: String, message: String) = write("ERROR", tag, message)

    fun debug(tag: String, message: String) = write("DEBUG", tag, message)

    fun verbose(tag: String, message: String) = write("VERBOSE", tag, message)

    fun exception(tag: String, message: String, error: Throwable, redactDetails: Boolean = false) {
        val detail = if (redactDetails || VpnState.isProfileLocked) {
            ""
        } else {
            error.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        }
        val reason = if (detail.isBlank() || message.contains(detail)) message else "$message · $detail"
        write("ERROR", tag, reason.replace(Regex("[\\r\\n]+"), " "))
    }

    private fun write(level: String, tag: String, message: String) {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val safeTag = tag.replace(Regex("[\\r\\n\\[\\]]"), "").take(24).ifBlank { "APP" }
        val safeMessage = sanitize(message)
        val line = "$timestamp  ${level.padEnd(7)}  [$safeTag] $safeMessage"
        synchronized(processLock) {
            val file = logFile
            if (file == null) {
                addFallback(line)
                return
            }
            runCatching {
                file.parentFile?.mkdirs()
                RandomAccessFile(file, "rw").use { output ->
                    val lock = output.channel.lock()
                    try {
                        if (safeTag == "PING") trimPingEntries(output)
                        output.seek(output.length())
                        output.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                        trimIfNeeded(output)
                    } finally {
                        lock.release()
                    }
                }
            }.onFailure {
                addFallback("$timestamp  ERROR    [LOGGER] Cannot persist event: ${sanitize(it.message.orEmpty())}")
            }
        }
    }

    private fun sanitize(value: String): String {
        var safe = value
        safe = secretAssignment.replace(safe) {
            "${it.groupValues[1]}${it.groupValues[2]}[REDACTED]"
        }
        safe = bearerToken.replace(safe) { "${it.groupValues[1]}[REDACTED]" }
        safe = uriCredentials.replace(safe) { "${it.groupValues[1]}[REDACTED]@" }
        return safe.replace("\r", "")
    }

    private fun addFallback(line: String) {
        memoryFallback.addLast(line)
        while (memoryFallback.size > MAX_FALLBACK_ENTRIES) {
            memoryFallback.removeFirst()
        }
    }

    private fun trimPingEntries(file: RandomAccessFile) {
        val size = file.length().coerceAtMost(MAX_BYTES.toLong()).toInt()
        file.seek((file.length() - size).coerceAtLeast(0L))
        val data = ByteArray(size); file.readFully(data)
        val lines = String(data, StandardCharsets.UTF_8).lineSequence().filter { it.isNotBlank() }.toList()
        var pingRemaining = 19
        val retained = lines.asReversed().filter { line -> if (!line.contains("[PING]")) true else if (pingRemaining > 0) { pingRemaining--; true } else false }.asReversed().joinToString("\n")
        file.setLength(0L); file.seek(0L)
        if (retained.isNotEmpty()) file.write((retained + "\n").toByteArray(StandardCharsets.UTF_8))
    }

    private fun trimIfNeeded(file: RandomAccessFile) {
        val length = file.length()
        if (length <= MAX_BYTES) return

        file.seek((length - MAX_BYTES / 2).coerceAtLeast(0L))
        while (file.filePointer < length) {
            if (file.read() == 10) break
        }
        val start = file.filePointer.coerceAtMost(length)
        val remaining = (length - start).toInt()
        val retained = ByteArray(remaining)
        file.readFully(retained)

        file.setLength(0L)
        file.seek(0L)
        file.write(retained)
    }

    fun removeTag(tag: String) {
        val safeTag = tag.replace(Regex("[\\r\\n\\[\\]]"), "").take(24)
        val marker = "[$safeTag]"
        synchronized(processLock) {
            val file = logFile
            if (file != null && file.exists()) {
                runCatching {
                    RandomAccessFile(file, "rw").use { output ->
                        val fileLock = output.channel.lock()
                        try {
                            val length = output.length().toInt()
                            output.seek(0L)
                            val bytes = ByteArray(length)
                            output.readFully(bytes)
                            val retained = String(bytes, StandardCharsets.UTF_8)
                                .lineSequence()
                                .filterNot { it.contains(marker) }
                                .joinToString("\n")
                            output.setLength(0L)
                            output.seek(0L)
                            if (retained.isNotEmpty()) {
                                output.write((retained + "\n").toByteArray(StandardCharsets.UTF_8))
                            }
                        } finally {
                            fileLock.release()
                        }
                    }
                }
            }
            memoryFallback.removeAll { it.contains(marker) }
        }
    }

    fun dump(): String = synchronized(processLock) {
        val file = logFile
        val stored = if (file != null && file.exists()) {
            runCatching {
                RandomAccessFile(file, "rw").use { input ->
                    val lock = input.channel.lock()
                    try {
                        val length = input.length().coerceAtMost(MAX_BYTES.toLong()).toInt()
                        input.seek((input.length() - length).coerceAtLeast(0L))
                        val bytes = ByteArray(length)
                        input.readFully(bytes)
                        String(bytes, StandardCharsets.UTF_8).trim()
                    } finally {
                        lock.release()
                    }
                }
            }.getOrDefault("")
        } else {
            ""
        }
        val fallback = memoryFallback.joinToString("\n")
        listOf(stored, fallback).filter { it.isNotBlank() }.joinToString("\n")
            .ifBlank { "No events yet." }
    }

    fun clear() {
        synchronized(processLock) {
            val file = logFile
            if (file != null) {
                runCatching {
                    file.parentFile?.mkdirs()
                    RandomAccessFile(file, "rw").use { output ->
                        val lock = output.channel.lock()
                        try {
                            output.setLength(0L)
                        } finally {
                            lock.release()
                        }
                    }
                }
            }
            memoryFallback.clear()
        }
    }
}
