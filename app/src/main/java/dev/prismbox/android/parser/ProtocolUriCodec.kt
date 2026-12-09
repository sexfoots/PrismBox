package dev.prismbox.android.parser

import dev.prismbox.android.model.ProtocolType
import dev.prismbox.android.model.ProxyNode
import dev.prismbox.android.model.TransportType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64

object ProtocolUriCodec {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parseSingleLink(rawInput: String, groupId: String = ProxyNode.DEFAULT_GROUP_ID): ProxyNode? {
        val text = rawInput.trim().removePrefix("\uFEFF")
        if (text.isEmpty() || text.startsWith("#") || text.startsWith("//")) return null

        // WireGuard standard .conf section
        if (text.contains("[Interface]", ignoreCase = true) && text.contains("[Peer]", ignoreCase = true)) {
            return parseWireGuardConf(text, groupId)
        }

        val schemeSep = text.indexOf("://")
        if (schemeSep <= 0) return null
        val scheme = text.substring(0, schemeSep).lowercase()

        return runCatching {
            when (scheme) {
                "vless" -> parseVless(text, groupId)
                "vmess" -> parseVmess(text, groupId)
                "trojan" -> parseTrojan(text, groupId)
                "ss", "shadowsocks" -> parseShadowsocks(text, groupId)
                "hy2", "hysteria2" -> parseHysteria2(text, groupId)
                "tuic" -> parseTuic(text, groupId)
                "wg", "wireguard" -> parseWireGuardUri(text, groupId)
                "anytls" -> parseAnyTls(text, groupId)
                "mierus", "mieru" -> parseMieruUri(text, groupId)
                "naive+https", "naive+quic", "naive" -> parseNaive(text, groupId)
                "hysteria", "hy" -> parseHysteriaV1(text, groupId)
                "socks", "socks5", "socks5h" -> parseSocks(text, groupId)
                "http", "https" -> parseHttpProxy(text, groupId)
                else -> null
            }
        }.getOrNull()?.takeIf { it.server.isNotBlank() && it.port in 1..65535 }
    }

    fun exportLink(node: ProxyNode): String {
        return when (node.protocol) {
            ProtocolType.VLESS -> exportVless(node)
            ProtocolType.VMESS -> exportVmess(node)
            ProtocolType.TROJAN -> exportTrojan(node)
            ProtocolType.SHADOWSOCKS -> exportShadowsocks(node)
            ProtocolType.HYSTERIA2 -> exportHysteria2(node)
            ProtocolType.TUIC -> exportTuic(node)
            ProtocolType.WIREGUARD -> exportWireGuard(node)
            ProtocolType.ANYTLS -> exportAnyTls(node)
            ProtocolType.MIERU -> exportMieru(node)
            ProtocolType.NAIVE -> exportNaive(node)
            ProtocolType.HYSTERIA -> exportHysteriaV1(node)
            ProtocolType.SOCKS -> exportSocks(node)
            ProtocolType.HTTP -> exportHttp(node)
            ProtocolType.CUSTOM_JSON -> node.customConfigJson
        }
    }

    private data class ParsedUriParts(
        val scheme: String,
        val userInfo: String,
        val host: String,
        val port: Int,
        val path: String,
        val query: Map<String, String>,
        val fragment: String
    )

    private fun splitStandardUri(raw: String, defaultPort: Int): ParsedUriParts? {
        val schemeIdx = raw.indexOf("://")
        if (schemeIdx <= 0) return null
        val scheme = raw.substring(0, schemeIdx).lowercase()
        var rest = raw.substring(schemeIdx + 3)

        var fragment = ""
        val hashIdx = rest.indexOf('#')
        if (hashIdx >= 0) {
            fragment = urlDecode(rest.substring(hashIdx + 1))
            rest = rest.substring(0, hashIdx)
        }

        var queryStr = ""
        val qIdx = rest.indexOf('?')
        if (qIdx >= 0) {
            queryStr = rest.substring(qIdx + 1)
            rest = rest.substring(0, qIdx)
        }

        var path = ""
        val slashIdx = rest.indexOf('/')
        if (slashIdx >= 0) {
            path = urlDecode(rest.substring(slashIdx))
            rest = rest.substring(0, slashIdx)
        }

        var userInfo = ""
        val atIdx = rest.lastIndexOf('@')
        val hostPortPart = if (atIdx >= 0) {
            userInfo = rest.substring(0, atIdx)
            rest.substring(atIdx + 1)
        } else {
            rest
        }

        val (host, port) = parseHostPort(hostPortPart, defaultPort) ?: return null
        val query = parseQueryMap(queryStr)
        return ParsedUriParts(scheme, userInfo, host, port, path, query, fragment)
    }

