package dev.prismbox.android.parser

import dev.prismbox.android.model.ProtocolType
import dev.prismbox.android.model.ProxyNode
import dev.prismbox.android.model.TransportType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class SubscriptionTrafficInfo(
    val uploadBytes: Long = 0L,
    val downloadBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val expireEpochSec: Long = 0L
)

object SubscriptionParser {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun parseSubscriptionContent(
        rawContent: String,
        groupId: String = ProxyNode.DEFAULT_GROUP_ID
    ): List<ProxyNode> {
        val trimmed = rawContent.trim().removePrefix("\uFEFF")
        if (trimmed.isEmpty()) return emptyList()

        // 1. WireGuard .conf file
        if (trimmed.contains("[Interface]", ignoreCase = true) && trimmed.contains("[Peer]", ignoreCase = true)) {
            ProtocolUriCodec.parseSingleLink(trimmed, groupId)?.let { return listOf(it) }
        }

        // 2. JSON format: sing-box config JSON or SIP008 Shadowsocks JSON
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            val fromJson = parseJsonSubscription(trimmed, groupId)
            if (fromJson.isNotEmpty()) return fromJson
        }

        // 3. Clash / Mihomo YAML format
        if (trimmed.contains("proxies:") && (trimmed.contains("- name:") || trimmed.contains("- {"))) {
            val fromClash = parseClashYaml(trimmed, groupId)
            if (fromClash.isNotEmpty()) return fromClash
        }

        // 4. Plain multi-line URI list
        val directNodes = parseUriLines(trimmed, groupId)
        if (directNodes.isNotEmpty()) return directNodes

        // 5. Base64-encoded subscription payload (recursive decode once)
        val decoded = ProtocolUriCodec.decodeBase64Flexible(trimmed)
        if (!decoded.isNullOrBlank() && decoded != trimmed) {
            if (decoded.contains("proxies:")) {
                val clashDecoded = parseClashYaml(decoded, groupId)
                if (clashDecoded.isNotEmpty()) return clashDecoded
            }
            return parseUriLines(decoded, groupId)
        }

