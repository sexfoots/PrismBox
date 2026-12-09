package dev.prismbox.android.core

import dev.prismbox.android.model.AppSettings
import dev.prismbox.android.model.CustomRouteRule
import dev.prismbox.android.model.DnsMode
import dev.prismbox.android.model.PerAppMode
import dev.prismbox.android.model.ProtocolType
import dev.prismbox.android.model.ProxyNode
import dev.prismbox.android.model.RoutingMode
import dev.prismbox.android.model.RuleActionType
import dev.prismbox.android.model.RuleMatchType
import dev.prismbox.android.model.ServiceMode
import dev.prismbox.android.model.TransportType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import java.nio.charset.StandardCharsets
import java.util.Base64

data class CompiledBoxConfig(
    val configJson: String,
    val selectedOutboundTag: String,
    val nodeIdToTag: Map<String, String>,
    val tagToNodeId: Map<String, String>,
    val nodeIdToProbePort: Map<String, Int> = emptyMap()
)

object SingBoxConfigBuilder {

    private val prettyJson = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val cnDirectSuffixes = listOf(
        "cn", "xn--fiqs8s", "baidu.com", "bdstatic.com", "qq.com", "gtimg.cn", "weixin.qq.com",
        "wechat.com", "qpic.cn", "taobao.com", "tmall.com", "alicdn.com", "aliyun.com",
        "alipay.com", "jd.com", "360buyimg.com", "bilibili.com", "bilivideo.com", "hdslb.com",
        "163.com", "126.net", "douyin.com", "toutiao.com", "bytedance.com", "byteimg.com",
        "xiaomi.com", "mi.com", "huawei.com", "vmall.com", "weibo.com", "sinaimg.cn",
        "zhihu.com", "meituan.com", "dianping.com", "pinduoduo.com", "kuaishou.com"
    )

    // Major domestic IPv4 CIDR blocks for instant local routing without external geoip file dependency
    private val cnDirectCidrs = listOf(
        "1.0.1.0/24", "1.0.2.0/23", "1.0.8.0/21", "1.1.8.0/24", "1.2.0.0/22", "1.4.4.0/22",
        "14.0.0.0/8", "27.0.0.0/8", "36.0.0.0/8", "39.0.0.0/8", "42.0.0.0/8", "49.0.0.0/8",
        "58.0.0.0/8", "59.0.0.0/8", "60.0.0.0/8", "61.0.0.0/8", "101.0.0.0/8", "106.0.0.0/8",
        "110.0.0.0/7", "112.0.0.0/6", "116.0.0.0/6", "120.0.0.0/6", "124.0.0.0/7",
        "171.0.0.0/8", "175.0.0.0/8", "180.0.0.0/7", "182.0.0.0/7", "202.96.0.0/12",
        "210.0.0.0/7", "218.0.0.0/7", "220.0.0.0/6"
    )

