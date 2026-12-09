package dev.prismbox.android.model

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
enum class ProtocolType(
    val displayName: String,
    val badgeText: String,
    val defaultPort: Int,
    val defaultTls: Boolean
) {
    VLESS("VLESS", "VLESS", 443, true),
    VMESS("VMess", "VMess", 443, false),
    TROJAN("Trojan", "Trojan", 443, true),
    SHADOWSOCKS("Shadowsocks / SS2022", "SS", 8388, false),
    HYSTERIA2("Hysteria 2", "HY2", 443, true),
    TUIC("TUIC v5", "TUIC", 443, true),
    WIREGUARD("WireGuard", "WG", 51820, false),
    ANYTLS("AnyTLS", "AnyTLS", 443, true),
    MIERU("Mieru", "Mieru", 1080, false),
    NAIVE("NaiveProxy", "Naive", 443, true),
    HYSTERIA("Hysteria v1", "HY1", 443, true),
    SOCKS("SOCKS5", "SOCKS", 1080, false),
    HTTP("HTTP / HTTPS", "HTTP", 8080, false),
    CUSTOM_JSON("Sing-box 原生 JSON", "JSON", 0, false)
}

@Serializable
enum class TransportType(val wireValue: String, val label: String) {
    TCP("tcp", "TCP (直连流)"),
    WS("ws", "WebSocket (WS)"),
    GRPC("grpc", "gRPC"),
    HTTP("http", "HTTP / H2"),
    HTTPUPGRADE("httpupgrade", "HTTPUpgrade");

    companion object {
        fun fromString(raw: String?): TransportType {
            return when (raw?.trim()?.lowercase()) {
                "ws", "websocket" -> WS
                "grpc", "gun" -> GRPC
                "h2", "http" -> HTTP
                "httpupgrade", "xhttp", "splithttp" -> HTTPUPGRADE
                else -> TCP
            }
        }
    }
}

@Serializable
data class ProxyNode(
    val id: String = UUID.randomUUID().toString(),
    val groupId: String = DEFAULT_GROUP_ID,
    val name: String = "未命名节点",
    val protocol: ProtocolType = ProtocolType.VLESS,
    val server: String = "",
    val port: Int = 443,

    // Credentials & cipher
    val uuid: String = "",
    val password: String = "",
    val username: String = "",
    val method: String = "2022-blake3-aes-128-gcm",
    val alterId: Int = 0,
    val flow: String = "",
    val packetEncoding: String = "xudp",

    // Transport layer
    val transport: TransportType = TransportType.TCP,
    val host: String = "",
    val path: String = "",
    val serviceName: String = "",
    val wsMaxEarlyData: Int = 0,
    val wsEarlyDataHeaderName: String = "",

    // TLS / REALITY / uTLS / ECH
    val tlsEnabled: Boolean = false,
    val sni: String = "",
    val alpn: String = "",
    val allowInsecure: Boolean = false,
    val utlsFingerprint: String = "chrome",
    val realityEnabled: Boolean = false,
    val realityPublicKey: String = "",
    val realityShortId: String = "",
    val echConfig: String = "",

    // Hysteria2 / Hysteria1 / TUIC
    val upMbps: Int = 0,
    val downMbps: Int = 0,
    val serverPorts: String = "",
    val hopInterval: String = "30s",
    val obfsType: String = "",
    val obfsPassword: String = "",
    val congestionControl: String = "bbr",
    val udpRelayMode: String = "native",
    val zeroRttHandshake: Boolean = false,

    // Shadowsocks plugin / UoT
    val plugin: String = "",
    val pluginOpts: String = "",
    val udpOverTcp: Boolean = false,

    // WireGuard
    val wgPrivateKey: String = "",
    val wgPublicKey: String = "",
    val wgPreSharedKey: String = "",
    val wgLocalAddresses: String = "10.0.0.2/32",
    val wgReserved: String = "",
    val wgMtu: Int = 1280,

    // Mieru (mierus:// / mieru://)
    val mieruTransport: String = "TCP",
    val mieruPortBindings: String = "",
    val mieruMultiplexing: String = "MULTIPLEXING_LOW",
    val mieruHandshakeMode: String = "HANDSHAKE_NO_WAIT",
    val mieruMtu: Int = 1400,

    // Multiplex (smux / yamux / h2mux)
    val muxEnabled: Boolean = false,
    val muxProtocol: String = "h2mux",
    val muxMaxStreams: Int = 8,
    val muxPadding: Boolean = false,

    // Chain proxy (front relay node ID -> current landing node)
    val detourNodeId: String = "",

    // Full or outbound sing-box JSON when protocol == CUSTOM_JSON
    val customConfigJson: String = "",

    // Runtime state
    val latencyMs: Int = LATENCY_UNTESTED,
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun summarySubtitle(): String {
        if (protocol == ProtocolType.CUSTOM_JSON) {
            return "自定义 sing-box 配置"
        }
        if (protocol == ProtocolType.MIERU) {
            val binds = mieruPortBindings.ifBlank { "$port/$mieruTransport" }
            val hs = if (mieruHandshakeMode == "HANDSHAKE_NO_WAIT") " · 0-RTT" else ""
            val chain = if (detourNodeId.isNotBlank()) " · 链式落地" else ""
            return "$server ($binds)$hs$chain"
        }
        val traits = buildList {
            add("$server:$port")
            if (realityEnabled) add("REALITY")
            else if (tlsEnabled) add("TLS")
            if (transport != TransportType.TCP) add(transport.wireValue.uppercase())
            if (flow.isNotBlank()) add("Vision")
            if (serverPorts.isNotBlank()) add("PortHop")
            if (muxEnabled) add("Mux")
            if (detourNodeId.isNotBlank()) add("链式落地")
        }
        return traits.joinToString(" · ")
    }

    fun badgeLabel(): String {
        return when {
            protocol == ProtocolType.VLESS && realityEnabled -> "VLESS·REALITY"
            protocol == ProtocolType.SHADOWSOCKS && method.startsWith("2022-") -> "SS-2022"
            else -> protocol.badgeText
        }
    }

    companion object {
        const val DEFAULT_GROUP_ID = "default_local"
        const val LATENCY_UNTESTED = -1
        const val LATENCY_TIMEOUT = -2
        const val LATENCY_TESTING = -3
    }
}

