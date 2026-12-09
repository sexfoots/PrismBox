package dev.prismbox.android.core

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.prismbox.android.data.AppRepository
import dev.prismbox.android.model.ProxyNode
import dev.prismbox.android.model.RoutingMode
import dev.prismbox.android.model.ServiceMode
import dev.prismbox.android.service.PrismProxyService
import dev.prismbox.android.service.PrismTileService
import dev.prismbox.android.service.PrismVpnService
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LogIterator
import io.nekohasekai.libbox.OutboundGroupIterator
import io.nekohasekai.libbox.OutboundGroupItemIterator
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class CoreRunState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING,
    ERROR
}

data class KernelLogLine(
    val timestamp: String,
    val level: String,
    val message: String
)

data class ActiveConnectionItem(
    val id: String,
    val network: String,
    val destination: String,
    val outbound: String,
    val protocol: String
)

data class RuntimeTelemetry(
    val runState: CoreRunState = CoreRunState.STOPPED,
    val activeNodeId: String = "",
    val activeNodeName: String = "",
    val activeServiceMode: ServiceMode = ServiceMode.VPN_TUN,
    val activeTunStack: String = "",
    val lastError: String = "",
    val startedAtMs: Long = 0L,
    val uplinkSpeed: Long = 0L,
    val downlinkSpeed: Long = 0L,
    val uplinkTotal: Long = 0L,
    val downlinkTotal: Long = 0L,
    val memoryBytes: Long = 0L,
    val goroutines: Int = 0,
    val connectionsIn: Int = 0,
    val connectionsOut: Int = 0,
    val realDelayMs: Int = ProxyNode.LATENCY_UNTESTED,
    val compiledConfigPreview: String = ""
)

object CoreController {

    const val ACTION_START = "dev.prismbox.android.action.START"
    const val ACTION_STOP = "dev.prismbox.android.action.STOP"

    private const val MAX_LOG_LINES = 400
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var repository: AppRepository? = null

    @Volatile
    private var commandServer: CommandServer? = null

    @Volatile
    private var commandClient: CommandClient? = null

    @Volatile
    private var currentCompiled: CompiledBoxConfig? = null

    @Volatile
    private var offlineProbeServer: CommandServer? = null

    private val offlineProbeMutex = Mutex()

    private val liveConnMap = ConcurrentHashMap<String, ActiveConnectionItem>()

    private val _telemetry = MutableStateFlow(RuntimeTelemetry())
    val telemetry: StateFlow<RuntimeTelemetry> = _telemetry.asStateFlow()

    private val _logs = MutableStateFlow<List<KernelLogLine>>(emptyList())
    val logs: StateFlow<List<KernelLogLine>> = _logs.asStateFlow()

    private val _connections = MutableStateFlow<List<ActiveConnectionItem>>(emptyList())
    val connections: StateFlow<List<ActiveConnectionItem>> = _connections.asStateFlow()

    fun bindRepository(repo: AppRepository) {
        repository = repo
    }

    fun startCoreService(context: Context) {
        val store = repository?.store?.value ?: return
        val selected = store.nodes.firstOrNull { it.id == store.selectedNodeId }
            ?: store.nodes.firstOrNull()
        if (selected == null) {
            _telemetry.update {
                it.copy(runState = CoreRunState.ERROR, lastError = "请先添加或导入至少一个代理节点")
            }
            return
        }

        val targetClass = when (store.settings.serviceMode) {
            ServiceMode.VPN_TUN -> PrismVpnService::class.java
            ServiceMode.PROXY_ONLY -> PrismProxyService::class.java
        }
        val intent = Intent(context, targetClass).apply { action = ACTION_START }
        ContextCompat.startForegroundService(context, intent)
    }

    fun stopCoreService(context: Context) {
        val mode = _telemetry.value.activeServiceMode
        val targetClass = when (mode) {
            ServiceMode.VPN_TUN -> PrismVpnService::class.java
            ServiceMode.PROXY_ONLY -> PrismProxyService::class.java
        }
        runCatching {
            context.startService(Intent(context, targetClass).apply { action = ACTION_STOP })
        }.onFailure {
            shutdownKernelInternal()
        }
    }

