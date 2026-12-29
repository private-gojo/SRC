
package io.rustray.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import org.xrayrust.mobile.XrayCoreException
import org.xrayrust.mobile.XrayNetworkRebindResult
import org.xrayrust.mobile.XrayTunInterface
import org.xrayrust.mobile.XrayUnderlyingNetwork
import org.xrayrust.mobile.XrayVpnRuntimeSnapshot
import org.xrayrust.mobile.XrayVpnService

class AppVpnService : XrayVpnService() {

    private var currentProfile: Profile? = null
    private val connectGeneration = AtomicLong(0L)
    @Volatile
    private var activeSettings: AppSettings = AppSettings()

    private val notifHandler = Handler(Looper.getMainLooper())
    private var notifLastUp = -1L
    private var notifLastDown = -1L
    private var notifLastAt = 0L
    private var tickCount = 0
    private var ownsVpnStateLock = false

    private val trafficTicker = object : Runnable {
        override fun run() {
            if (VpnState.phase != VpnPhase.CONNECTED) {
                return
            }
            val pm = getSystemService(PowerManager::class.java)
            val screenOn = pm?.isInteractive ?: true
            if (screenOn) {
                tickCount++
                publishTrafficSnapshot(updateNotif = activeSettings.notificationTraffic && (tickCount % 2 == 0))
            }
            notifHandler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        VpnState.init(this)
        EventLog.init(this)
        if (!VpnState.acquireServiceOwnership(this)) {
            EventLog.error("SERVICE", "Could not acquire VPN state ownership lock")
            stopSelf()
            return
        }
        ownsVpnStateLock = true
        VpnState.stopped()
        instance = this
        createChannel()
        EventLog.info("SERVICE", "VPN service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ownsVpnStateLock) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val action = intent?.action?.substringAfterLast('.') ?: "UNKNOWN"
        EventLog.debug("SERVICE", "Command received: $action (startId=$startId)")
        when (intent?.action) {
            ACTION_CONNECT -> handleConnect(intent.getStringExtra(EXTRA_PROFILE_ID))
            ACTION_RECONNECT -> handleReconnect(intent.getStringExtra(EXTRA_PROFILE_ID))
            ACTION_STOP -> handleStop()
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun handleReconnect(profileId: String?) {
        connectGeneration.incrementAndGet()
        stopTrafficTicker()
        val targetId = profileId ?: currentProfile?.id ?: ProfileStore(this).selectedId()
        EventLog.warning("CONNECT", "Reconnect requested")
        runCatching { stopXrayTunnel() }
        RustSshBridge.stop()
        VpnState.stopped()
        currentProfile = null
        syncExternalSurfaces()
        handleConnect(targetId)
    }

    private fun handleConnect(profileId: String?) {
        if (VpnState.phase == VpnPhase.CONNECTED || VpnState.phase == VpnPhase.CONNECTING) {
            startForegroundCompat(
                buildNotification(
                    title = "RustRay · ${formatUptime()}",
                    text = "↑ UP 0 B/s · ↓ DOWN 0 B/s",
                    ongoing = true,
                    withDisconnect = true,
                ),
            )
            return
        }
        // Satisfy the startForegroundService contract before any validation can fail.
        startForegroundCompat(
            buildNotification(
                title = "RustRay · Preparing",
                text = "Starting VPN…",
                ongoing = true,
                withDisconnect = true,
            ),
        )
        EventLog.info("CONNECT", "Connect request accepted")
        val profile = ProfileStore(this).find(profileId)
        if (profile == null) {
            EventLog.error("PROFILE", "Requested profile was not found")
            fail("Profile not found")
            return
        }
        if (profile.isExpired()) {
            EventLog.warning("PROFILE", "Selected profile is expired")
            fail(getString(R.string.err_config_expired))
            return
        }
        val settings = SettingsStore(this).load()
        activeSettings = settings
        val attemptGen = connectGeneration.incrementAndGet()
        currentProfile = profile
        VpnState.connecting(profile)
        syncExternalSurfaces()
        val selectedProfileLog = "Selected '${profile.name}' · ${profile.protocol.label} · ${profile.endpoint()}"
        if (profile.protocol == Protocol.SSH) {
            EventLog.debug("PROFILE", selectedProfileLog)
        } else {
            EventLog.info("PROFILE", selectedProfileLog)
        }
        val transport = if (profile.protocol == Protocol.SSH) profile.sshTransport.label else profile.network.label
        val security = if (profile.protocol == Protocol.SSH) "SSH transport" else profile.security.label
        EventLog.info("PROFILE", "Transport: $transport · Security: $security")
        if (profile.sni.isNotBlank()) EventLog.debug("PROFILE", "SNI: ${profile.sni}")
        if (profile.host.isNotBlank()) EventLog.debug("PROFILE", "Host: ${profile.host}")
        if (profile.path.isNotBlank() && profile.network != io.rustray.app.Network.TCP) {
            EventLog.debug("PROFILE", "Path: ${profile.path}")
        }
        if (profile.protocol == Protocol.SSH && profile.sshProxy.isNotBlank()) {
            EventLog.info("SSH", "Remote proxy configured · authentication values masked")
        }
        EventLog.info("SETTINGS", settingsSummary(settings))
        logNetworkSnapshot()
        if (settings.shizukuAutoCaptivePortal) {
            ShizukuCaptivePortal.applyOnVpnStartAsync(this)
        }
        startForegroundCompat(progressNotification("Connecting…", profile))

        if (profile.protocol == Protocol.SSH) {
            EventLog.info("SSH", "Starting native SSH bridge · ${profile.sshTransport.label}")
            Thread({
                EventLog.debug("SSH", "Initializing native SSH engine")
                val socksPort = try {
                    RustSshBridge.start(profile, settings, this)
                } catch (error: Throwable) {
                    if (connectGeneration.get() != attemptGen) {
                        return@Thread
                    }
                    EventLog.debug("SSH", "Connection detail: ${error.javaClass.simpleName}: ${error.message.orEmpty()}")
                    fail(safeMessage(error))
                    return@Thread
                }
                if (connectGeneration.get() != attemptGen ||
                    VpnState.phase != VpnPhase.CONNECTING ||
                    currentProfile?.id != profile.id
                ) {
                    RustSshBridge.stop()
                    return@Thread
                }
                EventLog.info("SSH", "Native bridge ready · SOCKS 127.0.0.1:$socksPort · UDPGW ${profile.sshUdpgwPort} · pool ${profile.sshPoolSize}")
                val config = try {
                    ConfigBuilder.configForSsh(socksPort, settings)
                } catch (error: Throwable) {
                    RustSshBridge.stop()
                    if (connectGeneration.get() == attemptGen) {
                        fail("Cannot build SSH config: ${safeMessage(error)}", error)
                    }
                    return@Thread
                }
                EventLog.debug("XRAY", "SSH tunnel configuration generated")
                if (connectGeneration.get() != attemptGen) {
                    RustSshBridge.stop()
                    return@Thread
                }
                EventLog.info("XRAY", "Starting Xray core over local SSH SOCKS inbound")
                try {
                    startXrayTunnel(
                        configJson = config,
                        tunRuntimeProfile = settings.runtimeProfile.toSdk(),
                        tunMtu = settings.tunMtu,
                    )
                } catch (error: Throwable) {
                    RustSshBridge.stop()
                    if (connectGeneration.get() == attemptGen) {
                        fail("Cannot start tunnel: ${safeMessage(error)}", error)
                    }
                }
            }, "rustray-ssh-start").apply { isDaemon = true }.start()
            return
        }

        val resolved = try {
            RrConfigCodec.resolveForConnect(profile)
        } catch (error: Throwable) {
            fail("Cannot resolve config: ${safeMessage(error)}", error)
            return
        }

        if (resolved.network == io.rustray.app.Network.HTTPUPGRADE && resolved.v2rayCustomPayload) {
            EventLog.info("PAYLOAD", "Starting HTTPUpgrade custom payload bridge")
            Thread({
                val bridgePort = try {
                    RustSshBridge.startPayloadBridge(resolved, this)
                } catch (error: Throwable) {
                    if (connectGeneration.get() != attemptGen) {
                        return@Thread
                    }
                    fail("Payload bridge error: ${safeMessage(error)}", error)
                    return@Thread
                }
                if (connectGeneration.get() != attemptGen ||
                    VpnState.phase != VpnPhase.CONNECTING ||
                    currentProfile?.id != profile.id
                ) {
                    RustSshBridge.stop()
                    return@Thread
                }
                EventLog.info("PAYLOAD", "HTTPUpgrade bridge ready on 127.0.0.1:$bridgePort")
                val config = try {
                    ConfigBuilder.configForV2rayPayload(resolved, bridgePort, settings)
                } catch (error: Throwable) {
                    RustSshBridge.stop()
                    if (connectGeneration.get() == attemptGen) {
                        fail("Cannot build config: ${safeMessage(error)}", error)
                    }
                    return@Thread
                }
                if (connectGeneration.get() != attemptGen) {
                    RustSshBridge.stop()
                    return@Thread
                }
                EventLog.info("XRAY", "Starting Xray core over HTTPUpgrade payload bridge")
                try {
                    startXrayTunnel(
                        configJson = config,
                        tunRuntimeProfile = settings.runtimeProfile.toSdk(),
                        tunMtu = settings.tunMtu,
                    )
                } catch (error: Throwable) {
                    RustSshBridge.stop()
                    if (connectGeneration.get() == attemptGen) {
                        fail("Cannot start tunnel: ${safeMessage(error)}", error)
                    }
                }
            }, "rustray-v2ray-payload").apply { isDaemon = true }.start()
            return
        }

        val config = try {
            ConfigBuilder.configFor(resolved, settings)
        } catch (error: Throwable) {
            fail("Cannot build config: ${safeMessage(error)}", error)
            return
        }

        EventLog.info("XRAY", "Starting Xray core · ${profile.protocol.label} · ${profile.network.label} · ${profile.security.label}")
        try {
            startXrayTunnel(
                configJson = config,
                tunRuntimeProfile = settings.runtimeProfile.toSdk(),
                tunMtu = settings.tunMtu,
            )
        } catch (error: Throwable) {
            fail("Cannot start tunnel: ${safeMessage(error)}", error)
        }
    }

    override fun buildTunnel(): Builder {
        val settings = activeSettings
        EventLog.info(
            "TUN",
            "Building VPN interface · IPv4 ${XrayTunInterface.IPV4_ADDRESS}/${XrayTunInterface.IPV4_PREFIX_LENGTH} · MTU ${settings.tunMtu}",
        )
        if (settings.ipv6Route) {
            EventLog.info("TUN", "IPv6 route enabled · ${XrayTunInterface.IPV6_ADDRESS}/${XrayTunInterface.IPV6_PREFIX_LENGTH}")
        }
        val builder = Builder()
            .setSession("RustRay")
            .addAddress(XrayTunInterface.IPV4_ADDRESS, XrayTunInterface.IPV4_PREFIX_LENGTH)
            .addRoute("0.0.0.0", 0)

        if (settings.ipv6Route) {
            builder
                .addAddress(XrayTunInterface.IPV6_ADDRESS, XrayTunInterface.IPV6_PREFIX_LENGTH)
                .addRoute("::", 0)
        }
        if (Build.VERSION.SDK_INT >= 29) {
            builder.setMetered(false)
        }

        val targetApps = settings.splitTunnelApps.filter { it.isNotBlank() && it != packageName }
        when (settings.splitTunnelMode) {
            SplitTunnelMode.ONLY_SELECTED -> {
                var added = 0
                for (pkg in targetApps) {
                    if (runCatching { builder.addAllowedApplication(pkg) }.isSuccess) {
                        added++
                    }
                }
                if (added == 0) {
                    runCatching { builder.addDisallowedApplication(packageName) }
                }
            }

            SplitTunnelMode.BYPASS -> {
                runCatching { builder.addDisallowedApplication(packageName) }
                for (pkg in targetApps) {
                    runCatching { builder.addDisallowedApplication(pkg) }
                }
            }

            SplitTunnelMode.ALL -> {
                runCatching { builder.addDisallowedApplication(packageName) }
            }
        }
        return builder
    }

    private fun handleStop() {
        EventLog.info("STOP", "Disconnect requested")
        connectGeneration.incrementAndGet()
        if (VpnState.phase == VpnPhase.STOPPED || VpnState.phase == VpnPhase.ERROR) {
            if (VpnState.phase == VpnPhase.STOPPED) {
                VpnState.stopped()
                syncExternalSurfaces()
            }
            stopForegroundCompat()
            stopSelf()
            return
        }
        stopTrafficTicker()
        VpnState.stopping()
        syncExternalSurfaces()
        EventLog.info("STOP", "Stopping tunnel")
        runCatching { stopXrayTunnel() }
            .onFailure { EventLog.exception("STOP", "Xray stop failed", it) }
        RustSshBridge.stop()
        ShizukuCaptivePortal.restoreOnVpnStopAsync(this)
        VpnState.stopped()
        currentProfile = null
        syncExternalSurfaces()
        stopForegroundCompat()
        stopSelf()
    }

    override fun onXrayTunnelStarted() {
        if (activeSettings.bindUnderlyingNetwork) {
            bindActiveUnderlyingNetwork()
        } else {
            runCatching { setUnderlyingNetworks(null) }
        }
        VpnState.connected()
        EventLog.info("XRAY", "Core started successfully")
        EventLog.info("VPN", "VPN interface established · tunnel connected")
        syncExternalSurfaces()
        startTrafficTicker()
        val notification = buildNotification(
            title = "RustRay · ${formatUptime()}",
            text = "↑ UP 0 B/s · ↓ DOWN 0 B/s",
            ongoing = true,
            withDisconnect = true,
        )
        notifyCompat(NOTIFICATION_ID, notification)
    }

    override fun onXrayTunnelStartFailed(error: Throwable) {
        fail(startFailureMessage(error), error)
    }

    override fun onXrayTunnelStartCancelled() {
        if (VpnState.phase == VpnPhase.CONNECTING) {
            EventLog.warning("XRAY", "Tunnel startup cancelled")
            VpnState.stopped()
            stopForegroundCompat()
            stopSelf()
        }
    }

    override fun onXrayTunnelFatalError(error: Throwable) {
        fail("Tunnel stopped unexpectedly: ${safeMessage(error)}", error)
    }

    override fun networkChangeRebindEnabled(): Boolean = activeSettings.networkRebind

    override fun selectUnderlyingNetwork(
        candidates: List<XrayUnderlyingNetwork>,
        previous: Network?,
    ): Network? {
        val chosen = super.selectUnderlyingNetwork(candidates, previous)
        if (activeSettings.bindUnderlyingNetwork) {
            runCatching { setUnderlyingNetworks(chosen?.let { arrayOf(it) }) }
        } else {
            runCatching { setUnderlyingNetworks(null) }
        }
        return chosen
    }

    private fun bindActiveUnderlyingNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val active = cm.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val chosen = if (active != null &&
            caps != null &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        ) {
            active
        } else {
            @Suppress("DEPRECATION")
            cm.allNetworks.firstOrNull { net ->
                val c = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
                !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
        }
        runCatching { setUnderlyingNetworks(chosen?.let { arrayOf(it) }) }
    }

    override fun onXrayNetworkRebind(result: XrayNetworkRebindResult) {
        EventLog.info("NETWORK", "Network changed · rebind requested (generation ${result.sessionGeneration})")
        if (currentProfile?.protocol == Protocol.SSH) RustSshBridge.rebind()
    }

    override fun onXrayNetworkChangeError(error: Exception) {
        EventLog.exception("NETWORK", "Network change error", error)
    }

    override fun onRevoke() {
        connectGeneration.incrementAndGet()
        EventLog.warning("VPN", "VPN permission revoked by the system")
        runCatching { stopXrayTunnel() }
            .onFailure { EventLog.exception("VPN", "Tunnel cleanup after revoke failed", it) }
        RustSshBridge.stop()
        ShizukuCaptivePortal.restoreOnVpnStopAsync(this)
        stopTrafficTicker()
        VpnState.failed("VPN access was revoked")
        syncExternalSurfaces()
        currentProfile = null
        stopForegroundCompat()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        EventLog.info("SERVICE", "VPN service destroyed")
        connectGeneration.incrementAndGet()
        stopTrafficTicker()
        RustSshBridge.stop()
        instance = null
        try {
            super.onDestroy()
            if (VpnState.phase == VpnPhase.CONNECTED ||
                VpnState.phase == VpnPhase.CONNECTING ||
                VpnState.phase == VpnPhase.STOPPING
            ) {
                VpnState.stopped()
            }
        } finally {
            if (ownsVpnStateLock) {
                VpnState.releaseServiceOwnership()
                ownsVpnStateLock = false
            }
        }
    }

    fun snapshot(): XrayVpnRuntimeSnapshot = xrayVpnRuntimeSnapshot()

    private fun logNetworkSnapshot() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: run {
            EventLog.warning("NETWORK", "Connectivity manager unavailable")
            return
        }
        val network = manager.activeNetwork
        if (network == null) {
            EventLog.warning("NETWORK", "No active underlying network")
            return
        }
        val capabilities = manager.getNetworkCapabilities(network)
        if (capabilities == null) {
            EventLog.warning("NETWORK", "Active network capabilities unavailable")
            return
        }
        val transports = mutableListOf<String>()
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transports.add("Wi-Fi")
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transports.add("Cellular")
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transports.add("Ethernet")
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) transports.add("Bluetooth")
        val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        EventLog.info(
            "NETWORK",
            "Active: ${transports.joinToString("+").ifBlank { "Unknown" }} · Internet: $hasInternet · Validated: $validated",
        )
        val dns = manager.getLinkProperties(network)?.dnsServers
            ?.mapNotNull { it.hostAddress }
            ?.distinct()
            .orEmpty()
        if (dns.isNotEmpty()) EventLog.debug("NETWORK", "DNS servers: ${dns.joinToString(", ")}")
    }

    private fun settingsSummary(settings: AppSettings): String {
        val split = when (settings.splitTunnelMode) {
            SplitTunnelMode.ALL -> "Split: All"
            SplitTunnelMode.BYPASS -> "Split: Bypass ${settings.splitTunnelApps.size} apps"
            SplitTunnelMode.ONLY_SELECTED -> "Split: Only ${settings.splitTunnelApps.size} apps"
        }
        val dns = if (settings.fakeIpEnabled) "FakeIP" else "DNS(${settings.parsedDnsServers().ifEmpty { listOf("1.1.1.1") }.joinToString(",")})"
        val sniff = if (settings.sniffingEnabled) "Sniff:on" else "Sniff:off"
        val ipv6 = if (settings.ipv6Route) "IPv6:on" else "IPv6:off"
        val bind = if (settings.bindUnderlyingNetwork) "Bind:on" else "Bind:off"
        return "Tuning: MTU ${settings.tunMtu} · ${settings.runtimeProfile.name} · $ipv6 · $bind · $sniff · $dns · $split"
    }

    private fun fail(message: String, cause: Throwable? = null) {
        RustSshBridge.stop()
        ShizukuCaptivePortal.restoreOnVpnStopAsync(this)
        stopTrafficTicker()
        VpnState.failed(message)
        syncExternalSurfaces()
        if (cause != null) {
            EventLog.exception("CONNECT", message, cause)
        } else {
            EventLog.error("CONNECT", message)
        }
        // Leave a dismissible failure notification so a background start is visible.
        val notification = buildNotification(
            title = "RustRay · Connection failed",
            text = getString(R.string.status_failed),
            ongoing = false,
            withDisconnect = false,
        )
        runCatching { notifyCompat(FAILURE_NOTIFICATION_ID, notification) }
        stopForegroundCompat()
        stopSelf()
    }

    private fun notifyCompat(id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            // startForeground still works; only notification updates are skipped.
            return
        }
        NotificationManagerCompat.from(this).notify(id, notification)
    }

    private fun startForegroundCompat(notification: Notification) {
        // This VPN service does not declare the dataSync foreground-service type.
        // Use the two-argument API so Android does not reject an undeclared type.
        @Suppress("DEPRECATION")
        startForeground(NOTIFICATION_ID, notification)
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun progressNotification(text: String, profile: Profile): Notification =
        buildNotification(
            title = "RustRay · $text",
            text = profile.name,
            ongoing = true,
            withDisconnect = true,
        )

    private fun buildNotification(
        title: String,
        text: String,
        ongoing: Boolean,
        withDisconnect: Boolean,
    ): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_rustray)
            .setContentTitle(title)
            .setContentText(text)
            .setColor(AppearancePrefs.accentColor(this))
            .setContentIntent(contentIntent())
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (withDisconnect) {
            builder.addAction(0, getString(R.string.reconnect), reconnectIntent())
            builder.addAction(0, getString(R.string.disconnect), stopIntent())
        }
        return builder.build()
    }

