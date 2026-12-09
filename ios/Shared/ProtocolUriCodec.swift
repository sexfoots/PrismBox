import Foundation

public enum ProtocolUriCodec {

    public static func parseSingleLink(_ rawInput: String, groupId: String = ProxyNode.defaultGroupId) -> ProxyNode? {
        var text = rawInput.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.hasPrefix("\u{FEFF}") { text.removeFirst() }
        if text.isEmpty || text.hasPrefix("#") || text.hasPrefix("//") { return nil }

        if text.range(of: "[Interface]", options: .caseInsensitive) != nil &&
           text.range(of: "[Peer]", options: .caseInsensitive) != nil {
            return parseWireGuardConf(text, groupId: groupId)
        }

        guard let schemeRange = text.range(of: "://") else { return nil }
        let scheme = String(text[..<schemeRange.lowerBound]).lowercased()

        let node: ProxyNode?
        switch scheme {
        case "vless": node = parseVless(text, groupId: groupId)
        case "vmess": node = parseVmess(text, groupId: groupId)
        case "trojan": node = parseTrojan(text, groupId: groupId)
        case "ss", "shadowsocks": node = parseShadowsocks(text, groupId: groupId)
        case "hy2", "hysteria2": node = parseHysteria2(text, groupId: groupId)
        case "tuic": node = parseTuic(text, groupId: groupId)
        case "wg", "wireguard": node = parseWireGuardUri(text, groupId: groupId)
        case "anytls": node = parseAnyTls(text, groupId: groupId)
        case "mierus", "mieru": node = parseMieruUri(text, groupId: groupId)
        case "naive+https", "naive+quic", "naive": node = parseNaive(text, groupId: groupId)
        case "hysteria", "hy": node = parseHysteriaV1(text, groupId: groupId)
        case "socks", "socks5", "socks5h": node = parseSocks(text, groupId: groupId)
        case "http", "https": node = parseHttpProxy(text, groupId: groupId)
        default: node = nil
        }

        guard let valid = node, !valid.server.isEmpty, (1...65535).contains(valid.port) else {
            return nil
        }
        return valid
    }