    fun launchKernelInService(
        context: Context,
        serviceMode: ServiceMode,
        platformInterface: PlatformInterface,
        onStatusNotificationUpdate: (upSpeed: Long, downSpeed: Long, nodeName: String) -> Unit,
        onFatalStop: () -> Unit
    ) {
        val repo = repository ?: return
        val snapshot = repo.store.value
        val node = snapshot.nodes.firstOrNull { it.id == snapshot.selectedNodeId }
            ?: snapshot.nodes.firstOrNull()
        if (node == null) {
            _telemetry.update { it.copy(runState = CoreRunState.ERROR, lastError = "未找到可用节点") }
            onFatalStop()
            return
        }

        _telemetry.update {
            it.copy(
                runState = CoreRunState.STARTING,
                activeNodeId = node.id,
                activeNodeName = node.name,
                activeServiceMode = serviceMode,
                lastError = "",
                realDelayMs = ProxyNode.LATENCY_UNTESTED
            )
        }

        scope.launch {
            try {
                abortOfflineProbeServer()

                val env = EmulatorDetector.detect()
                val emulatorActive = EmulatorDetector.isEmulatorModeActive(snapshot.settings, env)
                val stack = EmulatorDetector.resolveEffectiveTunStack(snapshot.settings, env)
                val sessionMieruNodes = snapshot.nodes.filter {
                    it.protocol == dev.prismbox.android.model.ProtocolType.MIERU &&
                        (it.groupId == node.groupId || it.id == node.id || it.id == node.detourNodeId)
                }
                val mieruPorts = MieruSidecarManager.ensureSidecarsForSession(context, sessionMieruNodes)
                val compiled = SingBoxConfigBuilder.build(
                    selectedNode = node,
                    allNodes = snapshot.nodes,
                    settings = snapshot.settings.copy(serviceMode = serviceMode),
                    emulatorActive = emulatorActive,
                    effectiveTunStack = stack,
                    appPackageName = context.packageName,
                    allocateProbePorts = true,
                    mieruLocalPorts = mieruPorts
                )

                // Pre-validate with official libbox config verifier before touching TUN
                Libbox.checkConfig(compiled.configJson)
                currentCompiled = compiled

                appendAppLog(
                    "INFO",
                    "启动 sing-box ${Libbox.version()} | 模式=${serviceMode.label} | 栈=$stack | 模拟器兼容=$emulatorActive"
                )

                val serverHandler = object : CommandServerHandler {
                    override fun serviceReload() {
                        reloadActiveService(context)
                    }

                    override fun serviceStop() {
                        shutdownKernelInternal()
                        onFatalStop()
                    }

                    override fun getSystemProxyStatus(): SystemProxyStatus {
                        return SystemProxyStatus().apply {
                            available = true
                            enabled = false
                        }
                    }

                    override fun setSystemProxyEnabled(isEnabled: Boolean) {}

                    override fun writeDebugMessage(message: String?) {
                        if (!message.isNullOrBlank()) {
                            appendAppLog("DEBUG", message)
                        }
                    }

                    override fun connectSSHAgent(): Int = -1

                    override fun triggerNativeCrash() {}
                }

                // Tear down any stale instance cleanly
                runCatching { commandClient?.disconnect() }
                runCatching { commandServer?.closeService() }
                runCatching { commandServer?.close() }

                val server = Libbox.newCommandServer(serverHandler, platformInterface)
                server.start()
                server.startOrReloadService(compiled.configJson, OverrideOptions())
                commandServer = server

                connectCommandClient(onStatusNotificationUpdate)

                _telemetry.update {
                    it.copy(
                        runState = CoreRunState.RUNNING,
                        activeNodeId = node.id,
                        activeNodeName = node.name,
                        activeServiceMode = serviceMode,
                        activeTunStack = stack,
                        startedAtMs = System.currentTimeMillis(),
                        compiledConfigPreview = compiled.configJson,
                        lastError = ""
                    )
                }
                PrismTileService.requestTileSync(context)
                appendAppLog("INFO", "代理隧道已就绪，当前节点: ${node.name} (Mixed 端口: ${snapshot.settings.mixedPort})")
            } catch (e: Throwable) {
                val msg = e.message ?: e.javaClass.simpleName
                appendAppLog("ERROR", "启动内核失败: $msg")
                _telemetry.update {
                    it.copy(runState = CoreRunState.ERROR, lastError = msg)
                }
                shutdownKernelInternal()
                PrismTileService.requestTileSync(context)
                onFatalStop()
            }
        }
    }