    fun build(
        selectedNode: ProxyNode,
        allNodes: List<ProxyNode>,
        settings: AppSettings,
        emulatorActive: Boolean,
        effectiveTunStack: String,
        appPackageName: String = "dev.prismbox.android",
        allocateProbePorts: Boolean = false,
        mieruLocalPorts: Map<String, Int> = emptyMap()
    ): CompiledBoxConfig {
        if (selectedNode.protocol == ProtocolType.CUSTOM_JSON) {
            val raw = selectedNode.customConfigJson.trim().removePrefix("\uFEFF")
            val parsed = runCatching { prettyJson.parseToJsonElement(raw).jsonObject }.getOrNull()
            if (parsed != null && (parsed.containsKey("outbounds") || parsed.containsKey("inbounds"))) {
                return CompiledBoxConfig(
                    configJson = prettyJson.encodeToString(JsonObject.serializer(), parsed),
                    selectedOutboundTag = "proxy",
                    nodeIdToTag = mapOf(selectedNode.id to "proxy"),
                    tagToNodeId = mapOf("proxy" to selectedNode.id)
                )
            }
        }

        val nodeById = allNodes.associateBy { it.id }
        val groupCandidates = allNodes
            .filter { it.groupId == selectedNode.groupId && it.protocol != ProtocolType.CUSTOM_JSON }
            .ifEmpty { listOf(selectedNode) }

        val orderedNodes = buildList {
            add(selectedNode)
            for (n in groupCandidates) {
                if (n.id != selectedNode.id) add(n)
            }
        }

        val usedTags = HashSet<String>(orderedNodes.size + 8)
        usedTags += listOf("proxy", "auto", "direct", "tun-in", "mixed-in", "dns-remote", "dns-direct", "dns-fakeip")

        val nodeIdToTag = LinkedHashMap<String, String>()
        val tagToNodeId = LinkedHashMap<String, String>()

        fun assignTag(node: ProxyNode): String {
            nodeIdToTag[node.id]?.let { return it }
            val cleanBase = node.name.trim().ifBlank { "${node.protocol.badgeText}-${node.server}" }
            var candidate = cleanBase
            var suffix = 2
            while (!usedTags.add(candidate)) {
                candidate = "$cleanBase #$suffix"
                suffix++
            }
            nodeIdToTag[node.id] = candidate
            tagToNodeId[candidate] = node.id
            return candidate
        }

        val compiledOutbounds = mutableListOf<JsonObject>()
        val compiledEndpoints = mutableListOf<JsonObject>()
        val compiledIds = HashSet<String>()

        fun compileNodeRecursive(node: ProxyNode, chainGuard: Set<String>): String? {
            if (node.id in chainGuard) return null
            val tag = assignTag(node)
            if (!compiledIds.add(node.id)) return tag

            var detourTag: String? = null
            if (node.detourNodeId.isNotBlank() && node.detourNodeId != node.id) {
                val frontNode = nodeById[node.detourNodeId]
                if (frontNode != null && frontNode.protocol != ProtocolType.CUSTOM_JSON) {
                    detourTag = compileNodeRecursive(frontNode, chainGuard + node.id)
                }
            }

            if (node.protocol == ProtocolType.WIREGUARD) {
                compiledEndpoints += buildWireGuardEndpoint(node, tag, detourTag)
            } else {
                compiledOutbounds += buildProtocolOutbound(
                    node = node,
                    tag = tag,
                    detourTag = if (node.protocol == ProtocolType.MIERU) null else detourTag,
                    defaultAllowInsecure = settings.allowInsecureDefault,
                    realityPqCompat = settings.realityPostQuantumCompat,
                    mieruLocalPort = mieruLocalPorts[node.id]
                )
            }
            return tag
        }

        val selectableTags = mutableListOf<String>()
        for (node in orderedNodes) {
            val tag = compileNodeRecursive(node, emptySet())
            if (tag != null) selectableTags += tag
        }
        val selectedTag = nodeIdToTag[selectedNode.id] ?: selectableTags.first()

        // Optional per-node local loopback probe ports for zero-interruption concurrent Real RTT testing while VPN is live
        val nodeIdToProbePort = LinkedHashMap<String, Int>()
        val probeInbounds = mutableListOf<JsonObject>()
        val probeRouteRules = mutableListOf<JsonObject>()
        if (allocateProbePorts) {
            val probeCandidates = orderedNodes.take(64)
            val rawPorts = LatencyTester.allocateFreeLoopbackPorts(probeCandidates.size + 4)
                .filter { it != settings.mixedPort && it != settings.clashApiPort }
            for ((idx, pNode) in probeCandidates.withIndex()) {
                val port = rawPorts.getOrNull(idx) ?: break
                val targetTag = nodeIdToTag[pNode.id] ?: continue
                val inboundTag = "probe-in-$idx"
                nodeIdToProbePort[pNode.id] = port
                probeInbounds += buildJsonObject {
                    put("type", JsonPrimitive("mixed"))
                    put("tag", JsonPrimitive(inboundTag))
                    put("listen", JsonPrimitive("127.0.0.1"))
                    put("listen_port", JsonPrimitive(port))
                }
                probeRouteRules += buildJsonObject {
                    put("inbound", buildJsonArray { add(JsonPrimitive(inboundTag)) })
                    put("outbound", JsonPrimitive(targetTag))
                }
            }
        }

        val root = buildJsonObject {
            put("log", buildJsonObject {
                put("level", JsonPrimitive("info"))
                put("timestamp", JsonPrimitive(true))
            })

            put("dns", buildDnsObject(settings))
            put("inbounds", buildInboundsArray(settings, emulatorActive, effectiveTunStack, appPackageName, probeInbounds))

            if (compiledEndpoints.isNotEmpty()) {
                put("endpoints", JsonArray(compiledEndpoints))
            }

            put("outbounds", buildJsonArray {
                // Primary selector group supporting instant hot-switch via CommandClient.selectOutbound("proxy", tag)
                add(buildJsonObject {
                    put("type", JsonPrimitive("selector"))
                    put("tag", JsonPrimitive("proxy"))
                    put("outbounds", buildJsonArray {
                        add(JsonPrimitive("auto"))
                        for (t in selectableTags) add(JsonPrimitive(t))
                        add(JsonPrimitive("direct"))
                    })
                    put("default", JsonPrimitive(selectedTag))
                    put("interrupt_exist_connections", JsonPrimitive(true))
                })

                // Automatic lowest-latency failover group
                add(buildJsonObject {
                    put("type", JsonPrimitive("urltest"))
                    put("tag", JsonPrimitive("auto"))
                    put("outbounds", buildJsonArray {
                        for (t in selectableTags) add(JsonPrimitive(t))
                    })
                    put("url", JsonPrimitive(settings.urlTestUrl.ifBlank { LatencyTester.DEFAULT_HTTP_204_URL }))
                    put("interval", JsonPrimitive("3m"))
                    put("tolerance", JsonPrimitive(50))
                })

                for (ob in compiledOutbounds) {
                    add(ob)
                }

                add(buildJsonObject {
                    put("type", JsonPrimitive("direct"))
                    put("tag", JsonPrimitive("direct"))
                })
            })

            put("route", buildRouteObject(settings, probeRouteRules))

            put("experimental", buildJsonObject {
                put("cache_file", buildJsonObject {
                    put("enabled", JsonPrimitive(true))
                    put("store_fakeip", JsonPrimitive(settings.dnsMode == DnsMode.FAKE_IP))
                })
                put("clash_api", buildJsonObject {
                    put("external_controller", JsonPrimitive("127.0.0.1:${settings.clashApiPort}"))
                    put("default_mode", JsonPrimitive(settings.routingMode.clashModeName))
                })
            })
        }

        return CompiledBoxConfig(
            configJson = prettyJson.encodeToString(JsonObject.serializer(), root),
            selectedOutboundTag = selectedTag,
            nodeIdToTag = nodeIdToTag,
            tagToNodeId = tagToNodeId,
            nodeIdToProbePort = nodeIdToProbePort
        )
    }