    public static func exportLink(_ n: ProxyNode) -> String {
        switch n.protocolType {
        case .vless:
            var p: [(String, String)] = [
                ("type", n.transport.rawValue),
                ("security", n.realityEnabled ? "reality" : (n.tlsEnabled ? "tls" : "none"))
            ]
            if !n.flow.isEmpty { p.append(("flow", n.flow)) }
            if !n.sni.isEmpty { p.append(("sni", n.sni)) }
            if !n.utlsFingerprint.isEmpty { p.append(("fp", n.utlsFingerprint)) }
            if !n.alpn.isEmpty { p.append(("alpn", n.alpn)) }
            if n.allowInsecure { p.append(("allowInsecure", "1")) }
            if n.realityEnabled {
                if !n.realityPublicKey.isEmpty { p.append(("pbk", n.realityPublicKey)) }
                if !n.realityShortId.isEmpty { p.append(("sid", n.realityShortId)) }
            }
            if !n.host.isEmpty { p.append(("host", n.host)) }
            if !n.path.isEmpty { p.append(("path", n.path)) }
            if !n.serviceName.isEmpty { p.append(("serviceName", n.serviceName)) }
            return buildUri(scheme: "vless", userInfo: urlEncode(n.uuid), host: n.server, port: n.port, params: p, name: n.name)

        case .vmess:
            let dict: [String: String] = [
                "v": "2", "ps": n.name, "add": n.server, "port": "\(n.port)",
                "id": n.uuid, "aid": "\(n.alterId)", "scy": n.method.isEmpty ? "auto" : n.method,
                "net": n.transport.rawValue, "type": "none", "host": n.host,
                "path": n.transport == .grpc ? n.serviceName : n.path,
                "tls": n.tlsEnabled ? "tls" : "", "sni": n.sni, "alpn": n.alpn, "fp": n.utlsFingerprint
            ]
            if let data = try? JSONSerialization.data(withJSONObject: dict),
               let b64 = Optional(data.base64EncodedString()) {
                return "vmess://\(b64)"
            }
            return ""

        case .trojan:
            var p: [(String, String)] = [
                ("type", n.transport.rawValue),
                ("security", n.realityEnabled ? "reality" : (n.tlsEnabled ? "tls" : "none"))
            ]
            if !n.sni.isEmpty { p.append(("sni", n.sni)) }
            if !n.utlsFingerprint.isEmpty { p.append(("fp", n.utlsFingerprint)) }
            if n.allowInsecure { p.append(("allowInsecure", "1")) }
            if !n.host.isEmpty { p.append(("host", n.host)) }
            if !n.path.isEmpty { p.append(("path", n.path)) }
            if !n.serviceName.isEmpty { p.append(("serviceName", n.serviceName)) }
            return buildUri(scheme: "trojan", userInfo: urlEncode(n.password), host: n.server, port: n.port, params: p, name: n.name)

        case .shadowsocks:
            let cred = "\(n.method):\(n.password)"
            let b64 = base64UrlNoPad(Data(cred.utf8))
            var p: [(String, String)] = []
            if n.udpOverTcp { p.append(("uot", "1")) }
            return buildUri(scheme: "ss", userInfo: b64, host: n.server, port: n.port, params: p, name: n.name)

        case .hysteria2:
            var p: [(String, String)] = []
            if !n.sni.isEmpty { p.append(("sni", n.sni)) }
            if n.allowInsecure { p.append(("insecure", "1")) }
            if !n.obfsType.isEmpty {
                p.append(("obfs", n.obfsType))
                if !n.obfsPassword.isEmpty { p.append(("obfs-password", n.obfsPassword)) }
            }
            if !n.serverPorts.isEmpty { p.append(("mport", n.serverPorts)) }
            if n.upMbps > 0 { p.append(("upmbps", "\(n.upMbps)")) }
            if n.downMbps > 0 { p.append(("downmbps", "\(n.downMbps)")) }
            return buildUri(scheme: "hysteria2", userInfo: urlEncode(n.password), host: n.server, port: n.port, params: p, name: n.name)

        case .tuic:
            var p: [(String, String)] = [
                ("congestion_control", n.congestionControl.isEmpty ? "bbr" : n.congestionControl),
                ("udp_relay_mode", n.udpRelayMode.isEmpty ? "native" : n.udpRelayMode)
            ]
            if !n.sni.isEmpty { p.append(("sni", n.sni)) }
            if !n.alpn.isEmpty { p.append(("alpn", n.alpn)) }
            if n.allowInsecure { p.append(("allow_insecure", "1")) }
            return buildUri(scheme: "tuic", userInfo: "\(urlEncode(n.uuid)):\(urlEncode(n.password))", host: n.server, port: n.port, params: p, name: n.name)

        case .wireguard:
            var p: [(String, String)] = [
                ("publickey", n.wgPublicKey),
                ("address", n.wgLocalAddresses.isEmpty ? "10.0.0.2/32" : n.wgLocalAddresses),
                ("mtu", "\(n.wgMtu)")
            ]
            if !n.wgPreSharedKey.isEmpty { p.append(("presharedkey", n.wgPreSharedKey)) }
            if !n.wgReserved.isEmpty { p.append(("reserved", n.wgReserved)) }
            return buildUri(scheme: "wireguard", userInfo: urlEncode(n.wgPrivateKey), host: n.server, port: n.port, params: p, name: n.name)

        case .anytls:
            var p: [(String, String)] = []
            if !n.sni.isEmpty { p.append(("sni", n.sni)) }
            if !n.utlsFingerprint.isEmpty { p.append(("fp", n.utlsFingerprint)) }
            if n.allowInsecure { p.append(("insecure", "1")) }
            return buildUri(scheme: "anytls", userInfo: urlEncode(n.password), host: n.server, port: n.port, params: p, name: n.name)

        case .mieru:
            let hostPart = (n.server.contains(":") && !n.server.hasPrefix("[")) ? "[\(n.server)]" : n.server
            let userInfo = "\(urlEncode(n.username)):\(urlEncode(n.password))"
            var q: [String] = [
                "handshake-mode=\(urlEncode(n.mieruHandshakeMode.isEmpty ? "HANDSHAKE_NO_WAIT" : n.mieruHandshakeMode))",
                "mtu=\(min(1500, max(1280, n.mieruMtu)))",
                "multiplexing=\(urlEncode(n.mieruMultiplexing.isEmpty ? "MULTIPLEXING_LOW" : n.mieruMultiplexing))"
            ]
            let binds = n.mieruPortBindings.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
            if !binds.isEmpty {
                for b in binds {
                    let parts = b.split(separator: "/", maxSplits: 1).map(String.init)
                    let pSpec = parts[0]
                    let proto = parts.count > 1 ? parts[1].uppercased() : n.mieruTransport.uppercased()
                    q.append("port=\(urlEncode(pSpec))")
                    q.append("protocol=\(urlEncode(proto))")
                }
            } else {
                q.append("port=\(n.port)")
                q.append("protocol=\(urlEncode(n.mieruTransport.isEmpty ? "TCP" : n.mieruTransport))")
            }
            q.append("profile=\(urlEncode(n.name.isEmpty ? "Mieru" : n.name))")
            return "mierus://\(userInfo)@\(hostPart)?\(q.joined(separator: "&"))"

        case .naive:
            let scheme = n.udpRelayMode == "quic" ? "naive+quic" : "naive+https"
            var p: [(String, String)] = []
            if !n.sni.isEmpty { p.append(("sni", n.sni)) }
            return buildUri(scheme: scheme, userInfo: "\(urlEncode(n.username)):\(urlEncode(n.password))", host: n.server, port: n.port, params: p, name: n.name)

        case .hysteria:
            var p: [(String, String)] = []
            if !n.password.isEmpty { p.append(("auth", n.password)) }
            if !n.sni.isEmpty { p.append(("peer", n.sni)) }
            return buildUri(scheme: "hysteria", userInfo: "", host: n.server, port: n.port, params: p, name: n.name)

        case .socks:
            let u = n.username.isEmpty ? "" : base64UrlNoPad(Data("\(n.username):\(n.password)".utf8))
            return buildUri(scheme: "socks", userInfo: u, host: n.server, port: n.port, params: [], name: n.name)

        case .http:
            let scheme = n.tlsEnabled ? "https" : "http"
            let u = n.username.isEmpty ? "" : "\(urlEncode(n.username)):\(urlEncode(n.password))"
            return buildUri(scheme: scheme, userInfo: u, host: n.server, port: n.port, params: [], name: n.name)

        case .customJson:
            return n.customConfigJson
        }
    }

