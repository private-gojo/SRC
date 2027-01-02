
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
    private var disconnectedLogged = false
    private data class PendingXrayStart(val callbackId: Long, val pingFallbackConfig: String?)
    private val nextXrayStartCallbackId = AtomicLong(0L)
    @Volatile private var pendingXrayStart: PendingXrayStart? = null
    @Volatile private var pendingPingSession: LivePingSession? = null
    private var livePingRunner: LivePingRunner? = null
    @Volatile private var selectedUnderlyingNetwork: Network? = null
    private var tunnelDnsForConnection: List<String> = emptyList()
    private var customDnsForConnection: List<String> = emptyList()
    private var localDnsForConnection: List<String> = emptyList()
    private var fakeIpPoolForConnection: String? = null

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
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ownsVpnStateLock) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_CONNECT -> handleConnect(intent.getStringExtra(EXTRA_PROFILE_ID))
            ACTION_RECONNECT -> handleReconnect(intent.getStringExtra(EXTRA_PROFILE_ID))
            ACTION_STOP -> handleStop()
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun handleReconnect(profileId: String?) {
        stopLivePing()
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
        disconnectedLogged = false
        selectedUnderlyingNetwork = null
        tunnelDnsForConnection = emptyList()
        customDnsForConnection = emptyList()
        localDnsForConnection = emptyList()
        fakeIpPoolForConnection = null
        EventLog.info("CONNECT", "Starting service")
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
        var settings = SettingsStore(this).load()
        val importedFakeIpPools = runCatching {
            val fakeIp = org.json.JSONObject(profile.importedConfig.orEmpty())
                .optJSONObject("dns")?.optJSONObject("fakeIp")
            val ipv4 = fakeIp?.optString("ipv4Pool")?.takeIf { it.isNotBlank() }
            val ipv6 = fakeIp?.optString("ipv6Pool")?.takeIf { it.isNotBlank() }
            ipv4 to ipv6
        }.getOrDefault(null to null)
        val customPool = settings.fakeIpCustomCidr
        val customPoolWillBeUsed = when {
            FakeIpPool.isValidIpv4Cidr(customPool) -> importedFakeIpPools.first == null
            FakeIpPool.isValidIpv6Cidr(customPool) -> settings.ipv6Route && importedFakeIpPools.second == null
            else -> importedFakeIpPools.first == null &&
                (!settings.ipv6Route || importedFakeIpPools.second == null)
        }
        if (settings.fakeIpEnabled && customPool.isNotBlank() && customPoolWillBeUsed &&
            (!FakeIpPool.isValidCustomCidr(customPool) || FakeIpPool.overlapsCurrentNetwork(this, customPool))
        ) {
            EventLog.warning("DNS", "Custom FakeIP CIDR conflicts with the VPN or current network; using the default pool")
            settings = settings.copy(fakeIpCustomCidr = "")
        }
        activeSettings = settings
        val configSettings = if (settings.localDns) {
            val systemDns = underlyingDnsServers()
            if (systemDns.isEmpty()) {
                fail("Local DNS is enabled, but the active network did not provide DNS servers")
                return
            }
            localDnsForConnection = systemDns
            settings.copy(dnsServers = systemDns.joinToString(","))
        } else settings
        val attemptGen = connectGeneration.incrementAndGet()
        currentProfile = profile
        VpnState.connecting(profile)
        syncExternalSurfaces()
        val profileFields = buildList {
            add("remarks: ${if (profile.isRrLocked) "Locked profile" else profile.name}")
            if (!profile.isRrLocked) {
                add("address: ${profile.endpoint()}")
                add("protocol: ${profile.protocol.wire}")
                val transport = if (profile.protocol == Protocol.SSH) profile.sshTransport.wire else profile.network.wire
                if (transport.isNotBlank()) add("transport protocol: $transport")
                if (profile.host.isNotBlank()) add("host: ${profile.host}")
                if (profile.security.wire.isNotBlank()) add("security type: ${profile.security.wire}")
                if (profile.sni.isNotBlank()) add("sni: ${profile.sni}")
            }
        }
        EventLog.info("PROFILE", "Using profile ${profileFields.joinToString(", ")}")
        if (!profile.isRrLocked && profile.protocol == Protocol.SSH && profile.sshProxy.isNotBlank()) {
            EventLog.info("SSH", "Remote proxy configured · authentication values masked")
        }
        if (settings.shizukuAutoCaptivePortal) {
            ShizukuCaptivePortal.applyOnVpnStartAsync(this)
        }
        startForegroundCompat(progressNotification("Connecting…", profile))

        if (profile.protocol == Protocol.SSH) {
            EventLog.info("SSH", "Starting SSH bridge")
            Thread({
                val socksPort = try {
                    RustSshBridge.start(profile, settings, this)
                } catch (error: Throwable) {
                    if (connectGeneration.get() != attemptGen) {
                        return@Thread
                    }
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
                EventLog.info("SSH", if (profile.isRrLocked) "SSH bridge ready" else "SSH bridge ready · SOCKS 127.0.0.1:$socksPort")
                val config = try {
                    ConfigBuilder.configForSsh(socksPort, configSettings)
                } catch (error: Throwable) {
                    RustSshBridge.stop()
                    if (connectGeneration.get() == attemptGen) {
                        fail("Cannot build SSH config: ${safeMessage(error)}")
                    }
                    return@Thread
                }
                if (connectGeneration.get() != attemptGen) {
                    RustSshBridge.stop()
                    return@Thread
                }
                try {
                    startTunnelWithPing(config, settings)
                } catch (error: Throwable) {
                    RustSshBridge.stop()
                    if (connectGeneration.get() == attemptGen) {
                        fail("Cannot start tunnel: ${safeMessage(error)}")
                    }
                }
            }, "rustray-ssh-start").apply { isDaemon = true }.start()
            return
        }

        val resolved = try {
            RrConfigCodec.resolveForConnect(profile)
        } catch (error: Throwable) {
            fail("Cannot resolve config: ${safeMessage(error)}")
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
                    fail("Payload bridge error: ${safeMessage(error)}")
                    return@Thread
                }
                if (connectGeneration.get() != attemptGen ||
                    VpnState.phase != VpnPhase.CONNECTING ||
                    currentProfile?.id != profile.id
                ) {
                    RustSshBridge.stop()
                    return@Thread
                }
                EventLog.info("PAYLOAD", if (profile.isRrLocked) "HTTPUpgrade bridge ready" else "HTTPUpgrade bridge ready on 127.0.0.1:$bridgePort")
                val config = try {
                    ConfigBuilder.configForV2rayPayload(resolved, bridgePort, configSettings)
                } catch (error: Throwable) {
                    RustSshBridge.stop()
                    if (connectGeneration.get() == attemptGen) {
                        fail("Cannot build config: ${safeMessage(error)}")
                    }
                    return@Thread
                }
                if (connectGeneration.get() != attemptGen) {
                    RustSshBridge.stop()
                    return@Thread
                }
                try {
                    startTunnelWithPing(config, settings)
                } catch (error: Throwable) {
                    RustSshBridge.stop()
                    if (connectGeneration.get() == attemptGen) {
                        fail("Cannot start tunnel: ${safeMessage(error)}")
                    }
                }
            }, "rustray-v2ray-payload").apply { isDaemon = true }.start()
            return
        }

        val config = try {
            ConfigBuilder.configFor(resolved, configSettings)
        } catch (error: Throwable) {
            fail("Cannot build config: ${safeMessage(error)}")
            return
        }

        try {
            startTunnelWithPing(config, settings)
        } catch (error: Throwable) {
            fail("Cannot start tunnel: ${safeMessage(error)}")
        }
    }


    private fun startTunnelWithPing(config: String, settings: AppSettings) {
        tunnelDnsForConnection = configuredTunnelDns(config)
        val requestedDns = settings.parsedDnsServers()
        customDnsForConnection = if (
            !settings.localDns &&
            currentProfile?.isRrLocked != true &&
            requestedDns.isNotEmpty() &&
            requestedDns.all { it in tunnelDnsForConnection }
        ) requestedDns else emptyList()
        fakeIpPoolForConnection = configuredFakeIpPool(config)
        if (!settings.pingEnabled) {
            startTrackedXrayTunnel(config, settings)
            return
        }
        val session = runCatching { LivePingConfig.inject(config, settings.ipv6Route) }.getOrElse {
            EventLog.warning("PING", "Ping unavailable")
            startTrackedXrayTunnel(config, settings)
            return
        }
        try {
            startTrackedXrayTunnel(
                session.configJson,
                settings,
                pingFallbackConfig = config,
                pingSession = session,
            )
        } catch (error: Throwable) {
            EventLog.warning("PING", "Ping unavailable")
            startTrackedXrayTunnel(config, settings)
        }
    }

    private fun startTrackedXrayTunnel(
        configJson: String,
        settings: AppSettings,
        pingFallbackConfig: String? = null,
        pingSession: LivePingSession? = null,
    ) {
        val attempt = PendingXrayStart(nextXrayStartCallbackId.incrementAndGet(), pingFallbackConfig)
        val previous = pendingXrayStart
        val previousPingSession = pendingPingSession
        pendingXrayStart = attempt
        pendingPingSession = pingSession
        try {
            val accepted = startXrayTunnelWithCallbackId(
                configJson = configJson,
                tunRuntimeProfile = settings.runtimeProfile.toSdk(),
                tunMtu = settings.tunMtu,
                callbackId = attempt.callbackId,
            )
            if (!accepted && pendingXrayStart === attempt) {
                pendingXrayStart = previous
                pendingPingSession = previousPingSession
            }
        } catch (error: Throwable) {
            if (pendingXrayStart === attempt) {
                pendingXrayStart = previous
                pendingPingSession = previousPingSession
            }
            throw error
        }
    }

    private fun startLivePing() {
        if (!activeSettings.pingEnabled) return
        val session = pendingPingSession ?: return
        livePingRunner?.stop()
        livePingRunner = LivePingRunner(this, session, activeSettings.pingUrl).also { it.start() }
    }

    private fun stopLivePing() {
        livePingRunner?.stop()
        livePingRunner = null
        pendingPingSession = null
    }

    override fun buildTunnel(): Builder {
        val settings = activeSettings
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

    private fun logConnectionDetails() {
        if (currentProfile?.isRrLocked == true) return
        if (activeSettings.localDns) {
            EventLog.info("DNS", "Local DNS: ${localDnsForConnection.joinToString(", ")}")
        } else if (customDnsForConnection.isNotEmpty()) {
            EventLog.info("DNS", "Custom DNS: ${customDnsForConnection.joinToString(", ")}")
        }
    }

    private fun isIpLiteral(value: String): Boolean {
        val address = value.trim().removePrefix("[").removeSuffix("]")
        val ipv4 = address.split('.')
        if (ipv4.size == 4 && ipv4.all { part ->
                part.isNotEmpty() && part.all(Char::isDigit) && part.toIntOrNull()?.let { it in 0..255 } == true
            }
        ) return true
        return address.contains(':') &&
            runCatching { java.net.InetAddress.getByName(address) is java.net.Inet6Address }.getOrDefault(false)
    }

    private fun configuredFakeIpPool(config: String): String? {
        return runCatching {
            val fakeIp = org.json.JSONObject(config).optJSONObject("dns")?.optJSONObject("fakeIp")
                ?: return@runCatching null
            if (!fakeIp.optBoolean("enabled", false)) return@runCatching null
            fakeIp.optString("ipv4Pool").takeIf { it.isNotBlank() }
                ?: AppSettings.FAKE_IP_IPV4_DEFAULT
        }.getOrNull()
    }

    private fun underlyingDnsServers(): List<String> {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        val network = selectedUnderlyingNetwork ?: run {
            val active = cm.activeNetwork
            val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
            if (active != null && activeCaps != null &&
                !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            ) {
                active
            } else {
                @Suppress("DEPRECATION")
                cm.allNetworks.firstOrNull { candidate ->
                    val caps = cm.getNetworkCapabilities(candidate) ?: return@firstOrNull false
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                }
            }
        } ?: return emptyList()
        return cm.getLinkProperties(network)?.dnsServers.orEmpty()
            .mapNotNull { address -> address.hostAddress?.takeIf { it.isNotBlank() } }
            .distinct()
    }

    private fun configuredTunnelDns(config: String): List<String> {
        if (currentProfile?.isRrLocked == true) return emptyList()
        return runCatching {
            val servers = org.json.JSONObject(config).optJSONObject("dns")?.optJSONArray("servers")
                ?: return@runCatching emptyList()
            buildList {
                for (index in 0 until servers.length()) {
                    val value = servers.opt(index)
                    val address = when (value) {
                        is String -> value
                        is org.json.JSONObject -> value.optString("address")
                        else -> ""
                    }.trim()
                    if (address.isNotEmpty()) add(address)
                }
            }.distinct()
        }.getOrDefault(emptyList())
    }

    private fun handleStop() {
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
        EventLog.info("STOP", "Disconnecting")
        stopLivePing()
        stopTrafficTicker()
        VpnState.stopping()
        syncExternalSurfaces()
        runCatching { stopXrayTunnel() }
            .onFailure { EventLog.exception("STOP", "Xray stop failed", it, currentProfile?.isRrLocked == true) }
        RustSshBridge.stop()
        ShizukuCaptivePortal.restoreOnVpnStopAsync(this)
        VpnState.stopped()
        currentProfile = null
        syncExternalSurfaces()
        logDisconnectedOnce()
        stopForegroundCompat()
        stopSelf()
    }

    override fun onXrayTunnelStarted(callbackId: Long) {
        val attempt = pendingXrayStart ?: return
        if (attempt.callbackId != callbackId) return
        pendingXrayStart = null
        if (activeSettings.bindUnderlyingNetwork) {
            bindActiveUnderlyingNetwork()
        } else {
            runCatching { setUnderlyingNetworks(null) }
        }
        VpnState.connected()
        val profile = currentProfile
        if (profile?.isRrLocked != true && profile != null && !isIpLiteral(profile.server)) {
            val dnsServers = underlyingDnsServers()
            if (dnsServers.isNotEmpty()) {
                EventLog.info("DNS", "DNS resolution of ${profile.server} via system DNS (${dnsServers.joinToString(", ")})")
            }
        }
        EventLog.info("XRAY", "Core: xray-rust ${BuildConfig.XRAY_RUST_SDK_VERSION}")
        EventLog.info("XRAY", "Xray core started")
        if (activeSettings.ipv6Route) {
            EventLog.info("VPN", "IPv6 enabled")
        }
        logConnectionDetails()
        EventLog.info("VPN", "VPN connected")
        startLivePing()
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

    override fun onXrayTunnelStartFailed(callbackId: Long, error: Throwable) {
        val attempt = pendingXrayStart ?: return
        if (attempt.callbackId != callbackId) return
        pendingXrayStart = null
        val fallback = attempt.pingFallbackConfig
        if (fallback != null) {
            pendingPingSession = null
            EventLog.warning("PING", "Ping unavailable")
            runCatching { startTrackedXrayTunnel(fallback, activeSettings) }
                .onFailure { fail(startFailureMessage(it)) }
            return
        }
        fail(startFailureMessage(error))
    }

    override fun onXrayTunnelFatalError(error: Throwable) {
        fail("Tunnel stopped unexpectedly: ${safeMessage(error)}")
    }

    override fun networkChangeRebindEnabled(): Boolean = activeSettings.networkRebind || activeSettings.localDns

    override fun selectUnderlyingNetwork(
        candidates: List<XrayUnderlyingNetwork>,
        previous: Network?,
    ): Network? {
        val chosen = super.selectUnderlyingNetwork(candidates, previous)
        selectedUnderlyingNetwork = chosen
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
        selectedUnderlyingNetwork = chosen
        runCatching { setUnderlyingNetworks(chosen?.let { arrayOf(it) }) }
    }

    override fun onXrayNetworkRebind(result: XrayNetworkRebindResult) {
        EventLog.info("NETWORK", "Network changed · rebind requested (generation ${result.sessionGeneration})")
        if (currentProfile?.protocol == Protocol.SSH) RustSshBridge.rebind()
        if (activeSettings.localDns) {
            val updatedDns = underlyingDnsServers()
            if (updatedDns.isNotEmpty() && updatedDns != localDnsForConnection) {
                localDnsForConnection = updatedDns
                val profileId = currentProfile?.id
                notifHandler.post {
                    if (VpnState.phase == VpnPhase.CONNECTED && activeSettings.localDns && currentProfile?.id == profileId) {
                        EventLog.info("DNS", "Local DNS changed · reconnecting with active network DNS")
                        handleReconnect(profileId)
                    }
                }
            }
        }
    }

    override fun onXrayNetworkChangeError(error: Exception) {
        EventLog.exception("NETWORK", "Network change error", error, currentProfile?.isRrLocked == true)
    }

    override fun onRevoke() {
        val wasActive = VpnState.phase == VpnPhase.CONNECTED ||
            VpnState.phase == VpnPhase.CONNECTING || VpnState.phase == VpnPhase.STOPPING
        if (wasActive) EventLog.info("STOP", "Disconnecting")
        connectGeneration.incrementAndGet()
        EventLog.warning("VPN", "VPN permission revoked by the system")
        runCatching { stopXrayTunnel() }
            .onFailure { EventLog.exception("VPN", "Tunnel cleanup after revoke failed", it, currentProfile?.isRrLocked == true) }
        RustSshBridge.stop()
        ShizukuCaptivePortal.restoreOnVpnStopAsync(this)
        stopLivePing()
        stopTrafficTicker()
        if (wasActive) logDisconnectedOnce()
        VpnState.failed("VPN access was revoked")
        syncExternalSurfaces()
        currentProfile = null
        stopForegroundCompat()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        val wasActive = VpnState.phase == VpnPhase.CONNECTED ||
            VpnState.phase == VpnPhase.CONNECTING || VpnState.phase == VpnPhase.STOPPING
        if (wasActive) EventLog.info("STOP", "Disconnecting")
        connectGeneration.incrementAndGet()
        stopLivePing()
        stopTrafficTicker()
        RustSshBridge.stop()
        if (wasActive) logDisconnectedOnce()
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

    private fun fail(message: String) {
        stopLivePing()
        RustSshBridge.stop()
        ShizukuCaptivePortal.restoreOnVpnStopAsync(this)
        stopTrafficTicker()
        val safeFailure = if (currentProfile?.isRrLocked == true) "Connection failed" else message
        VpnState.failed(safeFailure)
        syncExternalSurfaces()
        EventLog.error("CONNECT", safeFailure)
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

    private fun logDisconnectedOnce() {
        if (disconnectedLogged) return
        disconnectedLogged = true
        EventLog.info("STOP", "Disconnected")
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
