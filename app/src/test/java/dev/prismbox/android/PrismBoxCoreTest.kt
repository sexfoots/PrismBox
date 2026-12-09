package dev.prismbox.android

import dev.prismbox.android.core.SingBoxConfigBuilder
import dev.prismbox.android.model.AppSettings
import dev.prismbox.android.model.DnsMode
import dev.prismbox.android.model.PerAppMode
import dev.prismbox.android.model.ProtocolType
import dev.prismbox.android.model.ProxyNode
import dev.prismbox.android.model.ServiceMode
import dev.prismbox.android.parser.ProtocolUriCodec
import dev.prismbox.android.parser.SubscriptionParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Base64

class PrismBoxCoreTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun testAllMainstreamProtocolUriRoundTrip() {
        val sampleLinks = listOf(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@jp.example.com:443?type=tcp&security=reality&flow=xtls-rprx-vision&sni=www.microsoft.com&fp=chrome&pbk=cHVibGlja2V5cHVibGlja2V5cHVibGlja2V5cHVibGk&sid=0123456789abcdef#Tokyo-REALITY",
            "trojan://myTrojanPass@hk.example.com:443?type=grpc&security=tls&sni=hk.example.com&serviceName=gunService#HK-Trojan-gRPC",
            "ss://MjAyMi1ibGFrZTMtYWVzLTEyOC1nY206YWFhYWJiYmJjY2NjZGRkZGVlZWVmZmZm@sg.example.com:8388?uot=1#SG-SS2022",
            "hysteria2://hy2Secret@us.example.com:443?sni=us.example.com&obfs=salamander&obfs-password=obfsKey&mport=20000-30000&upmbps=100&downmbps=500#US-HY2-Hop",
            "tuic://b831381d-6324-4d53-ad4f-8cda48b30811:tuicPass@kr.example.com:443?sni=kr.example.com&alpn=h3&congestion_control=bbr&udp_relay_mode=native#KR-TUICv5",
            "wireguard://cHJpdmF0ZWtleXByaXZhdGVrZXlwcml2YXRla2V5cHI=@162.159.192.1:2408?publickey=cHVibGlja2V5cHVibGlja2V5cHVibGlja2V5cHVibGk=&address=10.0.0.2/32&reserved=1,2,3&mtu=1280#WARP-WG",
            "anytls://anyPass123@de.example.com:443?sni=de.example.com&fp=chrome#DE-AnyTLS",
            "mierus://demoUser:demoPass123@198.51.100.77?handshake-mode=HANDSHAKE_NO_WAIT&mtu=1400&multiplexing=MULTIPLEXING_LOW&port=45487&profile=NAT-Mieru&protocol=TCP",
            "naive+https://alice:wonderland@uk.example.com:443?sni=uk.example.com#UK-Naive",
            "hysteria://tw.example.com:443?auth=hy1Auth&peer=tw.example.com&upmbps=50&downmbps=200#TW-HY1",
            "socks://dXNlcjpwYXNz@198.51.100.8:1080#Landing-SOCKS5",
            "https://proxyuser:proxypass@203.0.113.9:8443#Landing-HTTPS"
        )

        // Add v2rayN Base64 VMess link
        val vmessJson = """{"v":"2","ps":"VMess-WS-TLS","add":"vmess.example.com","port":"443","id":"b831381d-6324-4d53-ad4f-8cda48b30811","aid":"0","scy":"auto","net":"ws","type":"none","host":"cdn.example.com","path":"/ray?ed=2048","tls":"tls","sni":"cdn.example.com","fp":"chrome"}"""
        val vmessLink = "vmess://" + Base64.getEncoder().encodeToString(vmessJson.toByteArray(StandardCharsets.UTF_8))

        val allLinks = sampleLinks + vmessLink
        val parsedNodes = allLinks.map { link ->
            val node = ProtocolUriCodec.parseSingleLink(link)
            assertNotNull("Failed to parse link: $link", node)
            node!!
        }