    /**
     * Builds a lightweight TUN-free multi-port sing-box config to test real 204 RTT across all protocols
     * (including UDP/QUIC protocols like Hysteria2, TUIC v5, WireGuard, AnyTLS, VLESS-Reality) while VPN is off.
     */
    fun buildStandaloneBatchProbeConfig(
        targetNodes: List<ProxyNode>,
        allNodes: List<ProxyNode>,
        directDnsServer: String = "223.5.5.5",
        defaultAllowInsecure: Boolean = true,
        realityPqCompat: Boolean = true
    ): CompiledBoxConfig {
        val validTargets = targetNodes.filter { it.protocol != ProtocolType.CUSTOM_JSON && it.server.isNotBlank() }
        if (validTargets.isEmpty()) {
            return CompiledBoxConfig("{}", "", emptyMap(), emptyMap(), emptyMap())
        }

        val nodeById = allNodes.associateBy { it.id }
        val usedTags = HashSet<String>(validTargets.size * 2 + 4)
        usedTags += listOf("direct", "dns-direct")

        val nodeIdToTag = LinkedHashMap<String, String>()
        val tagToNodeId = LinkedHashMap<String, String>()

        fun assignTag(node: ProxyNode): String {
            nodeIdToTag[node.id]?.let { return it }
            val cleanBase = node.name.trim().ifBlank { "${node.protocol.badgeText}-${node.server}" }
            var candidate = cleanBase
            var suffix = 2
            while (!usedTags.add(candidate)) {
                candidate = "$cleanBase #$suffix"
                suffix++
            }
            nodeIdToTag[node.id] = candidate
            tagToNodeId[candidate] = node.id
            return candidate
        }

        val compiledOutbounds = mutableListOf<JsonObject>()
        val compiledEndpoints = mutableListOf<JsonObject>()
        val compiledIds = HashSet<String>()

        fun compileRecursive(node: ProxyNode, guard: Set<String>): String? {
            if (node.id in guard) return null
            val tag = assignTag(node)
            if (!compiledIds.add(node.id)) return tag

            var detourTag: String? = null
            if (node.detourNodeId.isNotBlank() && node.detourNodeId != node.id) {
                val front = nodeById[node.detourNodeId]
                if (front != null && front.protocol != ProtocolType.CUSTOM_JSON) {
                    detourTag = compileRecursive(front, guard + node.id)
                }
            }
            if (node.protocol == ProtocolType.WIREGUARD) {
                compiledEndpoints += buildWireGuardEndpoint(node, tag, detourTag)
            } else {
                compiledOutbounds += buildProtocolOutbound(
                    node = node,
                    tag = tag,
                    detourTag = detourTag,
                    defaultAllowInsecure = defaultAllowInsecure,
                    realityPqCompat = realityPqCompat
                )
            }
            return tag
        }

        for (n in validTargets) {
            compileRecursive(n, emptySet())
        }

        val ports = LatencyTester.allocateFreeLoopbackPorts(validTargets.size)
        val nodeIdToProbePort = LinkedHashMap<String, Int>()
        val inboundsList = mutableListOf<JsonObject>()
        val rulesList = mutableListOf<JsonObject>()

        for ((idx, n) in validTargets.withIndex()) {
            val port = ports.getOrNull(idx) ?: break
            val tag = nodeIdToTag[n.id] ?: continue
            val inTag = "probe-in-$idx"
            nodeIdToProbePort[n.id] = port
            inboundsList += buildJsonObject {
                put("type", JsonPrimitive("mixed"))
                put("tag", JsonPrimitive(inTag))
                put("listen", JsonPrimitive("127.0.0.1"))
                put("listen_port", JsonPrimitive(port))
            }
            rulesList += buildJsonObject {
                put("inbound", buildJsonArray { add(JsonPrimitive(inTag)) })
                put("outbound", JsonPrimitive(tag))
            }
        }

        val cleanDns = directDnsServer.trim().ifBlank { "223.5.5.5" }
        val root = buildJsonObject {
            put("log", buildJsonObject {
                put("level", JsonPrimitive("warn"))
            })
            put("dns", buildJsonObject {
                put("servers", buildJsonArray {
                    add(buildJsonObject {
                        put("type", JsonPrimitive("udp"))
                        put("tag", JsonPrimitive("dns-direct"))
                        put("server", JsonPrimitive(cleanDns))
                        put("server_port", JsonPrimitive(53))
                    })
                })
                put("final", JsonPrimitive("dns-direct"))
                put("strategy", JsonPrimitive("ipv4_only"))
            })
            put("inbounds", JsonArray(inboundsList))
            if (compiledEndpoints.isNotEmpty()) {
                put("endpoints", JsonArray(compiledEndpoints))
            }
            put("outbounds", buildJsonArray {
                for (ob in compiledOutbounds) add(ob)
                add(buildJsonObject {
                    put("type", JsonPrimitive("direct"))
                    put("tag", JsonPrimitive("direct"))
                })
            })
            put("route", buildJsonObject {
                put("auto_detect_interface", JsonPrimitive(true))
                put("default_domain_resolver", JsonPrimitive("dns-direct"))
                put("rules", JsonArray(rulesList))
                put("final", JsonPrimitive("direct"))
            })
        }

        return CompiledBoxConfig(
            configJson = prettyJson.encodeToString(JsonObject.serializer(), root),
            selectedOutboundTag = "",
            nodeIdToTag = nodeIdToTag,
            tagToNodeId = tagToNodeId,
            nodeIdToProbePort = nodeIdToProbePort
        )
    }

