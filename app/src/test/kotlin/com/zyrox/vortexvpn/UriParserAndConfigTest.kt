package com.zyrox.vortexvpn

import com.zyrox.vortexvpn.core.AppUpdateManager
import com.zyrox.vortexvpn.core.UriParser
import com.zyrox.vortexvpn.core.XrayConfigBuilder
import com.zyrox.vortexvpn.data.AppSettings
import com.zyrox.vortexvpn.data.ProtocolKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UriParserAndConfigTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun parsesVlessFlowNoneStripsEarlyDataAndAutoSniInsecure() {
        val uri = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@139.162.57.154:443?security=tls&sni=fast.com&flow=none&type=ws&host=fast.com&path=%2Fws%3Fed%3D2048#BUY"
        val list = UriParser.parseImportText(uri, "Clipboard").getOrThrow()
        assertEquals(1, list.size)
        val p = list.first()
        assertEquals(ProtocolKind.VLESS, p.protocol)
        assertEquals("BUY", p.name)
        assertEquals("139.162.57.154", p.server)
        assertEquals("fast.com", p.sni)

        val settings = AppSettings(autoSniInsecure = true, optimizeWebQuic = true, priorityVpnDomains = listOf("https://online-fix.me/"))
        val samplePin = "ae243d668ec9c7f74a0dcd1ad21c6676b4efe30c39728934b362093af886bf77"
        val cfgStr = XrayConfigBuilder.buildConfig(
            p,
            settings,
            resolvedServerIp = "139.162.57.154",
            fetchedCertSha256 = samplePin
        )
        val root = json.parseToJsonElement(cfgStr).jsonObject

        val outbounds = root["outbounds"]!!.jsonArray
        val proxyOb = outbounds[0].jsonObject
        val vlessSettings = proxyOb["settings"]!!.jsonObject
        assertFalse(vlessSettings.containsKey("vnext"))
        assertFalse(vlessSettings.containsKey("users"))
        assertEquals("139.162.57.154", vlessSettings["address"]!!.jsonPrimitive.content)
        assertNull(vlessSettings["flow"])
        assertEquals("none", vlessSettings["encryption"]!!.jsonPrimitive.content)
        assertEquals("b831381d-6324-4d53-ad4f-8cda48b30811", vlessSettings["id"]!!.jsonPrimitive.content)
        assertTrue(outbounds.any { it.jsonObject["tag"]?.jsonPrimitive?.content == "dns-out" && it.jsonObject["protocol"]?.jsonPrimitive?.content == "dns" })
        val blockOb = outbounds.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "block" }.jsonObject
        assertEquals("blackhole", blockOb["protocol"]!!.jsonPrimitive.content)
        assertFalse(blockOb.containsKey("settings"))

        val stream = proxyOb["streamSettings"]!!.jsonObject
        assertEquals("/ws", stream["wsSettings"]!!.jsonObject["path"]!!.jsonPrimitive.content)
        val tls = stream["tlsSettings"]!!.jsonObject
        assertFalse(tls.containsKey("allowInsecure"))
        assertEquals(samplePin, tls["pinnedPeerCertSha256"]!!.jsonPrimitive.content)
        assertFalse(stream["sockopt"]!!.jsonObject.containsKey("tcpNoDelay"))
        assertEquals("AsIs", root["routing"]!!.jsonObject["domainStrategy"]!!.jsonPrimitive.content)

        val rules = root["routing"]!!.jsonObject["rules"]!!.jsonArray
        assertEquals("53", rules[0].jsonObject["port"]!!.jsonPrimitive.content)
        assertEquals("dns-out", rules[0].jsonObject["outboundTag"]!!.jsonPrimitive.content)
        assertEquals("443", rules[1].jsonObject["port"]!!.jsonPrimitive.content)
        assertEquals("block", rules[1].jsonObject["outboundTag"]!!.jsonPrimitive.content)
        assertEquals("::/0", rules.last().jsonObject["ip"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("block", rules.last().jsonObject["outboundTag"]!!.jsonPrimitive.content)
    }

    @Test
    fun parsesVmessTrojanShadowsocksAndWireGuardConf() {
        val vmessJson = """{"v":"2","ps":"SG Node","add":"1.2.3.4","port":"443","id":"b831381d-6324-4d53-ad4f-8cda48b30811","aid":"0","net":"ws","host":"cdn.test","path":"/v","tls":"tls"}"""
        val vmessB64 = java.util.Base64.getEncoder().encodeToString(vmessJson.toByteArray())
        val multi = """
            vmess://$vmessB64
            trojan://secret123@198.51.100.5:443?sni=tr.test&type=grpc&serviceName=g#TrojanNode
            ss://YWVzLTI1Ni1nY206cGFzc3dvcmQ=@198.51.100.6:8388#SSNode
        """.trimIndent()
        val res = UriParser.parseImportText(multi, "Multi").getOrThrow()
        assertEquals(3, res.size)
        assertEquals(ProtocolKind.VMESS, res[0].protocol)
        assertEquals(ProtocolKind.TROJAN, res[1].protocol)
        assertEquals(ProtocolKind.SHADOWSOCKS, res[2].protocol)

        val wgConf = """
            [Interface]
            PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
            Address = 10.66.66.2/32
            [Peer]
            PublicKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=
            Endpoint = 198.51.100.10:51820
        """.trimIndent()
        val wg = UriParser.parseImportText(wgConf, "WG").getOrThrow()
        assertEquals(ProtocolKind.WIREGUARD, wg.first().protocol)
        assertEquals(51820, wg.first().port)
    }

    @Test
    fun comparesMobileSemverCleanly() {
        assertTrue(AppUpdateManager.isNewerVersion("v1.0.3", "1.0.2"))
        assertTrue(AppUpdateManager.isNewerVersion("1.1.0", "1.0.9"))
        assertFalse(AppUpdateManager.isNewerVersion("1.0.2", "1.0.2"))
        assertFalse(AppUpdateManager.isNewerVersion("1.0.1", "1.0.2"))
    }

    @Test
    fun exportsShareableUriWithTunedFields() {
        val raw = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@old.example.com:443?security=tls&sni=old.sni&type=tcp#OldName"
        val orig = UriParser.parseImportText(raw, "Clipboard").getOrThrow().first()
        val tuned = orig.copy(name = "MyNode", server = "1.2.3.4", port = 8443, sni = "fast.com", allowInsecure = true)
        val exported = UriParser.exportShareUri(tuned)
        assertTrue(exported.startsWith("vless://b831381d-6324-4d53-ad4f-8cda48b30811@1.2.3.4:8443?"))
        assertTrue(exported.contains("sni=fast.com"))
        assertTrue(exported.contains("allowInsecure=1"))
        assertTrue(exported.endsWith("#MyNode"))
    }
}
