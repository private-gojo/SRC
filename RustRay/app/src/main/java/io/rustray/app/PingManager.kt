package io.rustray.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONArray
import org.json.JSONObject
import org.xrayrust.mobile.XrayCore
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Process-scoped ping runner. It owns no Activity or View references. */
object PingManager {
    enum class Status { SUCCESS, TIMEOUT, ERROR }

    data class Result(val status: Status, val latencyMs: Long? = null)

    data class StartOutcome(
        val started: Boolean,
        val error: String? = null,
    )

    private data class PingTask(
        val profileId: String,
        val execute: (Long) -> Result?,
    )

    private val lock = Any()
    private val notificationLock = Any()
    @Volatile private var running = false
    private var stopRequested = false
    private var generation = 0L
    private var workers: java.util.concurrent.ExecutorService? = null
    private val activeCores = linkedSetOf<XrayCore>()
    private val activeConnections = linkedSetOf<HttpURLConnection>()
    private val results = linkedMapOf<String, Result>()
    private var notificationContext: Context? = null
    private var notificationGroupName = ""
    private var successCount = 0
    private var timeoutCount = 0
    private var errorCount = 0
    private var skippedCount = 0
    private var finishedCount = 0
    private var totalCount = 0

    fun isRunning(): Boolean = running

    fun snapshot(): Map<String, Result> = synchronized(lock) { results.toMap() }

    fun startTcpOnly(
        context: Context,
        profiles: List<Profile>,
        store: ProfileStore,
        groupName: String,
    ): Boolean {
        if (profiles.isEmpty()) return false
        val tasks = profiles.map { profile ->
            PingTask(profile.id) { pingTcp(profile) }
        }
        return startTasks(
            context.applicationContext,
            groupName,
            tasks,
            store,
            MAX_TCP_WORKERS,
        )
    }

    fun startRealDelay(
        context: Context,
        profiles: List<Profile>,
        store: ProfileStore,
        settings: AppSettings,
        groupName: String,
        onSkipped: (Set<String>) -> Unit,
    ): StartOutcome {
        if (profiles.isEmpty()) return StartOutcome(started = false)
        if (synchronized(lock) { running }) {
            return StartOutcome(started = false, error = "A ping is already running.")
        }

        val skippedIds = ConcurrentHashMap.newKeySet<String>()
        val tasks = profiles.map { profile ->
            PingTask(profile.id) { runGeneration ->
                if (profile.protocol == Protocol.SSH) {
                    skippedIds += profile.id
                    null
                } else {
                    try {
                        val resolved = RrConfigCodec.resolveForConnect(profile)
                        if (resolved.network == Network.HTTPUPGRADE && resolved.v2rayCustomPayload) {
                            skippedIds += profile.id
                            null
                        } else {
                            val configJson = ConfigBuilder.configFor(resolved, settings)
                            pingRealDelay(configJson, runGeneration)
                        }
                    } catch (_: Throwable) {
                        Result(Status.ERROR)
                    }
                }
            }
        }

        val started = startTasks(
            context = context.applicationContext,
            groupName = groupName,
            tasks = tasks,
            store = store,
            maxWorkers = MAX_REAL_DELAY_WORKERS,
            skippedIds = skippedIds,
            onSkipped = onSkipped,
        )
        return StartOutcome(
            started = started,
            error = if (started) null else "A ping is already running.",
        )
    }

    fun stop() {
        val (coresToClose, connectionsToClose) = synchronized(lock) {
            if (!running) return
            stopRequested = true
            workers?.shutdownNow()
            activeCores.toList() to activeConnections.toList()
        }
        connectionsToClose.forEach { connection -> runCatching { connection.disconnect() } }
        postStoppedNotification()
        if (coresToClose.isNotEmpty()) {
            Thread(
                { coresToClose.forEach { core -> runCatching { core.close() } } },
                "PingManager-core-cancel",
            ).apply { isDaemon = true }.start()
        }
    }