@Serializable
data class SubscriptionGroup(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String = "",
    val userAgent: String = "PrismBox/1.0 (sing-box 1.14.7; ClashMeta; v2rayNG)",
    val autoUpdateHours: Int = 24,
    val uploadBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val expireEpochSec: Long = 0L,
    val lastUpdatedAt: Long = 0L
) {
    val isRemote: Boolean get() = url.startsWith("http://", true) || url.startsWith("https://", true)
    val usedBytes: Long get() = (uploadBytes + downloadBytes).coerceAtLeast(0L)
}

@Serializable
enum class ServiceMode(val label: String, val description: String) {
    VPN_TUN("VPN 全局网卡 (TUN)", "接管系统及应用全部 TCP/UDP 流量，手机与模拟器通用"),
    PROXY_ONLY("纯代理端口模式 (Proxy-Only)", "仅启动本地 Mixed(HTTP+SOCKS5) 端口，免 VPN 授权，适合模拟器桥接宿主机")
}

@Serializable
enum class RoutingMode(val clashModeName: String, val label: String) {
    RULE("Rule", "规则分流"),
    GLOBAL("Global", "全局代理"),
    DIRECT("Direct", "全局直连")
}

@Serializable
enum class DnsMode(val label: String, val description: String) {
    FAKE_IP("FakeIP 极速防泄漏", "A/AAAA 秒回虚拟 IP (198.18.0.0/15)，由远端节点解析真实域名，杜绝 DNS 抢答与污染"),
    DOH_SPLIT("DoH 真实 IP 分流", "境外走代理 DoH (1.1.1.1)，大陆域名走本地 DNS (223.5.5.5)")
}

@Serializable
enum class EmulatorCompatMode(val label: String) {
    AUTO("自动检测适配 (推荐)"),
    FORCE_ON("强制开启模拟器兼容栈"),
    FORCE_OFF("强制标准真机模式")
}

