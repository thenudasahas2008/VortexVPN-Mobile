package com.zyrox.vortexvpn.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.zyrox.vortexvpn.MainActivity
import com.zyrox.vortexvpn.R
import com.zyrox.vortexvpn.core.SpeedTestEngine
import com.zyrox.vortexvpn.core.XrayConfigBuilder
import com.zyrox.vortexvpn.data.AppSettings
import com.zyrox.vortexvpn.data.ConnectionPhase
import com.zyrox.vortexvpn.data.DnsPreset
import com.zyrox.vortexvpn.data.ProfileStore
import com.zyrox.vortexvpn.data.ProtocolKind
import com.zyrox.vortexvpn.data.TelemetrySnapshot
import com.zyrox.vortexvpn.data.VpnProfile
import hev.htproxy.TProxyService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

class VortexVpnService : VpnService() {

    companion object {
        const val ACTION_CONNECT = "com.zyrox.vortexvpn.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.zyrox.vortexvpn.ACTION_DISCONNECT"
        const val EXTRA_PROFILE_ID = "extra_profile_id"

        private const val CHANNEL_ID = "vortexvpn_shield_live"
        private const val NOTIF_ID = 7071

        fun startConnect(context: Context, profileId: String): Result<Unit> = runCatching {
            val intent = Intent(context, VortexVpnService::class.java).apply {
                action = ACTION_CONNECT
                putExtra(EXTRA_PROFILE_ID, profileId)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun requestDisconnect(context: Context) {
            val intent = Intent(context, VortexVpnService::class.java).apply {
                action = ACTION_DISCONNECT
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tunnelMutex = Mutex()
    private var connectJob: Job? = null
    private var monitorJob: Job? = null
    private var tunFd: ParcelFileDescriptor? = null
    private var coreController: CoreController? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var sessionBaseUpBytes = 0L

    @Volatile
    private var sessionBaseDownBytes = 0L

    @Volatile
    private var userRequestedDisconnect = false

    @Volatile
    private var activeProfile: VpnProfile? = null

    @Volatile
    private var activeSettings: AppSettings = AppSettings()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                userRequestedDisconnect = true
                connectJob?.cancel()
                connectJob = null
                sessionBaseUpBytes = 0L
                sessionBaseDownBytes = 0L
                VpnRuntimeState.addLog("Disconnect requested inside VortexVPN")
                serviceScope.launch {
                    stopTunnelAndSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_CONNECT, null -> {
                userRequestedDisconnect = false
                val requestedId = intent?.getStringExtra(EXTRA_PROFILE_ID)
                promoteForeground("Starting VortexVPN Shield...", "Preparing encrypted tunnel")
                connectJob?.cancel()
                sessionBaseUpBytes = 0L
                sessionBaseDownBytes = 0L
                connectJob = serviceScope.launch {
                    startTunnel(requestedId, resetTotals = true)
                }
                return START_STICKY
            }
            else -> return START_STICKY
        }
    }

    /**
     * Intentionally keep the VPN foreground service alive when the user swipes
     * VortexVPN away from Android's Recents screen. Only explicit in-app Disconnect stops it.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        VpnRuntimeState.addLog("App cleared from Recents - VPN tunnel remains active")
        if (!userRequestedDisconnect && (coreController?.isRunning == true || tunFd != null)) {
            val name = activeProfile?.name ?: "Shield"
            promoteForeground("VortexVPN • $name", "Tunnel locked across Recents & calls")
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onRevoke() {
        VpnRuntimeState.addLog("System revoked VPN permission")
        userRequestedDisconnect = true
        serviceScope.launch { stopTunnelAndSelf() }
        super.onRevoke()
    }

    override fun onDestroy() {
        unregisterNetworkCallback()
        releaseWakeLock()
        monitorJob?.cancel()
        runCatching { TProxyService.TProxyStopService() }
        runCatching { coreController?.stopLoop() }
        runCatching { tunFd?.close() }
        serviceScope.cancel()
        super.onDestroy()
    }

    private suspend fun startTunnel(requestedProfileId: String?, resetTotals: Boolean = false) = tunnelMutex.withLock {
        if (userRequestedDisconnect) return@withLock
        val store = ProfileStore(applicationContext)
        val settings = store.loadSettings()
        val profiles = store.loadProfiles()
        val targetId = requestedProfileId ?: settings.selectedProfileId
        val profile = profiles.firstOrNull { it.id == targetId } ?: profiles.firstOrNull()

        if (profile == null) {
            VpnRuntimeState.addLog("No server profile selected")
            VpnRuntimeState.updateTelemetry {
                it.copy(
                    phase = ConnectionPhase.DISCONNECTED,
                    lastError = "No server config selected"
                )
            }
            stopTunnelLocked()
            return@withLock
        }

        // Tear down prior session handles cleanly without stopping the foreground service
        tearDownCoreAndTunOnly()

        val socksPort = pickFreeLocalPort(settings.socksPort)
        val httpPort = pickFreeLocalPort(settings.httpPort, exclude = socksPort)
        val effectiveSettings = settings.copy(socksPort = socksPort, httpPort = httpPort)
        VpnRuntimeState.activeHttpPort = httpPort

        activeProfile = profile
        activeSettings = effectiveSettings
        if (resetTotals) {
            VpnRuntimeState.resetChart()
        }
        VpnRuntimeState.updateTelemetry {
            it.copy(
                phase = if (resetTotals) ConnectionPhase.CONNECTING else ConnectionPhase.RECONNECTING,
                profileId = profile.id,
                profileName = profile.name,
                protocol = profile.protocol.label,
                upBps = 0L,
                downBps = 0L,
                totalUpBytes = if (resetTotals) 0L else it.totalUpBytes,
                totalDownBytes = if (resetTotals) 0L else it.totalDownBytes,
                pingMs = if (resetTotals) null else it.pingMs,
                exitIp = if (resetTotals) null else it.exitIp,
                tunnelWarning = null,
                lastError = null,
                networkTransitionsSurvived = if (resetTotals) 0 else it.networkTransitionsSurvived,
                underlyingNetworkLabel = detectActiveNetworkLabel()
            )
        }
        VpnRuntimeState.addLog("Connecting ${profile.name} (${profile.protocol.label})...")
        promoteForeground("VortexVPN • Connecting", "${profile.name} • Initializing")

        runCatching {
            ensureGeoAssets()
            acquireWakeLock()
            registerCallResilientNetworkCallback()

            // Resolve remote node IP BEFORE establishing TUN so Xray never hits a DNS deadlock
            val resolvedIp = resolveServerIp(profile.server, effectiveSettings.blockIpv6)
            if (!resolvedIp.isNullOrBlank() && !resolvedIp.equals(profile.server.trim(), ignoreCase = true)) {
                VpnRuntimeState.addLog("Resolved node ${profile.server} -> $resolvedIp")
            }

            // When allowInsecure or SNI spoofing is active, fetch the peer TLS cert SHA-256 for Xray v26 pinning
            val tlsPinSha256 = maybeFetchTlsCertPin(profile, effectiveSettings, resolvedIp)
            if (!tlsPinSha256.isNullOrBlank()) {
                VpnRuntimeState.addLog("Pinned peer TLS cert SHA-256 (${tlsPinSha256.take(12)}...)")
            }

            val envDir = File(filesDir, "xray_env").apply { mkdirs() }
            Libv2ray.initCoreEnv(envDir.absolutePath, "")

            val xrayJson = XrayConfigBuilder.buildConfig(profile, effectiveSettings, resolvedIp, tlsPinSha256)
            File(envDir, "active_xray.json").writeText(xrayJson, Charsets.UTF_8)

            val coreFailureHint = AtomicReference<String?>(null)
            val controller = Libv2ray.newCoreController(object : CoreCallbackHandler {
                override fun onEmitStatus(code: Long, msg: String?): Long {
                    if (!msg.isNullOrBlank()) {
                        VpnRuntimeState.addLog("[Core] $msg")
                        if (msg.contains("error", ignoreCase = true) || msg.contains("failed", ignoreCase = true)) {
                            coreFailureHint.set(msg)
                        }
                    }
                    return 0L
                }

                override fun shutdown(): Long = 0L
                override fun startup(): Long = 0L
            })
            coreController = controller
            controller.startLoop(xrayJson, 0)

            // Wait until Xray's local SOCKS5 port is actually accepting TCP connections BEFORE hijacking device routes
            val socksReady = waitForSocksReady(controller, effectiveSettings.socksPort, timeoutMs = 3500L)
            if (!socksReady) {
                val hint = coreFailureHint.get()?.let { " ($it)" }.orEmpty()
                error("Tunnel core failed to open local proxy port$hint")
            }

            val prepIntent = runCatching { prepare(this@VortexVpnService) }.getOrNull()
            if (prepIntent != null) {
                error("VPN permission not granted by Android yet - tap Connect again and press OK on VPN dialog")
            }

            val initialMtu = if (profile.protocol == ProtocolKind.WIREGUARD) {
                effectiveSettings.mtu.coerceIn(1280, 1420)
            } else {
                effectiveSettings.mtu.coerceIn(1280, 4096)
            }
            val dnsIp = if (effectiveSettings.dnsPreset == DnsPreset.CUSTOM) {
                effectiveSettings.customDns.trim().takeIf { it.isNotEmpty() } ?: "1.1.1.1"
            } else effectiveSettings.dnsPreset.ip

            var lastTunFailure: String? = null
            fun establishTun(tunMtu: Int, includeIpv6: Boolean): ParcelFileDescriptor? {
                return try {
                    val b = Builder()
                        .setSession("VortexVPN • ${profile.name}")
                        .setMtu(tunMtu)
                        .addAddress("10.10.10.1", 30)
                        .addRoute("0.0.0.0", 0)
                        .addDnsServer(dnsIp)
                    if (includeIpv6) {
                        b.addAddress("fd00::1", 126)
                        b.addRoute("::/0", 0)
                    }
                    if (dnsIp != "8.8.8.8") {
                        b.addDnsServer("8.8.8.8")
                    }
                    b.setBlocking(false)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        b.setMetered(false)
                    }
                    runCatching { b.addDisallowedApplication(packageName) }
                        .onFailure { VpnRuntimeState.addLog("Warning: could not exclude self UID (${it.message})") }
                    val fd = b.establish()
                    if (fd == null) {
                        lastTunFailure = "Builder.establish() returned null (mtu=$tunMtu, ipv6=$includeIpv6)"
                    }
                    fd
                } catch (t: Throwable) {
                    lastTunFailure = "${t::class.java.simpleName}: ${t.message}"
                    VpnRuntimeState.addLog("TUN attempt failed (mtu=$tunMtu, ipv6=$includeIpv6): $lastTunFailure")
                    null
                }
            }

            var mtu = initialMtu
            var usedIpv6 = true
            var established = establishTun(mtu, includeIpv6 = true)
            if (established == null && mtu != 1500) {
                VpnRuntimeState.addLog("Retrying TUN with 1500 MTU...")
                mtu = 1500
                established = establishTun(1500, includeIpv6 = true)
            }
            if (established == null) {
                VpnRuntimeState.addLog("Retrying TUN in IPv4-only mode (mtu=$mtu)...")
                usedIpv6 = false
                established = establishTun(mtu, includeIpv6 = false)
            }
            if (established == null) {
                error("Android could not open VPN interface ($lastTunFailure). Turn off any other VPN / Always-on VPN in Phone Settings -> VPN.")
            }
            tunFd = established

            val yamlFile = File(envDir, "tun2socks.yml")
            val ipv6YamlLine = if (usedIpv6) "\n                  ipv6: 'fd00::1'" else ""
            val yaml = """
                tunnel:
                  name: tun0
                  mtu: $mtu
                  multi-queue: false
                  ipv4: 10.10.10.1$ipv6YamlLine
                socks5:
                  port: ${effectiveSettings.socksPort}
                  address: 127.0.0.1
                  udp: 'udp'
                misc:
                  task-stack-size: 131072
                  tcp-buffer-size: 2097152
                  connect-timeout: 10000
                  tcp-read-write-timeout: 300000
                  udp-read-write-timeout: 60000
                  limit-nofile: 65535
                  log-level: warn
            """.trimIndent()
            yamlFile.writeText(yaml, Charsets.UTF_8)

            val started = TProxyService.TProxyStartService(yamlFile.absolutePath, established.fd)
            if (!started) {
                error("Failed starting native packet tunnel engine")
            }

            // Wait up to 1.2s for core & hev-socks5-tunnel thread initialization; never fail falsely if TProxyIsRunning lags
            var tunReady = false
            for (i in 0 until 12) {
                delay(100)
                if (!controller.isRunning) {
                    val hint = coreFailureHint.get()?.let { " - $it" }.orEmpty()
                    error("Tunnel core stopped during startup$hint")
                }
                if (TProxyService.TProxyIsRunning()) {
                    tunReady = true
                    break
                }
            }
            if (!tunReady) {
                VpnRuntimeState.addLog("Notice: packet engine running (late status flag)")
            }

            val connectedAt = System.currentTimeMillis()
            VpnRuntimeState.updateTelemetry {
                it.copy(
                    phase = ConnectionPhase.CONNECTED,
                    connectedSinceEpochMs = it.connectedSinceEpochMs ?: connectedAt,
                    lastError = null
                )
            }
            VpnRuntimeState.addLog("Tunnel connected & call-resilient shield active (SOCKS ${effectiveSettings.socksPort})")
            promoteForeground("VortexVPN • Protected", "${profile.name} • Tap to open")

            launchTelemetryLoops(controller, profile, effectiveSettings)
        }.onFailure { err ->
            val msg = err.message ?: "Tunnel startup error"
            VpnRuntimeState.addLog("Connect failed: $msg")
            VpnRuntimeState.updateTelemetry {
                it.copy(
                    phase = ConnectionPhase.DISCONNECTED,
                    lastError = msg,
                    connectedSinceEpochMs = null
                )
            }
            stopTunnelLocked(preserveError = true)
        }
    }

    private fun launchTelemetryLoops(
        controller: CoreController,
        profile: VpnProfile,
        settings: AppSettings
    ) {
        monitorJob?.cancel()
        monitorJob = serviceScope.launch {
            // 1. Initial Exit IP & delay probe
            launch {
                delay(550)
                val (exitIp, _, _) = SpeedTestEngine.fetchGeoIp(viaVpn = true, httpPort = settings.httpPort)
                if (exitIp != "Unavailable") {
                    VpnRuntimeState.updateTelemetry { it.copy(exitIp = exitIp) }
                    VpnRuntimeState.addLog("Verified VPN Exit IP: $exitIp")
                }
            }

            var prevTx = 0L
            var prevRx = 0L
            var prevTimeMs = System.currentTimeMillis()
            var tick = 0
            val baseTx = sessionBaseUpBytes
            val baseRx = sessionBaseDownBytes
            val staleDelayStreak = AtomicInteger(0)
            val lastProbeRxBytes = AtomicLong(0L)

            while (isActive && !userRequestedDisconnect) {
                delay(1000)
                if (userRequestedDisconnect) break

                // Check core health & auto-recover if OS or idle stalled it
                if (!controller.isRunning) {
                    VpnRuntimeState.addLog("Tunnel core paused - recovering automatically...")
                    VpnRuntimeState.updateTelemetry {
                        it.copy(
                            phase = ConnectionPhase.RECONNECTING,
                            upBps = 0L,
                            downBps = 0L
                        )
                    }
                    sessionBaseUpBytes = baseTx + prevTx
                    sessionBaseDownBytes = baseRx + prevRx
                    delay(1200)
                    if (!userRequestedDisconnect) {
                        serviceScope.launch {
                            startTunnel(profile.id, resetTotals = false)
                        }
                    }
                    break
                }

                // Exact TX/RX traffic bytes directly from hev-socks5-tunnel C JNI
                val stats = runCatching { TProxyService.TProxyGetStats() }.getOrNull()
                val nowMs = System.currentTimeMillis()
                val dtSec = ((nowMs - prevTimeMs).coerceAtLeast(250L)) / 1000.0
                if (stats != null && stats.size >= 4) {
                    val txBytes = stats[1].coerceAtLeast(0L) // TUN -> SOCKS5 (Upload)
                    val rxBytes = stats[3].coerceAtLeast(0L) // SOCKS5 -> TUN (Download)
                    val deltaUp = if (prevTx > 0 && txBytes >= prevTx) txBytes - prevTx else if (prevTx == 0L) txBytes else 0L
                    val deltaDown = if (prevRx > 0 && rxBytes >= prevRx) rxBytes - prevRx else if (prevRx == 0L) rxBytes else 0L
                    prevTx = txBytes
                    prevRx = rxBytes
                    prevTimeMs = nowMs

                    val upBps = (deltaUp / dtSec).toLong()
                    val downBps = (deltaDown / dtSec).toLong()
                    VpnRuntimeState.pushChartSample(downBps, upBps)
                    VpnRuntimeState.updateTelemetry {
                        it.copy(
                            upBps = upBps,
                            downBps = downBps,
                            totalUpBytes = baseTx + txBytes,
                            totalDownBytes = baseRx + rxBytes
                        )
                    }

                    if (tick % 2 == 0) {
                        val dlStr = formatRate(downBps)
                        val ulStr = formatRate(upBps)
                        promoteForeground("VortexVPN • ${profile.name}", "↓ $dlStr   ↑ $ulStr")
                    }
                }

                tick++
                if (tick == 1 || tick % 6 == 0) {
                    val curRxSnapshot = prevRx
                    launch {
                        val prevMeasuredRx = lastProbeRxBytes.getAndSet(curRxSnapshot)
                        if (curRxSnapshot > prevMeasuredRx) {
                            staleDelayStreak.set(0)
                        }
                        var delayMs = runCatching {
                            controller.measureDelay("https://www.gstatic.com/generate_204")
                        }.getOrDefault(-1L)
                        if (delayMs <= 0L) {
                            delayMs = runCatching {
                                controller.measureDelay("https://cp.cloudflare.com/generate_204")
                            }.getOrDefault(-1L)
                        }
                        if (delayMs > 0) {
                            staleDelayStreak.set(0)
                            VpnRuntimeState.updateTelemetry {
                                it.copy(pingMs = delayMs.toInt(), tunnelWarning = null)
                            }
                        } else if (curRxSnapshot <= prevMeasuredRx && tick >= 6) {
                            val streak = staleDelayStreak.incrementAndGet()
                            if (streak >= 4 && !userRequestedDisconnect) {
                                staleDelayStreak.set(0)
                                VpnRuntimeState.addLog("Tunnel stalled silently - recovering automatically...")
                                VpnRuntimeState.updateTelemetry {
                                    it.copy(
                                        phase = ConnectionPhase.RECONNECTING,
                                        upBps = 0L,
                                        downBps = 0L,
                                        tunnelWarning = "Recovering stalled tunnel automatically..."
                                    )
                                }
                                sessionBaseUpBytes = baseTx + prevTx
                                sessionBaseDownBytes = baseRx + prevRx
                                serviceScope.launch {
                                    startTunnel(profile.id, resetTotals = false)
                                }
                            } else {
                                VpnRuntimeState.updateTelemetry {
                                    it.copy(tunnelWarning = "Server handshake timed out - verify active config, SNI, or server port")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun registerCallResilientNetworkCallback() {
        unregisterNetworkCallback()
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val label = describeNetwork(cm, network)
                VpnRuntimeState.addLog("Network ready ($label) - keeping tunnel alive")
                VpnRuntimeState.updateTelemetry {
                    val prev = it.underlyingNetworkLabel
                    val switched = prev != "Standby" && prev != label
                    it.copy(
                        underlyingNetworkLabel = label,
                        networkTransitionsSurvived = if (switched) it.networkTransitionsSurvived + 1 else it.networkTransitionsSurvived
                    )
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    runCatching { setUnderlyingNetworks(null) }
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                val label = describeCaps(caps)
                VpnRuntimeState.updateTelemetry { it.copy(underlyingNetworkLabel = label) }
            }

            override fun onLost(network: Network) {
                // During phone calls or Wi-Fi/4G handoffs, DO NOT disconnect VpnService!
                // Xray will transparently open new sockets once radio stabilizes.
                VpnRuntimeState.addLog("Underlying carrier handoff / call transition - holding VPN tunnel")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                    runCatching { setUnderlyingNetworks(null) }
                }
            }
        }
        networkCallback = cb
        runCatching { cm.registerNetworkCallback(req, cb) }
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun detectActiveNetworkLabel(): String {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return "Online"
        val net = cm.activeNetwork ?: return "Connecting"
        return describeNetwork(cm, net)
    }

    private fun describeNetwork(cm: ConnectivityManager, network: Network): String {
        val caps = cm.getNetworkCapabilities(network) ?: return "Network"
        return describeCaps(caps)
    }

    private fun describeCaps(caps: NetworkCapabilities): String = when {
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Mobile Data"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
        else -> "Network"
    }

    private fun tearDownCoreAndTunOnly() {
        monitorJob?.cancel()
        monitorJob = null
        val wasRunning = runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(false)
        runCatching { TProxyService.TProxyStopService() }
        runCatching { coreController?.stopLoop() }
        coreController = null
        runCatching { tunFd?.close() }
        tunFd = null
        if (wasRunning) {
            runCatching { Thread.sleep(80) }
        }
    }

    private suspend fun waitForSocksReady(controller: CoreController, port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (controller.isRunning) {
                val listening = runCatching {
                    Socket().use { sock ->
                        sock.connect(InetSocketAddress("127.0.0.1", port), 150)
                    }
                    true
                }.getOrDefault(false)
                if (listening) return true
            }
            delay(50)
        }
        return false
    }

    private fun resolveServerIp(host: String, preferIpv4: Boolean): String? {
        val clean = host.trim().trimStart('[').trimEnd(']')
        if (clean.isEmpty() || clean == "custom") return null
        val parts = clean.split('.')
        if (clean.contains(':') || (parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true })) {
            return clean
        }
        val cm = getSystemService(ConnectivityManager::class.java)
        val activeNet = cm?.activeNetwork
        val addrs = runCatching {
            activeNet?.getAllByName(clean)?.toList()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
            ?: runCatching { InetAddress.getAllByName(clean).toList() }.getOrNull().orEmpty()
        val chosen = if (preferIpv4) {
            addrs.firstOrNull { it is Inet4Address } ?: addrs.firstOrNull()
        } else {
            addrs.firstOrNull()
        }
        return chosen?.hostAddress
    }

    private fun maybeFetchTlsCertPin(
        profile: VpnProfile,
        settings: AppSettings,
        resolvedIp: String?
    ): String? {
        if (profile.protocol == ProtocolKind.WIREGUARD) return null
        val sni = profile.sni?.trim()?.takeIf { it.isNotEmpty() }
        val srv = profile.server.trim()
        val hasMismatch = !sni.isNullOrEmpty() && srv.isNotEmpty() && !sni.equals(srv, ignoreCase = true)
        if (!profile.allowInsecure && !(settings.autoSniInsecure && hasMismatch)) {
            return null
        }
        if (profile.outboundJson.contains("reality", ignoreCase = true)) return null
        if (profile.outboundJson.contains("pinnedPeerCertSha256", ignoreCase = true)) return null

        val targetHost = resolvedIp?.takeIf { it.isNotEmpty() } ?: srv
        if (targetHost.isEmpty() || targetHost == "custom" || profile.port <= 0) return null

        return runCatching {
            val tm = arrayOf<javax.net.ssl.TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val sslCtx = SSLContext.getInstance("TLS").apply { init(null, tm, SecureRandom()) }
            val net = findNonVpnNetwork()
            val baseSocket = runCatching {
                net?.socketFactory?.createSocket()?.apply {
                    soTimeout = 4000
                    connect(InetSocketAddress(targetHost, profile.port), 4000)
                }
            }.getOrNull() ?: Socket().apply {
                soTimeout = 4000
                connect(InetSocketAddress(targetHost, profile.port), 4000)
            }
            val sniHost = sni ?: srv.takeIf { it.isNotEmpty() && it != "custom" } ?: targetHost
            val sslSocket = (sslCtx.socketFactory.createSocket(baseSocket, sniHost, profile.port, true) as SSLSocket).apply {
                soTimeout = 4000
                val params = sslParameters
                if (!sni.isNullOrEmpty() && !isLiteralIpv4Or6(sni)) {
                    params.serverNames = listOf(SNIHostName(sni))
                }
                params.applicationProtocols = arrayOf("h2", "http/1.1")
                sslParameters = params
                startHandshake()
            }
            val cert = sslSocket.session.peerCertificates.firstOrNull()
            runCatching { sslSocket.close() }
            if (cert != null) {
                val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                digest.joinToString("") { b -> String.format(Locale.US, "%02x", b.toInt() and 0xff) }
            } else null
        }.onFailure { err ->
            VpnRuntimeState.addLog("TLS cert probe fallback (${err.message ?: "handshake unavailable"})")
        }.getOrNull()
    }

    private fun findNonVpnNetwork(): Network? {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return null
        val active = cm.activeNetwork
        if (active != null) {
            val caps = cm.getNetworkCapabilities(active)
            if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) {
                return active
            }
        }
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        }
    }

    private fun isLiteralIpv4Or6(host: String): Boolean {
        val clean = host.trim().trimStart('[').trimEnd(']')
        if (clean.contains(':')) return true
        val parts = clean.split('.')
        return parts.size == 4 && parts.all { p -> p.toIntOrNull()?.let { it in 0..255 } == true }
    }

    private suspend fun stopTunnelAndSelf() = tunnelMutex.withLock {
        stopTunnelLocked(preserveError = false)
    }

    private fun stopTunnelLocked(preserveError: Boolean = false) {
        unregisterNetworkCallback()
        tearDownCoreAndTunOnly()
        releaseWakeLock()
        VpnRuntimeState.updateTelemetry { cur ->
            TelemetrySnapshot(
                phase = ConnectionPhase.DISCONNECTED,
                lastError = if (preserveError) cur.lastError else null
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun pickFreeLocalPort(preferred: Int, exclude: Int? = null): Int {
        if (preferred > 0 && preferred != exclude) {
            val ok = runCatching {
                ServerSocket(preferred).use { true }
            }.getOrDefault(false)
            if (ok) return preferred
        }
        repeat(4) {
            val chosen = runCatching {
                ServerSocket(0).use { it.localPort }
            }.getOrNull()
            if (chosen != null && chosen != exclude) return chosen
        }
        return preferred
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VortexVPN::TunnelWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    private fun ensureGeoAssets() {
        val envDir = File(filesDir, "xray_env").apply { mkdirs() }
        listOf("geoip.dat", "geosite.dat").forEach { name ->
            val dst = File(envDir, name)
            if (!dst.exists() || dst.length() < 1024L) {
                runCatching {
                    assets.open(name).use { input ->
                        dst.outputStream().use { out -> input.copyTo(out) }
                    }
                }
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "VortexVPN Active Shield",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Shows live VPN tunnel speed and keeps connection active across calls & Recents"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun promoteForeground(title: String, text: String) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_shield)
            .setColor(0xFF22D3EE.toInt())
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun formatRate(bps: Long): String {
        val mbps = (bps * 8.0) / 1_000_000.0
        return String.format(Locale.US, "%.2f Mbps", mbps)
    }
}