    private fun startTasks(
        context: Context,
        groupName: String,
        tasks: List<PingTask>,
        store: ProfileStore,
        maxWorkers: Int,
        skippedIds: Set<String> = emptySet(),
        onSkipped: ((Set<String>) -> Unit)? = null,
    ): Boolean {
        if (tasks.isEmpty()) return false
        val executor = Executors.newFixedThreadPool(minOf(maxWorkers, tasks.size))
        val completion = ExecutorCompletionService<Unit>(executor)
        val runGeneration: Long

        synchronized(lock) {
            if (running) {
                executor.shutdownNow()
                return false
            }
            generation += 1
            runGeneration = generation
            running = true
            stopRequested = false
            results.clear()
            activeCores.clear()
            notificationContext = context.applicationContext
            notificationGroupName = groupName
            successCount = 0
            timeoutCount = 0
            errorCount = 0
            skippedCount = 0
            finishedCount = 0
            totalCount = tasks.size
            workers = executor
            tasks.forEach { task ->
                completion.submit {
                    val result = try {
                        task.execute(runGeneration)
                    } catch (error: Throwable) {
                        Result(Status.ERROR)
                    }
                    val shouldUpdateNotification = synchronized(lock) {
                        if (running && generation == runGeneration && !stopRequested) {
                            if (result == null && task.profileId in skippedIds) {
                                skippedCount++
                            } else {
                                when (result?.status) {
                                    Status.SUCCESS -> successCount++
                                    Status.TIMEOUT -> timeoutCount++
                                    Status.ERROR, null -> errorCount++
                                }
                                if (result != null) results[task.profileId] = result
                            }
                            finishedCount++
                            true
                        } else false
                    }
                    if (shouldUpdateNotification) postRunningNotification()
                    Unit
                }
            }
        }

        Thread(
            { runBatch(tasks.size, runGeneration, completion, executor, store, skippedIds, onSkipped) },
            "PingManager-coordinator",
        ).apply { isDaemon = true }.start()
        postRunningNotification()
        return true
    }

