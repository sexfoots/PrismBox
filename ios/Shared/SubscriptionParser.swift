import Foundation

public struct SubscriptionTrafficInfo {
    public let uploadBytes: Int64
    public let downloadBytes: Int64
    public let totalBytes: Int64
    public let expireEpochSec: Int64
}

public enum SubscriptionParser {

    public static func parseContent(_ rawContent: String, groupId: String = ProxyNode.defaultGroupId) -> [ProxyNode] {
        var trimmed = rawContent.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.hasPrefix("\u{FEFF}") { trimmed.removeFirst() }
        if trimmed.isEmpty { return [] }

        if trimmed.range(of: "[Interface]", options: .caseInsensitive) != nil &&
           trimmed.range(of: "[Peer]", options: .caseInsensitive) != nil,
           let wg = ProtocolUriCodec.parseSingleLink(trimmed, groupId: groupId) {
            return [wg]
        }

        if trimmed.hasPrefix("{") || trimmed.hasPrefix("[") {
            let jsonNodes = parseJsonSubscription(trimmed, groupId: groupId)
            if !jsonNodes.isEmpty { return jsonNodes }
        }

        if trimmed.contains("proxies:") && (trimmed.contains("- name:") || trimmed.contains("- {")) {
            let clashNodes = parseClashYaml(trimmed, groupId: groupId)
            if !clashNodes.isEmpty { return clashNodes }
        }

        let direct = parseUriLines(trimmed, groupId: groupId)
        if !direct.isEmpty { return direct }

        if let decoded = ProtocolUriCodec.decodeBase64Flexible(trimmed), decoded != trimmed {
            if decoded.contains("proxies:") {
                let clash = parseClashYaml(decoded, groupId: groupId)
                if !clash.isEmpty { return clash }
            }
            return parseUriLines(decoded, groupId: groupId)
        }
        return []
    }

    public static func parseUserInfoHeader(_ header: String?) -> SubscriptionTrafficInfo? {
        guard let header, !header.isEmpty else { return nil }
        var up: Int64 = 0, down: Int64 = 0, total: Int64 = 0, exp: Int64 = 0
        for part in header.split(separator: ";") {
            let kv = part.split(separator: "=", maxSplits: 1).map { $0.trimmingCharacters(in: .whitespaces) }
            guard kv.count == 2, let val = Int64(kv[1]) else { continue }
            switch kv[0].lowercased() {
            case "upload": up = val
            case "download": down = val
            case "total": total = val
            case "expire": exp = val
            default: break
            }
        }
        return SubscriptionTrafficInfo(uploadBytes: up, downloadBytes: down, totalBytes: total, expireEpochSec: exp)
    }

    private static func parseUriLines(_ text: String, groupId: String) -> [ProxyNode] {
        text.components(separatedBy: .newlines)
            .map { $0.trimmingCharacters(in: .whitespacesAndNewlines) }
            .filter { !$0.isEmpty && !$0.hasPrefix("#") }
            .compactMap { ProtocolUriCodec.parseSingleLink($0, groupId: groupId) }
    }