    private fun buildDnsObject(settings: AppSettings): JsonObject {
        val remoteHost = settings.remoteDnsServer
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore("/")
            .ifBlank { "1.1.1.1" }
        val directHost = settings.directDnsServer.trim().ifBlank { "223.5.5.5" }
        val isRemoteDomain = remoteHost.any { it.isLetter() }
        val strategy = if (settings.enableIpv6) "prefer_ipv4" else "ipv4_only"

        val customDirectDomains = settings.customRules
            .filter { it.enabled && it.action == RuleActionType.DIRECT && it.matchType == RuleMatchType.DOMAIN_SUFFIX }
            .flatMap { it.value.split(',') }
            .map { it.trim().removePrefix(".") }
            .filter { it.isNotBlank() }

        return buildJsonObject {
            put("servers", buildJsonArray {
                add(buildJsonObject {
                    put("type", JsonPrimitive("https"))
                    put("tag", JsonPrimitive("dns-remote"))
                    put("server", JsonPrimitive(remoteHost))
                    put("server_port", JsonPrimitive(443))
                    put("path", JsonPrimitive("/dns-query"))
                    put("detour", JsonPrimitive("proxy"))
                    if (isRemoteDomain) {
                        put("domain_resolver", JsonPrimitive("dns-direct"))
                    }
                })
                add(buildJsonObject {
                    put("type", JsonPrimitive("udp"))
                    put("tag", JsonPrimitive("dns-direct"))
                    put("server", JsonPrimitive(directHost))
                    put("server_port", JsonPrimitive(53))
                })
                if (settings.dnsMode == DnsMode.FAKE_IP) {
                    add(buildJsonObject {
                        put("type", JsonPrimitive("fakeip"))
                        put("tag", JsonPrimitive("dns-fakeip"))
                        put("inet4_range", JsonPrimitive("198.18.0.0/15"))
                        if (settings.enableIpv6) {
                            put("inet6_range", JsonPrimitive("fc00::/18"))
                        }
                    })
                }
            })

            put("rules", buildJsonArray {
                if (settings.bypassLanAndChina) {
                    val mergedCn = (cnDirectSuffixes + customDirectDomains).distinct()
                    add(buildJsonObject {
                        put("domain_suffix", JsonArray(mergedCn.map { JsonPrimitive(it) }))
                        put("server", JsonPrimitive("dns-direct"))
                    })
                }
                add(buildJsonObject {
                    put("clash_mode", JsonPrimitive("Direct"))
                    put("server", JsonPrimitive("dns-direct"))
                })
                if (settings.dnsMode == DnsMode.FAKE_IP) {
                    add(buildJsonObject {
                        put("query_type", buildJsonArray {
                            add(JsonPrimitive("A"))
                            if (settings.enableIpv6) add(JsonPrimitive("AAAA"))
                        })
                        put("server", JsonPrimitive("dns-fakeip"))
                        put("rewrite_ttl", JsonPrimitive(1))
                    })
                }
            })

            put("final", JsonPrimitive("dns-remote"))
            put("strategy", JsonPrimitive(strategy))
        }
    }

    private fun buildInboundsArray(
        settings: AppSettings,
        emulatorActive: Boolean,
        effectiveTunStack: String,
        appPackageName: String,
        extraProbeInbounds: List<JsonObject> = emptyList()
    ): JsonArray = buildJsonArray {
        if (settings.serviceMode == ServiceMode.VPN_TUN) {
            add(buildJsonObject {
                put("type", JsonPrimitive("tun"))
                put("tag", JsonPrimitive("tun-in"))
                put("address", buildJsonArray {
                    add(JsonPrimitive("172.19.0.1/30"))
                    if (settings.enableIpv6) {
                        add(JsonPrimitive("fdfe:dcba:9876::1/126"))
                    }
                })
                put("mtu", JsonPrimitive(settings.mtu.coerceIn(1280, 9000)))
                put("auto_route", JsonPrimitive(true))
                // Disable strict_route on Android emulators to prevent virtual bridge / netd rule failures
                put("strict_route", JsonPrimitive(!emulatorActive))
                put("stack", JsonPrimitive(effectiveTunStack))

                if (emulatorActive && settings.protectEmulatorHostAdb) {
                    // Preserve QEMU/AVD/LDPlayer (10.0.2.0/24) and VirtualBox/Genymotion (10.0.3.0/24) host ADB bridges
                    put("route_exclude_address", buildJsonArray {
                        add(JsonPrimitive("10.0.2.0/24"))
                        add(JsonPrimitive("10.0.3.0/24"))
                    })
                }

                when (settings.perAppMode) {
                    PerAppMode.WHITELIST -> {
                        val allowed = settings.perAppPackages.filter { it.isNotBlank() && it != appPackageName }
                        if (allowed.isNotEmpty()) {
                            put("include_package", JsonArray(allowed.map { JsonPrimitive(it) }))
                        }
                    }
                    PerAppMode.BLACKLIST -> {
                        val excluded = (settings.perAppPackages + appPackageName).filter { it.isNotBlank() }.distinct()
                        put("exclude_package", JsonArray(excluded.map { JsonPrimitive(it) }))
                    }
                    PerAppMode.OFF -> {
                        put("exclude_package", buildJsonArray { add(JsonPrimitive(appPackageName)) })
                    }
                }
            })
        }

        add(buildJsonObject {
            put("type", JsonPrimitive("mixed"))
            put("tag", JsonPrimitive("mixed-in"))
            put("listen", JsonPrimitive(if (settings.allowLan) "0.0.0.0" else "127.0.0.1"))
            put("listen_port", JsonPrimitive(settings.mixedPort.coerceIn(1024, 65535)))
        })

        for (probeIn in extraProbeInbounds) {
            add(probeIn)
        }
    }

