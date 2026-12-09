import Foundation

public enum ProtocolType: String, Codable, CaseIterable, Identifiable {
    case vless = "VLESS"
    case vmess = "VMESS"
    case trojan = "TROJAN"
    case shadowsocks = "SHADOWSOCKS"
    case hysteria2 = "HYSTERIA2"
    case tuic = "TUIC"
    case wireguard = "WIREGUARD"
    case anytls = "ANYTLS"
    case mieru = "MIERU"
    case naive = "NAIVE"
    case hysteria = "HYSTERIA"
    case socks = "SOCKS"
    case http = "HTTP"
    case customJson = "CUSTOM_JSON"

    public var id: String { rawValue }

    public var displayName: String {
        switch self {
        case .vless: return "VLESS"
        case .vmess: return "VMess"
        case .trojan: return "Trojan"
        case .shadowsocks: return "Shadowsocks / SS2022"
        case .hysteria2: return "Hysteria 2"
        case .tuic: return "TUIC v5"
        case .wireguard: return "WireGuard"
        case .anytls: return "AnyTLS"
        case .mieru: return "Mieru"
        case .naive: return "NaiveProxy"
        case .hysteria: return "Hysteria v1"
        case .socks: return "SOCKS5"
        case .http: return "HTTP / HTTPS"
        case .customJson: return "Sing-box 原生 JSON"
        }
    }

    public var badgeText: String {
        switch self {
        case .vless: return "VLESS"
        case .vmess: return "VMess"
        case .trojan: return "Trojan"
        case .shadowsocks: return "SS"
        case .hysteria2: return "HY2"
        case .tuic: return "TUIC"
        case .wireguard: return "WG"
        case .anytls: return "AnyTLS"
        case .mieru: return "Mieru"
        case .naive: return "Naive"
        case .hysteria: return "HY1"
        case .socks: return "SOCKS"
        case .http: return "HTTP"
        case .customJson: return "JSON"
        }
    }

    public var defaultPort: Int {
        switch self {
        case .shadowsocks: return 8388
        case .wireguard: return 51820
        case .socks, .mieru: return 1080
        case .http: return 8080
        case .customJson: return 0
        default: return 443
        }
    }

    public var defaultTls: Bool {
        switch self {
        case .vless, .trojan, .hysteria2, .tuic, .anytls, .naive, .hysteria:
            return true
        default:
            return false
        }
    }
}

public enum TransportType: String, Codable, CaseIterable, Identifiable {
    case tcp = "tcp"
    case ws = "ws"
    case grpc = "grpc"
    case http = "http"
    case httpupgrade = "httpupgrade"

    public var id: String { rawValue }

    public static func from(_ raw: String?) -> TransportType {
        switch raw?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "ws", "websocket": return .ws
        case "grpc", "gun": return .grpc
        case "h2", "http": return .http
        case "httpupgrade", "xhttp", "splithttp": return .httpupgrade
        default: return .tcp
        }
    }
}

public struct ProxyNode: Codable, Identifiable, Equatable {
    public static let defaultGroupId = "default_local"
    public static let latencyUntested = -1
    public static let latencyTimeout = -2
    public static let latencyTesting = -3

    public var id: String = UUID().uuidString
    public var groupId: String = ProxyNode.defaultGroupId
    public var name: String = "未命名节点"
    public var protocolType: ProtocolType = .vless
    public var server: String = ""
    public var port: Int = 443

    public var uuid: String = ""
    public var password: String = ""
    public var username: String = ""
    public var method: String = "2022-blake3-aes-128-gcm"
    public var alterId: Int = 0
    public var flow: String = ""
    public var packetEncoding: String = "xudp"

    public var transport: TransportType = .tcp
    public var host: String = ""
    public var path: String = ""
    public var serviceName: String = ""
    public var wsMaxEarlyData: Int = 0

    public var tlsEnabled: Bool = false
    public var sni: String = ""
    public var alpn: String = ""
    public var allowInsecure: Bool = false
    public var utlsFingerprint: String = "chrome"
    public var realityEnabled: Bool = false
    public var realityPublicKey: String = ""
    public var realityShortId: String = ""

