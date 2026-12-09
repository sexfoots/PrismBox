package dev.prismbox.android.core

import android.content.Context
import dev.prismbox.android.model.ProtocolType
import dev.prismbox.android.model.ProxyNode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

object MieruSidecarManager {

    private data class RunningMieruInstance(
        val nodeId: String,
        val configSignature: String,
        val socksPort: Int,
        val rpcPort: Int,
        val configFile: File,
        val process: Process
    )

    private val prettyJson = Json { prettyPrint = true }
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeInstances = ConcurrentHashMap<String, RunningMieruInstance>()

    fun findMieruBinary(context: Context): File? {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val bin = File(nativeDir, "libmieru.so")
        return if (bin.exists()) bin else null
    }

    /**
     * Ensures `libmieru.so` sidecar processes are running for all Mieru nodes in [sessionNodes]
     * so sing-box can route traffic or hot-switch between them with zero delay.
     * Returns map of `nodeId -> localSocks5Port`.
     */
    suspend fun ensureSidecarsForSession(
        context: Context,
        sessionNodes: List<ProxyNode>
    ): Map<String, Int> = withContext(Dispatchers.IO) {
        val mieruNodes = sessionNodes.filter { it.protocol == ProtocolType.MIERU }
        val wantedIds = mieruNodes.map { it.id }.toSet()

        // Stop stale instances no longer in session
        for ((id, inst) in activeInstances.entries.toList()) {
            if (id !in wantedIds) {
                activeInstances.remove(id)
                destroyInstance(inst)
            }
        }

        if (mieruNodes.isEmpty()) return@withContext emptyMap()

        val binary = findMieruBinary(context)
        if (binary == null) {
            CoreController.appendAppLog("ERROR", "当前设备指令集未内置 libmieru.so 原生插件")
            return@withContext emptyMap()
        }

        val resultPorts = LinkedHashMap<String, Int>()
        for (node in mieruNodes) {
            val sig = "${node.server}:${node.port}:${node.username}:${node.password}:${node.mieruPortBindings}:${node.mieruHandshakeMode}:${node.mieruMultiplexing}:${node.mieruMtu}"
            val existing = activeInstances[node.id]
            if (existing != null && existing.configSignature == sig && existing.process.isAliveSafe()) {
                resultPorts[node.id] = existing.socksPort
                continue
            }
            if (existing != null) {
                activeInstances.remove(node.id)
                destroyInstance(existing)
            }

            val started = spawnMieruInstance(context, binary, node, sig, logTag = node.name)
            if (started != null) {
                activeInstances[node.id] = started
                resultPorts[node.id] = started.socksPort
            }
        }
        resultPorts
    }

    /**
     * Measures True 1-RTT delay of a Mieru node (reusing active sidecar if running, or spawning an ephemeral one).
     */
    suspend fun probeSingleMieruNode(
        context: Context,
        node: ProxyNode,
        testUrl: String,
        timeoutMs: Int = 5500
    ): Int = withContext(Dispatchers.IO) {
        val running = activeInstances[node.id]
        if (running != null && running.process.isAliveSafe()) {
            return@withContext LatencyTester.measureActiveProxyRealDelay(
                mixedPort = running.socksPort,
                testUrl = testUrl,
                timeoutMs = timeoutMs
            )
        }

        val binary = findMieruBinary(context) ?: return@withContext ProxyNode.LATENCY_TIMEOUT
        val tempInst = spawnMieruInstance(context, binary, node, "probe", logTag = "测速-${node.name}")
            ?: return@withContext ProxyNode.LATENCY_TIMEOUT
        try {
            LatencyTester.measureActiveProxyRealDelay(
                mixedPort = tempInst.socksPort,
                testUrl = testUrl,
                timeoutMs = timeoutMs
            )
        } finally {
            destroyInstance(tempInst)
        }
    }

    fun stopAll() {
        val snapshot = activeInstances.values.toList()
        activeInstances.clear()
        for (inst in snapshot) {
            destroyInstance(inst)
        }
    }

    private suspend fun spawnMieruInstance(
        context: Context,
        binary: File,
        node: ProxyNode,
        signature: String,
        logTag: String
    ): RunningMieruInstance? {
        val allocated = LatencyTester.allocateFreeLoopbackPorts(2)
        if (allocated.size < 2) return null
        val socksPort = allocated[0]
        val rpcPort = allocated[1]

        // Pre-resolve domain name on Android JVM because static Linux Go binaries look for /etc/resolv.conf
        val resolvedIp = if (!isIpLiteral(node.server)) {
            runCatching { InetAddress.getByName(node.server.trim())?.hostAddress }.getOrNull()
        } else {
            node.server.trim().removePrefix("[").removeSuffix("]")
        }

        val workDir = File(context.cacheDir, "mieru_runtime").apply { mkdirs() }
        val cfgFile = File(workDir, "mieru_${node.id}_${socksPort}.json")
        val cfgJson = buildMieruClientConfigJson(node, socksPort, rpcPort, resolvedIp)
        cfgFile.writeText(cfgJson, Charsets.UTF_8)

        return try {
            runCatching { binary.setExecutable(true) }
            val pb = ProcessBuilder(binary.absolutePath, "run").apply {
                directory(workDir)
                redirectErrorStream(true)
                val env = environment()
                env["MIERU_CONFIG_JSON_FILE"] = cfgFile.absolutePath
                env["HOME"] = workDir.absolutePath
                env["XDG_CONFIG_HOME"] = workDir.absolutePath
                env["XDG_CACHE_HOME"] = workDir.absolutePath
                env["XDG_DATA_HOME"] = workDir.absolutePath
            }
            val proc = pb.start()
            ioScope.launch {
                runCatching {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            if (line.contains("ERROR") || line.contains("FATAL") || line.contains("failed")) {
                                CoreController.appendAppLog("WARN", "[Mieru:$logTag] $line")
                            }
                        }
                    }
                }
            }