    public static func normalizeRealityPublicKey(_ raw: String) -> String {
        raw.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .trimmingCharacters(in: CharacterSet(charactersIn: "="))
    }

    public static func normalizeRealityShortId(_ raw: String) -> String {
        let hex = raw.trimmingCharacters(in: .whitespacesAndNewlines).filter {
            ($0 >= "0" && $0 <= "9") || ($0 >= "a" && $0 <= "f") || ($0 >= "A" && $0 <= "F")
        }
        return hex.count % 2 == 1 ? hex + "0" : hex
    }

    public static func normalizePortRanges(_ raw: String) -> String {
        raw.split(whereSeparator: { $0 == "," || $0 == ";" })
            .map { $0.trimmingCharacters(in: .whitespaces).replacingOccurrences(of: "-", with: ":") }
            .filter { !$0.isEmpty }
            .joined(separator: ",")
    }

    public static func decodeBase64Flexible(_ input: String) -> String? {
        let clean = input
            .replacingOccurrences(of: "\r", with: "")
            .replacingOccurrences(of: "\n", with: "")
            .replacingOccurrences(of: " ", with: "")
        if clean.isEmpty { return nil }
        var std = clean.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        let rem = std.count % 4
        if rem == 2 { std += "==" }
        else if rem == 3 { std += "=" }
        else if rem != 0 { return nil }
        guard let data = Data(base64Encoded: std) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    // MARK: - Internal URI Helpers

    private struct UriParts {
        let scheme: String
        let userInfo: String
        let host: String
        let port: Int
        let path: String
        let query: [String: String]
        let rawQuery: String
        let fragment: String
    }

    private static func splitUri(_ raw: String, defaultPort: Int) -> UriParts? {
        guard let schemeRange = raw.range(of: "://") else { return nil }
        let scheme = String(raw[..<schemeRange.lowerBound]).lowercased()
        var rest = String(raw[schemeRange.upperBound...])

        var fragment = ""
        if let hashIdx = rest.firstIndex(of: "#") {
            fragment = urlDecode(String(rest[rest.index(after: hashIdx)...]))
            rest = String(rest[..<hashIdx])
        }

        var queryStr = ""
        if let qIdx = rest.firstIndex(of: "?") {
            queryStr = String(rest[rest.index(after: qIdx)...])
            rest = String(rest[..<qIdx])
        }

        var path = ""
        if let slashIdx = rest.firstIndex(of: "/") {
            path = urlDecode(String(rest[slashIdx...]))
            rest = String(rest[..<slashIdx])
        }

        var userInfo = ""
        let hostPortPart: String
        if let atIdx = rest.lastIndex(of: "@") {
            userInfo = String(rest[..<atIdx])
            hostPortPart = String(rest[rest.index(after: atIdx)...])
        } else {
            hostPortPart = rest
        }

        guard let (host, port) = parseHostPort(hostPortPart, defaultPort: defaultPort) else { return nil }
        return UriParts(
            scheme: scheme,
            userInfo: userInfo,
            host: host,
            port: port,
            path: path,
            query: parseQueryMap(queryStr),
            rawQuery: queryStr,
            fragment: fragment
        )
    }

    private static func parseHostPort(_ raw: String, defaultPort: Int) -> (String, Int)? {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty { return nil }
        if trimmed.hasPrefix("[") {
            guard let closeIdx = trimmed.firstIndex(of: "]") else { return nil }
            let ipv6 = String(trimmed[trimmed.index(after: trimmed.startIndex)..<closeIdx])
            var portPart = String(trimmed[trimmed.index(after: closeIdx)...])
            if portPart.hasPrefix(":") { portPart.removeFirst() }
            let p = portPart.isEmpty ? defaultPort : (Int(portPart) ?? -1)
            return p >= 0 ? (ipv6, p) : nil
        }
        if let firstColon = trimmed.firstIndex(of: ":"),
           let lastColon = trimmed.lastIndex(of: ":"),
           firstColon == lastColon {
            let h = String(trimmed[..<lastColon])
            guard let p = Int(trimmed[trimmed.index(after: lastColon)...]) else { return nil }
            return (h, p)
        }
        return (trimmed, defaultPort)
    }

    private static func parseQueryMap(_ query: String) -> [String: String] {
        if query.isEmpty { return [:] }
        var map: [String: String] = [:]
        for pair in query.split(separator: "&") {
            let s = String(pair)
            if let eq = s.firstIndex(of: "=") {
                let k = urlDecode(String(s[..<eq])).trimmingCharacters(in: .whitespaces).lowercased()
                let v = urlDecode(String(s[s.index(after: eq)...]))
                map[k] = v
            } else {
                map[urlDecode(s).lowercased()] = ""
            }
        }
        return map
    }

    private static func isTruthy(_ values: String?...) -> Bool {
        values.contains { raw in
            guard let v = raw?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() else { return false }
            return v == "1" || v == "true" || v == "yes"
        }
    }

    private static func parseVless(_ raw: String, groupId: String) -> ProxyNode? {
        guard let u = splitUri(raw, defaultPort: 443) else { return nil }
        let q = u.query
        let sec = q["security"]?.lowercased() ?? ""
        let pbk = normalizeRealityPublicKey(q["pbk"] ?? q["publickey"] ?? "")
        let sid = normalizeRealityShortId(q["sid"] ?? q["shortid"] ?? "")
        let reality = sec == "reality" || !pbk.isEmpty
        let tls = reality || sec == "tls" || sec == "xtls" || isTruthy(q["tls"])
        let rawFlow = (q["flow"] ?? "").trimmingCharacters(in: .whitespaces)

        var n = ProxyNode(
            groupId: groupId,
            name: u.fragment.isEmpty ? "\(u.host):\(u.port)" : u.fragment,
            protocolType: .vless,
            server: u.host,
            port: u.port
        )
        n.uuid = urlDecode(u.userInfo)
        n.flow = rawFlow.hasPrefix("xtls-rprx-vision") ? "xtls-rprx-vision" : rawFlow
        n.packetEncoding = (q["packetencoding"] ?? "xudp").isEmpty ? "xudp" : (q["packetencoding"] ?? "xudp")
        n.transport = TransportType.from(q["type"] ?? q["net"])
        n.host = q["host"] ?? ""
        n.path = (q["path"] ?? "").isEmpty ? u.path : (q["path"] ?? "")
        n.serviceName = q["servicename"] ?? q["authority"] ?? ""
        n.tlsEnabled = tls
        n.sni = q["sni"] ?? q["servername"] ?? q["peer"] ?? ""
        n.alpn = q["alpn"] ?? ""
        n.allowInsecure = isTruthy(q["allowinsecure"], q["allow_insecure"], q["insecure"])
        let fp = (q["fp"] ?? "chrome").lowercased()
        n.utlsFingerprint = fp == "randomized" ? "random" : (fp.isEmpty ? "chrome" : fp)
        n.realityEnabled = reality
        n.realityPublicKey = pbk
        n.realityShortId = sid
        return n
    }

    private static func parseVmess(_ raw: String, groupId: String) -> ProxyNode? {
        guard let r = raw.range(of: "://") else { return nil }
        let body = String(raw[r.upperBound...]).trimmingCharacters(in: .whitespacesAndNewlines)
        if body.contains("@") && body.components(separatedBy: "@")[0].contains("-") {
            guard let u = splitUri(raw, defaultPort: 443) else { return nil }
            let q = u.query
            var n = ProxyNode(
                groupId: groupId,
                name: u.fragment.isEmpty ? "\(u.host):\(u.port)" : u.fragment,
                protocolType: .vmess,
                server: u.host,
                port: u.port
            )
            n.uuid = urlDecode(u.userInfo)
            n.method = q["encryption"] ?? "auto"
            n.transport = TransportType.from(q["type"] ?? q["net"])
            n.host = q["host"] ?? ""
            n.path = (q["path"] ?? "").isEmpty ? u.path : (q["path"] ?? "")
            n.serviceName = q["servicename"] ?? ""
            n.tlsEnabled = (q["security"]?.lowercased() == "tls") || isTruthy(q["tls"])
            n.sni = q["sni"] ?? ""
            n.allowInsecure = isTruthy(q["allowinsecure"], q["insecure"])
            return n
        }

        let b64Part = body.components(separatedBy: "#")[0]
        guard let decoded = decodeBase64Flexible(b64Part),
              let data = decoded.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            return nil
        }
        func str(_ k: String) -> String {
            if let s = obj[k] as? String { return s.trimmingCharacters(in: .whitespacesAndNewlines) }
            if let num = obj[k] as? NSNumber { return num.stringValue }
            return ""
        }
        let host = str("add")
        let port = Int(str("port")) ?? 443
        let net = str("net").isEmpty ? "tcp" : str("net")
        let tlsStr = str("tls").lowercased()
        var n = ProxyNode(
            groupId: groupId,
            name: str("ps").isEmpty ? "\(host):\(port)" : str("ps"),
            protocolType: .vmess,
            server: host,
            port: port
        )
        n.uuid = str("id")
        n.method = str("scy").isEmpty ? "auto" : str("scy")
        n.alterId = Int(str("aid")) ?? 0
        n.transport = TransportType.from(net)
        n.host = str("host")
        n.path = net == "grpc" ? "" : str("path")
        n.serviceName = net == "grpc" ? str("path") : ""
        n.tlsEnabled = (tlsStr == "tls" || tlsStr == "1" || tlsStr == "true")
        n.sni = str("sni").isEmpty ? str("host") : str("sni")
        n.alpn = str("alpn")
        n.utlsFingerprint = str("fp").isEmpty ? "chrome" : str("fp")
        return n
    }