    private fun connectCommandClient(
        onStatusNotificationUpdate: (upSpeed: Long, downSpeed: Long, nodeName: String) -> Unit
    ) {
        runCatching {
            val options = CommandClientOptions().apply {
                statusInterval = 1_000_000_000L // 1 second in Go time.Duration nanoseconds
                addCommand(Libbox.CommandStatus)
                addCommand(Libbox.CommandLog)
                addCommand(Libbox.CommandGroup)
                addCommand(Libbox.CommandConnections)
            }
            val handler = object : CommandClientHandler {
                override fun connected() {
                    appendAppLog("INFO", "已连接 CommandServer 实时遥测总线")
                }

                override fun disconnected(message: String?) {
                    if (!message.isNullOrBlank() && _telemetry.value.runState == CoreRunState.RUNNING) {
                        appendAppLog("WARN", "遥测总线断开: $message")
                    }
                }

                override fun clearLogs() {
                    _logs.value = emptyList()
                }

                override fun setDefaultLogLevel(level: Int) {}

                override fun writeLogs(messageList: LogIterator?) {
                    if (messageList == null) return
                    val incoming = mutableListOf<KernelLogLine>()
                    while (messageList.hasNext()) {
                        val entry = messageList.next() ?: continue
                        val lvl = when (entry.level) {
                            0, 1, 2 -> "ERROR"
                            3 -> "WARN"
                            4 -> "INFO"
                            else -> "DEBUG"
                        }
                        incoming += KernelLogLine(nowTimeStr(), lvl, entry.message.orEmpty())
                    }
                    if (incoming.isNotEmpty()) {
                        _logs.update { prev -> (prev + incoming).takeLast(MAX_LOG_LINES) }
                    }
                }

                override fun writeStatus(message: StatusMessage?) {
                    if (message == null) return
                    _telemetry.update { cur ->
                        cur.copy(
                            memoryBytes = message.memory,
                            goroutines = message.goroutines,
                            connectionsIn = message.connectionsIn,
                            connectionsOut = message.connectionsOut,
                            uplinkSpeed = message.uplink,
                            downlinkSpeed = message.downlink,
                            uplinkTotal = message.uplinkTotal,
                            downlinkTotal = message.downlinkTotal
                        )
                    }
                    onStatusNotificationUpdate(
                        message.uplink,
                        message.downlink,
                        _telemetry.value.activeNodeName
                    )
                }

                override fun writeGroups(groups: OutboundGroupIterator?) {
                    if (groups == null) return
                    val compiled = currentCompiled ?: return
                    val delays = HashMap<String, Int>()
                    while (groups.hasNext()) {
                        val g = groups.next() ?: continue
                        val items = g.items ?: continue
                        while (items.hasNext()) {
                            val item = items.next() ?: continue
                            if (item.urlTestDelay > 0) {
                                delays[item.tag] = item.urlTestDelay
                            }
                        }
                    }
                    if (delays.isNotEmpty()) {
                        repository?.updateNodeLatenciesByTag(compiled.tagToNodeId, delays)
                    }
                }

                override fun writeOutbounds(outbounds: OutboundGroupItemIterator?) {
                    if (outbounds == null) return
                    val compiled = currentCompiled ?: return
                    val delays = HashMap<String, Int>()
                    while (outbounds.hasNext()) {
                        val item = outbounds.next() ?: continue
                        if (item.urlTestDelay > 0) {
                            delays[item.tag] = item.urlTestDelay
                        }
                    }
                    if (delays.isNotEmpty()) {
                        repository?.updateNodeLatenciesByTag(compiled.tagToNodeId, delays)
                    }
                }

                override fun initializeClashMode(modeList: StringIterator?, currentMode: String?) {}

                override fun updateClashMode(newMode: String?) {}

                override fun writeConnectionEvents(events: ConnectionEvents?) {
                    if (events == null) return
                    if (events.reset) {
                        liveConnMap.clear()
                    }
                    val iter = events.iterator() ?: return
                    while (iter.hasNext()) {
                        val ev = iter.next() ?: continue
                        if (ev.closedAt > 0L || ev.type.toLong() == Libbox.ConnectionEventClosed) {
                            liveConnMap.remove(ev.id)
                        } else {
                            val c = ev.connection
                            if (c != null) {
                                liveConnMap[ev.id] = ActiveConnectionItem(
                                    id = ev.id,
                                    network = c.network.uppercase(),
                                    destination = c.displayDestination().ifBlank { c.domain.ifBlank { c.destination } },
                                    outbound = c.fromOutbound.ifBlank { "proxy" },
                                    protocol = c.protocol
                                )
                            }
                        }
                    }
                    _connections.value = liveConnMap.values.take(150)
                }
            }
            val client = Libbox.newCommandClient(handler, options)
            client.connect()
            commandClient = client
        }.onFailure { err ->
            appendAppLog("WARN", "连接遥测客户端异常: ${err.message}")
        }
    }