    private fun buildRouteObject(
        settings: AppSettings,
        probeRouteRules: List<JsonObject> = emptyList()
    ): JsonObject = buildJsonObject {
        put("auto_detect_interface", JsonPrimitive(true))
        put("default_domain_resolver", JsonPrimitive("dns-direct"))
        put("rules", buildJsonArray {
            add(buildJsonObject {
                put("action", JsonPrimitive("sniff"))
            })
            add(buildJsonObject {
                put("protocol", JsonPrimitive("dns"))
                put("action", JsonPrimitive("hijack-dns"))
            })
            // Dedicated per-node local probe rules take priority before Clash mode or private IP rules
            for (pr in probeRouteRules) {
                add(pr)
            }
            add(buildJsonObject {
                put("ip_is_private", JsonPrimitive(true))
                put("outbound", JsonPrimitive("direct"))
            })
            add(buildJsonObject {
                put("clash_mode", JsonPrimitive("Direct"))
                put("outbound", JsonPrimitive("direct"))
            })
            add(buildJsonObject {
                put("clash_mode", JsonPrimitive("Global"))
                put("outbound", JsonPrimitive("proxy"))
            })

            // User custom routing rules
            for (rule in settings.customRules) {
                if (!rule.enabled) continue
                buildCustomRuleJson(rule)?.let { add(it) }
            }

            if (settings.blockAds) {
                add(buildJsonObject {
                    put("domain_suffix", buildJsonArray {
                        add(JsonPrimitive("doubleclick.net"))
                        add(JsonPrimitive("googlesyndication.com"))
                        add(JsonPrimitive("adservice.google.com"))
                        add(JsonPrimitive("app-measurement.com"))
                    })
                    put("action", JsonPrimitive("reject"))
                })
                // Block QUIC ads / force fallback where needed is optional; keep standard UDP/QUIC open for HY2/TUIC
            }

            if (settings.bypassLanAndChina) {
                add(buildJsonObject {
                    put("domain_suffix", JsonArray(cnDirectSuffixes.map { JsonPrimitive(it) }))
                    put("outbound", JsonPrimitive("direct"))
                })
                add(buildJsonObject {
                    put("ip_cidr", JsonArray(cnDirectCidrs.map { JsonPrimitive(it) }))
                    put("outbound", JsonPrimitive("direct"))
                })
            }
        })
        put("final", JsonPrimitive(if (settings.routingMode == RoutingMode.DIRECT) "direct" else "proxy"))
    }

    private fun buildCustomRuleJson(rule: CustomRouteRule): JsonObject? {
        val items = rule.value.split(',', ';', '\n')
            .map { it.trim() }
            .filter { it.isNotBlank() }
        if (items.isEmpty()) return null

        return buildJsonObject {
            val arr = JsonArray(items.map {
                JsonPrimitive(if (rule.matchType == RuleMatchType.DOMAIN_SUFFIX) it.removePrefix(".") else it)
            })
            when (rule.matchType) {
                RuleMatchType.DOMAIN_SUFFIX -> put("domain_suffix", arr)
                RuleMatchType.DOMAIN_KEYWORD -> put("domain_keyword", arr)
                RuleMatchType.DOMAIN_FULL -> put("domain", arr)
                RuleMatchType.IP_CIDR -> put("ip_cidr", arr)
                RuleMatchType.PACKAGE_NAME -> put("package_name", arr)
            }
            when (rule.action) {
                RuleActionType.PROXY -> put("outbound", JsonPrimitive("proxy"))
                RuleActionType.DIRECT -> put("outbound", JsonPrimitive("direct"))
                RuleActionType.REJECT -> put("action", JsonPrimitive("reject"))
            }
        }
    }