    private static func parseTrojan(_ raw: String, groupId: String) -> ProxyNode? {
        guard let u = splitUri(raw, defaultPort: 443) else { return nil }
        let q = u.query
        let sec = q["security"]?.lowercased()
        let pbk = normalizeRealityPublicKey(q["pbk"] ?? "")
        let reality = sec == "reality" || !pbk.isEmpty
        var n = ProxyNode(
            groupId: groupId,
            name: u.fragment.isEmpty ? "\(u.host):\(u.port)" : u.fragment,
            protocolType: .trojan,
            server: u.host,
            port: u.port
        )
        n.password = urlDecode(u.userInfo)
        n.transport = TransportType.from(q["type"] ?? q["net"])
        n.host = q["host"] ?? ""
        n.path = (q["path"] ?? "").isEmpty ? u.path : (q["path"] ?? "")
        n.serviceName = q["servicename"] ?? ""
        n.tlsEnabled = sec != "none"
        n.sni = q["sni"] ?? q["peer"] ?? ""
        n.alpn = q["alpn"] ?? ""
        n.allowInsecure = isTruthy(q["allowinsecure"], q["allow_insecure"], q["insecure"])
        n.realityEnabled = reality
        n.realityPublicKey = pbk
        n.realityShortId = normalizeRealityShortId(q["sid"] ?? "")
        return n
    }