    fun hotSwitchOrSelectNode(context: Context, node: ProxyNode) {
        repository?.selectNode(node.id)
        if (_telemetry.value.runState != CoreRunState.RUNNING) return

        val compiled = currentCompiled
        val targetTag = compiled?.nodeIdToTag?.get(node.id)
        if (targetTag != null && commandClient != null) {
            scope.launch {
                runCatching {
                    commandClient?.selectOutbound("proxy", targetTag)
                    _telemetry.update {
                        it.copy(
                            activeNodeId = node.id,
                            activeNodeName = node.name,
                            realDelayMs = ProxyNode.LATENCY_UNTESTED
                        )
                    }
                    appendAppLog("INFO", "无缝热切节点 -> ${node.name}")
                }.onFailure {
                    reloadActiveService(context)
                }
            }
        } else {
            reloadActiveService(context)
        }
    }

    fun reloadActiveService(context: Context) {
        if (_telemetry.value.runState != CoreRunState.RUNNING) return
        val repo = repository ?: return
        val server = commandServer ?: return
        val snapshot = repo.store.value
        val node = snapshot.nodes.firstOrNull { it.id == snapshot.selectedNodeId } ?: return

        scope.launch {
            runCatching {
                val env = EmulatorDetector.detect()
                val emulatorActive = EmulatorDetector.isEmulatorModeActive(snapshot.settings, env)
                val stack = EmulatorDetector.resolveEffectiveTunStack(snapshot.settings, env)
                val sessionMieruNodes = snapshot.nodes.filter {
                    it.protocol == dev.prismbox.android.model.ProtocolType.MIERU &&
                        (it.groupId == node.groupId || it.id == node.id || it.id == node.detourNodeId)
                }
                val mieruPorts = MieruSidecarManager.ensureSidecarsForSession(context, sessionMieruNodes)
                val compiled = SingBoxConfigBuilder.build(
                    selectedNode = node,
                    allNodes = snapshot.nodes,
                    settings = snapshot.settings.copy(serviceMode = _telemetry.value.activeServiceMode),
                    emulatorActive = emulatorActive,
                    effectiveTunStack = stack,
                    appPackageName = context.packageName,
                    allocateProbePorts = true,
                    mieruLocalPorts = mieruPorts
                )
                Libbox.checkConfig(compiled.configJson)
                server.startOrReloadService(compiled.configJson, OverrideOptions())
                currentCompiled = compiled
                _telemetry.update {
                    it.copy(
                        activeNodeId = node.id,
                        activeNodeName = node.name,
                        activeTunStack = stack,
                        compiledConfigPreview = compiled.configJson,
                        realDelayMs = ProxyNode.LATENCY_UNTESTED
                    )
                }
                appendAppLog("INFO", "已热重载内核配置，当前节点: ${node.name}")
            }.onFailure { err ->
                appendAppLog("ERROR", "热重载配置失败: ${err.message}")
            }
        }
    }