    private fun buildProtocolOutbound(
        node: ProxyNode,
        tag: String,
        detourTag: String?,
        defaultAllowInsecure: Boolean = true,
        realityPqCompat: Boolean = true,
        mieruLocalPort: Int? = null
    ): JsonObject {
        if (node.protocol == ProtocolType.CUSTOM_JSON) {
            val rawObj = runCatching { prettyJson.parseToJsonElement(node.customConfigJson).jsonObject }.getOrNull()
            if (rawObj != null) {
                val mutable = rawObj.toMutableMap()
                mutable["tag"] = JsonPrimitive(tag)
                if (detourTag != null) mutable["detour"] = JsonPrimitive(detourTag)
                return JsonObject(mutable)
            }
        }

        return buildJsonObject {
            when (node.protocol) {
                ProtocolType.VLESS -> {
                    put("type", JsonPrimitive("vless"))
                    put("tag", JsonPrimitive(tag))
                    put("server", JsonPrimitive(node.server))
                    put("server_port", JsonPrimitive(node.port))
                    put("uuid", JsonPrimitive(node.uuid))
                    if (node.flow.isNotBlank() && node.transport == TransportType.TCP) {
                        val cleanFlow = if (node.flow.startsWith("xtls-rprx-vision")) "xtls-rprx-vision" else node.flow
                        put("flow", JsonPrimitive(cleanFlow))
                    }
                    if (node.packetEncoding.isNotBlank()) {
                        put("packet_encoding", JsonPrimitive(node.packetEncoding))
                    }
                    putTransportIfNeeded(node)
                    putTlsIfNeeded(node, defaultAllowInsecure, realityPqCompat)
                    putMultiplexIfNeeded(node)
                }

                ProtocolType.VMESS -> {
                    put("type", JsonPrimitive("vmess"))
                    put("tag", JsonPrimitive(tag))
                    put("server", JsonPrimitive(node.server))
                    put("server_port", JsonPrimitive(node.port))
                    put("uuid", JsonPrimitive(node.uuid))
                    put("security", JsonPrimitive(node.method.ifBlank { "auto" }))
                    put("alter_id", JsonPrimitive(node.alterId))
                    put("packet_encoding", JsonPrimitive(node.packetEncoding.ifBlank { "xudp" }))
                    putTransportIfNeeded(node)
                    putTlsIfNeeded(node, defaultAllowInsecure, realityPqCompat)
                    putMultiplexIfNeeded(node)
                }

                ProtocolType.TROJAN -> {
                    put("type", JsonPrimitive("trojan"))
                    put("tag", JsonPrimitive(tag))
                    put("server", JsonPrimitive(node.server))
                    put("server_port", JsonPrimitive(node.port))
                    put("password", JsonPrimitive(node.password))
                    putTransportIfNeeded(node)
                    putTlsIfNeeded(node.copy(tlsEnabled = node.tlsEnabled || node.realityEnabled), defaultAllowInsecure, realityPqCompat)
                    putMultiplexIfNeeded(node)
                }

                ProtocolType.SHADOWSOCKS -> {
                    put("type", JsonPrimitive("shadowsocks"))
                    put("tag", JsonPrimitive(tag))
                    put("server", JsonPrimitive(node.server))
                    put("server_port", JsonPrimitive(node.port))
                    put("method", JsonPrimitive(node.method.ifBlank { "2022-blake3-aes-128-gcm" }))
                    put("password", JsonPrimitive(node.password))
                    if (node.plugin.isNotBlank()) {
                        put("plugin", JsonPrimitive(node.plugin))
                        if (node.pluginOpts.isNotBlank()) {
                            put("plugin_opts", JsonPrimitive(node.pluginOpts))
                        }
                    }
                    if (node.udpOverTcp) {
                        put("udp_over_tcp", JsonPrimitive(true))
                    }
                    putMultiplexIfNeeded(node)
                }

                ProtocolType.HYSTERIA2 -> {
                    put("type", JsonPrimitive("hysteria2"))
                    put("tag", JsonPrimitive(tag))
                    put("server", JsonPrimitive(node.server))
                    put("server_port", JsonPrimitive(node.port))
                    put("password", JsonPrimitive(node.password))
                    if (node.serverPorts.isNotBlank()) {
                        val ranges = node.serverPorts.split(',', ';')
                            .map { it.trim().replace('-', ':') }
                            .filter { it.isNotBlank() }
                        if (ranges.isNotEmpty()) {
                            put("server_ports", JsonArray(ranges.map { JsonPrimitive(it) }))
                            if (node.hopInterval.isNotBlank()) {
                                put("hop_interval", JsonPrimitive(node.hopInterval))
                            }
                        }
                    }
                    if (node.upMbps > 0) put("up_mbps", JsonPrimitive(node.upMbps))
                    if (node.downMbps > 0) put("down_mbps", JsonPrimitive(node.downMbps))
                    if (node.obfsType.isNotBlank()) {
                        put("obfs", buildJsonObject {
                            put("type", JsonPrimitive(node.obfsType))
                            put("password", JsonPrimitive(node.obfsPassword))
                        })
                    }
                    put("tls", buildQuicTlsObject(node, defaultAllowInsecure))
                }

                ProtocolType.TUIC -> {
                    put("type", JsonPrimitive("tuic"))
                    put("tag", JsonPrimitive(tag))
                    put("server", JsonPrimitive(node.server))
                    put("server_port", JsonPrimitive(node.port))
                    put("uuid", JsonPrimitive(node.uuid))
                    put("password", JsonPrimitive(node.password))
                    put("congestion_control", JsonPrimitive(node.congestionControl.ifBlank { "bbr" }))
                    put("udp_relay_mode", JsonPrimitive(node.udpRelayMode.ifBlank { "native" }))
                    if (node.zeroRttHandshake) {
                        put("zero_rtt_handshake", JsonPrimitive(true))
                    }
                    put("tls", buildQuicTlsObject(node, defaultAllowInsecure))
                }

                ProtocolType.ANYTLS -> {
                    put("type", JsonPrimitive("anytls"))
                    put("tag", JsonPrimitive(tag))
                    put("server", JsonPrimitive(node.server))
                    put("server_port", JsonPrimitive(node.port))
                    put("password", JsonPrimitive(node.password))
                    putTlsIfNeeded(node.copy(tlsEnabled = true), defaultAllowInsecure, realityPqCompat)
                }

                ProtocolType.NAIVE -> {
                    put("type", JsonPrimitive("naive"))
                    put("tag", JsonPrimitive(tag))
                    put("server", JsonPrimitive(node.server))
                    put("server_port", JsonPrimitive(node.port))
                    if (node.username.isNotBlank()) put("username", JsonPrimitive(node.username))
                    if (node.password.isNotBlank()) put("password", JsonPrimitive(node.password))
                    if (node.udpRelayMode == "quic") {
                        put("quic", JsonPrimitive(true))
                    }
                    put("tls", buildJsonObject {
                        put("enabled", JsonPrimitive(true))
                        put("server_name", JsonPrimitive(node.sni.ifBlank { node.server }))
                    })
                }

                ProtocolType.HYSTERIA -> {
                    put("type", JsonPrimitive("hysteria"))
                    put("tag", JsonPrimitive(tag))
                    put("server", JsonPrimitive(node.server))
                    put("server_port", JsonPrimitive(node.port))
                    if (node.password.isNotBlank()) put("auth_str", JsonPrimitive(node.password))
                    put("up_mbps", JsonPrimitive(node.upMbps.takeIf { it > 0 } ?: 50))
                    put("down_mbps", JsonPrimitive(node.downMbps.takeIf { it > 0 } ?: 200))
                    if (node.obfsPassword.isNotBlank()) put("obfs", JsonPrimitive(node.obfsPassword))
                    put("tls", buildQuicTlsObject(node, defaultAllowInsecure))
                }

                ProtocolType.SOCKS -> {
                    put("type", JsonPrimitive("socks"))
                    put("tag", JsonPrimitive(tag))
                    put("server", JsonPrimitive(node.server))
                    put("server_port", JsonPrimitive(node.port))
                    put("version", JsonPrimitive("5"))
                    if (node.username.isNotBlank()) {
                        put("username", JsonPrimitive(node.username))
                        put("password", JsonPrimitive(node.password))
                    }
                }

                ProtocolType.HTTP -> {
                    put("type", JsonPrimitive("http"))
                    put("tag", JsonPrimitive(tag))
                    put("server", JsonPrimitive(node.server))
                    put("server_port", JsonPrimitive(node.port))
                    if (node.username.isNotBlank()) {
                        put("username", JsonPrimitive(node.username))
                        put("password", JsonPrimitive(node.password))
                    }
                    if (node.tlsEnabled) {
                        putTlsIfNeeded(node, defaultAllowInsecure, realityPqCompat)
                    }
                }

                ProtocolType.MIERU -> {
                    // Routed seamlessly into local libmieru.so SOCKS5 sidecar process
                    put("type", JsonPrimitive("socks"))
                    put("tag", JsonPrimitive(tag))
                    put("server", JsonPrimitive("127.0.0.1"))
                    put("server_port", JsonPrimitive(mieruLocalPort ?: 1080))
                    put("version", JsonPrimitive("5"))
                }

                ProtocolType.WIREGUARD, ProtocolType.CUSTOM_JSON -> Unit
            }

            if (detourTag != null) {
                put("detour", JsonPrimitive(detourTag))
            }
        }
    }