            // Wait up to 1.5s for local SOCKS5 port to begin accepting connections
            var ready = false
            repeat(50) {
                if (!proc.isAliveSafe()) return@repeat
                if (isLocalPortListening(socksPort)) {
                    ready = true
                    return@repeat
                }
                delay(30)
            }
            if (!ready) {
                runCatching { proc.destroyForcibly() }
                runCatching { cfgFile.delete() }
                CoreController.appendAppLog("WARN", "Mieru 进程未在预期时间内就绪: $logTag")
                null
            } else {
                RunningMieruInstance(node.id, signature, socksPort, rpcPort, cfgFile, proc)
            }
        } catch (e: Throwable) {
            runCatching { cfgFile.delete() }
            CoreController.appendAppLog("ERROR", "启动 Mieru 插件异常: ${e.message}")
            null
        }
    }

    fun buildMieruClientConfigJson(
        node: ProxyNode,
        socksPort: Int,
        rpcPort: Int,
        resolvedIp: String? = null
    ): String {
        val profileName = node.name.trim().ifBlank { "mieru-${node.id.take(6)}" }
        val bindingsRaw = node.mieruPortBindings.split(',')
            .map { it.trim() }
            .filter { it.isNotBlank() }

        val portBindingsJson = buildJsonArray {
            if (bindingsRaw.isNotEmpty()) {
                for (b in bindingsRaw) {
                    val pSpec = b.substringBefore('/').trim()
                    val proto = b.substringAfter('/', node.mieruTransport).trim().uppercase().ifBlank { "TCP" }
                    add(buildJsonObject {
                        if (pSpec.contains('-')) {
                            put("portRange", JsonPrimitive(pSpec))
                        } else {
                            put("port", JsonPrimitive(pSpec.toIntOrNull() ?: node.port))
                        }
                        put("protocol", JsonPrimitive(proto))
                    })
                }
            } else {
                add(buildJsonObject {
                    put("port", JsonPrimitive(node.port))
                    put("protocol", JsonPrimitive(node.mieruTransport.uppercase().ifBlank { "TCP" }))
                })
            }
        }

        val root = buildJsonObject {
            put("activeProfile", JsonPrimitive(profileName))
            put("rpcPort", JsonPrimitive(rpcPort))
            put("socks5Port", JsonPrimitive(socksPort))
            put("loggingLevel", JsonPrimitive("WARN"))
            put("profiles", buildJsonArray {
                add(buildJsonObject {
                    put("profileName", JsonPrimitive(profileName))
                    put("user", buildJsonObject {
                        put("name", JsonPrimitive(node.username))
                        put("password", JsonPrimitive(node.password))
                    })
                    put("servers", buildJsonArray {
                        add(buildJsonObject {
                            if (!resolvedIp.isNullOrBlank()) {
                                put("ipAddress", JsonPrimitive(resolvedIp))
                            } else if (isIpLiteral(node.server)) {
                                put("ipAddress", JsonPrimitive(node.server.trim().removePrefix("[").removeSuffix("]")))
                            } else {
                                put("domainName", JsonPrimitive(node.server.trim()))
                            }
                            put("portBindings", portBindingsJson)
                        })
                    })
                    put("mtu", JsonPrimitive(node.mieruMtu.coerceIn(1280, 1500)))
                    put("multiplexing", buildJsonObject {
                        put("level", JsonPrimitive(node.mieruMultiplexing.ifBlank { "MULTIPLEXING_LOW" }))
                    })
                    put("handshakeMode", JsonPrimitive(node.mieruHandshakeMode.ifBlank { "HANDSHAKE_NO_WAIT" }))
                })
            })
        }
        return prettyJson.encodeToString(JsonObject.serializer(), root)
    }

    private fun isLocalPortListening(port: Int): Boolean {
        return runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", port), 80)
                true
            }
        }.getOrDefault(false)
    }

    private fun destroyInstance(inst: RunningMieruInstance) {
        runCatching { inst.process.destroy() }
        runCatching { inst.process.destroyForcibly() }
        runCatching { inst.configFile.delete() }
    }

    private fun Process.isAliveSafe(): Boolean = runCatching {
        exitValue()
        false
    }.getOrDefault(true)

    private fun isIpLiteral(host: String): Boolean {
        val h = host.trim().removePrefix("[").removeSuffix("]")
        if (h.isEmpty()) return false
        if (h.contains(':')) return true
        val parts = h.split('.')
        return parts.size == 4 && parts.all { p -> p.toIntOrNull() in 0..255 }
    }
}