    fun setRoutingModeLive(mode: RoutingMode) {
        repository?.updateSettings { it.copy(routingMode = mode) }
        if (_telemetry.value.runState == CoreRunState.RUNNING) {
            scope.launch {
                runCatching {
                    commandClient?.setClashMode(mode.clashModeName)
                    appendAppLog("INFO", "已切换分流模式 -> ${mode.label} (${mode.clashModeName})")
                }
            }
        }
    }

    fun triggerKernelGroupUrlTest() {
        if (_telemetry.value.runState != CoreRunState.RUNNING) return
        scope.launch {
            runCatching {
                commandClient?.urlTest("proxy")
                appendAppLog("INFO", "已触发 sing-box 内核并发真连接 URLTest")
            }
        }
    }

    suspend fun measureActiveRealDelay(): Int {
        val repo = repository ?: return ProxyNode.LATENCY_TIMEOUT
        val settings = repo.store.value.settings
        _telemetry.update { it.copy(realDelayMs = ProxyNode.LATENCY_TESTING) }
        val ms = LatencyTester.measureActiveProxyRealDelay(
            mixedPort = settings.mixedPort,
            testUrl = settings.urlTestUrl
        )
        _telemetry.update { it.copy(realDelayMs = ms) }
        val activeId = _telemetry.value.activeNodeId
        if (activeId.isNotBlank() && ms > 0) {
            repo.updateNodeLatency(activeId, ms)
        }
        return ms
    }