    private fun buildWireGuardEndpoint(node: ProxyNode, tag: String, detourTag: String?): JsonObject {
        val addresses = node.wgLocalAddresses.split(',', ';')
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .map { if (it.contains('/')) it else if (it.contains(':')) "$it/128" else "$it/32" }
            .ifEmpty { listOf("10.0.0.2/32") }

        val reservedBytes = parseWireGuardReserved(node.wgReserved)

        return buildJsonObject {
            put("type", JsonPrimitive("wireguard"))
            put("tag", JsonPrimitive(tag))
            put("address", JsonArray(addresses.map { JsonPrimitive(it) }))
            put("private_key", JsonPrimitive(node.wgPrivateKey))
            put("mtu", JsonPrimitive(node.wgMtu.coerceIn(1200, 1500)))
            put("peers", buildJsonArray {
                add(buildJsonObject {
                    put("address", JsonPrimitive(node.server))
                    put("port", JsonPrimitive(node.port))
                    put("public_key", JsonPrimitive(node.wgPublicKey))
                    if (node.wgPreSharedKey.isNotBlank()) {
                        put("pre_shared_key", JsonPrimitive(node.wgPreSharedKey))
                    }
                    put("allowed_ips", buildJsonArray {
                        add(JsonPrimitive("0.0.0.0/0"))
                        add(JsonPrimitive("::/0"))
                    })
                    if (reservedBytes != null) {
                        put("reserved", JsonArray(reservedBytes.map { JsonPrimitive(it) }))
                    }
                })
            })
            if (detourTag != null) {
                put("detour", JsonPrimitive(detourTag))
            }
        }
    }