    private static func parseJsonSubscription(_ text: String, groupId: String) -> [ProxyNode] {
        guard let data = text.data(using: .utf8),
              let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return []
        }
        if json["outbounds"] != nil || json["inbounds"] != nil {
            var custom = ProxyNode(
                groupId: groupId,
                name: "Sing-box 原生配置",
                protocolType: .customJson,
                server: "custom.json",
                port: 443
            )
            custom.customConfigJson = text
            return [custom]
        }
        return []
    }

    private static func parseClashYaml(_ yamlText: String, groupId: String) -> [ProxyNode] {
        var inProxies = false
        var maps: [[String: String]] = []
        var current: [String: String]?
        var sectionPrefix = ""
        var sectionIndent = -1

        for rawLine in yamlText.components(separatedBy: .newlines) {
            let noComment = stripYamlComment(rawLine)
            let trimmed = noComment.trimmingCharacters(in: .whitespaces)
            if trimmed.isEmpty { continue }
            let indent = noComment.prefix(while: { $0 == " " || $0 == "\t" }).count

            if indent == 0 {
                if trimmed == "proxies:" {
                    inProxies = true
                    continue
                } else if inProxies && trimmed.hasSuffix(":") && !trimmed.hasPrefix("-") {
                    break
                }
            }
            if !inProxies { continue }

            if trimmed.hasPrefix("- {") && trimmed.hasSuffix("}") {
                if let c = current, !c.isEmpty { maps.append(c) }
                current = nil
                let inner = String(trimmed.dropFirst()).trimmingCharacters(in: .whitespaces)
                maps.append(parseInlineYaml(inner))
                continue
            }

            if trimmed.hasPrefix("- ") {
                if let c = current, !c.isEmpty { maps.append(c) }
                var nextMap: [String: String] = [:]
                sectionPrefix = ""
                sectionIndent = -1
                putYamlKv(&nextMap, prefix: "", line: String(trimmed.dropFirst(2)))
                current = nextMap
                continue
            }

            guard var map = current else { continue }
            if sectionIndent >= 0 && indent <= sectionIndent {
                sectionPrefix = ""
                sectionIndent = -1
            }
            if trimmed.hasSuffix(":") && !trimmed.contains(": ") {
                let sec = String(trimmed.dropLast()).trimmingCharacters(in: .whitespaces)
                sectionPrefix = sectionPrefix.isEmpty ? sec : "\(sectionPrefix).\(sec)"
                sectionIndent = indent
            } else {
                putYamlKv(&map, prefix: sectionPrefix, line: trimmed)
            }
            current = map
        }
        if let c = current, !c.isEmpty { maps.append(c) }
        return maps.compactMap { clashMapToNode($0, groupId: groupId) }
    }

    private static func parseInlineYaml(_ braceText: String) -> [String: String] {
        var t = braceText.trimmingCharacters(in: .whitespaces)
        if t.hasPrefix("{") { t.removeFirst() }
        if t.hasSuffix("}") { t.removeLast() }
        var out: [String: String] = [:]
        var depth = 0
        var start = t.startIndex
        var idx = t.startIndex
        var tokens: [String] = []
        while idx < t.endIndex {
            let ch = t[idx]
            if ch == "{" || ch == "[" { depth += 1 }
            else if ch == "}" || ch == "]" { depth -= 1 }
            else if ch == "," && depth == 0 {
                tokens.append(String(t[start..<idx]))
                start = t.index(after: idx)
            }
            idx = t.index(after: idx)
        }
        tokens.append(String(t[start...]))
        for tok in tokens {
            putYamlKv(&out, prefix: "", line: tok.trimmingCharacters(in: .whitespaces))
        }
        return out
    }

    private static func putYamlKv(_ target: inout [String: String], prefix: String, line: String) {
        guard let colon = line.firstIndex(of: ":") else { return }
        let k = unquote(String(line[..<colon]))
        let vRaw = String(line[line.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
        let fullKey = prefix.isEmpty ? k : "\(prefix).\(k)"
        if vRaw.hasPrefix("{") && vRaw.hasSuffix("}") {
            for (sk, sv) in parseInlineYaml(vRaw) {
                target["\(fullKey).\(sk)"] = sv
            }
        } else {
            target[fullKey] = unquote(vRaw)
        }
    }

    private static func clashMapToNode(_ m: [String: String], groupId: String) -> ProxyNode? {
        guard let type = m["type"]?.lowercased(),
              let server = m["server"], !server.isEmpty,
              let port = Int(m["port"] ?? "") else { return nil }
        let name = (m["name"] ?? "").isEmpty ? "\(server):\(port)" : (m["name"] ?? "")
        let transport = TransportType.from(m["network"])
        let wsHost = m["ws-opts.headers.Host"] ?? m["ws-opts.headers.host"] ?? m["servername"] ?? ""
        let wsPath = m["ws-opts.path"] ?? ""
        let grpcSvc = m["grpc-opts.grpc-service-name"] ?? ""
        let sni = (m["servername"] ?? m["sni"] ?? "").isEmpty ? wsHost : (m["servername"] ?? m["sni"] ?? "")
        let skipCert = (m["skip-cert-verify"]?.lowercased() == "true")
        let pubKey = ProtocolUriCodec.normalizeRealityPublicKey(m["reality-opts.public-key"] ?? "")
        let sid = ProtocolUriCodec.normalizeRealityShortId(m["reality-opts.short-id"] ?? "")
        let reality = !pubKey.isEmpty
        let tls = (m["tls"]?.lowercased() == "true") || reality

        switch type {
        case "vless":
            var n = ProxyNode(groupId: groupId, name: name, protocolType: .vless, server: server, port: port)
            n.uuid = m["uuid"] ?? ""
            n.flow = m["flow"] ?? ""
            n.transport = transport; n.host = wsHost; n.path = wsPath; n.serviceName = grpcSvc
            n.tlsEnabled = tls; n.sni = sni; n.allowInsecure = skipCert
            n.realityEnabled = reality; n.realityPublicKey = pubKey; n.realityShortId = sid
            return n
        case "vmess":
            var n = ProxyNode(groupId: groupId, name: name, protocolType: .vmess, server: server, port: port)
            n.uuid = m["uuid"] ?? ""; n.method = m["cipher"] ?? "auto"
            n.transport = transport; n.host = wsHost; n.path = wsPath; n.serviceName = grpcSvc
            n.tlsEnabled = tls; n.sni = sni; n.allowInsecure = skipCert
            return n
        case "trojan":
            var n = ProxyNode(groupId: groupId, name: name, protocolType: .trojan, server: server, port: port)
            n.password = m["password"] ?? ""
            n.transport = transport; n.host = wsHost; n.path = wsPath; n.serviceName = grpcSvc
            n.tlsEnabled = true; n.sni = sni; n.allowInsecure = skipCert
            return n
        case "ss":
            var n = ProxyNode(groupId: groupId, name: name, protocolType: .shadowsocks, server: server, port: port)
            n.method = m["cipher"] ?? ""; n.password = m["password"] ?? ""
            return n
        case "hysteria2":
            var n = ProxyNode(groupId: groupId, name: name, protocolType: .hysteria2, server: server, port: port)
            n.password = m["password"] ?? ""; n.tlsEnabled = true; n.sni = sni; n.allowInsecure = skipCert
            n.serverPorts = ProtocolUriCodec.normalizePortRanges(m["ports"] ?? "")
            return n
        case "tuic":
            var n = ProxyNode(groupId: groupId, name: name, protocolType: .tuic, server: server, port: port)
            n.uuid = m["uuid"] ?? ""; n.password = m["password"] ?? ""
            n.tlsEnabled = true; n.sni = sni; n.allowInsecure = skipCert
            return n
        case "mieru":
            var n = ProxyNode(groupId: groupId, name: name, protocolType: .mieru, server: server, port: port)
            n.username = m["username"] ?? ""; n.password = m["password"] ?? ""
            let tr = (m["transport"] ?? "TCP").uppercased()
            n.mieruTransport = tr
            n.mieruPortBindings = "\(m["port-range"] ?? "\(port)")/\(tr)"
            return n
        default:
            return nil
        }
    }

    private static func stripYamlComment(_ line: String) -> String {
        if let idx = line.range(of: " #") { return String(line[..<idx.lowerBound]) }
        return line
    }

    private static func unquote(_ s: String) -> String {
        let t = s.trimmingCharacters(in: .whitespaces)
        if t.count >= 2 && ((t.hasPrefix("\"") && t.hasSuffix("\"")) || (t.hasPrefix("'") && t.hasSuffix("'"))) {
            return String(t.dropFirst().dropLast())
        }
        return t
    }
}
