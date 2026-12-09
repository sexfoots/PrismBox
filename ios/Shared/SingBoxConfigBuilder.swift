import Foundation

public struct CompiledBoxConfig {
    public let configJson: String
    public let selectedOutboundTag: String
    public let nodeIdToTag: [String: String]
    public let tagToNodeId: [String: String]
    public let nodeIdToProbePort: [String: Int]
}

public enum SingBoxConfigBuilder {

    private static let cnDirectSuffixes: [String] = [
        "cn", "xn--fiqs8s", "baidu.com", "bdstatic.com", "qq.com", "gtimg.cn", "weixin.qq.com",
        "wechat.com", "taobao.com", "tmall.com", "alicdn.com", "aliyun.com", "alipay.com",
        "jd.com", "360buyimg.com", "bilibili.com", "bilivideo.com", "hdslb.com", "163.com",
        "126.net", "douyin.com", "toutiao.com", "bytedance.com", "xiaomi.com", "mi.com",
        "huawei.com", "weibo.com", "zhihu.com", "meituan.com", "pinduoduo.com", "apple.com", "icloud.com"
    ]

    private static let cnDirectCidrs: [String] = [
        "1.0.1.0/24", "1.0.2.0/23", "1.0.8.0/21", "14.0.0.0/8", "27.0.0.0/8", "36.0.0.0/8",
        "39.0.0.0/8", "42.0.0.0/8", "49.0.0.0/8", "58.0.0.0/8", "59.0.0.0/8", "60.0.0.0/8",
        "61.0.0.0/8", "101.0.0.0/8", "106.0.0.0/8", "110.0.0.0/7", "112.0.0.0/6", "116.0.0.0/6",
        "120.0.0.0/6", "124.0.0.0/7", "171.0.0.0/8", "175.0.0.0/8", "180.0.0.0/7", "182.0.0.0/7",
        "202.96.0.0/12", "210.0.0.0/7", "218.0.0.0/7", "220.0.0.0/6"
    ]

    /// Builds `appctlpb.ClientProfile` JSON accepted by `StartMieruProxy` in `mieru_bridge.go`.
    public static func buildMieruProfileJson(_ node: ProxyNode, resolvedIp: String? = nil) -> String {
        let profileName = node.name.isEmpty ? "mieru-\(node.id.prefix(6))" : node.name
        let rawBindings = node.mieruPortBindings
            .split(separator: ",")
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }

        var bindings: [[String: Any]] = []
        if !rawBindings.isEmpty {
            for b in rawBindings {
                let parts = b.split(separator: "/", maxSplits: 1).map(String.init)
                let pSpec = parts[0]
                let proto = (parts.count > 1 ? parts[1] : node.mieruTransport).uppercased()
                if pSpec.contains("-") {
                    bindings.append(["portRange": pSpec, "protocol": proto])
                } else {
                    bindings.append(["port": Int(pSpec) ?? node.port, "protocol": proto])
                }
            }
        } else {
            bindings.append(["port": node.port, "protocol": node.mieruTransport.uppercased()])
        }

        var srv: [String: Any] = ["portBindings": bindings]
        if let ip = resolvedIp, !ip.isEmpty {
            srv["ipAddress"] = ip
        } else if isIpLiteral(node.server) {
            srv["ipAddress"] = node.server.trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
        } else {
            srv["domainName"] = node.server
        }