    internal fun parseWireGuardReserved(raw: String): List<Int>? {
        val trimmed = raw.trim().removePrefix("[").removeSuffix("]")
        if (trimmed.isEmpty()) return null
        if (trimmed.contains(',')) {
            val nums = trimmed.split(',').mapNotNull { it.trim().toIntOrNull()?.and(0xFF) }
            return if (nums.size == 3) nums else null
        }
        return runCatching {
            val bytes = Base64.getDecoder().decode(trimmed)
            if (bytes.size == 3) bytes.map { it.toInt() and 0xFF } else null
        }.getOrNull()
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putTransportIfNeeded(node: ProxyNode) {
        when (node.transport) {
            TransportType.TCP -> Unit
            TransportType.WS -> {
                put("transport", buildJsonObject {
                    put("type", JsonPrimitive("ws"))
                    if (node.path.isNotBlank()) {
                        val cleanPath = node.path.substringBefore("?ed=")
                        put("path", JsonPrimitive(cleanPath.ifBlank { "/" }))
                        val edMatch = node.path.substringAfter("?ed=", "").substringBefore("&").toIntOrNull()
                        val earlyData = edMatch ?: node.wsMaxEarlyData
                        if (earlyData > 0) {
                            put("max_early_data", JsonPrimitive(earlyData))
                            put("early_data_header_name", JsonPrimitive(node.wsEarlyDataHeaderName.ifBlank { "Sec-WebSocket-Protocol" }))
                        }
                    }
                    if (node.host.isNotBlank()) {
                        put("headers", buildJsonObject {
                            put("Host", JsonPrimitive(node.host))
                        })
                    }
                })
            }
            TransportType.GRPC -> {
                put("transport", buildJsonObject {
                    put("type", JsonPrimitive("grpc"))
                    if (node.serviceName.isNotBlank()) {
                        put("service_name", JsonPrimitive(node.serviceName))
                    }
                })
            }
            TransportType.HTTP -> {
                put("transport", buildJsonObject {
                    put("type", JsonPrimitive("http"))
                    if (node.host.isNotBlank()) {
                        put("host", JsonArray(node.host.split(',').map { JsonPrimitive(it.trim()) }))
                    }
                    if (node.path.isNotBlank()) {
                        put("path", JsonPrimitive(node.path))
                    }
                })
            }
            TransportType.HTTPUPGRADE -> {
                put("transport", buildJsonObject {
                    put("type", JsonPrimitive("httpupgrade"))
                    if (node.host.isNotBlank()) put("host", JsonPrimitive(node.host))
                    if (node.path.isNotBlank()) put("path", JsonPrimitive(node.path))
                })
            }
        }
    }

    private fun isIpLiteral(host: String): Boolean {
        val h = host.trim().removePrefix("[").removeSuffix("]")
        if (h.isEmpty()) return false
        if (h.contains(':')) return true // IPv6 literal
        val parts = h.split('.')
        return parts.size == 4 && parts.all { p -> p.toIntOrNull() in 0..255 }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putTlsIfNeeded(
        node: ProxyNode,
        defaultAllowInsecure: Boolean,
        realityPqCompat: Boolean = true
    ) {
        if (!node.tlsEnabled && !node.realityEnabled) return
        put("tls", buildJsonObject {
            put("enabled", JsonPrimitive(true))
            val candidateSni = node.sni.ifBlank { node.host.ifBlank { node.server } }.trim()
            if (candidateSni.isNotBlank() && (!isIpLiteral(candidateSni) || node.realityEnabled)) {
                put("server_name", JsonPrimitive(candidateSni))
            }
            if ((node.allowInsecure || defaultAllowInsecure || isIpLiteral(candidateSni)) && !node.realityEnabled) {
                put("insecure", JsonPrimitive(true))
            }
            if (node.alpn.isNotBlank() && !node.realityEnabled) {
                val alpnList = node.alpn.split(',').map { it.trim() }.filter { it.isNotBlank() }
                if (alpnList.isNotEmpty()) {
                    put("alpn", JsonArray(alpnList.map { JsonPrimitive(it) }))
                }
            }
            val rawFp = node.utlsFingerprint.trim().lowercase()
            val normalizedFp = when (rawFp) {
                "randomized" -> "random"
                "" -> if (node.realityEnabled) "edge" else ""
                else -> rawFp
            }
            // sing-box 1.14.x uTLS "chrome"/"firefox"/"safari"/"random" send >1600B X25519MLKEM768 post-quantum
            // ClientHello split across 2 TCP segments, causing pre-PQ Xray/sing-box REALITY servers to drop with EOF.
            // Mapping them to compact single-packet Chromium "edge" (<600B) works universally on both old and new servers.
            val fp = if (node.realityEnabled && realityPqCompat &&
                normalizedFp in setOf("chrome", "firefox", "safari", "random")
            ) {
                "edge"
            } else {
                normalizedFp
            }
            if (fp.isNotBlank() && fp != "none") {
                put("utls", buildJsonObject {
                    put("enabled", JsonPrimitive(true))
                    put("fingerprint", JsonPrimitive(fp))
                })
            }
            if (node.realityEnabled) {
                val cleanPbk = dev.prismbox.android.parser.ProtocolUriCodec.normalizeRealityPublicKey(node.realityPublicKey)
                val cleanSid = dev.prismbox.android.parser.ProtocolUriCodec.normalizeRealityShortId(node.realityShortId)
                put("reality", buildJsonObject {
                    put("enabled", JsonPrimitive(true))
                    put("public_key", JsonPrimitive(cleanPbk))
                    if (cleanSid.isNotBlank()) {
                        put("short_id", JsonPrimitive(cleanSid))
                    }
                })
            }
            if (node.echConfig.isNotBlank()) {
                put("ech", buildJsonObject {
                    put("enabled", JsonPrimitive(true))
                })
            }
        })
    }

    private fun buildQuicTlsObject(
        node: ProxyNode,
        defaultAllowInsecure: Boolean
    ): JsonObject = buildJsonObject {
        put("enabled", JsonPrimitive(true))
        val explicitSni = node.sni.trim()
        val finalSni = when {
            explicitSni.isNotBlank() && !isIpLiteral(explicitSni) -> explicitSni
            explicitSni.isBlank() && !isIpLiteral(node.server) -> node.server.trim()
            else -> ""
        }
        if (finalSni.isNotBlank()) {
            put("server_name", JsonPrimitive(finalSni))
        }
        if (node.allowInsecure || defaultAllowInsecure || finalSni.isEmpty()) {
            put("insecure", JsonPrimitive(true))
        }
        val alpnList = node.alpn.split(',').map { it.trim() }.filter { it.isNotBlank() }
        if (alpnList.isNotEmpty()) {
            put("alpn", JsonArray(alpnList.map { JsonPrimitive(it) }))
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putMultiplexIfNeeded(node: ProxyNode) {
        if (!node.muxEnabled || node.flow.isNotBlank()) return
        put("multiplex", buildJsonObject {
            put("enabled", JsonPrimitive(true))
            put("protocol", JsonPrimitive(node.muxProtocol.ifBlank { "h2mux" }))
            put("max_streams", JsonPrimitive(node.muxMaxStreams.coerceIn(1, 128)))
            if (node.muxPadding) {
                put("padding", JsonPrimitive(true))
            }
        })
    }
}
