package io.rustray.app

import android.os.SystemClock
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
    @Volatile private var running = false
    private var stopRequested = false
    private var generation = 0L
    private var workers: java.util.concurrent.ExecutorService? = null
    private val activeCores = linkedSetOf<XrayCore>()
    private val results = linkedMapOf<String, Result>()

    fun isRunning(): Boolean = running

    fun snapshot(): Map<String, Result> = synchronized(lock) { results.toMap() }

    fun startTcpOnly(profiles: List<Profile>, store: ProfileStore): Boolean {
        if (profiles.isEmpty()) return false
        val tasks = profiles.map { profile ->
            PingTask(profile.id) { pingTcp(profile) }
        }
        return startTasks(tasks, store, MAX_TCP_WORKERS)
    }

    fun startRealDelay(
        profiles: List<Profile>,
        store: ProfileStore,
        settings: AppSettings,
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
                    } catch (error: Throwable) {
                        if (isCurrentRun(runGeneration)) logFailure("config preparation", error)
                        Result(Status.ERROR)
                    }
                }
            }
        }

        val started = startTasks(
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
        if (coresToClose.isNotEmpty()) {
            Thread(
                { coresToClose.forEach { core -> runCatching { core.close() } } },
                "PingManager-core-cancel",
            ).apply { isDaemon = true }.start()
        }
    }

    private fun startTasks(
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
            workers = executor
            tasks.forEach { task ->
                completion.submit {
                    val result = try {
                        task.execute(runGeneration)
                    } catch (error: Throwable) {
                        logFailure("worker", error)
                        Result(Status.ERROR)
                    }
                    if (result != null) {
                        synchronized(lock) {
                            if (running && generation == runGeneration && !stopRequested) {
                                results[task.profileId] = result
                            }
                        }
                    }
                    Unit
                }
            }
        }

        Thread(
            { runBatch(tasks.size, runGeneration, completion, executor, store, skippedIds, onSkipped) },
            "PingManager-coordinator",
        ).apply { isDaemon = true }.start()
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

            synchronized(lock) {
                if (generation == runGeneration) {
                    workers = null
                    activeCores.clear()
                    running = false
                    stopRequested = false
                }
            }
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
            EventLog.info("PING", "Real delay succeeded: " + elapsed + "ms")
            return Result(Status.SUCCESS, elapsed)
        } catch (error: Throwable) {
            val elapsed = if (probeStartedAt == 0L) 0L
                else SystemClock.elapsedRealtime() - probeStartedAt
            if (isCurrentRun(runGeneration)) {
                logFailure("preflight", error, elapsed)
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

    private fun logFailure(stage: String, error: Throwable, elapsedMs: Long? = null) {
        val reason = when (error) {
            is org.xrayrust.mobile.XrayCoreException -> "XrayCoreException code=" + error.code
            else -> error.javaClass.simpleName
        }
        val timing = elapsedMs?.let { " after " + it + "ms" }.orEmpty()
        EventLog.warning("PING", "Real delay " + stage + " failed: " + reason + timing)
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

    private const val MAX_REAL_DELAY_WORKERS = 3
    private const val MAX_TCP_WORKERS = 8
    private const val PING_TIMEOUT_MS = 3000
    private const val REAL_DELAY_TIMEOUT_MS = 5000
    private const val STARTUP_PROBE_MIN_ABI = 12
    private const val STARTUP_PROBE_URL = "http://www.gstatic.com/generate_204"
}