@Serializable
enum class TunStackMode(val wireValue: String, val label: String) {
    AUTO("auto", "智能选择 (真机 mixed / 模拟器 gvisor)"),
    GVISOR("gvisor", "gVisor 用户态栈 (兼容性最强，推荐模拟器)"),
    MIXED("mixed", "Mixed 混合栈 (TCP system + UDP gVisor)"),
    SYSTEM("system", "System 内核栈 (高性能，部分精简内核模拟器不支持)")
}

@Serializable
enum class PerAppMode(val label: String) {
    OFF("关闭 (代理全部应用)"),
    WHITELIST("白名单模式 (仅代理勾选应用)"),
    BLACKLIST("黑名单模式 (绕过勾选应用)")
}

@Serializable
enum class RuleMatchType(val label: String, val placeholder: String) {
    DOMAIN_SUFFIX("域名后缀", "例如 google.com"),
    DOMAIN_KEYWORD("域名关键字", "例如 openai"),
    DOMAIN_FULL("完整域名", "例如 api.github.com"),
    IP_CIDR("IP / CIDR 网段", "例如 91.108.4.0/22"),
    PACKAGE_NAME("安卓应用包名", "例如 com.twitter.android")
}

@Serializable
enum class RuleActionType(val label: String, val outboundTag: String) {
    PROXY("走代理", "proxy"),
    DIRECT("直连", "direct"),
    REJECT("拦截阻断", "reject")
}

@Serializable
data class CustomRouteRule(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val matchType: RuleMatchType = RuleMatchType.DOMAIN_SUFFIX,
    val value: String = "",
    val action: RuleActionType = RuleActionType.PROXY,
    val enabled: Boolean = true
)

@Serializable
data class AppSettings(
    val serviceMode: ServiceMode = ServiceMode.VPN_TUN,
    val routingMode: RoutingMode = RoutingMode.RULE,
    val dnsMode: DnsMode = DnsMode.FAKE_IP,
    val remoteDnsServer: String = "1.1.1.1",
    val directDnsServer: String = "223.5.5.5",
    val emulatorCompatMode: EmulatorCompatMode = EmulatorCompatMode.AUTO,
    val tunStackMode: TunStackMode = TunStackMode.AUTO,
    val mtu: Int = 1400,
    val mixedPort: Int = 2080,
    val clashApiPort: Int = 9090,
    val allowLan: Boolean = false,
    val enableIpv6: Boolean = false,
    val bypassLanAndChina: Boolean = true,
    val blockAds: Boolean = true,
    val protectEmulatorHostAdb: Boolean = true,
    val autoStartOnBoot: Boolean = false,
    val allowInsecureDefault: Boolean = true,
    val realityPostQuantumCompat: Boolean = true,
    val urlTestUrl: String = "http://www.gstatic.com/generate_204",
    val perAppMode: PerAppMode = PerAppMode.OFF,
    val perAppPackages: Set<String> = emptySet(),
    val customRules: List<CustomRouteRule> = defaultStarterRules()
) {
    companion object {
        fun defaultStarterRules(): List<CustomRouteRule> = listOf(
            CustomRouteRule(
                name = "AI 服务走代理",
                matchType = RuleMatchType.DOMAIN_SUFFIX,
                value = "openai.com,anthropic.com,claude.ai,gemini.google.com,googleapis.com",
                action = RuleActionType.PROXY
            ),
            CustomRouteRule(
                name = "Telegram IP 段走代理",
                matchType = RuleMatchType.IP_CIDR,
                value = "91.108.4.0/22,91.108.8.0/22,91.108.56.0/22,149.154.160.0/20",
                action = RuleActionType.PROXY
            ),
            CustomRouteRule(
                name = "常见应用内广告拦截",
                matchType = RuleMatchType.DOMAIN_SUFFIX,
                value = "doubleclick.net,googlesyndication.com,adservice.google.com",
                action = RuleActionType.REJECT
            )
        )
    }
}

@Serializable
data class PersistedStore(
    val selectedGroupId: String = ProxyNode.DEFAULT_GROUP_ID,
    val selectedNodeId: String = "",
    val groups: List<SubscriptionGroup> = listOf(
        SubscriptionGroup(id = ProxyNode.DEFAULT_GROUP_ID, name = "默认分组")
    ),
    val nodes: List<ProxyNode> = emptyList(),
    val settings: AppSettings = AppSettings()
)