        let dict: [String: Any] = [
            "profileName": profileName,
            "user": ["name": node.username, "password": node.password],
            "servers": [srv],
            "mtu": min(1500, max(1280, node.mieruMtu)),
            "multiplexing": ["level": node.mieruMultiplexing.isEmpty ? "MULTIPLEXING_LOW" : node.mieruMultiplexing],
            "handshakeMode": node.mieruHandshakeMode.isEmpty ? "HANDSHAKE_NO_WAIT" : node.mieruHandshakeMode
        ]
        guard let data = try? JSONSerialization.data(withJSONObject: dict, options: [.prettyPrinted]),
              let str = String(data: data, encoding: .utf8) else {
            return "{}"
        }
        return str
    }

    public static func buildTunnelConfig(
        selectedNode: ProxyNode,
        allNodes: [ProxyNode],
        settings: AppSettings,
        mieruLocalPorts: [String: Int] = [:],
        allocateProbePorts: Bool = false
    ) -> CompiledBoxConfig {
        if selectedNode.protocolType == .customJson {
            return CompiledBoxConfig(
                configJson: selectedNode.customConfigJson,
                selectedOutboundTag: "proxy",
                nodeIdToTag: [selectedNode.id: "proxy"],
                tagToNodeId: ["proxy": selectedNode.id],
                nodeIdToProbePort: [:]
            )
        }

        let nodeById = Dictionary(uniqueKeysWithValues: allNodes.map { ($0.id, $0) })
        let groupNodes = allNodes.filter { $0.groupId == selectedNode.groupId && $0.protocolType != .customJson }
        var ordered = [selectedNode]
        for n in groupNodes where n.id != selectedNode.id {
            ordered.append(n)
        }

        var usedTags: Set<String> = ["proxy", "auto", "direct", "tun-in", "mixed-in", "dns-remote", "dns-direct", "dns-fakeip"]
        var nodeIdToTag: [String: String] = [:]
        var tagToNodeId: [String: String] = [:]

        func assignTag(_ node: ProxyNode) -> String {
            if let existing = nodeIdToTag[node.id] { return existing }
            let base = node.name.trimmingCharacters(in: .whitespaces).isEmpty ? "\(node.protocolType.badgeText)-\(node.server)" : node.name
            var candidate = base
            var suffix = 2
            while usedTags.contains(candidate) {
                candidate = "\(base) #\(suffix)"
                suffix += 1
            }
            usedTags.insert(candidate)
            nodeIdToTag[node.id] = candidate
            tagToNodeId[candidate] = node.id
            return candidate
        }

        var outbounds: [[String: Any]] = []
        var endpoints: [[String: Any]] = []
        var compiledIds: Set<String> = []

        func compileRecursive(_ node: ProxyNode, guardSet: Set<String>) -> String? {
            if guardSet.contains(node.id) { return nil }
            let tag = assignTag(node)
            if compiledIds.contains(node.id) { return tag }
            compiledIds.insert(node.id)

            var detourTag: String?
            if !node.detourNodeId.isEmpty && node.detourNodeId != node.id,
               let front = nodeById[node.detourNodeId], front.protocolType != .customJson {
                detourTag = compileRecursive(front, guardSet: guardSet.union([node.id]))
            }

            if node.protocolType == .wireguard {
                endpoints.append(buildWireGuardEndpoint(node, tag: tag, detourTag: detourTag))
            } else {
                outbounds.append(buildOutbound(
                    node,
                    tag: tag,
                    detourTag: node.protocolType == .mieru ? nil : detourTag,
                    settings: settings,
                    mieruPort: mieruLocalPorts[node.id]
                ))
            }
            return tag
        }

        var selectableTags: [String] = []
        for n in ordered {
            if let t = compileRecursive(n, guardSet: []) {
                selectableTags.append(t)
            }
        }
        let selectedTag = nodeIdToTag[selectedNode.id] ?? selectableTags.first ?? "direct"

        var probeInbounds: [[String: Any]] = []
        var probeRules: [[String: Any]] = []
        var nodeIdToProbePort: [String: Int] = [:]
        if allocateProbePorts {
            let candidates = Array(ordered.prefix(48))
            let ports = LatencyTester.allocateFreeLoopbackPorts(count: candidates.count + 4)
                .filter { $0 != settings.mixedPort && $0 != settings.clashApiPort }
            for (idx, n) in candidates.enumerated() where idx < ports.count {
                guard let tag = nodeIdToTag[n.id] else { continue }
                let inTag = "probe-in-\(idx)"
                nodeIdToProbePort[n.id] = ports[idx]
                probeInbounds.append([
                    "type": "mixed",
                    "tag": inTag,
                    "listen": "127.0.0.1",
                    "listen_port": ports[idx]
                ])
                probeRules.append([
                    "inbound": [inTag],
                    "outbound": tag
                ])
            }
        }

        var allOutbounds: [[String: Any]] = [
            [
                "type": "selector",
                "tag": "proxy",
                "outbounds": ["auto"] + selectableTags + ["direct"],
                "default": selectedTag,
                "interrupt_exist_connections": true
            ],
            [
                "type": "urltest",
                "tag": "auto",
                "outbounds": selectableTags,
                "url": settings.urlTestUrl.isEmpty ? LatencyTester.defaultHttp204Url : settings.urlTestUrl,
                "interval": "3m",
                "tolerance": 50
            ]
        ]
        allOutbounds.append(contentsOf: outbounds)
        allOutbounds.append(["type": "direct", "tag": "direct"])

        var tunAddresses = ["172.19.0.1/30"]
        if settings.enableIpv6 { tunAddresses.append("fdfe:dcba:9876::1/126") }

        var inbounds: [[String: Any]] = [
            [
                "type": "tun",
                "tag": "tun-in",
                "address": tunAddresses,
                "mtu": min(9000, max(1280, settings.mtu)),
                "auto_route": true,
                "strict_route": true,
                "stack": "gvisor"
            ],
            [
                "type": "mixed",
                "tag": "mixed-in",
                "listen": "127.0.0.1",
                "listen_port": settings.mixedPort
            ]
        ]
        inbounds.append(contentsOf: probeInbounds)

        var root: [String: Any] = [
            "log": [
                "level": "info",
                "timestamp": true,
                "output": AppGroup.singBoxCoreLogFileURL.path
            ],
            "dns": buildDnsDict(settings),
            "inbounds": inbounds,
            "outbounds": allOutbounds,
            "route": buildRouteDict(settings, probeRules: probeRules),
            "experimental": [
                "cache_file": [
                    "enabled": true,
                    "store_fakeip": settings.dnsMode == .fakeIp
                ],
                "clash_api": [
                    "external_controller": "127.0.0.1:\(settings.clashApiPort)",
                    "default_mode": settings.routingMode.rawValue
                ]
            ]
        ]
        if !endpoints.isEmpty {
            root["endpoints"] = endpoints
        }

        let jsonData = (try? JSONSerialization.data(withJSONObject: root, options: [.prettyPrinted])) ?? Data()
        let jsonStr = String(data: jsonData, encoding: .utf8) ?? "{}"
        return CompiledBoxConfig(
            configJson: jsonStr,
            selectedOutboundTag: selectedTag,
            nodeIdToTag: nodeIdToTag,
            tagToNodeId: tagToNodeId,
            nodeIdToProbePort: nodeIdToProbePort
        )
    }

    public static func buildStandaloneBatchProbeConfig(
        targetNodes: [ProxyNode],
        allNodes: [ProxyNode],
        settings: AppSettings,
        mieruLocalPorts: [String: Int] = [:]
    ) -> CompiledBoxConfig {
        let valid = targetNodes.filter { $0.protocolType != .customJson && !$0.server.isEmpty }
        if valid.isEmpty {
            return CompiledBoxConfig(configJson: "{}", selectedOutboundTag: "", nodeIdToTag: [:], tagToNodeId: [:], nodeIdToProbePort: [:])
        }

        let nodeById = Dictionary(uniqueKeysWithValues: allNodes.map { ($0.id, $0) })
        var usedTags: Set<String> = ["direct", "dns-direct"]
        var nodeIdToTag: [String: String] = [:]
        var tagToNodeId: [String: String] = [:]

        func assignTag(_ node: ProxyNode) -> String {
            if let existing = nodeIdToTag[node.id] { return existing }
            let base = node.name.isEmpty ? "\(node.protocolType.badgeText)-\(node.server)" : node.name
            var candidate = base
            var suffix = 2
            while usedTags.contains(candidate) {
                candidate = "\(base) #\(suffix)"
                suffix += 1
            }
            usedTags.insert(candidate)
            nodeIdToTag[node.id] = candidate
            tagToNodeId[candidate] = node.id
            return candidate
        }

        var outbounds: [[String: Any]] = []
        var endpoints: [[String: Any]] = []
        var compiledIds: Set<String> = []

        func compileRecursive(_ node: ProxyNode, guardSet: Set<String>) -> String? {
            if guardSet.contains(node.id) { return nil }
            let tag = assignTag(node)
            if compiledIds.contains(node.id) { return tag }
            compiledIds.insert(node.id)

            var detourTag: String?
            if !node.detourNodeId.isEmpty && node.detourNodeId != node.id,
               let front = nodeById[node.detourNodeId], front.protocolType != .customJson {
                detourTag = compileRecursive(front, guardSet: guardSet.union([node.id]))
            }
            if node.protocolType == .wireguard {
                endpoints.append(buildWireGuardEndpoint(node, tag: tag, detourTag: detourTag))
            } else {
                outbounds.append(buildOutbound(
                    node,
                    tag: tag,
                    detourTag: node.protocolType == .mieru ? nil : detourTag,
                    settings: settings,
                    mieruPort: mieruLocalPorts[node.id]
                ))
            }
            return tag
        }

        for n in valid { _ = compileRecursive(n, guardSet: []) }

        let ports = LatencyTester.allocateFreeLoopbackPorts(count: valid.count)
        var inbounds: [[String: Any]] = []
        var rules: [[String: Any]] = []
        var nodeIdToProbePort: [String: Int] = [:]

        for (idx, n) in valid.enumerated() where idx < ports.count {
            guard let tag = nodeIdToTag[n.id] else { continue }
            let inTag = "probe-in-\(idx)"
            nodeIdToProbePort[n.id] = ports[idx]
            inbounds.append(["type": "mixed", "tag": inTag, "listen": "127.0.0.1", "listen_port": ports[idx]])
            rules.append(["inbound": [inTag], "outbound": tag])
        }

        outbounds.append(["type": "direct", "tag": "direct"])
        var root: [String: Any] = [
            "log": [
                "level": "info",
                "timestamp": true,
                "output": AppGroup.singBoxCoreLogFileURL.path
            ],
            "dns": [
                "servers": [
                    ["type": "udp", "tag": "dns-direct", "server": settings.directDnsServer.isEmpty ? "223.5.5.5" : settings.directDnsServer, "server_port": 53]
                ],
                "final": "dns-direct",
                "strategy": "ipv4_only"
            ],
            "inbounds": inbounds,
            "outbounds": outbounds,
            "route": [
                "auto_detect_interface": true,
                "default_domain_resolver": "dns-direct",
                "rules": rules,
                "final": "direct"
            ]
        ]
        if !endpoints.isEmpty { root["endpoints"] = endpoints }

        let data = (try? JSONSerialization.data(withJSONObject: root, options: [.prettyPrinted])) ?? Data()
        return CompiledBoxConfig(
            configJson: String(data: data, encoding: .utf8) ?? "{}",
            selectedOutboundTag: "",
            nodeIdToTag: nodeIdToTag,
            tagToNodeId: tagToNodeId,
            nodeIdToProbePort: nodeIdToProbePort
        )
    }

    // MARK: - Protocol Outbounds

    private static func buildDnsDict(_ settings: AppSettings) -> [String: Any] {
        let remoteHost = settings.remoteDnsServer
            .replacingOccurrences(of: "https://", with: "")
            .replacingOccurrences(of: "http://", with: "")
            .components(separatedBy: "/")[0]
        var remoteSrv: [String: Any] = [
            "type": "https",
            "tag": "dns-remote",
            "server": remoteHost.isEmpty ? "1.1.1.1" : remoteHost,
            "server_port": 443,
            "path": "/dns-query",
            "detour": "proxy"
        ]
        if remoteHost.contains(where: \.isLetter) {
            remoteSrv["domain_resolver"] = "dns-direct"
        }

        var servers: [[String: Any]] = [
            remoteSrv,
            [
                "type": "udp",
                "tag": "dns-direct",
                "server": settings.directDnsServer.isEmpty ? "223.5.5.5" : settings.directDnsServer,
                "server_port": 53
            ]
        ]
        if settings.dnsMode == .fakeIp {
            var fake: [String: Any] = [
                "type": "fakeip",
                "tag": "dns-fakeip",
                "inet4_range": "198.18.0.0/15"
            ]
            if settings.enableIpv6 { fake["inet6_range"] = "fc00::/18" }
            servers.append(fake)
        }

        var rules: [[String: Any]] = []
        if settings.bypassLanAndChina {
            rules.append(["domain_suffix": cnDirectSuffixes, "server": "dns-direct"])
        }
        rules.append(["clash_mode": "Direct", "server": "dns-direct"])
        if settings.dnsMode == .fakeIp {
            rules.append([
                "query_type": settings.enableIpv6 ? ["A", "AAAA"] : ["A"],
                "server": "dns-fakeip",
                "rewrite_ttl": 1
            ])
        }

        return [
            "servers": servers,
            "rules": rules,
            "final": "dns-remote",
            "strategy": settings.enableIpv6 ? "prefer_ipv4" : "ipv4_only"
        ]
    }

    private static func buildRouteDict(_ settings: AppSettings, probeRules: [[String: Any]]) -> [String: Any] {
        var rules: [[String: Any]] = [
            ["action": "sniff"],
            ["protocol": "dns", "action": "hijack-dns"]
        ]
        rules.append(contentsOf: probeRules)
        rules.append(["ip_is_private": true, "outbound": "direct"])
        rules.append(["clash_mode": "Direct", "outbound": "direct"])
        rules.append(["clash_mode": "Global", "outbound": "proxy"])

        for rule in settings.customRules where rule.enabled {
            let items = rule.value.split(whereSeparator: { $0 == "," || $0 == ";" || $0 == "\n" })
                .map { $0.trimmingCharacters(in: .whitespaces) }
                .filter { !$0.isEmpty }
            if items.isEmpty { continue }
            var r: [String: Any] = [:]
            switch rule.matchType {
            case .domainSuffix: r["domain_suffix"] = items
            case .domainKeyword: r["domain_keyword"] = items
            case .ipCidr: r["ip_cidr"] = items
            }
            switch rule.action {
            case .proxy: r["outbound"] = "proxy"
            case .direct: r["outbound"] = "direct"
            case .reject: r["action"] = "reject"
            }
            rules.append(r)
        }

        if settings.blockAds {
            rules.append([
                "domain_suffix": ["doubleclick.net", "googlesyndication.com", "adservice.google.com", "app-measurement.com"],
                "action": "reject"
            ])
        }
        if settings.bypassLanAndChina {
            rules.append(["domain_suffix": cnDirectSuffixes, "outbound": "direct"])
            rules.append(["ip_cidr": cnDirectCidrs, "outbound": "direct"])
        }

        return [
            "auto_detect_interface": true,
            "default_domain_resolver": "dns-direct",
            "rules": rules,
            "final": settings.routingMode == .direct ? "direct" : "proxy"
        ]
    }

    private static func buildOutbound(
        _ node: ProxyNode,
        tag: String,
        detourTag: String?,
        settings: AppSettings,
        mieruPort: Int?
    ) -> [String: Any] {
        var ob: [String: Any] = ["tag": tag]

        switch node.protocolType {
        case .vless:
            ob["type"] = "vless"
            ob["server"] = node.server
            ob["server_port"] = node.port
            ob["uuid"] = node.uuid
            if !node.flow.isEmpty && node.transport == .tcp {
                ob["flow"] = node.flow.hasPrefix("xtls-rprx-vision") ? "xtls-rprx-vision" : node.flow
            }
            if !node.packetEncoding.isEmpty { ob["packet_encoding"] = node.packetEncoding }
            if let tr = buildTransport(node) { ob["transport"] = tr }
            if let tls = buildStreamTls(node, settings: settings) { ob["tls"] = tls }

        case .vmess:
            ob["type"] = "vmess"
            ob["server"] = node.server
            ob["server_port"] = node.port
            ob["uuid"] = node.uuid
            ob["security"] = node.method.isEmpty ? "auto" : node.method
            ob["alter_id"] = node.alterId
            ob["packet_encoding"] = "xudp"
            if let tr = buildTransport(node) { ob["transport"] = tr }
            if let tls = buildStreamTls(node, settings: settings) { ob["tls"] = tls }

        case .trojan:
            ob["type"] = "trojan"
            ob["server"] = node.server
            ob["server_port"] = node.port
            ob["password"] = node.password
            if let tr = buildTransport(node) { ob["transport"] = tr }
            var copyNode = node
            copyNode.tlsEnabled = node.tlsEnabled || node.realityEnabled
            if let tls = buildStreamTls(copyNode, settings: settings) { ob["tls"] = tls }

        case .shadowsocks:
            ob["type"] = "shadowsocks"
            ob["server"] = node.server
            ob["server_port"] = node.port
            ob["method"] = node.method.isEmpty ? "2022-blake3-aes-128-gcm" : node.method
            ob["password"] = node.password
            if node.udpOverTcp { ob["udp_over_tcp"] = true }

        case .hysteria2:
            ob["type"] = "hysteria2"
            ob["server"] = node.server
            ob["server_port"] = node.port
            ob["password"] = node.password
            if !node.serverPorts.isEmpty {
                let ranges = node.serverPorts.split(separator: ",").map { $0.replacingOccurrences(of: "-", with: ":") }
                if !ranges.isEmpty {
                    ob["server_ports"] = ranges
                    ob["hop_interval"] = node.hopInterval.isEmpty ? "30s" : node.hopInterval
                }
            }
            if node.upMbps > 0 { ob["up_mbps"] = node.upMbps }
            if node.downMbps > 0 { ob["down_mbps"] = node.downMbps }
            if !node.obfsType.isEmpty {
                ob["obfs"] = ["type": node.obfsType, "password": node.obfsPassword]
            }
            ob["disable_path_mtu_discovery"] = true
            ob["disable_chrome_parrot"] = true
            ob["tls"] = buildQuicTls(node, settings: settings, defaultAlpn: ["h3"])

        case .tuic:
            ob["type"] = "tuic"
            ob["server"] = node.server
            ob["server_port"] = node.port
            ob["uuid"] = node.uuid
            ob["password"] = node.password
            ob["congestion_control"] = node.congestionControl.isEmpty ? "bbr" : node.congestionControl
            ob["udp_relay_mode"] = node.udpRelayMode.isEmpty ? "native" : node.udpRelayMode
            if node.zeroRttHandshake { ob["zero_rtt_handshake"] = true }
            ob["disable_path_mtu_discovery"] = true
            ob["tls"] = buildQuicTls(node, settings: settings, defaultAlpn: ["h3"])

        case .anytls:
            ob["type"] = "anytls"
            ob["server"] = node.server
            ob["server_port"] = node.port
            ob["password"] = node.password
            var copyNode = node
            copyNode.tlsEnabled = true
            if let tls = buildStreamTls(copyNode, settings: settings) { ob["tls"] = tls }

        case .mieru:
            ob["type"] = "socks"
            ob["server"] = "127.0.0.1"
            ob["server_port"] = mieruPort ?? 1080
            ob["version"] = "5"

        case .naive:
            ob["type"] = "naive"
            ob["server"] = node.server
            ob["server_port"] = node.port
            if !node.username.isEmpty { ob["username"] = node.username }
            if !node.password.isEmpty { ob["password"] = node.password }
            if node.udpRelayMode == "quic" { ob["quic"] = true }
            ob["tls"] = ["enabled": true, "server_name": node.sni.isEmpty ? node.server : node.sni]

        case .hysteria:
            ob["type"] = "hysteria"
            ob["server"] = node.server
            ob["server_port"] = node.port
            if !node.password.isEmpty { ob["auth_str"] = node.password }
            ob["up_mbps"] = node.upMbps > 0 ? node.upMbps : 50
            ob["down_mbps"] = node.downMbps > 0 ? node.downMbps : 200
            ob["tls"] = buildQuicTls(node, settings: settings)

        case .socks:
            ob["type"] = "socks"
            ob["server"] = node.server
            ob["server_port"] = node.port
            ob["version"] = "5"
            if !node.username.isEmpty {
                ob["username"] = node.username
                ob["password"] = node.password
            }

        case .http:
            ob["type"] = "http"
            ob["server"] = node.server
            ob["server_port"] = node.port
            if !node.username.isEmpty {
                ob["username"] = node.username
                ob["password"] = node.password
            }
            if node.tlsEnabled, let tls = buildStreamTls(node, settings: settings) { ob["tls"] = tls }

        case .wireguard, .customJson:
            break
        }

        if let detourTag, !detourTag.isEmpty {
            ob["detour"] = detourTag
        }
        return ob
    }

    private static func buildWireGuardEndpoint(_ node: ProxyNode, tag: String, detourTag: String?) -> [String: Any] {
        let addrs = node.wgLocalAddresses.split(separator: ",").map { s -> String in
            let t = s.trimmingCharacters(in: .whitespaces)
            if t.contains("/") { return t }
            return t.contains(":") ? "\(t)/128" : "\(t)/32"
        }
        var peer: [String: Any] = [
            "address": node.server,
            "port": node.port,
            "public_key": node.wgPublicKey,
            "allowed_ips": ["0.0.0.0/0", "::/0"]
        ]
        if !node.wgPreSharedKey.isEmpty { peer["pre_shared_key"] = node.wgPreSharedKey }
        let resNums = node.wgReserved.split(separator: ",").compactMap { Int($0.trimmingCharacters(in: .whitespaces)) }
        if resNums.count == 3 { peer["reserved"] = resNums }

        var ep: [String: Any] = [
            "type": "wireguard",
            "tag": tag,
            "address": addrs.isEmpty ? ["10.0.0.2/32"] : addrs,
            "private_key": node.wgPrivateKey,
            "mtu": min(1500, max(1200, node.wgMtu)),
            "peers": [peer]
        ]
        if let detourTag, !detourTag.isEmpty { ep["detour"] = detourTag }
        return ep
    }

    private static func buildTransport(_ node: ProxyNode) -> [String: Any]? {
        switch node.transport {
        case .tcp: return nil
        case .ws:
            var t: [String: Any] = ["type": "ws"]
            if !node.path.isEmpty {
                let parts = node.path.components(separatedBy: "?ed=")
                t["path"] = parts[0].isEmpty ? "/" : parts[0]
                if parts.count > 1, let ed = Int(parts[1].components(separatedBy: "&")[0]), ed > 0 {
                    t["max_early_data"] = ed
                    t["early_data_header_name"] = "Sec-WebSocket-Protocol"
                }
            }
            if !node.host.isEmpty { t["headers"] = ["Host": node.host] }
            return t
        case .grpc:
            var t: [String: Any] = ["type": "grpc"]
            if !node.serviceName.isEmpty { t["service_name"] = node.serviceName }
            return t
        case .http:
            var t: [String: Any] = ["type": "http"]
            if !node.host.isEmpty { t["host"] = node.host.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) } }
            if !node.path.isEmpty { t["path"] = node.path }
            return t
        case .httpupgrade:
            var t: [String: Any] = ["type": "httpupgrade"]
            if !node.host.isEmpty { t["host"] = node.host }
            if !node.path.isEmpty { t["path"] = node.path }
            return t
        }
    }

    private static func buildStreamTls(_ node: ProxyNode, settings: AppSettings) -> [String: Any]? {
        if !node.tlsEnabled && !node.realityEnabled { return nil }
        var tls: [String: Any] = ["enabled": true]
        let candidateSni = !node.sni.isEmpty ? node.sni : (!node.host.isEmpty ? node.host : node.server)
        if !candidateSni.isEmpty && (!isIpLiteral(candidateSni) || node.realityEnabled) {
            tls["server_name"] = candidateSni
        }
        if (node.allowInsecure || settings.allowInsecureDefault || isIpLiteral(candidateSni)) && !node.realityEnabled {
            tls["insecure"] = true
        }
        if !node.alpn.isEmpty && !node.realityEnabled {
            let list = node.alpn.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
            if !list.isEmpty { tls["alpn"] = list }
        }

        let rawFp = node.utlsFingerprint.trimmingCharacters(in: .whitespaces).lowercased()
        var fp = rawFp == "randomized" ? "random" : (rawFp.isEmpty ? (node.realityEnabled ? "edge" : "") : rawFp)
        if node.realityEnabled && settings.realityPostQuantumCompat && ["chrome", "firefox", "safari", "random"].contains(fp) {
            fp = "edge"
        }
        if !fp.isEmpty && fp != "none" {
            tls["utls"] = ["enabled": true, "fingerprint": fp]
        }
        if node.realityEnabled {
            var r: [String: Any] = [
                "enabled": true,
                "public_key": ProtocolUriCodec.normalizeRealityPublicKey(node.realityPublicKey)
            ]
            let sid = ProtocolUriCodec.normalizeRealityShortId(node.realityShortId)
            if !sid.isEmpty { r["short_id"] = sid }
            tls["reality"] = r
        }
        return tls
    }

    private static func buildQuicTls(_ node: ProxyNode, settings: AppSettings, defaultAlpn: [String] = []) -> [String: Any] {
        var tls: [String: Any] = ["enabled": true]
        let explicitSni = node.sni.trimmingCharacters(in: .whitespaces)
        let finalSni = (!explicitSni.isEmpty && !isIpLiteral(explicitSni)) ? explicitSni : (!isIpLiteral(node.server) ? node.server : "")
        if !finalSni.isEmpty { tls["server_name"] = finalSni }
        if node.allowInsecure || settings.allowInsecureDefault || finalSni.isEmpty {
            tls["insecure"] = true
        }
        let alpnList = node.alpn.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
        if !alpnList.isEmpty {
            tls["alpn"] = alpnList
        } else if !defaultAlpn.isEmpty {
            tls["alpn"] = defaultAlpn
        }
        return tls
    }

    private static func isIpLiteral(_ host: String) -> Bool {
        let h = host.trimmingCharacters(in: CharacterSet(charactersIn: "[] "))
        if h.isEmpty { return false }
        if h.contains(":") { return true }
        let parts = h.split(separator: ".")
        return parts.count == 4 && parts.allSatisfy { if let v = Int($0) { return (0...255).contains(v) } else { return false } }
    }
}