    internal fun parseHostPort(hostPort: String, defaultPort: Int): Pair<String, Int>? {
        val trimmed = hostPort.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.startsWith("[")) {
            val closeBracket = trimmed.indexOf(']')
            if (closeBracket <= 1) return null
            val ipv6 = trimmed.substring(1, closeBracket)
            val portStr = trimmed.substring(closeBracket + 1).removePrefix(":")
            val port = if (portStr.isEmpty()) defaultPort else portStr.toIntOrNull() ?: return null
            ipv6 to port
        } else {
            val colonIdx = trimmed.lastIndexOf(':')
            if (colonIdx > 0 && trimmed.indexOf(':') == colonIdx) {
                val h = trimmed.substring(0, colonIdx)
                val p = trimmed.substring(colonIdx + 1).toIntOrNull() ?: return null
                h to p
            } else {
                trimmed to defaultPort
            }
        }
    }

    private fun parseQueryMap(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = urlDecode(pair.substring(0, eq)).trim()
                val v = urlDecode(pair.substring(eq + 1))
                map[k] = v
                map.putIfAbsent(k.lowercase(), v)
            } else {
                val k = urlDecode(pair).trim()
                map[k] = ""
                map.putIfAbsent(k.lowercase(), "")
            }
        }
        return map
    }

    private fun isTruthy(vararg values: String?): Boolean {
        return values.any { raw ->
            val v = raw?.trim()?.lowercase()
            v == "1" || v == "true" || v == "yes"
        }
    }

    fun normalizeRealityPublicKey(raw: String): String =
        raw.trim().replace('+', '-').replace('/', '_').trimEnd('=')

    fun normalizeRealityShortId(raw: String): String {
        val hex = raw.trim().filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        return if (hex.length % 2 == 1) "${hex}0" else hex
    }

    fun normalizeUtlsFingerprint(raw: String): String {
        val v = raw.trim().lowercase()
        return when (v) {
            "randomized" -> "random"
            "" -> "chrome"
            else -> v
        }
    }

    private fun parseVless(raw: String, groupId: String): ProxyNode? {
        val u = splitStandardUri(raw, 443) ?: return null
        val q = u.query
        val security = q["security"]?.lowercase().orEmpty()
        val pbk = normalizeRealityPublicKey(q["pbk"] ?: q["publickey"].orEmpty())
        val sid = normalizeRealityShortId(q["sid"] ?: q["shortid"].orEmpty())
        val reality = security == "reality" || pbk.isNotBlank()
        val tls = reality || security == "tls" || security == "xtls" || isTruthy(q["tls"])
        val transport = TransportType.fromString(q["type"] ?: q["net"])
        val rawFlow = q["flow"].orEmpty().trim()
        val cleanFlow = if (rawFlow.startsWith("xtls-rprx-vision")) "xtls-rprx-vision" else rawFlow
        return ProxyNode(
            groupId = groupId,
            name = u.fragment.ifBlank { "${u.host}:${u.port}" },
            protocol = ProtocolType.VLESS,
            server = u.host,
            port = u.port,
            uuid = urlDecode(u.userInfo),
            flow = cleanFlow,
            packetEncoding = (q["packetencoding"] ?: q["packetEncoding"])?.ifBlank { "xudp" } ?: "xudp",
            transport = transport,
            host = q["host"].orEmpty(),
            path = q["path"]?.ifBlank { u.path } ?: u.path,
            serviceName = (q["servicename"] ?: q["serviceName"] ?: q["authority"]).orEmpty(),
            tlsEnabled = tls,
            sni = (q["sni"] ?: q["servername"] ?: q["peer"]).orEmpty(),
            alpn = q["alpn"].orEmpty(),
            allowInsecure = isTruthy(q["allowinsecure"], q["allow_insecure"], q["insecure"]),
            utlsFingerprint = normalizeUtlsFingerprint(q["fp"].orEmpty()),
            realityEnabled = reality,
            realityPublicKey = pbk,
            realityShortId = sid,
            echConfig = q["ech"].orEmpty()
        )
    }

    private fun parseVmess(raw: String, groupId: String): ProxyNode? {
        val body = raw.substringAfter("://").trim()
        // Standard URI form: vmess://uuid@host:port?...
        if (body.contains("@") && body.substringBefore("@").contains("-")) {
            val u = splitStandardUri(raw, 443) ?: return null
            val q = u.query
            val security = q["security"]?.lowercase().orEmpty()
            val tls = security == "tls" || q["tls"] == "1" || q["tls"].equals("true", true)
            return ProxyNode(
                groupId = groupId,
                name = u.fragment.ifBlank { "${u.host}:${u.port}" },
                protocol = ProtocolType.VMESS,
                server = u.host,
                port = u.port,
                uuid = urlDecode(u.userInfo),
                method = q["encryption"]?.ifBlank { "auto" } ?: "auto",
                alterId = q["alterId"]?.toIntOrNull() ?: 0,
                transport = TransportType.fromString(q["type"] ?: q["net"]),
                host = q["host"].orEmpty(),
                path = q["path"]?.ifBlank { u.path } ?: u.path,
                serviceName = q["serviceName"].orEmpty(),
                tlsEnabled = tls,
                sni = q["sni"].orEmpty(),
                alpn = q["alpn"].orEmpty(),
                allowInsecure = q["allowInsecure"] == "1" || q["insecure"] == "1",
                utlsFingerprint = q["fp"]?.ifBlank { "chrome" } ?: "chrome"
            )
        }

        // v2rayN Base64 JSON format
        val b64Part = body.substringBefore("#")
        val decoded = decodeBase64Flexible(b64Part) ?: return null
        val obj = json.parseToJsonElement(decoded).jsonObject
        val host = obj.str("add")
        val port = obj.str("port").toIntOrNull() ?: 443
        val net = obj.str("net").ifBlank { "tcp" }
        val tlsField = obj.str("tls").lowercase()
        val tls = tlsField == "tls" || tlsField == "1" || tlsField == "true"
        val ps = obj.str("ps").ifBlank {
            if (body.contains("#")) urlDecode(body.substringAfter("#")) else "$host:$port"
        }
        val pathVal = obj.str("path")
        return ProxyNode(
            groupId = groupId,
            name = ps,
            protocol = ProtocolType.VMESS,
            server = host,
            port = port,
            uuid = obj.str("id"),
            method = obj.str("scy").ifBlank { "auto" },
            alterId = obj.str("aid").toIntOrNull() ?: 0,
            transport = TransportType.fromString(net),
            host = obj.str("host"),
            path = if (net == "grpc") "" else pathVal,
            serviceName = if (net == "grpc") pathVal.ifBlank { obj.str("serviceName") } else "",
            tlsEnabled = tls,
            sni = obj.str("sni").ifBlank { obj.str("host") },
            alpn = obj.str("alpn"),
            allowInsecure = obj.str("allowInsecure") == "1" || obj.str("verify_cert") == "false",
            utlsFingerprint = obj.str("fp").ifBlank { "chrome" }
        )
    }

    private fun parseTrojan(raw: String, groupId: String): ProxyNode? {
        val u = splitStandardUri(raw, 443) ?: return null
        val q = u.query
        val security = q["security"]?.lowercase()
        val reality = security == "reality" || !q["pbk"].isNullOrBlank()
        val tls = if (security == "none") false else true
        return ProxyNode(
            groupId = groupId,
            name = u.fragment.ifBlank { "${u.host}:${u.port}" },
            protocol = ProtocolType.TROJAN,
            server = u.host,
            port = u.port,
            password = urlDecode(u.userInfo),
            transport = TransportType.fromString(q["type"] ?: q["net"]),
            host = q["host"].orEmpty(),
            path = q["path"]?.ifBlank { u.path } ?: u.path,
            serviceName = q["serviceName"].orEmpty(),
            tlsEnabled = tls,
            sni = q["sni"] ?: q["peer"].orEmpty(),
            alpn = q["alpn"].orEmpty(),
            allowInsecure = q["allowInsecure"] == "1" || q["allowInsecure"].equals("true", true) || q["insecure"] == "1",
            utlsFingerprint = q["fp"]?.ifBlank { "chrome" } ?: "chrome",
            realityEnabled = reality,
            realityPublicKey = q["pbk"].orEmpty(),
            realityShortId = q["sid"].orEmpty()
        )
    }

    private fun parseShadowsocks(raw: String, groupId: String): ProxyNode? {
        var rest = raw.substringAfter("://").trim()
        var fragment = ""
        val hashIdx = rest.indexOf('#')
        if (hashIdx >= 0) {
            fragment = urlDecode(rest.substring(hashIdx + 1))
            rest = rest.substring(0, hashIdx)
        }
        var queryStr = ""
        val qIdx = rest.indexOf('?')
        if (qIdx >= 0) {
            queryStr = rest.substring(qIdx + 1)
            rest = rest.substring(0, qIdx)
        }
        rest = rest.removeSuffix("/")
        val q = parseQueryMap(queryStr)

        val method: String
        val password: String
        val server: String
        val port: Int

        if (rest.contains('@')) {
            // SIP002: ss://base64(method:password)@host:port or plain ss://method:password@host:port
            val atIdx = rest.lastIndexOf('@')
            val rawUser = urlDecode(rest.substring(0, atIdx))
            val hostPort = rest.substring(atIdx + 1)
            val hp = parseHostPort(hostPort, 8388) ?: return null
            server = hp.first
            port = hp.second

            val cred = if (rawUser.contains(':')) {
                rawUser
            } else {
                decodeBase64Flexible(rawUser) ?: return null
            }
            val colon = cred.indexOf(':')
            if (colon <= 0) return null
            method = cred.substring(0, colon)
            password = cred.substring(colon + 1)
        } else {
            // Legacy whole Base64: ss://base64(method:password@host:port)
            val decoded = decodeBase64Flexible(rest) ?: return null
            val atIdx = decoded.lastIndexOf('@')
            if (atIdx <= 0) return null
            val cred = decoded.substring(0, atIdx)
            val hp = parseHostPort(decoded.substring(atIdx + 1), 8388) ?: return null
            val colon = cred.indexOf(':')
            if (colon <= 0) return null
            method = cred.substring(0, colon)
            password = cred.substring(colon + 1)
            server = hp.first
            port = hp.second
        }

        var pluginName = ""
        var pluginOpts = ""
        val rawPlugin = q["plugin"].orEmpty()
        if (rawPlugin.isNotBlank()) {
            val semi = rawPlugin.indexOf(';')
            if (semi >= 0) {
                pluginName = rawPlugin.substring(0, semi)
                pluginOpts = rawPlugin.substring(semi + 1)
            } else {
                pluginName = rawPlugin
            }
        }
        if (pluginName == "simple-obfs") pluginName = "obfs-local"

        return ProxyNode(
            groupId = groupId,
            name = fragment.ifBlank { "$server:$port" },
            protocol = ProtocolType.SHADOWSOCKS,
            server = server,
            port = port,
            method = method,
            password = password,
            plugin = pluginName,
            pluginOpts = pluginOpts,
            udpOverTcp = q["uot"] == "1" || q["uot"].equals("true", true)
        )
    }

    private fun parseHysteria2(raw: String, groupId: String): ProxyNode? {
        val u = splitStandardUri(raw, 443) ?: return null
        val q = u.query
        val rawPorts = (q["mport"] ?: q["ports"]).orEmpty()
        val normalizedPorts = normalizePortRanges(rawPorts)
        return ProxyNode(
            groupId = groupId,
            name = u.fragment.ifBlank { "${u.host}:${u.port}" },
            protocol = ProtocolType.HYSTERIA2,
            server = u.host,
            port = u.port,
            password = urlDecode(u.userInfo).ifBlank { q["auth"].orEmpty() },
            tlsEnabled = true,
            sni = (q["sni"] ?: q["servername"] ?: q["peer"]).orEmpty(),
            alpn = q["alpn"].orEmpty(),
            allowInsecure = isTruthy(q["insecure"], q["allow_insecure"], q["allowinsecure"]),
            obfsType = q["obfs"].orEmpty().takeIf { it != "none" }.orEmpty(),
            obfsPassword = (q["obfs-password"] ?: q["obfsparam"] ?: q["obfsParam"]).orEmpty(),
            upMbps = (q["upmbps"] ?: q["up"])?.filter { it.isDigit() }?.toIntOrNull() ?: 0,
            downMbps = (q["downmbps"] ?: q["down"])?.filter { it.isDigit() }?.toIntOrNull() ?: 0,
            serverPorts = normalizedPorts,
            hopInterval = q["hop-interval"]?.ifBlank { "30s" } ?: "30s"
        )
    }

    private fun parseTuic(raw: String, groupId: String): ProxyNode? {
        val u = splitStandardUri(raw, 443) ?: return null
        val q = u.query
        val userRaw = urlDecode(u.userInfo)
        val colon = userRaw.indexOf(':')
        val uuid = if (colon >= 0) userRaw.substring(0, colon) else userRaw
        val pass = if (colon >= 0) userRaw.substring(colon + 1) else (q["password"] ?: q["token"]).orEmpty()
        return ProxyNode(
            groupId = groupId,
            name = u.fragment.ifBlank { "${u.host}:${u.port}" },
            protocol = ProtocolType.TUIC,
            server = u.host,
            port = u.port,
            uuid = uuid,
            password = pass,
            tlsEnabled = true,
            sni = (q["sni"] ?: q["servername"] ?: q["peer"]).orEmpty(),
            alpn = q["alpn"].orEmpty(),
            allowInsecure = isTruthy(q["allow_insecure"], q["insecure"], q["allowinsecure"]),
            congestionControl = (q["congestion_control"] ?: q["congestion-controller"] ?: q["cc"])?.ifBlank { "bbr" } ?: "bbr",
            udpRelayMode = (q["udp_relay_mode"] ?: q["udp-relay-mode"])?.ifBlank { "native" } ?: "native",
            zeroRttHandshake = isTruthy(q["reduce_rtt"], q["zero_rtt"])
        )
    }

    private fun parseWireGuardUri(raw: String, groupId: String): ProxyNode? {
        val u = splitStandardUri(raw, 51820) ?: return null
        val q = u.query
        val privKey = urlDecode(u.userInfo).ifBlank { q["privatekey"] ?: q["privateKey"].orEmpty() }
        val pubKey = (q["publickey"] ?: q["publicKey"] ?: q["peer_public_key"]).orEmpty()
        val psk = (q["presharedkey"] ?: q["preSharedKey"] ?: q["psk"]).orEmpty()
        val addr = (q["address"] ?: q["ip"])?.ifBlank { "10.0.0.2/32" } ?: "10.0.0.2/32"
        val mtu = q["mtu"]?.toIntOrNull() ?: 1280
        val reserved = q["reserved"].orEmpty()
        return ProxyNode(
            groupId = groupId,
            name = u.fragment.ifBlank { "WG ${u.host}:${u.port}" },
            protocol = ProtocolType.WIREGUARD,
            server = u.host,
            port = u.port,
            wgPrivateKey = privKey,
            wgPublicKey = pubKey,
            wgPreSharedKey = psk,
            wgLocalAddresses = addr,
            wgReserved = reserved,
            wgMtu = mtu
        )
    }

    private fun parseWireGuardConf(conf: String, groupId: String): ProxyNode? {
        var privKey = ""
        var pubKey = ""
        var psk = ""
        var address = "10.0.0.2/32"
        var endpoint = ""
        var mtu = 1280
        var reserved = ""

        for (rawLine in conf.lineSequence()) {
            val line = rawLine.substringBefore('#').trim()
            if (!line.contains('=')) continue
            val key = line.substringBefore('=').trim().lowercase()
            val value = line.substringAfter('=').trim()
            when (key) {
                "privatekey" -> privKey = value
                "publickey" -> pubKey = value
                "presharedkey" -> psk = value
                "address" -> address = value
                "endpoint" -> endpoint = value
                "mtu" -> mtu = value.toIntOrNull() ?: 1280
                "reserved" -> reserved = value
            }
        }
        val hp = parseHostPort(endpoint, 51820) ?: return null
        if (privKey.isBlank() || pubKey.isBlank()) return null
        return ProxyNode(
            groupId = groupId,
            name = "WireGuard ${hp.first}:${hp.second}",
            protocol = ProtocolType.WIREGUARD,
            server = hp.first,
            port = hp.second,
            wgPrivateKey = privKey,
            wgPublicKey = pubKey,
            wgPreSharedKey = psk,
            wgLocalAddresses = address,
            wgReserved = reserved,
            wgMtu = mtu
        )
    }

    private fun parseAnyTls(raw: String, groupId: String): ProxyNode? {
        val u = splitStandardUri(raw, 443) ?: return null
        val q = u.query
        val reality = !q["pbk"].isNullOrBlank() || q["security"] == "reality"
        return ProxyNode(
            groupId = groupId,
            name = u.fragment.ifBlank { "AnyTLS ${u.host}:${u.port}" },
            protocol = ProtocolType.ANYTLS,
            server = u.host,
            port = u.port,
            password = urlDecode(u.userInfo).ifBlank { q["password"].orEmpty() },
            tlsEnabled = true,
            sni = q["sni"] ?: q["peer"].orEmpty(),
            alpn = q["alpn"].orEmpty(),
            allowInsecure = q["insecure"] == "1" || q["allowInsecure"] == "1",
            utlsFingerprint = q["fp"]?.ifBlank { "chrome" } ?: "chrome",
            realityEnabled = reality,
            realityPublicKey = q["pbk"].orEmpty(),
            realityShortId = q["sid"].orEmpty()
        )
    }

    private fun parseNaive(raw: String, groupId: String): ProxyNode? {
        val u = splitStandardUri(raw, 443) ?: return null
        val q = u.query
        val cred = urlDecode(u.userInfo)
        val colon = cred.indexOf(':')
        val user = if (colon >= 0) cred.substring(0, colon) else cred
        val pass = if (colon >= 0) cred.substring(colon + 1) else ""
        return ProxyNode(
            groupId = groupId,
            name = u.fragment.ifBlank { "Naive ${u.host}:${u.port}" },
            protocol = ProtocolType.NAIVE,
            server = u.host,
            port = u.port,
            username = user,
            password = pass,
            tlsEnabled = true,
            sni = q["sni"].orEmpty(),
            udpRelayMode = if (u.scheme.contains("quic")) "quic" else "https"
        )
    }

    private fun parseHysteriaV1(raw: String, groupId: String): ProxyNode? {
        val u = splitStandardUri(raw, 443) ?: return null
        val q = u.query
        return ProxyNode(
            groupId = groupId,
            name = u.fragment.ifBlank { "HY1 ${u.host}:${u.port}" },
            protocol = ProtocolType.HYSTERIA,
            server = u.host,
            port = u.port,
            password = (q["auth"] ?: u.userInfo).orEmpty(),
            tlsEnabled = true,
            sni = (q["peer"] ?: q["sni"]).orEmpty(),
            alpn = q["alpn"]?.ifBlank { "h3" } ?: "h3",
            allowInsecure = q["insecure"] == "1" || q["allowInsecure"] == "1",
            upMbps = q["upmbps"]?.toIntOrNull() ?: 50,
            downMbps = q["downmbps"]?.toIntOrNull() ?: 200,
            obfsPassword = (q["obfsParam"] ?: q["obfs"]).orEmpty()
        )
    }

    private fun parseSocks(raw: String, groupId: String): ProxyNode? {
        val u = splitStandardUri(raw, 1080) ?: return null
        var user = ""
        var pass = ""
        if (u.userInfo.isNotBlank()) {
            val rawCred = urlDecode(u.userInfo)
            val decoded = if (rawCred.contains(':')) rawCred else decodeBase64Flexible(rawCred) ?: rawCred
            val colon = decoded.indexOf(':')
            if (colon >= 0) {
                user = decoded.substring(0, colon)
                pass = decoded.substring(colon + 1)
            } else {
                user = decoded
            }
        }
        return ProxyNode(
            groupId = groupId,
            name = u.fragment.ifBlank { "SOCKS5 ${u.host}:${u.port}" },
            protocol = ProtocolType.SOCKS,
            server = u.host,
            port = u.port,
            username = user,
            password = pass
        )
    }

    private fun parseHttpProxy(raw: String, groupId: String): ProxyNode? {
        val u = splitStandardUri(raw, if (raw.startsWith("https://", true)) 443 else 8080) ?: return null
        // Distinguish HTTP proxy node from subscription URLs with paths like /api/v1/client/subscribe
        if (u.path.length > 1 || u.query.containsKey("token")) return null
        val cred = urlDecode(u.userInfo)
        val colon = cred.indexOf(':')
        val user = if (colon >= 0) cred.substring(0, colon) else cred
        val pass = if (colon >= 0) cred.substring(colon + 1) else ""
        return ProxyNode(
            groupId = groupId,
            name = u.fragment.ifBlank { "${u.scheme.uppercase()} ${u.host}:${u.port}" },
            protocol = ProtocolType.HTTP,
            server = u.host,
            port = u.port,
            username = user,
            password = pass,
            tlsEnabled = u.scheme == "https"
        )
    }

    private fun exportVless(n: ProxyNode): String {
        val params = LinkedHashMap<String, String>()
        params["type"] = n.transport.wireValue
        params["security"] = when {
            n.realityEnabled -> "reality"
            n.tlsEnabled -> "tls"
            else -> "none"
        }
        if (n.flow.isNotBlank()) params["flow"] = n.flow
        if (n.sni.isNotBlank()) params["sni"] = n.sni
        if (n.utlsFingerprint.isNotBlank()) params["fp"] = n.utlsFingerprint
        if (n.alpn.isNotBlank()) params["alpn"] = n.alpn
        if (n.allowInsecure) params["allowInsecure"] = "1"
        if (n.realityEnabled) {
            if (n.realityPublicKey.isNotBlank()) params["pbk"] = n.realityPublicKey
            if (n.realityShortId.isNotBlank()) params["sid"] = n.realityShortId
        }
        if (n.host.isNotBlank()) params["host"] = n.host
        if (n.path.isNotBlank()) params["path"] = n.path
        if (n.serviceName.isNotBlank()) params["serviceName"] = n.serviceName
        return buildUri("vless", urlEncode(n.uuid), n.server, n.port, params, n.name)
    }

    private fun exportVmess(n: ProxyNode): String {
        val obj = buildJsonObject {
            put("v", JsonPrimitive("2"))
            put("ps", JsonPrimitive(n.name))
            put("add", JsonPrimitive(n.server))
            put("port", JsonPrimitive(n.port.toString()))
            put("id", JsonPrimitive(n.uuid))
            put("aid", JsonPrimitive(n.alterId.toString()))
            put("scy", JsonPrimitive(n.method.ifBlank { "auto" }))
            put("net", JsonPrimitive(n.transport.wireValue))
            put("type", JsonPrimitive("none"))
            put("host", JsonPrimitive(n.host))
            put("path", JsonPrimitive(if (n.transport == TransportType.GRPC) n.serviceName else n.path))
            put("tls", JsonPrimitive(if (n.tlsEnabled) "tls" else ""))
            put("sni", JsonPrimitive(n.sni))
            put("alpn", JsonPrimitive(n.alpn))
            put("fp", JsonPrimitive(n.utlsFingerprint))
        }
        val b64 = Base64.getEncoder().encodeToString(obj.toString().toByteArray(StandardCharsets.UTF_8))
        return "vmess://$b64"
    }

    private fun exportTrojan(n: ProxyNode): String {
        val params = LinkedHashMap<String, String>()
        params["type"] = n.transport.wireValue
        params["security"] = when {
            n.realityEnabled -> "reality"
            n.tlsEnabled -> "tls"
            else -> "none"
        }
        if (n.sni.isNotBlank()) params["sni"] = n.sni
        if (n.utlsFingerprint.isNotBlank()) params["fp"] = n.utlsFingerprint
        if (n.alpn.isNotBlank()) params["alpn"] = n.alpn
        if (n.allowInsecure) params["allowInsecure"] = "1"
        if (n.realityEnabled) {
            params["pbk"] = n.realityPublicKey
            params["sid"] = n.realityShortId
        }
        if (n.host.isNotBlank()) params["host"] = n.host
        if (n.path.isNotBlank()) params["path"] = n.path
        if (n.serviceName.isNotBlank()) params["serviceName"] = n.serviceName
        return buildUri("trojan", urlEncode(n.password), n.server, n.port, params, n.name)
    }

    private fun exportShadowsocks(n: ProxyNode): String {
        val rawCred = "${n.method}:${n.password}"
        val b64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(rawCred.toByteArray(StandardCharsets.UTF_8))
        val params = LinkedHashMap<String, String>()
        if (n.plugin.isNotBlank()) {
            params["plugin"] = if (n.pluginOpts.isNotBlank()) "${n.plugin};${n.pluginOpts}" else n.plugin
        }
        if (n.udpOverTcp) params["uot"] = "1"
        return buildUri("ss", b64, n.server, n.port, params, n.name)
    }

    private fun exportHysteria2(n: ProxyNode): String {
        val params = LinkedHashMap<String, String>()
        if (n.sni.isNotBlank()) params["sni"] = n.sni
        if (n.allowInsecure) params["insecure"] = "1"
        if (n.obfsType.isNotBlank()) {
            params["obfs"] = n.obfsType
            if (n.obfsPassword.isNotBlank()) params["obfs-password"] = n.obfsPassword
        }
        if (n.serverPorts.isNotBlank()) params["mport"] = n.serverPorts
        if (n.upMbps > 0) params["upmbps"] = n.upMbps.toString()
        if (n.downMbps > 0) params["downmbps"] = n.downMbps.toString()
        return buildUri("hysteria2", urlEncode(n.password), n.server, n.port, params, n.name)
    }

    private fun exportTuic(n: ProxyNode): String {
        val params = LinkedHashMap<String, String>()
        if (n.sni.isNotBlank()) params["sni"] = n.sni
        if (n.alpn.isNotBlank()) params["alpn"] = n.alpn
        if (n.allowInsecure) params["allow_insecure"] = "1"
        params["congestion_control"] = n.congestionControl.ifBlank { "bbr" }
        params["udp_relay_mode"] = n.udpRelayMode.ifBlank { "native" }
        val userInfo = "${urlEncode(n.uuid)}:${urlEncode(n.password)}"
        return buildUri("tuic", userInfo, n.server, n.port, params, n.name)
    }

    private fun exportWireGuard(n: ProxyNode): String {
        val params = LinkedHashMap<String, String>()
        params["publickey"] = n.wgPublicKey
        if (n.wgPreSharedKey.isNotBlank()) params["presharedkey"] = n.wgPreSharedKey
        params["address"] = n.wgLocalAddresses.ifBlank { "10.0.0.2/32" }
        if (n.wgReserved.isNotBlank()) params["reserved"] = n.wgReserved
        params["mtu"] = n.wgMtu.toString()
        return buildUri("wireguard", urlEncode(n.wgPrivateKey), n.server, n.port, params, n.name)
    }

    private fun exportAnyTls(n: ProxyNode): String {
        val params = LinkedHashMap<String, String>()
        if (n.sni.isNotBlank()) params["sni"] = n.sni
        if (n.utlsFingerprint.isNotBlank()) params["fp"] = n.utlsFingerprint
        if (n.allowInsecure) params["insecure"] = "1"
        if (n.realityEnabled) {
            params["security"] = "reality"
            params["pbk"] = n.realityPublicKey
            params["sid"] = n.realityShortId
        }
        return buildUri("anytls", urlEncode(n.password), n.server, n.port, params, n.name)
    }

    private fun exportNaive(n: ProxyNode): String {
        val scheme = if (n.udpRelayMode == "quic") "naive+quic" else "naive+https"
        val params = LinkedHashMap<String, String>()
        if (n.sni.isNotBlank()) params["sni"] = n.sni
        val userInfo = "${urlEncode(n.username)}:${urlEncode(n.password)}"
        return buildUri(scheme, userInfo, n.server, n.port, params, n.name)
    }

    private fun exportHysteriaV1(n: ProxyNode): String {
        val params = LinkedHashMap<String, String>()
        if (n.password.isNotBlank()) params["auth"] = n.password
        if (n.sni.isNotBlank()) params["peer"] = n.sni
        if (n.upMbps > 0) params["upmbps"] = n.upMbps.toString()
        if (n.downMbps > 0) params["downmbps"] = n.downMbps.toString()
        if (n.obfsPassword.isNotBlank()) params["obfsParam"] = n.obfsPassword
        return buildUri("hysteria", "", n.server, n.port, params, n.name)
    }

    private fun exportSocks(n: ProxyNode): String {
        val userInfo = if (n.username.isNotBlank()) {
            Base64.getUrlEncoder().withoutPadding()
                .encodeToString("${n.username}:${n.password}".toByteArray(StandardCharsets.UTF_8))
        } else ""
        return buildUri("socks", userInfo, n.server, n.port, emptyMap(), n.name)
    }

    private fun exportHttp(n: ProxyNode): String {
        val scheme = if (n.tlsEnabled) "https" else "http"
        val userInfo = if (n.username.isNotBlank()) "${urlEncode(n.username)}:${urlEncode(n.password)}" else ""
        return buildUri(scheme, userInfo, n.server, n.port, emptyMap(), n.name)
    }

    private fun parseMieruUri(raw: String, groupId: String): ProxyNode? {
        val scheme = raw.substringBefore("://").lowercase()
        val body = raw.substringAfter("://").trim()
        if (scheme == "mieru" && !body.contains('@')) {
            // Base64 full JSON profile format: mieru://<base64>
            val decoded = decodeBase64Flexible(body.substringBefore('#')) ?: return null
            val root = json.parseToJsonElement(decoded).jsonObject
            val prof = (root["profiles"] as? kotlinx.serialization.json.JsonArray)
                ?.firstOrNull()?.jsonObject ?: root
            val profName = prof.str("profileName")
            val userObj = prof["user"]?.jsonObject
            val username = userObj?.str("name").orEmpty()
            val password = userObj?.str("password").orEmpty()
            val srvObj = (prof["servers"] as? kotlinx.serialization.json.JsonArray)
                ?.firstOrNull()?.jsonObject ?: return null
            val host = srvObj.str("ipAddress").ifBlank { srvObj.str("domainName") }
            if (host.isBlank()) return null

            val bindingsArr = srvObj["portBindings"] as? kotlinx.serialization.json.JsonArray
            val bindingPairs = mutableListOf<String>()
            var firstPort = 1080
            var firstProto = "TCP"
            bindingsArr?.forEachIndexed { idx, el ->
                val bo = el.jsonObject
                val proto = bo.str("protocol").uppercase().ifBlank { "TCP" }
                val pr = bo.str("portRange")
                val p = bo.str("port")
                val spec = pr.ifBlank { p }
                if (spec.isNotBlank()) {
                    bindingPairs += "$spec/$proto"
                    if (idx == 0) {
                        firstProto = proto
                        firstPort = spec.substringBefore('-').trim().toIntOrNull() ?: 1080
                    }
                }
            }
            val mtu = prof.str("mtu").toIntOrNull() ?: 1400
            val muxLevel = prof["multiplexing"]?.jsonObject?.str("level")
                ?.ifBlank { "MULTIPLEXING_LOW" } ?: "MULTIPLEXING_LOW"
            val hsMode = prof.str("handshakeMode").ifBlank { "HANDSHAKE_NO_WAIT" }

            return ProxyNode(
                groupId = groupId,
                name = profName.ifBlank { "Mieru $host:$firstPort" },
                protocol = ProtocolType.MIERU,
                server = host,
                port = firstPort,
                username = username,
                password = password,
                mieruTransport = firstProto,
                mieruPortBindings = bindingPairs.joinToString(","),
                mieruMultiplexing = muxLevel,
                mieruHandshakeMode = hsMode,
                mieruMtu = mtu
            )
        }

        // Simple URL format: mierus://user:pass@host?handshake-mode=...&mtu=1400&multiplexing=...&port=45487&profile=NAT-Mieru&protocol=TCP
        var rest = body
        var fragment = ""
        val hashIdx = rest.indexOf('#')
        if (hashIdx >= 0) {
            fragment = urlDecode(rest.substring(hashIdx + 1))
            rest = rest.substring(0, hashIdx)
        }
        var queryStr = ""
        val qIdx = rest.indexOf('?')
        if (qIdx >= 0) {
            queryStr = rest.substring(qIdx + 1)
            rest = rest.substring(0, qIdx)
        }
        rest = rest.removeSuffix("/")

        val atIdx = rest.lastIndexOf('@')
        if (atIdx <= 0) return null
        val cred = urlDecode(rest.substring(0, atIdx))
        val colon = cred.indexOf(':')
        if (colon <= 0) return null
        val username = cred.substring(0, colon)
        val password = cred.substring(colon + 1)

        val hostPortRaw = rest.substring(atIdx + 1)
        val hp = parseHostPort(hostPortRaw, 0) ?: return null
        val host = hp.first

        val qSingle = parseQueryMap(queryStr)
        val multiPorts = mutableListOf<String>()
        val multiProtos = mutableListOf<String>()
        for (pair in queryStr.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = urlDecode(pair.substring(0, eq)).trim().lowercase()
            val v = urlDecode(pair.substring(eq + 1)).trim()
            if (k == "port" && v.isNotBlank()) multiPorts += v
            if (k == "protocol" && v.isNotBlank()) multiProtos += v.uppercase()
        }
        if (multiPorts.isEmpty() && hp.second in 1..65535) {
            multiPorts += hp.second.toString()
        }
        if (multiPorts.isEmpty()) return null

        val bindingPairs = multiPorts.mapIndexed { i, pSpec ->
            val proto = multiProtos.getOrNull(i) ?: multiProtos.firstOrNull() ?: "TCP"
            "${pSpec.replace(':', '-')}/$proto"
        }
        val firstPort = multiPorts.first().substringBefore('-').substringBefore(':').trim().toIntOrNull() ?: return null
        val firstProto = multiProtos.firstOrNull() ?: "TCP"
        val profileName = fragment.ifBlank { qSingle["profile"].orEmpty() }.ifBlank { "Mieru $host:$firstPort" }
        val mtu = qSingle["mtu"]?.toIntOrNull() ?: 1400
        val mux = (qSingle["multiplexing"] ?: "MULTIPLEXING_LOW").ifBlank { "MULTIPLEXING_LOW" }
        val hsMode = (qSingle["handshake-mode"] ?: qSingle["handshakemode"] ?: "HANDSHAKE_STANDARD")
            .ifBlank { "HANDSHAKE_STANDARD" }

        return ProxyNode(
            groupId = groupId,
            name = profileName,
            protocol = ProtocolType.MIERU,
            server = host,
            port = firstPort,
            username = username,
            password = password,
            mieruTransport = firstProto,
            mieruPortBindings = bindingPairs.joinToString(","),
            mieruMultiplexing = mux,
            mieruHandshakeMode = hsMode,
            mieruMtu = mtu
        )
    }

    private fun exportMieru(n: ProxyNode): String {
        val hostPart = if (n.server.contains(':') && !n.server.startsWith("[")) "[${n.server}]" else n.server
        val userInfo = "${urlEncode(n.username)}:${urlEncode(n.password)}"
        val queryParts = mutableListOf<String>()
        queryParts += "handshake-mode=${urlEncode(n.mieruHandshakeMode.ifBlank { "HANDSHAKE_NO_WAIT" })}"
        queryParts += "mtu=${n.mieruMtu.coerceIn(1280, 1500)}"
        queryParts += "multiplexing=${urlEncode(n.mieruMultiplexing.ifBlank { "MULTIPLEXING_LOW" })}"

        val bindings = n.mieruPortBindings.split(',')
            .map { it.trim() }
            .filter { it.isNotBlank() }
        if (bindings.isNotEmpty()) {
            for (b in bindings) {
                val pSpec = b.substringBefore('/').trim()
                val proto = b.substringAfter('/', n.mieruTransport).trim().uppercase().ifBlank { "TCP" }
                queryParts += "port=${urlEncode(pSpec)}"
                queryParts += "protocol=${urlEncode(proto)}"
            }
        } else {
            queryParts += "port=${n.port}"
            queryParts += "protocol=${urlEncode(n.mieruTransport.ifBlank { "TCP" })}"
        }
        queryParts += "profile=${urlEncode(n.name.ifBlank { "Mieru" })}"
        return "mierus://$userInfo@$hostPart?${queryParts.joinToString("&")}"
    }

    private fun buildUri(
        scheme: String,
        encodedUserInfo: String,
        host: String,
        port: Int,
        params: Map<String, String>,
        name: String
    ): String {
        val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val authPart = if (encodedUserInfo.isNotBlank()) "$encodedUserInfo@" else ""
        val queryPart = if (params.isNotEmpty()) {
            "?" + params.entries.joinToString("&") { (k, v) -> "${urlEncode(k)}=${urlEncode(v)}" }
        } else ""
        val fragPart = if (name.isNotBlank()) "#${urlEncode(name)}" else ""
        return "$scheme://$authPart$hostPart:$port$queryPart$fragPart"
    }

    fun normalizePortRanges(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.split(',', ';')
            .map { it.trim().replace('-', ':') }
            .filter { it.isNotBlank() }
            .joinToString(",")
    }

    internal fun decodeBase64Flexible(input: String): String? {
        val clean = input.trim()
            .replace("\r", "")
            .replace("\n", "")
            .replace(" ", "")
        if (clean.isEmpty()) return null
        val standard = clean.replace('-', '+').replace('_', '/')
        val padded = when (standard.length % 4) {
            2 -> "$standard=="
            3 -> "$standard="
            0 -> standard
            else -> return null
        }
        return runCatching {
            val bytes = Base64.getDecoder().decode(padded)
            String(bytes, StandardCharsets.UTF_8)
        }.getOrNull()
    }

    private fun urlDecode(s: String): String = runCatching {
        URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8.name())
    }.getOrDefault(s)

    private fun urlEncode(s: String): String =
        URLEncoder.encode(s, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
}
