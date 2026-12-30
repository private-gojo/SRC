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
import org.json.JSONObject
import org.xrayrust.mobile.XrayCore
import org.xrayrust.mobile.XrayFfiCapability
import org.xrayrust.mobile.XrayStartupProbeOptions
import java.net.InetSocketAddress
import java.net.Socket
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

        val ffiInfo = try {
            XrayCore.ffiInfo()
        } catch (error: Throwable) {
            return StartOutcome(
                started = false,
                error = "Real delay unavailable: cannot read Xray native capabilities (" + error.javaClass.simpleName + ").",
            )
        }
        if (ffiInfo.version.minor < STARTUP_PROBE_MIN_ABI ||
            !ffiInfo.supports(XrayFfiCapability.StartupProbePreflight)
        ) {
            return StartOutcome(
                started = false,
                error = "Real delay unavailable: the installed Xray library does not support StartupProbePreflight.",
            )
        }
        if (!ffiInfo.supports(XrayFfiCapability.StartupProbe)) {
            return StartOutcome(
                started = false,
                error = "Real delay unavailable: the installed Xray library does not support StartupProbe.",
            )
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
                            val outboundTag = proxyOutboundTag(configJson, resolved.protocol)
                            pingRealDelay(configJson, outboundTag, runGeneration)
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
        val coresToClose = synchronized(lock) {
            if (!running) return
            stopRequested = true
            workers?.shutdownNow()
            activeCores.toList()
        }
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

    private fun pingRealDelay(configJson: String, outboundTag: String, runGeneration: Long): Result {
        var core: XrayCore? = null
        var probeStartedAt = 0L
        try {
            val created = XrayCore.create(
                configJson = configJson,
                startupProbe = XrayStartupProbeOptions(
                    STARTUP_PROBE_URL,
                    REAL_DELAY_TIMEOUT_MS.toLong(),
                    outboundTag,
                ),
            )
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

            probeStartedAt = SystemClock.elapsedRealtime()
            created.preflightStartupProbe()
            val elapsed = SystemClock.elapsedRealtime() - probeStartedAt
            return Result(Status.SUCCESS, elapsed)
        } catch (_: Throwable) {
            val elapsed = if (probeStartedAt == 0L) 0L
                else SystemClock.elapsedRealtime() - probeStartedAt
            if (isCurrentRun(runGeneration)) {
                return if (elapsed >= REAL_DELAY_TIMEOUT_MS) {
                    Result(Status.TIMEOUT)
                } else {
                    Result(Status.ERROR)
                }
            }
            return Result(Status.ERROR)
        } finally {
            val closingCore = core
            if (closingCore != null) {
                synchronized(lock) { activeCores.remove(closingCore) }
                runCatching { closingCore.close() }
            }
        }
    }

    private fun proxyOutboundTag(configJson: String, protocol: Protocol): String {
        val root = JSONObject(configJson)
        val outbounds = root.optJSONArray("outbounds")
            ?: throw IllegalStateException("Config has no outbounds")
        val candidates = (0 until outbounds.length()).mapNotNull { index ->
            outbounds.optJSONObject(index)
        }
        val proxy = candidates.firstOrNull { it.optString("tag") == "proxy" }
        val matchingProtocol = candidates.firstOrNull {
            it.optString("protocol").equals(protocol.wire, ignoreCase = true)
        }
        val selected = proxy ?: matchingProtocol
            ?: throw IllegalStateException("Proxy outbound tag is unavailable")
        return selected.optString("tag").takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Proxy outbound tag is empty")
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
        return try {
            Socket().use { socket ->
                AppVpnService.instance?.protect(socket)
                val startedAt = SystemClock.elapsedRealtime()
                socket.connect(InetSocketAddress(profile.server, profile.port), PING_TIMEOUT_MS)
                Result(Status.SUCCESS, SystemClock.elapsedRealtime() - startedAt)
            }
        } catch (_: java.net.SocketTimeoutException) {
            Result(Status.TIMEOUT)
        } catch (_: Exception) {
            Result(Status.ERROR)
        }
    }

    private const val NOTIFICATION_CHANNEL_ID = "ping_test"
    private const val NOTIFICATION_ID = 7201
    private const val MAX_REAL_DELAY_WORKERS = 3
    private const val MAX_TCP_WORKERS = 8
    private const val PING_TIMEOUT_MS = 3000
    private const val REAL_DELAY_TIMEOUT_MS = 5000
    private const val STARTUP_PROBE_MIN_ABI = 12
    private const val STARTUP_PROBE_URL = "http://www.gstatic.com/generate_204"
}