    private fun contentIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun stopIntent(): PendingIntent = PendingIntent.getService(
        this,
        1,
        Intent(this, AppVpnService::class.java).setAction(ACTION_STOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun reconnectIntent(): PendingIntent = PendingIntent.getService(
        this,
        2,
        Intent(this, AppVpnService::class.java).setAction(ACTION_RECONNECT),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun startTrafficTicker() {
        stopTrafficTicker()
        tickCount = 0
        notifLastUp = -1L
        notifLastDown = -1L
        notifLastAt = 0L
        notifHandler.postDelayed(trafficTicker, 1000L)
    }

    private fun stopTrafficTicker() {
        notifHandler.removeCallbacks(trafficTicker)
    }

    private fun publishTrafficSnapshot(updateNotif: Boolean) {
        val snap = runCatching { snapshot() }.getOrNull() ?: return
        val stats = snap.tunStats ?: return
        val up = stats.uplinkBytes
        val down = stats.downlinkBytes
        val sshSummary = if (currentProfile?.protocol == Protocol.SSH) RustSshBridge.statsSummary() else ""
        VpnState.updateTraffic(up, down, snap.activeConnections, sshSummary)
        if (!updateNotif) return
        val now = SystemClock.elapsedRealtime()
        val upRate: Long
        val downRate: Long
        if (notifLastUp < 0 || notifLastDown < 0 || now - notifLastAt > 6000) {
            upRate = 0L
            downRate = 0L
        } else {
            val dt = (now - notifLastAt).coerceAtLeast(1)
            upRate = ((up - notifLastUp).coerceAtLeast(0) * 1000) / dt
            downRate = ((down - notifLastDown).coerceAtLeast(0) * 1000) / dt
        }
        notifLastUp = up
        notifLastDown = down
        notifLastAt = now

        val text = "↑ UP ${formatRateShort(upRate)} · ↓ DOWN ${formatRateShort(downRate)}"
        val notification = buildNotification(
            title = "RustRay · ${formatUptime()}",
            text = text,
            ongoing = true,
            withDisconnect = true,
        )
        notifyCompat(NOTIFICATION_ID, notification)
    }

    private fun formatUptime(): String {
        val startedAt = VpnState.startedAtElapsed
        val elapsedMs = if (startedAt > 0L) SystemClock.elapsedRealtime() - startedAt else 0L
        val totalSeconds = elapsedMs.coerceAtLeast(0L) / 1_000L
        val hours = totalSeconds / 3_600L
        val minutes = (totalSeconds % 3_600L) / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    private fun formatBytesShort(bytes: Long): String {
        val b = bytes.coerceAtLeast(0).toDouble()
        return when {
            b >= 1024 * 1024 * 1024 -> String.format("%.1f GB", b / (1024 * 1024 * 1024))
            b >= 1024 * 1024 -> String.format("%.1f MB", b / (1024 * 1024))
            b >= 1024 -> String.format("%.0f KB", b / 1024)
            else -> "${bytes.coerceAtLeast(0)} B"
        }
    }

    private fun formatRateShort(bps: Long): String = "${formatBytesShort(bps)}/s"

    private fun syncExternalSurfaces() {
        RustRayWidgetProvider.refreshAll(this)
        TileSync.requestUpdates(this)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "VPN status", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Connection status and disconnect action"
                    setShowBadge(false)
                },
            )
        }
    }

    private fun startFailureMessage(error: Throwable): String {
        val core = error as? XrayCoreException
        val detail = error.message?.lineSequence()?.firstOrNull()?.trim()
        return when {
            core != null && !detail.isNullOrEmpty() -> "Core error ${core.code}: ${detail.take(220)}"
            !detail.isNullOrEmpty() -> detail.take(260)
            else -> "Start failed (${error.javaClass.simpleName})"
        }
    }

    private fun safeMessage(error: Throwable): String =
        error.message?.lineSequence()?.firstOrNull()?.trim()?.take(220)
            ?: error.javaClass.simpleName

    companion object {
        const val ACTION_CONNECT = "io.rustray.app.CONNECT"
        const val ACTION_RECONNECT = "io.rustray.app.RECONNECT"
        const val ACTION_STOP = "io.rustray.app.STOP"
        const val EXTRA_PROFILE_ID = "profile_id"

        private const val CHANNEL_ID = "vpn_status"
        private const val NOTIFICATION_ID = 7001
        private const val FAILURE_NOTIFICATION_ID = 7002

        @Volatile
        var instance: AppVpnService? = null
            private set
    }
}