    private static func parseShadowsocks(_ raw: String, groupId: String) -> ProxyNode? {
        guard let r = raw.range(of: "://") else { return nil }
        var rest = String(raw[r.upperBound...]).trimmingCharacters(in: .whitespacesAndNewlines)
        var fragment = ""
        if let hIdx = rest.firstIndex(of: "#") {
            fragment = urlDecode(String(rest[rest.index(after: hIdx)...]))
            rest = String(rest[..<hIdx])
        }
        var queryStr = ""
        if let qIdx = rest.firstIndex(of: "?") {
            queryStr = String(rest[rest.index(after: qIdx)...])
            rest = String(rest[..<qIdx])
        }
        if rest.hasSuffix("/") { rest.removeLast() }
        let q = parseQueryMap(queryStr)

        let method: String
        let password: String
        let server: String
        let port: Int

        if let atIdx = rest.lastIndex(of: "@") {
            let rawUser = urlDecode(String(rest[..<atIdx]))
            guard let hp = parseHostPort(String(rest[rest.index(after: atIdx)...]), defaultPort: 8388) else { return nil }
            server = hp.0
            port = hp.1
            let cred = rawUser.contains(":") ? rawUser : (decodeBase64Flexible(rawUser) ?? "")
            guard let colon = cred.firstIndex(of: ":") else { return nil }
            method = String(cred[..<colon])
            password = String(cred[cred.index(after: colon)...])
        } else {
            guard let decoded = decodeBase64Flexible(rest),
                  let atIdx = decoded.lastIndex(of: "@") else { return nil }
            let cred = String(decoded[..<atIdx])
            guard let hp = parseHostPort(String(decoded[decoded.index(after: atIdx)...]), defaultPort: 8388),
                  let colon = cred.firstIndex(of: ":") else { return nil }
            method = String(cred[..<colon])
            password = String(cred[cred.index(after: colon)...])
            server = hp.0
            port = hp.1
        }

        var n = ProxyNode(
            groupId: groupId,
            name: fragment.isEmpty ? "\(server):\(port)" : fragment,
            protocolType: .shadowsocks,
            server: server,
            port: port
        )
        n.method = method
        n.password = password
        n.udpOverTcp = isTruthy(q["uot"])
        return n
    }

