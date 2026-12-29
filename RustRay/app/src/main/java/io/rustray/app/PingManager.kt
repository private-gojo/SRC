package io.rustray.app

import android.os.SystemClock
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Process-scoped ping runner. It owns no Activity or View references. */
object PingManager {
    enum class Status { SUCCESS, TIMEOUT, ERROR }

    data class Result(val status: Status, val latencyMs: Long? = null)

    private val lock = Any()
    @Volatile private var running = false
    private var stopRequested = false
    private var generation = 0L
    private var workers: java.util.concurrent.ExecutorService? = null
    private val results = linkedMapOf<String, Result>()

    fun isRunning(): Boolean = running

    fun snapshot(): Map<String, Result> = synchronized(lock) { results.toMap() }

    fun start(profiles: List<Profile>, store: ProfileStore): Boolean {
        if (profiles.isEmpty()) return false
        val executor = Executors.newFixedThreadPool(minOf(MAX_WORKERS, profiles.size))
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
            workers = executor
            profiles.forEach { profile ->
                completion.submit {
                    val result = pingTcp(profile)
                    synchronized(lock) {
                        if (running && generation == runGeneration && !stopRequested) {
                            results[profile.id] = result
                        }
                    }
                    Unit
                }
            }
        }

        Thread(
            { runBatch(profiles.size, runGeneration, completion, executor, store) },
            "PingManager-coordinator",
        ).start()
        return true
    }

    fun stop() {
        synchronized(lock) {
            if (!running) return
            stopRequested = true
            workers?.shutdownNow()
        }
    }

    private fun runBatch(
        total: Int,
        runGeneration: Long,
        completion: ExecutorCompletionService<Unit>,
        executor: java.util.concurrent.ExecutorService,
        store: ProfileStore,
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
                runCatching { executor.awaitTermination(PING_TIMEOUT_MS.toLong() + 1000L, TimeUnit.MILLISECONDS) }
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
            runCatching { store.updatePingResults(updates) }

            synchronized(lock) {
                if (generation == runGeneration) {
                    workers = null
                    running = false
                    stopRequested = false
                }
            }
        }
    }

    private fun isCurrentRun(runGeneration: Long): Boolean = synchronized(lock) {
        running && generation == runGeneration && !stopRequested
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

    private const val MAX_WORKERS = 8
    private const val PING_TIMEOUT_MS = 3000
}
