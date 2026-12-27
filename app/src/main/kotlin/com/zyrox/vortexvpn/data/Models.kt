package com.zyrox.vortexvpn.data

import kotlinx.serialization.Serializable

@Serializable
enum class ProtocolKind(val label: String) {
    VLESS("VLESS"),
    VMESS("VMess"),
    TROJAN("Trojan"),
    SHADOWSOCKS("Shadowsocks"),
    WIREGUARD("WireGuard"),
    CUSTOM_RAW("Custom JSON");

    fun supportsUdp(): Boolean = true
}

@Serializable
enum class DnsPreset(val label: String, val ip: String) {
    CLOUDFLARE("Cloudflare (1.1.1.1)", "1.1.1.1"),
    GOOGLE("Google (8.8.8.8)", "8.8.8.8"),
    QUAD9("Quad9 (9.9.9.9)", "9.9.9.9"),
    ADGUARD("AdGuard (94.140.14.14)", "94.140.14.14"),
    CUSTOM("Custom DNS IP", "1.1.1.1")
}

@Serializable
data class VpnProfile(
    val id: String,
    val name: String,
    val protocol: ProtocolKind,
    val server: String,
    val port: Int,
    val rawUri: String,
    val outboundJson: String,
    val sni: String? = null,
    val hostHeader: String? = null,
    val path: String? = null,
    val transport: String? = null,
    val utlsFingerprint: String? = null,
    val allowInsecure: Boolean = false,
    val latencyMs: Int? = null,
    val lastTestedAt: String? = null,
    val sourceGroup: String = "Imported",
    val createdAt: String = ""
)

@Serializable
data class AppSettings(
    val selectedProfileId: String? = null,
    val mtu: Int = 8500,
    val blockIpv6: Boolean = true,
    val dnsShield: Boolean = true,
    val dnsPreset: DnsPreset = DnsPreset.CLOUDFLARE,
    val customDns: String = "1.1.1.1",
    val optimizeWebQuic: Boolean = true,
    val autoSniInsecure: Boolean = true,
    val tlsFragment: Boolean = false,
    val enableMux: Boolean = false,
    val tcpKeepAliveSecs: Int = 15,
    val keepScreenAwakeDuringTest: Boolean = true,
    val priorityVpnDomains: List<String> = listOf("online-fix.me"),
    val directBypassDomains: List<String> = emptyList(),
    val socksPort: Int = 10808,
    val httpPort: Int = 10809
)

@Serializable
enum class ConnectionPhase {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    DISCONNECTING
}

data class TelemetrySnapshot(
    val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val profileId: String? = null,
    val profileName: String? = null,
    val protocol: String? = null,
    val upBps: Long = 0L,
    val downBps: Long = 0L,
    val totalUpBytes: Long = 0L,
    val totalDownBytes: Long = 0L,
    val pingMs: Int? = null,
    val connectedSinceEpochMs: Long? = null,
    val networkTransitionsSurvived: Int = 0,
    val underlyingNetworkLabel: String = "Standby",
    val exitIp: String? = null,
    val tunnelWarning: String? = null,
    val lastError: String? = null
)

data class SpeedTestProgress(
    val stage: String = "idle",
    val progressPct: Int = 0,
    val pingMs: Double = 0.0,
    val jitterMs: Double = 0.0,
    val downloadMbps: Double = 0.0,
    val uploadMbps: Double = 0.0
)

@Serializable
data class SpeedTestResult(
    val id: String,
    val timestamp: String,
    val viaVpn: Boolean,
    val profileName: String,
    val pingMs: Double,
    val jitterMs: Double,
    val downloadMbps: Double,
    val uploadMbps: Double,
    val exitIp: String,
    val country: String,
    val isp: String
)

data class SiteCheckResult(
    val url: String,
    val statusCode: Int,
    val latencyMs: Int,
    val ok: Boolean,
    val viaVpn: Boolean,
    val detail: String
)