    public var upMbps: Int = 0
    public var downMbps: Int = 0
    public var serverPorts: String = ""
    public var hopInterval: String = "30s"
    public var obfsType: String = ""
    public var obfsPassword: String = ""
    public var congestionControl: String = "bbr"
    public var udpRelayMode: String = "native"
    public var zeroRttHandshake: Bool = false

    public var plugin: String = ""
    public var pluginOpts: String = ""
    public var udpOverTcp: Bool = false

    public var wgPrivateKey: String = ""
    public var wgPublicKey: String = ""
    public var wgPreSharedKey: String = ""
    public var wgLocalAddresses: String = "10.0.0.2/32"
    public var wgReserved: String = ""
    public var wgMtu: Int = 1280

    public var mieruTransport: String = "TCP"
    public var mieruPortBindings: String = ""
    public var mieruMultiplexing: String = "MULTIPLEXING_LOW"
    public var mieruHandshakeMode: String = "HANDSHAKE_NO_WAIT"
    public var mieruMtu: Int = 1400

    public var muxEnabled: Bool = false
    public var muxProtocol: String = "h2mux"
    public var muxMaxStreams: Int = 8
    public var muxPadding: Bool = false

    public var detourNodeId: String = ""
    public var customConfigJson: String = ""
    public var latencyMs: Int = ProxyNode.latencyUntested

    public init(
        id: String = UUID().uuidString,
        groupId: String = ProxyNode.defaultGroupId,
        name: String = "未命名节点",
        protocolType: ProtocolType = .vless,
        server: String = "",
        port: Int = 443
    ) {
        self.id = id
        self.groupId = groupId
        self.name = name
        self.protocolType = protocolType
        self.server = server
        self.port = port
        self.tlsEnabled = protocolType.defaultTls
    }

    public func badgeLabel() -> String {
        if protocolType == .vless && realityEnabled { return "VLESS·REALITY" }
        if protocolType == .shadowsocks && method.hasPrefix("2022-") { return "SS-2022" }
        return protocolType.badgeText
    }

    public func summarySubtitle() -> String {
        if protocolType == .customJson { return "自定义 sing-box 配置" }
        if protocolType == .mieru {
            let binds = mieruPortBindings.isEmpty ? "\(port)/\(mieruTransport)" : mieruPortBindings
            let hs = mieruHandshakeMode == "HANDSHAKE_NO_WAIT" ? " · 0-RTT" : ""
            return "\(server) (\(binds))\(hs)"
        }
        var parts = ["\(server):\(port)"]
        if realityEnabled { parts.append("REALITY") }
        else if tlsEnabled { parts.append("TLS") }
        if transport != .tcp { parts.append(transport.rawValue.uppercased()) }
        if !flow.isEmpty { parts.append("Vision") }
        if !serverPorts.isEmpty { parts.append("PortHop") }
        if !detourNodeId.isEmpty { parts.append("链式落地") }
        return parts.joined(separator: " · ")
    }
}

public struct SubscriptionGroup: Codable, Identifiable, Equatable {
    public var id: String = UUID().uuidString
    public var name: String
    public var url: String = ""
    public var userAgent: String = "PrismBox-iOS/1.3 (sing-box 1.14.7; ClashMeta; v2rayNG)"
    public var uploadBytes: Int64 = 0
    public var downloadBytes: Int64 = 0
    public var totalBytes: Int64 = 0
    public var expireEpochSec: Int64 = 0
    public var lastUpdatedAt: Int64 = 0

    public var isRemote: Bool {
        url.lowercased().hasPrefix("http://") || url.lowercased().hasPrefix("https://")
    }

    public var usedBytes: Int64 {
        max(0, uploadBytes + downloadBytes)
    }

    public init(
        id: String = UUID().uuidString,
        name: String,
        url: String = "",
        userAgent: String = "PrismBox-iOS/1.3 (sing-box 1.14.7; ClashMeta; v2rayNG)"
    ) {
        self.id = id
        self.name = name
        self.url = url
        self.userAgent = userAgent
    }
}