    private fun runBatch(
        total: Int,
        runGeneration: Long,
        completion: ExecutorCompletionService<Unit>,
        executor: java.util.concurrent.ExecutorService,
        store: ProfileStore,
        skippedIds: Set<String>,
        onSkipped: ((Set<String>) -> Unit)?,
    ) {
        var completed = 0
        try {
            while (completed < total && isCurrentRun(runGeneration)) {
                val future = completion.poll(100, TimeUnit.MILLISECONDS) ?: continue
                runCatching { future.get() }
                completed++
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            synchronized(lock) {
                if (generation == runGeneration) stopRequested = true
            }
        } finally {
            val shouldStop = synchronized(lock) {
                generation == runGeneration && stopRequested
            }
            if (shouldStop) {
                executor.shutdownNow()
                runCatching {
                    executor.awaitTermination(REAL_DELAY_TIMEOUT_MS.toLong() + 1000L, TimeUnit.MILLISECONDS)
                }
            } else {
                executor.shutdown()
            }

            val updates = synchronized(lock) {
                if (generation == runGeneration) {
                    results.mapValues { (_, result) ->
                        val status = when (result.status) {
                            Status.SUCCESS -> "success"
                            Status.TIMEOUT -> "timeout"
                            Status.ERROR -> "error"
                        }
                        status to result.latencyMs
                    }
                } else emptyMap()
            }
            runCatching { store.updatePingResults(updates, skippedIds) }
            if (skippedIds.isNotEmpty()) {
                runCatching { onSkipped?.invoke(skippedIds.toSet()) }
            }

            val wasStopped = synchronized(lock) {
                if (generation == runGeneration) {
                    val stopped = stopRequested
                    workers = null
                    activeCores.clear()
                    running = false
                    stopRequested = false
                    stopped
                } else false
            }
            if (wasStopped) postStoppedNotification() else postCompletedNotification()
        }
    }

    private fun isCurrentRun(runGeneration: Long): Boolean = synchronized(lock) {
        running && generation == runGeneration && !stopRequested
    }

    private fun pingRealDelay(configJson: String, runGeneration: Long): Result {
        val deadline = SystemClock.elapsedRealtime() + REAL_DELAY_TIMEOUT_MS
        var core: XrayCore? = null
        try {
            val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use {
                it.localPort
            }
            val root = JSONObject(configJson)
            val existingInbound = root.optJSONArray("inbounds")?.optJSONObject(0)
            val socksInbound = JSONObject()
                .put("tag", existingInbound?.optString("tag")?.takeIf { it.isNotBlank() } ?: "ping-in")
                .put("listen", "127.0.0.1")
                .put("port", port)
                .put("protocol", "socks")
                .put("settings", JSONObject().put("auth", "noauth").put("udp", false))
            root.put("inbounds", JSONArray().put(socksInbound))

            val created = XrayCore.create(configJson = root.toString())
            val accepted = synchronized(lock) {
                if (running && generation == runGeneration && !stopRequested) {
                    activeCores += created
                    true
                } else {
                    false
                }
            }
            if (!accepted) {
                runCatching { created.close() }
                return Result(Status.ERROR)
            }
            core = created
            created.start()

            if (!isCurrentRun(runGeneration)) return Result(Status.ERROR)
            if (SystemClock.elapsedRealtime() >= deadline) return Result(Status.TIMEOUT)

            val proxy = Proxy(
                Proxy.Type.SOCKS,
                InetSocketAddress("127.0.0.1", port),
            )
            var bestLatency: Long? = null
            var sawTimeout = false

            repeat(2) {
                if (!isCurrentRun(runGeneration)) return Result(Status.ERROR)
                val remaining = (deadline - SystemClock.elapsedRealtime()).toInt()
                if (remaining <= 0) {
                    sawTimeout = true
                    return@repeat
                }

                var connection: HttpURLConnection? = null
                val requestStartedAt = SystemClock.elapsedRealtime()
                try {
                    val opened = URL(REAL_DELAY_URL).openConnection(proxy) as HttpURLConnection
                    connection = opened
                    opened.connectTimeout = remaining
                    opened.readTimeout = remaining
                    opened.requestMethod = "GET"
                    opened.instanceFollowRedirects = false
                    opened.setRequestProperty("Connection", "keep-alive")

                    val registered = synchronized(lock) {
                        if (running && generation == runGeneration && !stopRequested) {
                            activeConnections += opened
                            true
                        } else {
                            false
                        }
                    }
                    if (!registered) {
                        opened.disconnect()
                        return Result(Status.ERROR)
                    }

                    val responseCode = opened.responseCode
                    val responseStream = if (responseCode in 200..299) {
                        opened.inputStream
                    } else {
                        opened.errorStream
                    }
                    responseStream?.use { stream ->
                        val buffer = ByteArray(8192)
                        while (stream.read(buffer) != -1) {
                            if (!isCurrentRun(runGeneration)) return Result(Status.ERROR)
                            if (SystemClock.elapsedRealtime() >= deadline) {
                                sawTimeout = true
                                break
                            }
                        }
                    }

                    if (responseCode == HttpURLConnection.HTTP_NO_CONTENT &&
                        SystemClock.elapsedRealtime() <= deadline
                    ) {
                        val elapsed = SystemClock.elapsedRealtime() - requestStartedAt
                        bestLatency = minOf(bestLatency ?: Long.MAX_VALUE, elapsed)
                    }
                } catch (_: SocketTimeoutException) {
                    sawTimeout = true
                } catch (_: Throwable) {
                    // A failed first request does not suppress the second warm-up attempt.
                } finally {
                    connection?.let { active ->
                        synchronized(lock) { activeConnections.remove(active) }
                    }
                }
            }

            bestLatency?.let { return Result(Status.SUCCESS, it) }
            return if (sawTimeout || SystemClock.elapsedRealtime() >= deadline) {
                Result(Status.TIMEOUT)
            } else {
                Result(Status.ERROR)
            }
        } catch (_: SocketTimeoutException) {
            return Result(Status.TIMEOUT)
        } catch (_: Throwable) {
            return if (SystemClock.elapsedRealtime() >= deadline) {
                Result(Status.TIMEOUT)
            } else {
                Result(Status.ERROR)
            }
        } finally {
            core?.let { closingCore ->
                synchronized(lock) { activeCores.remove(closingCore) }
                runCatching { closingCore.close() }
            }
        }
    }

    private fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Ping notifications",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Ping test progress and results"
            setSound(null, null)
            enableVibration(false)
            vibrationPattern = longArrayOf(0L)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun notificationBuilder(context: Context, text: String): NotificationCompat.Builder {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_network_ping)
            .setContentTitle("Ping Test")
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setDefaults(0)
            .setSound(null)
            .setVibrate(longArrayOf(0L))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(false)
    }