    private static func parseHysteria2(_ raw: String, groupId: String) -> ProxyNode? {
        guard let u = splitUri(raw, defaultPort: 443) else { return nil }
        let q = u.query
        var n = ProxyNode(
            groupId: groupId,
            name: u.fragment.isEmpty ? "\(u.host):\(u.port)" : u.fragment,
            protocolType: .hysteria2,
            server: u.host,
            port: u.port
        )
        let decodedUser = urlDecode(u.userInfo)
        n.password = decodedUser.isEmpty ? (q["auth"] ?? "") : decodedUser
        n.tlsEnabled = true
        n.sni = q["sni"] ?? q["servername"] ?? q["peer"] ?? ""
        n.alpn = q["alpn"] ?? ""
        n.allowInsecure = isTruthy(q["insecure"], q["allow_insecure"], q["allowinsecure"])
        let obfs = q["obfs"] ?? ""
        n.obfsType = obfs == "none" ? "" : obfs
        n.obfsPassword = q["obfs-password"] ?? q["obfsparam"] ?? ""
        n.upMbps = Int((q["upmbps"] ?? q["up"] ?? "").filter(\.isNumber)) ?? 0
        n.downMbps = Int((q["downmbps"] ?? q["down"] ?? "").filter(\.isNumber)) ?? 0
        n.serverPorts = normalizePortRanges(q["mport"] ?? q["ports"] ?? "")
        n.hopInterval = (q["hop-interval"] ?? "30s").isEmpty ? "30s" : (q["hop-interval"] ?? "30s")
        return n
    }

    private static func parseTuic(_ raw: String, groupId: String) -> ProxyNode? {
        guard let u = splitUri(raw, defaultPort: 443) else { return nil }
        let q = u.query
        let userRaw = urlDecode(u.userInfo)
        let uuid: String
        let pass: String
        if let colon = userRaw.firstIndex(of: ":") {
            uuid = String(userRaw[..<colon])
            pass = String(userRaw[userRaw.index(after: colon)...])
        } else {
            uuid = userRaw
            pass = q["password"] ?? q["token"] ?? ""
        }
        var n = ProxyNode(
            groupId: groupId,
            name: u.fragment.isEmpty ? "\(u.host):\(u.port)" : u.fragment,
            protocolType: .tuic,
            server: u.host,
            port: u.port
        )
        n.uuid = uuid
        n.password = pass
        n.tlsEnabled = true
        n.sni = q["sni"] ?? q["servername"] ?? q["peer"] ?? ""
        n.alpn = q["alpn"] ?? ""
        n.allowInsecure = isTruthy(q["allow_insecure"], q["insecure"], q["allowinsecure"])
        n.congestionControl = (q["congestion_control"] ?? q["congestion-controller"] ?? q["cc"] ?? "bbr")
        n.udpRelayMode = (q["udp_relay_mode"] ?? q["udp-relay-mode"] ?? "native")
        n.zeroRttHandshake = isTruthy(q["reduce_rtt"], q["zero_rtt"])
        return n
    }

    private static func parseWireGuardUri(_ raw: String, groupId: String) -> ProxyNode? {
        guard let u = splitUri(raw, defaultPort: 51820) else { return nil }
        let q = u.query
        var n = ProxyNode(
            groupId: groupId,
            name: u.fragment.isEmpty ? "WG \(u.host):\(u.port)" : u.fragment,
            protocolType: .wireguard,
            server: u.host,
            port: u.port
        )
        let decodedUser = urlDecode(u.userInfo)
        n.wgPrivateKey = decodedUser.isEmpty ? (q["privatekey"] ?? "") : decodedUser
        n.wgPublicKey = q["publickey"] ?? q["peer_public_key"] ?? ""
        n.wgPreSharedKey = q["presharedkey"] ?? q["psk"] ?? ""
        n.wgLocalAddresses = q["address"] ?? q["ip"] ?? "10.0.0.2/32"
        n.wgReserved = q["reserved"] ?? ""
        n.wgMtu = Int(q["mtu"] ?? "") ?? 1280
        return n
    }