public enum RoutingMode: String, Codable, CaseIterable, Identifiable {
    case rule = "Rule"
    case global = "Global"
    case direct = "Direct"

    public var id: String { rawValue }
    public var label: String {
        switch self {
        case .rule: return "规则分流"
        case .global: return "全局代理"
        case .direct: return "全局直连"
        }
    }
}

public enum DnsMode: String, Codable, CaseIterable, Identifiable {
    case fakeIp = "FAKE_IP"
    case dohSplit = "DOH_SPLIT"

    public var id: String { rawValue }
    public var label: String {
        switch self {
        case .fakeIp: return "FakeIP 极速防泄漏"
        case .dohSplit: return "DoH 真实 IP 分流"
        }
    }
}

public enum RuleMatchType: String, Codable, CaseIterable, Identifiable {
    case domainSuffix = "DOMAIN_SUFFIX"
    case domainKeyword = "DOMAIN_KEYWORD"
    case ipCidr = "IP_CIDR"

    public var id: String { rawValue }
    public var label: String {
        switch self {
        case .domainSuffix: return "域名后缀"
        case .domainKeyword: return "域名关键字"
        case .ipCidr: return "IP / CIDR"
        }
    }
}

public enum RuleActionType: String, Codable, CaseIterable, Identifiable {
    case proxy = "PROXY"
    case direct = "DIRECT"
    case reject = "REJECT"

    public var id: String { rawValue }
    public var label: String {
        switch self {
        case .proxy: return "走代理"
        case .direct: return "直连"
        case .reject: return "拦截"
        }
    }
}

public struct CustomRouteRule: Codable, Identifiable, Equatable {
    public var id: String = UUID().uuidString
    public var name: String = ""
    public var matchType: RuleMatchType = .domainSuffix
    public var value: String = ""
    public var action: RuleActionType = .proxy
    public var enabled: Bool = true

    public init(
        id: String = UUID().uuidString,
        name: String = "",
        matchType: RuleMatchType = .domainSuffix,
        value: String = "",
        action: RuleActionType = .proxy,
        enabled: Bool = true
    ) {
        self.id = id
        self.name = name
        self.matchType = matchType
        self.value = value
        self.action = action
        self.enabled = enabled
    }
}

public struct AppSettings: Codable, Equatable {
    public var routingMode: RoutingMode = .rule
    public var dnsMode: DnsMode = .fakeIp
    public var remoteDnsServer: String = "1.1.1.1"
    public var directDnsServer: String = "223.5.5.5"
    public var mtu: Int = 1400
    public var mixedPort: Int = 2080
    public var clashApiPort: Int = 9090
    public var enableIpv6: Bool = false
    public var bypassLanAndChina: Bool = true
    public var blockAds: Bool = true
    public var allowInsecureDefault: Bool = true
    public var realityPostQuantumCompat: Bool = true
    public var urlTestUrl: String = "http://www.gstatic.com/generate_204"
    public var customRules: [CustomRouteRule] = [
        CustomRouteRule(
            name: "AI 服务走代理",
            matchType: .domainSuffix,
            value: "openai.com,anthropic.com,claude.ai,gemini.google.com,googleapis.com",
            action: .proxy
        ),
        CustomRouteRule(
            name: "Telegram IP 段走代理",
            matchType: .ipCidr,
            value: "91.108.4.0/22,91.108.8.0/22,91.108.56.0/22,149.154.160.0/20",
            action: .proxy
        )
    ]

    public init() {}
}

public struct PersistedStore: Codable {
    public var selectedGroupId: String = ProxyNode.defaultGroupId
    public var selectedNodeId: String = ""
    public var groups: [SubscriptionGroup] = [
        SubscriptionGroup(id: ProxyNode.defaultGroupId, name: "默认分组")
    ]
    public var nodes: [ProxyNode] = []
    public var settings: AppSettings = AppSettings()

    public init() {}
}
