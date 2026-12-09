package dev.prismbox.android.data

import android.content.Context
import dev.prismbox.android.model.AppSettings
import dev.prismbox.android.model.PersistedStore
import dev.prismbox.android.model.ProtocolType
import dev.prismbox.android.model.ProxyNode
import dev.prismbox.android.model.SubscriptionGroup
import dev.prismbox.android.parser.SubscriptionParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class AppRepository(context: Context) {

    private val appContext = context.applicationContext
    private val storeFile = File(appContext.filesDir, "prismbox_store.json")
    private val tempStoreFile = File(appContext.filesDir, "prismbox_store.json.tmp")
    private val writeMutex = Mutex()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val _store = MutableStateFlow(loadInitialStore())
    val store: StateFlow<PersistedStore> = _store.asStateFlow()

    private fun loadInitialStore(): PersistedStore {
        if (!storeFile.exists()) return PersistedStore()
        return runCatching {
            val raw = storeFile.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            val loaded = json.decodeFromString(PersistedStore.serializer(), raw)
            // Migrate legacy default HTTPS 204 URL to HTTP 204 URL to avoid double-TLS handshake inflation
            val migratedSettings = if (loaded.settings.urlTestUrl == "https://www.gstatic.com/generate_204") {
                loaded.settings.copy(urlTestUrl = "http://www.gstatic.com/generate_204")
            } else {
                loaded.settings
            }
            val withGroups = if (loaded.groups.isEmpty()) {
                loaded.copy(
                    groups = listOf(SubscriptionGroup(id = ProxyNode.DEFAULT_GROUP_ID, name = "默认分组")),
                    settings = migratedSettings
                )
            } else {
                loaded.copy(settings = migratedSettings)
            }
            withGroups
        }.getOrDefault(PersistedStore())
    }

    private fun updateAndPersist(transform: (PersistedStore) -> PersistedStore) {
        var snapshot: PersistedStore? = null
        _store.update { current ->
            val next = transform(current)
            snapshot = next
            next
        }
        val toSave = snapshot ?: return
        ioScope.launch {
            writeMutex.withLock {
                runCatching {
                    val encoded = json.encodeToString(PersistedStore.serializer(), toSave)
                    tempStoreFile.writeText(encoded, Charsets.UTF_8)
                    if (!tempStoreFile.renameTo(storeFile)) {
                        storeFile.writeText(encoded, Charsets.UTF_8)
                        tempStoreFile.delete()
                    }
                }
            }
        }
    }

    fun selectGroup(groupId: String) {
        updateAndPersist { it.copy(selectedGroupId = groupId) }
    }

    fun selectNode(nodeId: String) {
        updateAndPersist { it.copy(selectedNodeId = nodeId) }
    }

    fun upsertNode(node: ProxyNode) {
        updateAndPersist { state ->
            val idx = state.nodes.indexOfFirst { it.id == node.id }
            val updatedNodes = if (idx >= 0) {
                state.nodes.toMutableList().apply { this[idx] = node.copy(updatedAt = System.currentTimeMillis()) }
            } else {
                state.nodes + node
            }
            val nextSelected = state.selectedNodeId.ifBlank { node.id }
            state.copy(nodes = updatedNodes, selectedNodeId = nextSelected)
        }
    }

    fun importNodes(rawText: String, targetGroupId: String): Int {
        val parsed = SubscriptionParser.parseSubscriptionContent(rawText, targetGroupId)
        if (parsed.isEmpty()) return 0
        updateAndPersist { state ->
            val updated = state.nodes + parsed
            val selected = if (state.selectedNodeId.isBlank()) parsed.first().id else state.selectedNodeId
            state.copy(nodes = updated, selectedNodeId = selected)
        }
        return parsed.size
    }

    fun deleteNode(nodeId: String) {
        updateAndPersist { state ->
            val remaining = state.nodes.filterNot { it.id == nodeId }
            val nextSelected = if (state.selectedNodeId == nodeId) {
                remaining.firstOrNull { it.groupId == state.selectedGroupId }?.id
                    ?: remaining.firstOrNull()?.id.orEmpty()
            } else {
                state.selectedNodeId
            }
            state.copy(nodes = remaining, selectedNodeId = nextSelected)
        }
    }

    fun duplicateNode(node: ProxyNode) {
        val copy = node.copy(
            id = java.util.UUID.randomUUID().toString(),
            name = "${node.name} (副本)",
            latencyMs = ProxyNode.LATENCY_UNTESTED,
            updatedAt = System.currentTimeMillis()
        )
        upsertNode(copy)
    }

    fun updateNodeLatency(nodeId: String, latencyMs: Int) {
        updateAndPersist { state ->
            state.copy(
                nodes = state.nodes.map { if (it.id == nodeId) it.copy(latencyMs = latencyMs) else it }
            )
        }
    }

    fun updateNodeLatenciesByTag(tagToNodeId: Map<String, String>, delaysByTag: Map<String, Int>) {
        if (delaysByTag.isEmpty()) return
        val delaysById = HashMap<String, Int>()
        for ((tag, delay) in delaysByTag) {
            val id = tagToNodeId[tag] ?: continue
            if (delay > 0) delaysById[id] = delay
        }
        if (delaysById.isEmpty()) return
        updateAndPersist { state ->
            state.copy(
                nodes = state.nodes.map { n ->
                    // Only fill untested nodes from background cold urltest so warm 1-RTT measurements are not overwritten
                    if (n.latencyMs == ProxyNode.LATENCY_UNTESTED) {
                        delaysById[n.id]?.let { n.copy(latencyMs = it) } ?: n
                    } else {
                        n
                    }
                }
            )
        }
    }

    fun sortGroupByLatency(groupId: String) {
        updateAndPersist { state ->
            val inGroup = state.nodes.filter { it.groupId == groupId }.sortedWith(
                compareBy<ProxyNode> {
                    when {
                        it.latencyMs > 0 -> 0
                        it.latencyMs == ProxyNode.LATENCY_UNTESTED -> 1
                        else -> 2
                    }
                }.thenBy { if (it.latencyMs > 0) it.latencyMs else Int.MAX_VALUE }
                    .thenBy { it.name }
            )
            val result = ArrayList<ProxyNode>(state.nodes.size)
            var groupInserted = false
            for (n in state.nodes) {
                if (n.groupId == groupId) {
                    if (!groupInserted) {
                        result.addAll(inGroup)
                        groupInserted = true
                    }
                } else {
                    result.add(n)
                }
            }
            state.copy(nodes = result)
        }
    }

    fun removeUnavailableAndDuplicates(groupId: String): Int {
        var removedCount = 0
        updateAndPersist { state ->
            val seenFingerprints = HashSet<String>()
            val filtered = state.nodes.filter { n ->
                if (n.groupId != groupId) return@filter true
                if (n.latencyMs == ProxyNode.LATENCY_TIMEOUT) {
                    removedCount++
                    return@filter false
                }
                val fp = if (n.protocol == ProtocolType.CUSTOM_JSON) {
                    "json:${n.customConfigJson.hashCode()}"
                } else {
                    "${n.protocol}:${n.server.lowercase()}:${n.port}:${n.uuid}:${n.password}:${n.path}:${n.realityPublicKey}"
                }
                if (!seenFingerprints.add(fp)) {
                    removedCount++
                    false
                } else {
                    true
                }
            }
            val nextSelected = if (filtered.any { it.id == state.selectedNodeId }) {
                state.selectedNodeId
            } else {
                filtered.firstOrNull { it.groupId == groupId }?.id ?: filtered.firstOrNull()?.id.orEmpty()
            }
            state.copy(nodes = filtered, selectedNodeId = nextSelected)
        }
        return removedCount
    }

    fun clearGroupNodes(groupId: String) {
        updateAndPersist { state ->
            val remaining = state.nodes.filterNot { it.groupId == groupId }
            val nextSelected = if (remaining.any { it.id == state.selectedNodeId }) {
                state.selectedNodeId
            } else {
                remaining.firstOrNull()?.id.orEmpty()
            }
            state.copy(nodes = remaining, selectedNodeId = nextSelected)
        }
    }

    fun upsertGroup(group: SubscriptionGroup) {
        updateAndPersist { state ->
            val idx = state.groups.indexOfFirst { it.id == group.id }
            val nextGroups = if (idx >= 0) {
                state.groups.toMutableList().apply { this[idx] = group }
            } else {
                state.groups + group
            }
            state.copy(groups = nextGroups, selectedGroupId = group.id)
        }
    }

    fun deleteGroup(groupId: String) {
        if (groupId == ProxyNode.DEFAULT_GROUP_ID) return
        updateAndPersist { state ->
            val nextGroups = state.groups.filterNot { it.id == groupId }
            val nextNodes = state.nodes.filterNot { it.groupId == groupId }
            val nextSelectedGroup = if (state.selectedGroupId == groupId) {
                ProxyNode.DEFAULT_GROUP_ID
            } else state.selectedGroupId
            val nextSelectedNode = if (nextNodes.any { it.id == state.selectedNodeId }) {
                state.selectedNodeId
            } else nextNodes.firstOrNull()?.id.orEmpty()
            state.copy(
                groups = nextGroups,
                nodes = nextNodes,
                selectedGroupId = nextSelectedGroup,
                selectedNodeId = nextSelectedNode
            )
        }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        updateAndPersist { it.copy(settings = transform(it.settings)) }
    }

    suspend fun refreshSubscription(group: SubscriptionGroup): Result<Int> = withContext(Dispatchers.IO) {
        if (!group.isRemote) {
            return@withContext Result.failure(IllegalArgumentException("本地分组无订阅链接"))
        }
        runCatching {
            val conn = (URL(group.url.trim()).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 20_000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("User-Agent", group.userAgent.ifBlank { "PrismBox/1.0 (sing-box; ClashMeta)" })
                setRequestProperty("Accept", "*/*")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP 状态码异常: $code")
                }
                val userInfoHeader = conn.headerFields.entries
                    .firstOrNull { it.key?.equals("subscription-userinfo", ignoreCase = true) == true }
                    ?.value?.firstOrNull()
                val traffic = SubscriptionParser.parseUserInfoHeader(userInfoHeader)
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val parsedNodes = SubscriptionParser.parseSubscriptionContent(body, group.id)
                if (parsedNodes.isEmpty()) {
                    throw IllegalStateException("订阅返回内容未解析出任何有效节点")
                }

                updateAndPersist { state ->
                    val oldSelectedName = state.nodes.firstOrNull { it.id == state.selectedNodeId }?.name
                    val otherNodes = state.nodes.filterNot { it.groupId == group.id }
                    val updatedNodes = otherNodes + parsedNodes
                    val matchedSelected = parsedNodes.firstOrNull { it.name == oldSelectedName }?.id
                        ?: if (state.selectedNodeId.isBlank() || state.nodes.any { it.id == state.selectedNodeId && it.groupId == group.id }) {
                            parsedNodes.first().id
                        } else state.selectedNodeId

                    val updatedGroup = group.copy(
                        uploadBytes = traffic?.uploadBytes ?: group.uploadBytes,
                        downloadBytes = traffic?.downloadBytes ?: group.downloadBytes,
                        totalBytes = traffic?.totalBytes ?: group.totalBytes,
                        expireEpochSec = traffic?.expireEpochSec ?: group.expireEpochSec,
                        lastUpdatedAt = System.currentTimeMillis()
                    )
                    val nextGroups = state.groups.map { if (it.id == group.id) updatedGroup else it }
                    state.copy(
                        groups = nextGroups,
                        nodes = updatedNodes,
                        selectedNodeId = matchedSelected
                    )
                }
                parsedNodes.size
            } finally {
                conn.disconnect()
            }
        }
    }

    fun exportBackupJson(): String = json.encodeToString(PersistedStore.serializer(), _store.value)

    fun importBackupJson(rawJson: String): Boolean {
        return runCatching {
            val imported = json.decodeFromString(PersistedStore.serializer(), rawJson.trim().removePrefix("\uFEFF"))
            updateAndPersist { imported }
            true
        }.getOrDefault(false)
    }
}