    /**
     * Full-protocol True Proxy RTT batch tester supporting Hysteria2, TUIC, WireGuard, VLESS-Reality,
     * VMess, Trojan, Shadowsocks-2022, AnyTLS, Naive, SOCKS5, and HTTP both when VPN is ON and when VPN is OFF.
     */
    suspend fun runGroupRealLatencyTest(
        context: Context,
        groupNodes: List<ProxyNode>,
        onEachResult: (nodeId: String, latencyMs: Int) -> Unit
    ) = withContext(Dispatchers.IO) {
        val repo = repository ?: return@withContext
        val storeSnapshot = repo.store.value
        val settings = storeSnapshot.settings
        val testUrl = settings.urlTestUrl.ifBlank { LatencyTester.DEFAULT_HTTP_204_URL }

        if (_telemetry.value.runState == CoreRunState.RUNNING) {
            var compiled = currentCompiled
            // If user switched to another group tab whose nodes don't have probe ports yet, reload with probe ports
            if (compiled == null || groupNodes.any { it.id !in compiled.nodeIdToProbePort && it.protocol != dev.prismbox.android.model.ProtocolType.CUSTOM_JSON }.and(compiled.nodeIdToProbePort.isEmpty())) {
                val activeNode = storeSnapshot.nodes.firstOrNull { it.id == _telemetry.value.activeNodeId }
                    ?: storeSnapshot.nodes.firstOrNull()
                val server = commandServer
                if (activeNode != null && server != null) {
                    runCatching {
                        val env = EmulatorDetector.detect()
                        val emu = EmulatorDetector.isEmulatorModeActive(settings, env)
                        val stack = EmulatorDetector.resolveEffectiveTunStack(settings, env)
                        val rebuilt = SingBoxConfigBuilder.build(
                            selectedNode = activeNode,
                            allNodes = storeSnapshot.nodes,
                            settings = settings.copy(serviceMode = _telemetry.value.activeServiceMode),
                            emulatorActive = emu,
                            effectiveTunStack = stack,
                            appPackageName = context.packageName,
                            allocateProbePorts = true
                        )
                        server.startOrReloadService(rebuilt.configJson, OverrideOptions())
                        currentCompiled = rebuilt
                        compiled = rebuilt
                        delay(80)
                    }
                }
            }

            val finalCompiled = compiled
            val semaphore = Semaphore(6)
            val failedOnline = java.util.concurrent.CopyOnWriteArrayList<ProxyNode>()
            coroutineScope {
                groupNodes.map { node ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            val probePort = finalCompiled?.nodeIdToProbePort?.get(node.id)
                            val ms = when {
                                node.protocol == dev.prismbox.android.model.ProtocolType.MIERU -> {
                                    MieruSidecarManager.probeSingleMieruNode(context, node, testUrl, 5500)
                                }
                                probePort != null -> LatencyTester.measureActiveProxyRealDelay(
                                    mixedPort = probePort,
                                    testUrl = testUrl,
                                    timeoutMs = 5500
                                )
                                finalCompiled?.nodeIdToTag?.containsKey(node.id) == true -> {
                                    val tag = finalCompiled.nodeIdToTag.getValue(node.id)
                                    queryClashApiNodeDelay(settings.clashApiPort, tag, testUrl, 5500)
                                }
                                node.id == _telemetry.value.activeNodeId -> {
                                    LatencyTester.measureActiveProxyRealDelay(settings.mixedPort, testUrl, 5500)
                                }
                                else -> ProxyNode.LATENCY_TIMEOUT
                            }
                            if (ms > 0) {
                                onEachResult(node.id, ms)
                            } else {
                                failedOnline += node
                            }
                        }
                    }
                }.awaitAll()
            }
            if (failedOnline.isNotEmpty()) {
                val retrySem = Semaphore(2)
                coroutineScope {
                    failedOnline.map { node ->
                        async(Dispatchers.IO) {
                            retrySem.withPermit {
                                val probePort = finalCompiled?.nodeIdToProbePort?.get(node.id)
                                val ms = when {
                                    node.protocol == dev.prismbox.android.model.ProtocolType.MIERU -> {
                                        MieruSidecarManager.probeSingleMieruNode(context, node, testUrl, 6000)
                                    }
                                    probePort != null -> {
                                        LatencyTester.measureActiveProxyRealDelay(probePort, testUrl, 6000)
                                    }
                                    else -> ProxyNode.LATENCY_TIMEOUT
                                }
                                onEachResult(node.id, ms)
                            }
                        }
                    }.awaitAll()
                }
            }
            return@withContext
        }

        // Offline mode: spin up temporary TUN-free multi-port sing-box probe engine in safe chunks of 32 nodes
        offlineProbeMutex.withLock {
            for (chunk in groupNodes.chunked(32)) {
                if (_telemetry.value.runState != CoreRunState.STOPPED && _telemetry.value.runState != CoreRunState.ERROR) {
                    break
                }
                val customJsonNodes = chunk.filter { it.protocol == dev.prismbox.android.model.ProtocolType.CUSTOM_JSON }
                for (cn in customJsonNodes) {
                    onEachResult(cn.id, ProxyNode.LATENCY_UNTESTED)
                }

                // Probe Mieru nodes directly via ephemeral libmieru.so sidecars
                val mieruChunk = chunk.filter { it.protocol == dev.prismbox.android.model.ProtocolType.MIERU }
                if (mieruChunk.isNotEmpty()) {
                    val mSem = Semaphore(4)
                    coroutineScope {
                        mieruChunk.map { mNode ->
                            async(Dispatchers.IO) {
                                mSem.withPermit {
                                    var ms = MieruSidecarManager.probeSingleMieruNode(context, mNode, testUrl, 5500)
                                    if (ms <= 0) {
                                        ms = MieruSidecarManager.probeSingleMieruNode(context, mNode, testUrl, 6000)
                                    }
                                    onEachResult(mNode.id, ms)
                                }
                            }
                        }.awaitAll()
                    }
                }

                val testable = chunk.filter {
                    it.protocol != dev.prismbox.android.model.ProtocolType.CUSTOM_JSON &&
                        it.protocol != dev.prismbox.android.model.ProtocolType.MIERU
                }
                if (testable.isEmpty()) continue

                val probeCompiled = SingBoxConfigBuilder.buildStandaloneBatchProbeConfig(
                    targetNodes = testable,
                    allNodes = storeSnapshot.nodes,
                    directDnsServer = settings.directDnsServer,
                    defaultAllowInsecure = settings.allowInsecureDefault,
                    realityPqCompat = settings.realityPostQuantumCompat
                )
                if (probeCompiled.nodeIdToProbePort.isEmpty()) {
                    for (n in testable) onEachResult(n.id, ProxyNode.LATENCY_TIMEOUT)
                    continue
                }

                val dummyHandler = object : CommandServerHandler {
                    override fun serviceReload() {}
                    override fun serviceStop() {}
                    override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus()
                    override fun setSystemProxyEnabled(isEnabled: Boolean) {}
                    override fun writeDebugMessage(message: String?) {
                        if (!message.isNullOrBlank()) appendAppLog("DEBUG", "[测速] $message")
                    }
                    override fun connectSSHAgent(): Int = -1
                    override fun triggerNativeCrash() {}
                }
                val probePlatform = BoxPlatformInterface(
                    context = context.applicationContext,
                    isVpnMode = false,
                    protectSocket = { true },
                    openTunDevice = { throw UnsupportedOperationException("Probe engine never opens TUN") }
                )

                var server: CommandServer? = null
                try {
                    Libbox.checkConfig(probeCompiled.configJson)
                    server = Libbox.newCommandServer(dummyHandler, probePlatform)
                    offlineProbeServer = server
                    server.start()
                    server.startOrReloadService(probeCompiled.configJson, OverrideOptions())
                    delay(120)

                    // Pass 1: Emulator-friendly concurrency (6) to prevent virtual NAT UDP burst packet drops
                    val semaphore = Semaphore(6)
                    val firstPassTimeouts = java.util.concurrent.CopyOnWriteArrayList<ProxyNode>()
                    coroutineScope {
                        testable.map { node ->
                            async(Dispatchers.IO) {
                                semaphore.withPermit {
                                    if (offlineProbeServer == null) return@withPermit
                                    val port = probeCompiled.nodeIdToProbePort[node.id]
                                    val ms = if (port != null) {
                                        LatencyTester.measureActiveProxyRealDelay(
                                            mixedPort = port,
                                            testUrl = testUrl,
                                            timeoutMs = 5500
                                        )
                                    } else {
                                        ProxyNode.LATENCY_TIMEOUT
                                    }
                                    if (ms > 0) {
                                        onEachResult(node.id, ms)
                                    } else {
                                        firstPassTimeouts += node
                                    }
                                }
                            }
                        }.awaitAll()
                    }

                    // Pass 2: Quiet retry (concurrency 2) for nodes that timed out during initial burst
                    if (firstPassTimeouts.isNotEmpty() && offlineProbeServer != null) {
                        val retrySem = Semaphore(2)
                        coroutineScope {
                            firstPassTimeouts.map { node ->
                                async(Dispatchers.IO) {
                                    retrySem.withPermit {
                                        if (offlineProbeServer == null) return@withPermit
                                        val port = probeCompiled.nodeIdToProbePort[node.id]
                                        val ms = if (port != null) {
                                            LatencyTester.measureActiveProxyRealDelay(
                                                mixedPort = port,
                                                testUrl = testUrl,
                                                timeoutMs = 6000
                                            )
                                        } else {
                                            ProxyNode.LATENCY_TIMEOUT
                                        }
                                        onEachResult(node.id, ms)
                                    }
                                }
                            }.awaitAll()
                        }
                    }
                } catch (e: Throwable) {
                    appendAppLog("WARN", "离线内核测速异常: ${e.message}")
                    for (n in testable) {
                        onEachResult(n.id, ProxyNode.LATENCY_TIMEOUT)
                    }
                } finally {
                    offlineProbeServer = null
                    runCatching { server?.closeService() }
                    runCatching { server?.close() }
                }
            }
        }
    }

    private fun abortOfflineProbeServer() {
        val probe = offlineProbeServer ?: return
        offlineProbeServer = null
        runCatching { probe.closeService() }
        runCatching { probe.close() }
    }

    private fun queryClashApiNodeDelay(
        clashPort: Int,
        tag: String,
        testUrl: String,
        timeoutMs: Int
    ): Int {
        return runCatching {
            val encodedTag = URLEncoder.encode(tag, "UTF-8").replace("+", "%20")
            val encodedUrl = URLEncoder.encode(testUrl, "UTF-8")
            val endpoint = "http://127.0.0.1:$clashPort/proxies/$encodedTag/delay?url=$encodedUrl&timeout=$timeoutMs"
            // Warm-up call + second call to strip initial QUIC/DNS cold setup where supported
            httpGetDelayField(endpoint, timeoutMs) ?: return ProxyNode.LATENCY_TIMEOUT
            httpGetDelayField(endpoint, timeoutMs) ?: ProxyNode.LATENCY_TIMEOUT
        }.getOrDefault(ProxyNode.LATENCY_TIMEOUT)
    }

    private fun httpGetDelayField(endpoint: String, timeoutMs: Int): Int? {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            connectTimeout = 2000
            readTimeout = timeoutMs + 1000
            requestMethod = "GET"
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val match = Regex(""""delay"\s*:\s*(\d+)""").find(body)
            match?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
        } finally {
            conn.disconnect()
        }
    }

    fun closeAllActiveConnections() {
        scope.launch {
            runCatching {
                commandClient?.closeConnections()
                liveConnMap.clear()
                _connections.value = emptyList()
                appendAppLog("INFO", "已重置全部活跃连接")
            }
        }
    }

    fun validateConfigText(configJson: String): Result<String> {
        return runCatching {
            val clean = configJson.trim().removePrefix("\uFEFF")
            Libbox.checkConfig(clean)
            val formatted = Libbox.formatConfig(clean)?.value ?: clean
            formatted
        }
    }

    fun previewCurrentCompiledConfig(context: Context): String {
        if (_telemetry.value.compiledConfigPreview.isNotBlank() && _telemetry.value.runState == CoreRunState.RUNNING) {
            return _telemetry.value.compiledConfigPreview
        }
        val snapshot = repository?.store?.value ?: return "{}"
        val node = snapshot.nodes.firstOrNull { it.id == snapshot.selectedNodeId }
            ?: snapshot.nodes.firstOrNull()
            ?: return "{\n  \"message\": \"暂无节点，请先新建或导入节点\"\n}"
        val env = EmulatorDetector.detect()
        val emulatorActive = EmulatorDetector.isEmulatorModeActive(snapshot.settings, env)
        val stack = EmulatorDetector.resolveEffectiveTunStack(snapshot.settings, env)
        return SingBoxConfigBuilder.build(
            selectedNode = node,
            allNodes = snapshot.nodes,
            settings = snapshot.settings,
            emulatorActive = emulatorActive,
            effectiveTunStack = stack,
            appPackageName = context.packageName
        ).configJson
    }

    fun shutdownKernelInternal() {
        _telemetry.update { it.copy(runState = CoreRunState.STOPPING) }
        runCatching { commandClient?.disconnect() }
        commandClient = null
        runCatching { commandServer?.closeService() }
        runCatching { commandServer?.close() }
        commandServer = null
        MieruSidecarManager.stopAll()
        currentCompiled = null
        liveConnMap.clear()
        _connections.value = emptyList()
        _telemetry.update {
            RuntimeTelemetry(
                runState = CoreRunState.STOPPED,
                compiledConfigPreview = it.compiledConfigPreview
            )
        }
        appendAppLog("INFO", "代理核心已安全停止")
    }

    fun clearAppLogs() {
        _logs.value = emptyList()
        scope.launch { runCatching { commandClient?.clearLogs() } }
    }

    fun appendAppLog(level: String, message: String) {
        val line = KernelLogLine(nowTimeStr(), level, message)
        _logs.update { (it + line).takeLast(MAX_LOG_LINES) }
    }

    private fun nowTimeStr(): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
}