    private static func parseWireGuardConf(_ conf: String, groupId: String) -> ProxyNode? {
        var priv = "", pub = "", psk = "", addr = "10.0.0.2/32", endpoint = "", reserved = ""
        var mtu = 1280
        for rawLine in conf.components(separatedBy: .newlines) {
            let line = rawLine.components(separatedBy: "#")[0].trimmingCharacters(in: .whitespaces)
            guard let eq = line.firstIndex(of: "=") else { continue }
            let k = String(line[..<eq]).trimmingCharacters(in: .whitespaces).lowercased()
            let v = String(line[line.index(after: eq)...]).trimmingCharacters(in: .whitespaces)
            switch k {
            case "privatekey": priv = v
            case "publickey": pub = v
            case "presharedkey": psk = v
            case "address": addr = v
            case "endpoint": endpoint = v
            case "mtu": mtu = Int(v) ?? 1280
            case "reserved": reserved = v
            default: break
            }
        }
        guard let hp = parseHostPort(endpoint, defaultPort: 51820), !priv.isEmpty, !pub.isEmpty else { return nil }
        var n = ProxyNode(groupId: groupId, name: "WireGuard \(hp.0):\(hp.1)", protocolType: .wireguard, server: hp.0, port: hp.1)
        n.wgPrivateKey = priv
        n.wgPublicKey = pub
        n.wgPreSharedKey = psk
        n.wgLocalAddresses = addr
        n.wgReserved = reserved
        n.wgMtu = mtu
        return n
    }

    private static func parseAnyTls(_ raw: String, groupId: String) -> ProxyNode? {
        guard let u = splitUri(raw, defaultPort: 443) else { return nil }
        let q = u.query
        var n = ProxyNode(
            groupId: groupId,
            name: u.fragment.isEmpty ? "AnyTLS \(u.host):\(u.port)" : u.fragment,
            protocolType: .anytls,
            server: u.host,
            port: u.port
        )
        let decodedUser = urlDecode(u.userInfo)
        n.password = decodedUser.isEmpty ? (q["password"] ?? "") : decodedUser
        n.tlsEnabled = true
        n.sni = q["sni"] ?? q["peer"] ?? ""
        n.allowInsecure = isTruthy(q["insecure"], q["allowinsecure"])
        n.utlsFingerprint = q["fp"] ?? "chrome"
        return n
    }

    private static func parseMieruUri(_ raw: String, groupId: String) -> ProxyNode? {
        guard let u = splitUri(raw, defaultPort: 0) else { return nil }
        let cred = urlDecode(u.userInfo)
        guard let colon = cred.firstIndex(of: ":") else { return nil }
        let user = String(cred[..<colon])
        let pass = String(cred[cred.index(after: colon)...])

        var multiPorts: [String] = []
        var multiProtos: [String] = []
        for pair in u.rawQuery.split(separator: "&") {
            let s = String(pair)
            guard let eq = s.firstIndex(of: "=") else { continue }
            let k = urlDecode(String(s[..<eq])).trimmingCharacters(in: .whitespaces).lowercased()
            let v = urlDecode(String(s[s.index(after: eq)...])).trimmingCharacters(in: .whitespaces)
            if k == "port" && !v.isEmpty { multiPorts.append(v) }
            if k == "protocol" && !v.isEmpty { multiProtos.append(v.uppercased()) }
        }
        if multiPorts.isEmpty && (1...65535).contains(u.port) {
            multiPorts.append("\(u.port)")
        }
        guard let firstSpec = multiPorts.first,
              let firstPort = Int(firstSpec.components(separatedBy: CharacterSet(charactersIn: "-:"))[0]) else {
            return nil
        }
        let firstProto = multiProtos.first ?? "TCP"
        var bindings: [String] = []
        for (idx, spec) in multiPorts.enumerated() {
            let pr = idx < multiProtos.count ? multiProtos[idx] : firstProto
            bindings.append("\(spec.replacingOccurrences(of: ":", with: "-"))/\(pr)")
        }

        let q = u.query
        let profName = !u.fragment.isEmpty ? u.fragment : ((q["profile"] ?? "").isEmpty ? "Mieru \(u.host):\(firstPort)" : (q["profile"] ?? ""))
        var n = ProxyNode(groupId: groupId, name: profName, protocolType: .mieru, server: u.host, port: firstPort)
        n.username = user
        n.password = pass
        n.mieruTransport = firstProto
        n.mieruPortBindings = bindings.joined(separator: ",")
        n.mieruMtu = Int(q["mtu"] ?? "") ?? 1400
        n.mieruMultiplexing = q["multiplexing"] ?? "MULTIPLEXING_LOW"
        n.mieruHandshakeMode = q["handshake-mode"] ?? q["handshakemode"] ?? "HANDSHAKE_NO_WAIT"
        return n
    }