    private fun postRunningNotification() {
        synchronized(notificationLock) {
            val snapshot = synchronized(lock) {
                if (!running || stopRequested) return
                val context = notificationContext ?: return
                Triple(
                    context,
                    "Testing " + finishedCount + " of " + totalCount + " · " + notificationGroupName,
                    totalCount to finishedCount,
                )
            }
            postNotification(
                snapshot.first,
                notificationBuilder(snapshot.first, snapshot.second)
                    .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                    .setProgress(snapshot.third.first, snapshot.third.second.coerceAtMost(snapshot.third.first), false)
                    .setOngoing(true)
                    .build(),
            )
        }
    }

    private fun countsTextLocked(): String =
        successCount.toString() + " success · " +
            timeoutCount + " timeout · " +
            errorCount + " error" +
            if (skippedCount > 0) " · " + skippedCount + " skipped" else ""

    private fun postCompletedNotification() {
        synchronized(notificationLock) {
            val context = synchronized(lock) { notificationContext } ?: return
            val counts = synchronized(lock) { countsTextLocked() }
            postNotification(
                context,
                notificationBuilder(context, counts)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .setProgress(0, 0, false)
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }

    private fun postStoppedNotification() {
        synchronized(notificationLock) {
            val context = synchronized(lock) { notificationContext } ?: return
            val counts = synchronized(lock) { countsTextLocked() }
            postNotification(
                context,
                notificationBuilder(context, "Stopped · " + counts)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .setProgress(0, 0, false)
                    .setOngoing(false)
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }

    private fun postNotification(context: Context, notification: android.app.Notification) {
        ensureNotificationChannel(context)
        runCatching {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        }
    }

    private fun pingTcp(profile: Profile): Result {
        if (profile.server.isBlank() || profile.port !in 1..65535) {
            return Result(Status.ERROR)
        }
        val address = try {
            InetAddress.getByName(profile.server)
        } catch (_: Exception) {
            return Result(Status.ERROR)
        }

        var bestLatency: Long? = null
        var sawTimeout = false
        repeat(2) {
            try {
                Socket().use { socket ->
                    AppVpnService.instance?.protect(socket)
                    val startedAt = SystemClock.elapsedRealtime()
                    socket.connect(InetSocketAddress(address, profile.port), PING_TIMEOUT_MS)
                    val elapsed = SystemClock.elapsedRealtime() - startedAt
                    bestLatency = minOf(bestLatency ?: Long.MAX_VALUE, elapsed)
                }
            } catch (_: SocketTimeoutException) {
                sawTimeout = true
            } catch (_: Exception) {
                // Keep the second attempt even when the first one fails.
            }
        }
        bestLatency?.let { return Result(Status.SUCCESS, it) }
        return if (sawTimeout) Result(Status.TIMEOUT) else Result(Status.ERROR)
    }

    private const val NOTIFICATION_CHANNEL_ID = "ping_test"
    private const val NOTIFICATION_ID = 7201
    private const val MAX_REAL_DELAY_WORKERS = 3
    private const val MAX_TCP_WORKERS = 8
    private const val PING_TIMEOUT_MS = 3000
    private const val REAL_DELAY_TIMEOUT_MS = 5000
    private const val REAL_DELAY_URL = "https://www.gstatic.com/generate_204"
}