        return emptyList()
    }

    fun parseUserInfoHeader(headerValue: String?): SubscriptionTrafficInfo? {
        if (headerValue.isNullOrBlank()) return null
        var upload = 0L
        var download = 0L
        var total = 0L
        var expire = 0L
        val parts = headerValue.split(';')
        for (part in parts) {
            val kv = part.trim().split('=', limit = 2)
            if (kv.size != 2) continue
            val k = kv[0].trim().lowercase()
            val v = kv[1].trim().toLongOrNull() ?: continue
            when (k) {
                "upload" -> upload = v
                "download" -> download = v
                "total" -> total = v
                "expire" -> expire = v
            }
        }
        return SubscriptionTrafficInfo(upload, download, total, expire)
    }

    private fun parseUriLines(text: String, groupId: String): List<ProxyNode> {
        return text.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { ProtocolUriCodec.parseSingleLink(it, groupId) }
            .toList()
    }

    private fun parseJsonSubscription(text: String, groupId: String): List<ProxyNode> {
        return runCatching {
            val elem = json.parseToJsonElement(text)
            if (elem is JsonArray) {
                // SIP008 array or outbound array
                return elem.mapNotNull { parseJsonOutboundNode(it.jsonObject, groupId) }
            }
            val obj = elem.jsonObject
            // SIP008 { "version": 1, "servers": [...] }
            obj["servers"]?.let { servers ->
                if (servers is JsonArray) {
                    return servers.mapNotNull { s ->
                        val so = s.jsonObject
                        val server = so.str("server")
                        val port = so.int("server_port", 8388)
                        if (server.isBlank()) null else ProxyNode(
                            groupId = groupId,
                            name = so.str("remarks").ifBlank { "$server:$port" },
                            protocol = ProtocolType.SHADOWSOCKS,
                            server = server,
                            port = port,
                            method = so.str("method"),
                            password = so.str("password"),
                            plugin = so.str("plugin"),
                            pluginOpts = so.str("plugin_opts")
                        )
                    }
                }
            }

            // sing-box config with outbounds / endpoints
            val extracted = mutableListOf<ProxyNode>()
            (obj["outbounds"] as? JsonArray)?.forEach { item ->
                (item as? JsonObject)?.let { o ->
                    parseJsonOutboundNode(o, groupId)?.let { extracted += it }
                }
            }
            (obj["endpoints"] as? JsonArray)?.forEach { item ->
                (item as? JsonObject)?.let { ep ->
                    parseJsonEndpointNode(ep, groupId)?.let { extracted += it }
                }
            }
            if (extracted.isNotEmpty()) {
                extracted
            } else if (obj.containsKey("inbounds") || obj.containsKey("outbounds")) {
                listOf(
                    ProxyNode(
                        groupId = groupId,
                        name = "Sing-box 自定义配置",
                        protocol = ProtocolType.CUSTOM_JSON,
                        server = "custom.json",
                        port = 443,
                        customConfigJson = text
                    )
                )
            } else {
                emptyList()
            }
        }.getOrDefault(emptyList())
    }

    private fun parseJsonOutboundNode(o: JsonObject, groupId: String): ProxyNode? {
        val type = o.str("type").lowercase()
        if (type in setOf("direct", "block", "dns", "selector", "urltest", "")) return null
        val server = o.str("server")
        val port = o.int("server_port", 443)
        if (server.isBlank()) return null
        val tag = o.str("tag").ifBlank { "$type $server:$port" }

        val tlsObj = o["tls"] as? JsonObject
        val tlsEnabled = tlsObj?.bool("enabled") ?: false
        val sni = tlsObj?.str("server_name").orEmpty()
        val insecure = tlsObj?.bool("insecure") ?: false
        val utlsFp = (tlsObj?.get("utls") as? JsonObject)?.str("fingerprint")?.ifBlank { "chrome" } ?: "chrome"
        val realityObj = tlsObj?.get("reality") as? JsonObject
        val realityEnabled = realityObj?.bool("enabled") ?: false
        val alpn = (tlsObj?.get("alpn") as? JsonArray)?.joinToString(",") { it.jsonPrimitive.content }.orEmpty()

        val transObj = o["transport"] as? JsonObject
        val transport = TransportType.fromString(transObj?.str("type"))
        val wsHost = ((transObj?.get("headers") as? JsonObject)?.str("Host")).orEmpty()
            .ifBlank { (transObj?.get("host") as? JsonArray)?.firstOrNull()?.jsonPrimitive?.contentOrNull.orEmpty() }
        val path = transObj?.str("path").orEmpty()
        val serviceName = transObj?.str("service_name").orEmpty()

        val muxObj = o["multiplex"] as? JsonObject
        val muxEnabled = muxObj?.bool("enabled") ?: false

        val proto = when (type) {
            "vless" -> ProtocolType.VLESS
            "vmess" -> ProtocolType.VMESS
            "trojan" -> ProtocolType.TROJAN
            "shadowsocks" -> ProtocolType.SHADOWSOCKS
            "hysteria2" -> ProtocolType.HYSTERIA2
            "tuic" -> ProtocolType.TUIC
            "anytls" -> ProtocolType.ANYTLS
            "naive" -> ProtocolType.NAIVE
            "hysteria" -> ProtocolType.HYSTERIA
            "socks" -> ProtocolType.SOCKS
            "http" -> ProtocolType.HTTP
            else -> return null
        }

        val obfsObj = o["obfs"] as? JsonObject
        val serverPorts = (o["server_ports"] as? JsonArray)
            ?.joinToString(",") { it.jsonPrimitive.content }.orEmpty()

        return ProxyNode(
            groupId = groupId,
            name = tag,
            protocol = proto,
            server = server,
            port = port,
            uuid = o.str("uuid"),
            password = o.str("password").ifBlank { o.str("auth_str") },
            username = o.str("username"),
            method = o.str("method").ifBlank { o.str("security").ifBlank { "auto" } },
            alterId = o.int("alter_id", 0),
            flow = o.str("flow"),
            packetEncoding = o.str("packet_encoding").ifBlank { "xudp" },
            transport = transport,
            host = wsHost,
            path = path,
            serviceName = serviceName,
            tlsEnabled = tlsEnabled,
            sni = sni,
            alpn = alpn,
            allowInsecure = insecure,
            utlsFingerprint = utlsFp,
            realityEnabled = realityEnabled,
            realityPublicKey = realityObj?.str("public_key").orEmpty(),
            realityShortId = realityObj?.str("short_id").orEmpty(),
            upMbps = o.int("up_mbps", 0),
            downMbps = o.int("down_mbps", 0),
            serverPorts = serverPorts,
            hopInterval = o.str("hop_interval").ifBlank { "30s" },
            obfsType = obfsObj?.str("type").orEmpty(),
            obfsPassword = obfsObj?.str("password").orEmpty(),
            congestionControl = o.str("congestion_control").ifBlank { "bbr" },
            udpRelayMode = o.str("udp_relay_mode").ifBlank { "native" },
            muxEnabled = muxEnabled,
            muxProtocol = muxObj?.str("protocol")?.ifBlank { "h2mux" } ?: "h2mux",
            muxPadding = muxObj?.bool("padding") ?: false
        )
    }

    private fun parseJsonEndpointNode(ep: JsonObject, groupId: String): ProxyNode? {
        if (ep.str("type").lowercase() != "wireguard") return null
        val peer = (ep["peers"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return null
        val server = peer.str("address")
        val port = peer.int("port", 51820)
        if (server.isBlank()) return null
        val localAddr = (ep["address"] as? JsonArray)?.joinToString(",") { it.jsonPrimitive.content }
            .orEmpty().ifBlank { "10.0.0.2/32" }
        val reserved = (peer["reserved"] as? JsonArray)?.joinToString(",") { it.jsonPrimitive.content }.orEmpty()
        return ProxyNode(
            groupId = groupId,
            name = ep.str("tag").ifBlank { "WG $server:$port" },
            protocol = ProtocolType.WIREGUARD,
            server = server,
            port = port,
            wgPrivateKey = ep.str("private_key"),
            wgPublicKey = peer.str("public_key"),
            wgPreSharedKey = peer.str("pre_shared_key"),
            wgLocalAddresses = localAddr,
            wgReserved = reserved,
            wgMtu = ep.int("mtu", 1280)
        )
    }

    // Lightweight, dependency-free Clash / Mihomo YAML `proxies:` block parser
    internal fun parseClashYaml(yamlText: String, groupId: String): List<ProxyNode> {
        val lines = yamlText.lines()
        var inProxies = false
        val proxyMaps = mutableListOf<Map<String, String>>()
        var currentMap: MutableMap<String, String>? = null
        var currentSectionPrefix = ""
        var sectionIndent = -1

        for (rawLine in lines) {
            val withoutComment = stripYamlComment(rawLine)
            val trimmed = withoutComment.trim()
            if (trimmed.isEmpty()) continue
            val indent = withoutComment.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)

            if (indent == 0) {
                if (trimmed == "proxies:") {
                    inProxies = true
                    continue
                } else if (inProxies && trimmed.endsWith(":") && !trimmed.startsWith("-")) {
                    break
                }
            }
            if (!inProxies) continue

            if (trimmed.startsWith("- {") && trimmed.endsWith("}")) {
                currentMap?.let { if (it.isNotEmpty()) proxyMaps += it }
                currentMap = null
                proxyMaps += parseInlineYamlObject(trimmed.removePrefix("-").trim())
                continue
            }

            if (trimmed.startsWith("- ")) {
                currentMap?.let { if (it.isNotEmpty()) proxyMaps += it }
                currentMap = LinkedHashMap()
                currentSectionPrefix = ""
                sectionIndent = -1
                val firstKv = trimmed.removePrefix("- ").trim()
                putYamlKeyValue(currentMap, "", firstKv)
                continue
            }

            val map = currentMap ?: continue
            if (sectionIndent >= 0 && indent <= sectionIndent) {
                currentSectionPrefix = ""
                sectionIndent = -1
            }

            if (trimmed.endsWith(":") && !trimmed.contains(": ")) {
                val secName = trimmed.removeSuffix(":").trim()
                currentSectionPrefix = if (currentSectionPrefix.isEmpty()) secName else "$currentSectionPrefix.$secName"
                sectionIndent = indent
            } else if (trimmed.startsWith("- ") && currentSectionPrefix.endsWith("alpn")) {
                val item = unquoteYaml(trimmed.removePrefix("- ").trim())
                val prev = map["alpn"].orEmpty()
                map["alpn"] = if (prev.isEmpty()) item else "$prev,$item"
            } else {
                putYamlKeyValue(map, currentSectionPrefix, trimmed)
            }
        }
        currentMap?.let { if (it.isNotEmpty()) proxyMaps += it }

        return proxyMaps.mapNotNull { clashMapToNode(it, groupId) }
    }

    private fun parseInlineYamlObject(braceText: String): Map<String, String> {
        val inner = braceText.trim().removePrefix("{").removeSuffix("}")
        val result = LinkedHashMap<String, String>()
        val tokens = splitTopLevelCommas(inner)
        for (tok in tokens) {
            val colon = tok.indexOf(':')
            if (colon <= 0) continue
            val key = unquoteYaml(tok.substring(0, colon).trim())
            val valRaw = tok.substring(colon + 1).trim()
            if (valRaw.startsWith("{") && valRaw.endsWith("}")) {
                val sub = parseInlineYamlObject(valRaw)
                for ((sk, sv) in sub) {
                    result["$key.$sk"] = sv
                }
            } else if (valRaw.startsWith("[") && valRaw.endsWith("]")) {
                val arr = valRaw.removePrefix("[").removeSuffix("]")
                    .split(',').map { unquoteYaml(it.trim()) }.filter { it.isNotBlank() }
                result[key] = arr.joinToString(",")
            } else {
                result[key] = unquoteYaml(valRaw)
            }
        }
        return result
    }

    private fun splitTopLevelCommas(s: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var inSingle = false
        var inDouble = false
        var start = 0
        for (i in s.indices) {
            when (s[i]) {
                '\'' -> if (!inDouble) inSingle = !inSingle
                '"' -> if (!inSingle) inDouble = !inDouble
                '{', '[' -> if (!inSingle && !inDouble) depth++
                '}', ']' -> if (!inSingle && !inDouble) depth--
                ',' -> if (!inSingle && !inDouble && depth == 0) {
                    out += s.substring(start, i)
                    start = i + 1
                }
            }
        }
        if (start <= s.length) out += s.substring(start)
        return out
    }

    private fun putYamlKeyValue(target: MutableMap<String, String>, prefix: String, line: String) {
        val colon = line.indexOf(':')
        if (colon <= 0) return
        val k = unquoteYaml(line.substring(0, colon).trim())
        val vRaw = line.substring(colon + 1).trim()
        val fullKey = if (prefix.isEmpty()) k else "$prefix.$k"
        if (vRaw.startsWith("{") && vRaw.endsWith("}")) {
            for ((sk, sv) in parseInlineYamlObject(vRaw)) {
                target["$fullKey.$sk"] = sv
            }
        } else if (vRaw.startsWith("[") && vRaw.endsWith("]")) {
            target[fullKey] = vRaw.removePrefix("[").removeSuffix("]")
                .split(',').joinToString(",") { unquoteYaml(it.trim()) }
        } else {
            target[fullKey] = unquoteYaml(vRaw)
        }
    }

    private fun clashMapToNode(m: Map<String, String>, groupId: String): ProxyNode? {
        val type = m["type"]?.lowercase() ?: return null
        val server = m["server"].orEmpty()
        val port = m["port"]?.toIntOrNull() ?: return null
        if (server.isBlank()) return null
        val name = m["name"]?.ifBlank { "$server:$port" } ?: "$server:$port"

        val network = m["network"] ?: "tcp"
        val transport = TransportType.fromString(network)
        val wsPath = m["ws-opts.path"] ?: m["ws-path"] ?: m["http-opts.path"] ?: ""
        val wsHost = m["ws-opts.headers.Host"] ?: m["ws-opts.headers.host"] ?: m["servername"] ?: ""
        val grpcService = m["grpc-opts.grpc-service-name"].orEmpty()
        val sni = (m["servername"] ?: m["sni"] ?: "").ifBlank { wsHost }
        val skipCert = m["skip-cert-verify"].equals("true", true)
        val fp = (m["client-fingerprint"] ?: "chrome").ifBlank { "chrome" }
        val realityPub = m["reality-opts.public-key"].orEmpty()
        val realitySid = m["reality-opts.short-id"].orEmpty()
        val reality = realityPub.isNotBlank()
        val tlsFlag = m["tls"].equals("true", true) || reality

        return when (type) {
            "vless" -> ProxyNode(
                groupId = groupId,
                name = name,
                protocol = ProtocolType.VLESS,
                server = server,
                port = port,
                uuid = m["uuid"].orEmpty(),
                flow = m["flow"].orEmpty(),
                transport = transport,
                host = wsHost,
                path = wsPath,
                serviceName = grpcService,
                tlsEnabled = tlsFlag,
                sni = sni,
                alpn = m["alpn"].orEmpty(),
                allowInsecure = skipCert,
                utlsFingerprint = fp,
                realityEnabled = reality,
                realityPublicKey = realityPub,
                realityShortId = realitySid
            )
            "vmess" -> ProxyNode(
                groupId = groupId,
                name = name,
                protocol = ProtocolType.VMESS,
                server = server,
                port = port,
                uuid = m["uuid"].orEmpty(),
                method = m["cipher"]?.ifBlank { "auto" } ?: "auto",
                alterId = m["alterId"]?.toIntOrNull() ?: 0,
                transport = transport,
                host = wsHost,
                path = wsPath,
                serviceName = grpcService,
                tlsEnabled = tlsFlag,
                sni = sni,
                alpn = m["alpn"].orEmpty(),
                allowInsecure = skipCert,
                utlsFingerprint = fp
            )
            "trojan" -> ProxyNode(
                groupId = groupId,
                name = name,
                protocol = ProtocolType.TROJAN,
                server = server,
                port = port,
                password = m["password"].orEmpty(),
                transport = transport,
                host = wsHost,
                path = wsPath,
                serviceName = grpcService,
                tlsEnabled = true,
                sni = sni,
                alpn = m["alpn"].orEmpty(),
                allowInsecure = skipCert,
                utlsFingerprint = fp,
                realityEnabled = reality,
                realityPublicKey = realityPub,
                realityShortId = realitySid
            )
            "ss" -> ProxyNode(
                groupId = groupId,
                name = name,
                protocol = ProtocolType.SHADOWSOCKS,
                server = server,
                port = port,
                method = m["cipher"].orEmpty(),
                password = m["password"].orEmpty(),
                udpOverTcp = m["udp-over-tcp"].equals("true", true)
            )
            "hysteria2" -> ProxyNode(
                groupId = groupId,
                name = name,
                protocol = ProtocolType.HYSTERIA2,
                server = server,
                port = port,
                password = m["password"].orEmpty(),
                tlsEnabled = true,
                sni = sni,
                alpn = m["alpn"]?.ifBlank { "h3" } ?: "h3",
                allowInsecure = skipCert,
                obfsType = m["obfs"].orEmpty(),
                obfsPassword = m["obfs-password"].orEmpty(),
                serverPorts = ProtocolUriCodec.normalizePortRanges(m["ports"].orEmpty()),
                upMbps = m["up"]?.filter { it.isDigit() }?.toIntOrNull() ?: 0,
                downMbps = m["down"]?.filter { it.isDigit() }?.toIntOrNull() ?: 0
            )
            "tuic" -> ProxyNode(
                groupId = groupId,
                name = name,
                protocol = ProtocolType.TUIC,
                server = server,
                port = port,
                uuid = m["uuid"].orEmpty(),
                password = m["password"].orEmpty(),
                tlsEnabled = true,
                sni = sni,
                alpn = m["alpn"]?.ifBlank { "h3" } ?: "h3",
                allowInsecure = skipCert,
                congestionControl = m["congestion-controller"]?.ifBlank { "bbr" } ?: "bbr",
                udpRelayMode = m["udp-relay-mode"]?.ifBlank { "native" } ?: "native"
            )
            "wireguard" -> ProxyNode(
                groupId = groupId,
                name = name,
                protocol = ProtocolType.WIREGUARD,
                server = server,
                port = port,
                wgPrivateKey = m["private-key"].orEmpty(),
                wgPublicKey = m["public-key"].orEmpty(),
                wgPreSharedKey = m["pre-shared-key"].orEmpty(),
                wgLocalAddresses = listOfNotNull(m["ip"], m["ipv6"]).filter { it.isNotBlank() }
                    .joinToString(",").ifBlank { "10.0.0.2/32" },
                wgReserved = m["reserved"].orEmpty(),
                wgMtu = m["mtu"]?.toIntOrNull() ?: 1280
            )
            "anytls" -> ProxyNode(
                groupId = groupId,
                name = name,
                protocol = ProtocolType.ANYTLS,
                server = server,
                port = port,
                password = m["password"].orEmpty(),
                tlsEnabled = true,
                sni = sni,
                allowInsecure = skipCert,
                utlsFingerprint = fp
            )
            "mieru" -> {
                val transportProto = (m["transport"] ?: "TCP").uppercase()
                val portSpec = m["port-range"] ?: port.toString()
                ProxyNode(
                    groupId = groupId,
                    name = name,
                    protocol = ProtocolType.MIERU,
                    server = server,
                    port = port,
                    username = m["username"].orEmpty(),
                    password = m["password"].orEmpty(),
                    mieruTransport = transportProto,
                    mieruPortBindings = "$portSpec/$transportProto",
                    mieruMultiplexing = m["multiplexing"]?.ifBlank { "MULTIPLEXING_LOW" } ?: "MULTIPLEXING_LOW",
                    mieruHandshakeMode = (m["handshake-mode"] ?: "HANDSHAKE_NO_WAIT").ifBlank { "HANDSHAKE_NO_WAIT" }
                )
            }
            "socks5" -> ProxyNode(
                groupId = groupId,
                name = name,
                protocol = ProtocolType.SOCKS,
                server = server,
                port = port,
                username = m["username"].orEmpty(),
                password = m["password"].orEmpty()
            )
            "http" -> ProxyNode(
                groupId = groupId,
                name = name,
                protocol = ProtocolType.HTTP,
                server = server,
                port = port,
                username = m["username"].orEmpty(),
                password = m["password"].orEmpty(),
                tlsEnabled = tlsFlag
            )
            else -> null
        }
    }

    private fun stripYamlComment(line: String): String {
        var inSingle = false
        var inDouble = false
        for (i in line.indices) {
            when (line[i]) {
                '\'' -> if (!inDouble) inSingle = !inSingle
                '"' -> if (!inSingle) inDouble = !inDouble
                '#' -> if (!inSingle && !inDouble && (i == 0 || line[i - 1].isWhitespace())) {
                    return line.substring(0, i)
                }
            }
        }
        return line
    }

    private fun unquoteYaml(s: String): String {
        val t = s.trim()
        if (t.length >= 2 && ((t.startsWith("\"") && t.endsWith("\"")) || (t.startsWith("'") && t.endsWith("'")))) {
            return t.substring(1, t.length - 1)
        }
        return t
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.int(key: String, default: Int): Int =
        (this[key] as? JsonPrimitive)?.intOrNull ?: default

    private fun JsonObject.bool(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: false
}