    private static func parseNaive(_ raw: String, groupId: String) -> ProxyNode? {
        guard let u = splitUri(raw, defaultPort: 443) else { return nil }
        let cred = urlDecode(u.userInfo)
        let colon = cred.firstIndex(of: ":")
        var n = ProxyNode(
            groupId: groupId,
            name: u.fragment.isEmpty ? "Naive \(u.host):\(u.port)" : u.fragment,
            protocolType: .naive,
            server: u.host,
            port: u.port
        )
        n.username = colon != nil ? String(cred[..<colon!]) : cred
        n.password = colon != nil ? String(cred[cred.index(after: colon!)...]) : ""
        n.tlsEnabled = true
        n.sni = u.query["sni"] ?? ""
        n.udpRelayMode = u.scheme.contains("quic") ? "quic" : "https"
        return n
    }

    private static func parseHysteriaV1(_ raw: String, groupId: String) -> ProxyNode? {
        guard let u = splitUri(raw, defaultPort: 443) else { return nil }
        let q = u.query
        var n = ProxyNode(
            groupId: groupId,
            name: u.fragment.isEmpty ? "HY1 \(u.host):\(u.port)" : u.fragment,
            protocolType: .hysteria,
            server: u.host,
            port: u.port
        )
        n.password = q["auth"] ?? u.userInfo
        n.tlsEnabled = true
        n.sni = q["peer"] ?? q["sni"] ?? ""
        n.allowInsecure = isTruthy(q["insecure"], q["allowinsecure"])
        n.upMbps = Int(q["upmbps"] ?? "") ?? 50
        n.downMbps = Int(q["downmbps"] ?? "") ?? 200
        return n
    }

    private static func parseSocks(_ raw: String, groupId: String) -> ProxyNode? {
        guard let u = splitUri(raw, defaultPort: 1080) else { return nil }
        var user = "", pass = ""
        if !u.userInfo.isEmpty {
            let rawCred = urlDecode(u.userInfo)
            let decoded = rawCred.contains(":") ? rawCred : (decodeBase64Flexible(rawCred) ?? rawCred)
            if let colon = decoded.firstIndex(of: ":") {
                user = String(decoded[..<colon])
                pass = String(decoded[decoded.index(after: colon)...])
            } else {
                user = decoded
            }
        }
        var n = ProxyNode(
            groupId: groupId,
            name: u.fragment.isEmpty ? "SOCKS5 \(u.host):\(u.port)" : u.fragment,
            protocolType: .socks,
            server: u.host,
            port: u.port
        )
        n.username = user
        n.password = pass
        return n
    }

    private static func parseHttpProxy(_ raw: String, groupId: String) -> ProxyNode? {
        let defPort = raw.lowercased().hasPrefix("https://") ? 443 : 8080
        guard let u = splitUri(raw, defaultPort: defPort) else { return nil }
        if u.path.count > 1 || u.query["token"] != nil { return nil }
        let cred = urlDecode(u.userInfo)
        let colon = cred.firstIndex(of: ":")
        var n = ProxyNode(
            groupId: groupId,
            name: u.fragment.isEmpty ? "\(u.scheme.uppercased()) \(u.host):\(u.port)" : u.fragment,
            protocolType: .http,
            server: u.host,
            port: u.port
        )
        n.username = colon != nil ? String(cred[..<colon!]) : cred
        n.password = colon != nil ? String(cred[cred.index(after: colon!)...]) : ""
        n.tlsEnabled = u.scheme == "https"
        return n
    }

    private static func buildUri(
        scheme: String,
        userInfo: String,
        host: String,
        port: Int,
        params: [(String, String)],
        name: String
    ) -> String {
        let hostPart = (host.contains(":") && !host.hasPrefix("[")) ? "[\(host)]" : host
        let authPart = userInfo.isEmpty ? "" : "\(userInfo)@"
        let queryPart = params.isEmpty ? "" : "?" + params.map { "\(urlEncode($0.0))=\(urlEncode($0.1))" }.joined(separator: "&")
        let fragPart = name.isEmpty ? "" : "#\(urlEncode(name))"
        return "\(scheme)://\(authPart)\(hostPart):\(port)\(queryPart)\(fragPart)"
    }

    private static func urlDecode(_ s: String) -> String {
        s.replacingOccurrences(of: "+", with: "%2B").removingPercentEncoding ?? s
    }

    private static func urlEncode(_ s: String) -> String {
        var allowed = CharacterSet.urlQueryAllowed
        allowed.remove(charactersIn: "&=+#/?:@")
        return s.addingPercentEncoding(withAllowedCharacters: allowed) ?? s
    }

    private static func base64UrlNoPad(_ data: Data) -> String {
        data.base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }
}