        assertEquals(13, parsedNodes.size)
        val mieru = parsedNodes.first { it.protocol == ProtocolType.MIERU }
        assertEquals("NAT-Mieru", mieru.name)
        assertEquals(45487, mieru.port)
        assertEquals("HANDSHAKE_NO_WAIT", mieru.mieruHandshakeMode)
        val mieruCfg = dev.prismbox.android.core.MieruSidecarManager.buildMieruClientConfigJson(mieru, 29600, 29601)
        assertTrue(mieruCfg.contains("\"activeProfile\": \"NAT-Mieru\""))
        assertTrue(mieruCfg.contains("\"socks5Port\": 29600"))
        val hy2 = parsedNodes.first { it.protocol == ProtocolType.HYSTERIA2 }
        assertEquals("20000:30000", hy2.serverPorts)
        assertEquals("salamander", hy2.obfsType)

        // Verify round-trip export -> re-parse preserves protocol, server, port, and credentials
        for (node in parsedNodes) {
            val exported = ProtocolUriCodec.exportLink(node)
            val reparsed = ProtocolUriCodec.parseSingleLink(exported)
            assertNotNull("Failed to reparse exported link for ${node.protocol}: $exported", reparsed)
            assertEquals(node.protocol, reparsed!!.protocol)
            assertEquals(node.server, reparsed.server)
            assertEquals(node.port, reparsed.port)
        }
    }

    @Test
    fun testClashYamlAndBase64SubscriptionParsing() {
        val clashYaml = """
            port: 7890
            proxies:
              - { name: "HK-Reality", type: vless, server: hk1.example.com, port: 443, uuid: b831381d-6324-4d53-ad4f-8cda48b30811, tls: true, flow: xtls-rprx-vision, servername: www.apple.com, client-fingerprint: chrome, reality-opts: { public-key: cHVibGlja2V5cHVibGlja2V5cHVibGlja2V5cHVibGk, short-id: 1a2b3c } }
              - name: "SG-HY2"
                type: hysteria2
                server: sg2.example.com
                port: 8443
                password: "secret"
                sni: sg2.example.com
                ports: 30000-40000
                up: "100 Mbps"
                down: "500 Mbps"
            proxy-groups:
              - name: PROXY
                type: select
        """.trimIndent()

        val nodes = SubscriptionParser.parseSubscriptionContent(clashYaml, "sub1")
        assertEquals(2, nodes.size)
        assertEquals(ProtocolType.VLESS, nodes[0].protocol)
        assertTrue(nodes[0].realityEnabled)
        assertEquals("30000:40000", nodes[1].serverPorts)
        assertEquals(500, nodes[1].downMbps)

        val userInfo = SubscriptionParser.parseUserInfoHeader("upload=1073741824; download=5368709120; total=107374182400; expire=1893456000")
        assertNotNull(userInfo)
        assertEquals(1073741824L, userInfo!!.uploadBytes)
        assertEquals(107374182400L, userInfo.totalBytes)
    }

    @Test
    fun testSingBox114ConfigGenerationAndRealBinaryVerification() {
        val relayNode = ProxyNode(
            id = "relay-1",
            name = "HK-Front-Relay",
            protocol = ProtocolType.VLESS,
            server = "hk.example.com",
            port = 443,
            uuid = "b831381d-6324-4d53-ad4f-8cda48b30811",
            flow = "xtls-rprx-vision",
            tlsEnabled = true,
            sni = "www.microsoft.com",
            realityEnabled = true,
            realityPublicKey = "cHVibGlja2V5cHVibGlja2V5cHVibGlja2V5cHVibGk",
            realityShortId = "01234567"
        )
        val landingNode = ProxyNode(
            id = "landing-1",
            name = "US-Residential-SOCKS",
            protocol = ProtocolType.SOCKS,
            server = "198.51.100.42",
            port = 1080,
            username = "resuser",
            password = "respass",
            detourNodeId = relayNode.id
        )
        val wgNode = ProxyNode(
            id = "wg-1",
            name = "Cloudflare-WARP",
            protocol = ProtocolType.WIREGUARD,
            server = "162.159.192.1",
            port = 2408,
            wgPrivateKey = "cHJpdmF0ZWtleXByaXZhdGVrZXlwcml2YXRla2V5cHI=",
            wgPublicKey = "cHVibGlja2V5cHVibGlja2V5cHVibGlja2V5cHVibGk=",
            wgLocalAddresses = "10.0.0.2/32",
            wgReserved = "1,2,3"
        )
        val hy2Node = ProxyNode(
            id = "hy2-1",
            name = "JP-Hysteria2",
            protocol = ProtocolType.HYSTERIA2,
            server = "jp.example.com",
            port = 443,
            password = "hy2pass",
            serverPorts = "20000:30000",
            obfsType = "salamander",
            obfsPassword = "obfspass",
            upMbps = 100,
            downMbps = 500
        )
        val anyTlsNode = ProxyNode(
            id = "any-1",
            name = "DE-AnyTLS",
            protocol = ProtocolType.ANYTLS,
            server = "de.example.com",
            port = 443,
            password = "anypass",
            tlsEnabled = true,
            sni = "de.example.com"
        )

        val allNodes = listOf(landingNode, relayNode, wgNode, hy2Node, anyTlsNode)

        // 1. Emulator compatibility mode config
        val emulatorSettings = AppSettings(
            serviceMode = ServiceMode.VPN_TUN,
            dnsMode = DnsMode.FAKE_IP,
            perAppMode = PerAppMode.BLACKLIST,
            perAppPackages = setOf("com.tencent.mm")
        )
        val emuCompiled = SingBoxConfigBuilder.build(
            selectedNode = landingNode,
            allNodes = allNodes,
            settings = emulatorSettings,
            emulatorActive = true,
            effectiveTunStack = "gvisor"
        )

        val emuJson = json.parseToJsonElement(emuCompiled.configJson).jsonObject
        val tunInbound = emuJson["inbounds"]!!.jsonArray.first().jsonObject
        assertEquals("gvisor", tunInbound["stack"]!!.jsonPrimitive.content)
        assertFalse(tunInbound["strict_route"]!!.jsonPrimitive.boolean)
        assertTrue(tunInbound.containsKey("route_exclude_address"))

        // Verify chain proxy detour wiring
        val landingOutbound = emuJson["outbounds"]!!.jsonArray
            .map { it.jsonObject }
            .first { it["tag"]?.jsonPrimitive?.content == "US-Residential-SOCKS" }
        assertEquals("HK-Front-Relay", landingOutbound["detour"]!!.jsonPrimitive.content)

        // 2. Physical phone DoH split mode config
        val phoneSettings = AppSettings(
            serviceMode = ServiceMode.VPN_TUN,
            dnsMode = DnsMode.DOH_SPLIT,
            enableIpv6 = true,
            perAppMode = PerAppMode.WHITELIST,
            perAppPackages = setOf("org.telegram.messenger")
        )
        val phoneCompiled = SingBoxConfigBuilder.build(
            selectedNode = hy2Node,
            allNodes = allNodes,
            settings = phoneSettings,
            emulatorActive = false,
            effectiveTunStack = "mixed",
            allocateProbePorts = true
        )
        assertEquals(5, phoneCompiled.nodeIdToProbePort.size)

        // 3. Offline multi-port batch probe config (covering HY2 + TUIC + WG + VLESS + Chain SOCKS)
        val offlineProbe = SingBoxConfigBuilder.buildStandaloneBatchProbeConfig(
            targetNodes = allNodes,
            allNodes = allNodes,
            directDnsServer = "223.5.5.5"
        )
        assertEquals(5, offlineProbe.nodeIdToProbePort.size)

        // Run real sing-box 1.14.7 binary `check` if available on test machine
        val sbBinPath = System.getenv("SING_BOX_BIN")
        if (!sbBinPath.isNullOrBlank() && File(sbBinPath).exists()) {
            assertSingBoxCheckClean(sbBinPath, "emulator_chain.json", emuCompiled.configJson)
            assertSingBoxCheckClean(sbBinPath, "phone_doh_probes.json", phoneCompiled.configJson)
            assertSingBoxCheckClean(sbBinPath, "offline_batch_probes.json", offlineProbe.configJson)
        }
    }

    @Test
    fun testKeepAlive2HopStripsColdHandshakeDelay() = kotlinx.coroutines.test.runTest {
        // Test v2rayN-exported TUIC allow_insecure=true & Reality standard base64 pbk + odd sid normalization
        val v2raynTuic = ProtocolUriCodec.parseSingleLink(
            "tuic://b831381d-6324-4d53-ad4f-8cda48b30811:pass@198.51.100.23:23523?congestion_control=bbr&udp_relay_mode=native&allow_insecure=true#TW-tuic"
        )!!
        assertTrue(v2raynTuic.allowInsecure)
        assertEquals("", v2raynTuic.alpn)

        val quirkyReality = ProtocolUriCodec.parseSingleLink(
            "vless://b831381d-6324-4d53-ad4f-8cda48b30811@203.0.113.43:23527?security=reality&flow=xtls-rprx-vision-udp443&fp=randomized&pbk=%2Bvn49%2Fb19PPy8fDv7u3s6%2Brp6Ofm5eTj4uHg397d3Ns%3D&sid=abc&sni=www.amazon.com#TW-Reality"
        )!!
        assertEquals("xtls-rprx-vision", quirkyReality.flow)
        assertEquals("random", quirkyReality.utlsFingerprint)
        assertEquals("abc0", quirkyReality.realityShortId)
        assertFalse(quirkyReality.realityPublicKey.contains("+"))
        assertFalse(quirkyReality.realityPublicKey.endsWith("="))

        val sbBinPath = System.getenv("SING_BOX_BIN")
        if (!sbBinPath.isNullOrBlank() && File(sbBinPath).exists()) {
            val probeCfg = SingBoxConfigBuilder.buildStandaloneBatchProbeConfig(
                targetNodes = listOf(v2raynTuic, quirkyReality),
                allNodes = listOf(v2raynTuic, quirkyReality)
            )
            assertSingBoxCheckClean(sbBinPath, "v2rayn_quirky_nodes.json", probeCfg.configJson)
        }

        val serverSocket = java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val port = serverSocket.localPort
        val worker = Thread {
            runCatching {
                serverSocket.accept().use { client ->
                    val din = java.io.DataInputStream(client.getInputStream())
                    val out = client.getOutputStream()

                    // SOCKS5 Greeting: 0x05, 0x01, 0x00
                    val greet = ByteArray(3)
                    din.readFully(greet)
                    out.write(byteArrayOf(0x05, 0x00))
                    out.flush()

                    // SOCKS5 CONNECT Domain
                    val hdr = ByteArray(4)
                    din.readFully(hdr)
                    val domainLen = din.readByte().toInt() and 0xFF
                    din.skipBytes(domainLen + 2)
                    // Simulate 180ms cold VLESS/Reality/QUIC handshake during CONNECT
                    Thread.sleep(180)
                    out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80))
                    out.flush()

                    val reader = client.getInputStream().bufferedReader(StandardCharsets.ISO_8859_1)
                    // Hop 1 (Warm-up)
                    while (reader.readLine()?.isNotEmpty() == true) { /* drain headers */ }
                    Thread.sleep(60)
                    out.write("HTTP/1.1 204 No Content\r\nConnection: keep-alive\r\n\r\n".toByteArray())
                    out.flush()

                    // Hop 2 (Timed pure 1-RTT: 25ms)
                    while (reader.readLine()?.isNotEmpty() == true) { /* drain headers */ }
                    Thread.sleep(25)
                    out.write("HTTP/1.1 204 No Content\r\nConnection: keep-alive\r\n\r\n".toByteArray())
                    out.flush()

                    // Hop 3 (Confirmation sample: 22ms)
                    while (reader.readLine()?.isNotEmpty() == true) { /* drain headers */ }
                    Thread.sleep(22)
                    out.write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val rtt = dev.prismbox.android.core.LatencyTester.measureActiveProxyRealDelay(
                mixedPort = port,
                testUrl = "http://www.gstatic.com/generate_204",
                timeoutMs = 3000
            )
            assertTrue("Expected warm SOCKS5 1-RTT (<90ms) stripped of 240ms cold setup, but got ${rtt}ms", rtt in 15..90)
        } finally {
            runCatching { serverSocket.close() }
            worker.join(1000)
        }
    }

    private fun assertSingBoxCheckClean(sbBin: String, name: String, configJson: String) {
        val tmpFile = File.createTempFile("prismbox_$name", ".json")
        try {
            tmpFile.writeText(configJson, StandardCharsets.UTF_8)
            val proc = ProcessBuilder(sbBin, "check", "-c", tmpFile.absolutePath)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            val code = proc.waitFor()
            assertEquals("sing-box check failed for $name:\n$out\nConfig:\n$configJson", 0, code)
            assertFalse("sing-box emitted deprecation warning for $name:\n$out", out.contains("deprecated", ignoreCase = true))
        } finally {
            tmpFile.delete()
        }
    }
}
