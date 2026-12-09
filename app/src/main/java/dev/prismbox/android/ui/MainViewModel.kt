package dev.prismbox.android.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.prismbox.android.PrismBoxApp
import dev.prismbox.android.core.CoreController
import dev.prismbox.android.core.CoreRunState
import dev.prismbox.android.core.DeviceEnvironmentReport
import dev.prismbox.android.core.EmulatorDetector
import dev.prismbox.android.core.LatencyTester
import dev.prismbox.android.model.AppSettings
import dev.prismbox.android.model.ProxyNode
import dev.prismbox.android.model.RoutingMode
import dev.prismbox.android.model.SubscriptionGroup
import dev.prismbox.android.parser.ProtocolUriCodec
import io.nekohasekai.libbox.Libbox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class InstalledAppItem(
    val packageName: String,
    val appName: String,
    val uid: Int,
    val isSystemApp: Boolean
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val repo = (application as PrismBoxApp).repository

    val store = repo.store
    val telemetry = CoreController.telemetry
    val logs = CoreController.logs
    val connections = CoreController.connections

    val environmentReport: DeviceEnvironmentReport = EmulatorDetector.detect()
    val kernelVersion: String = runCatching { Libbox.version() }.getOrDefault("1.14.7")

    private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastEvents: SharedFlow<String> = _toastEvents.asSharedFlow()

    private val _isBatchTesting = MutableStateFlow(false)
    val isBatchTesting: StateFlow<Boolean> = _isBatchTesting.asStateFlow()

    private val _isUpdatingSubs = MutableStateFlow(false)
    val isUpdatingSubs: StateFlow<Boolean> = _isUpdatingSubs.asStateFlow()

    private val _installedApps = MutableStateFlow<List<InstalledAppItem>>(emptyList())
    val installedApps: StateFlow<List<InstalledAppItem>> = _installedApps.asStateFlow()

    fun emitMessage(msg: String) {
        _toastEvents.tryEmit(msg)
    }

    fun selectGroup(groupId: String) = repo.selectGroup(groupId)

    fun clickNode(context: Context, node: ProxyNode) {
        CoreController.hotSwitchOrSelectNode(context, node)
    }

    fun saveNode(context: Context, node: ProxyNode) {
        repo.upsertNode(node)
        if (telemetry.value.runState == CoreRunState.RUNNING && telemetry.value.activeNodeId == node.id) {
            CoreController.reloadActiveService(context)
        }
        emitMessage("已保存节点: ${node.name}")
    }

    fun deleteNode(node: ProxyNode) {
        repo.deleteNode(node.id)
        emitMessage("已删除: ${node.name}")
    }

    fun duplicateNode(node: ProxyNode) {
        repo.duplicateNode(node)
        emitMessage("已创建节点副本")
    }

    fun copyNodeShareLink(context: Context, node: ProxyNode) {
        val link = ProtocolUriCodec.exportLink(node)
        copyToClipboard(context, "PrismBox Node", link)
        emitMessage("已复制分享链接到剪贴板")
    }

    fun importFromClipboard(context: Context) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        val raw = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty().trim()
        if (raw.isBlank()) {
            emitMessage("剪贴板为空")
            return
        }
        importRawTextOrUrl(raw)
    }

    fun importRawTextOrUrl(raw: String) {
        val text = raw.trim()
        if ((text.startsWith("http://", true) || text.startsWith("https://", true)) &&
            !text.contains('\n') &&
            ProtocolUriCodec.parseSingleLink(text) == null
        ) {
            val host = runCatching { java.net.URL(text).host }.getOrDefault("远程订阅")
            val newGroup = SubscriptionGroup(name = "订阅 $host", url = text)
            repo.upsertGroup(newGroup)
            refreshSubscriptionGroup(newGroup)
            return
        }

        val targetGroupId = store.value.selectedGroupId
        val count = repo.importNodes(text, targetGroupId)
        if (count > 0) {
            emitMessage("成功导入 $count 个节点")
        } else {
            emitMessage("未识别出有效节点链接、Clash YAML 或 Sing-box 配置")
        }
    }

    fun handleDeepLinkUrl(uriString: String) {
        if (uriString.isBlank()) return
        // Handle sing-box://import-remote-profile?url=... or clash://install-config?url=... or v2rayng://install-config?url=...
        val query = uriString.substringAfter('?', "")
        var extractedSubUrl = ""
        var extractedName = ""
        for (part in query.split('&')) {
            val kv = part.split('=', limit = 2)
            if (kv.size == 2) {
                val k = kv[0].lowercase()
                val v = runCatching { java.net.URLDecoder.decode(kv[1], "UTF-8") }.getOrDefault(kv[1])
                if (k == "url") extractedSubUrl = v
                if (k == "name") extractedName = v
            }
        }
        if (extractedSubUrl.startsWith("http://", true) || extractedSubUrl.startsWith("https://", true)) {
            val name = extractedName.ifBlank {
                uriString.substringAfter('#', "").let {
                    runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
                }.ifBlank { "导入订阅" }
            }
            val group = SubscriptionGroup(name = name, url = extractedSubUrl)
            repo.upsertGroup(group)
            refreshSubscriptionGroup(group)
        } else {
            importRawTextOrUrl(uriString)
        }
    }

    fun testCurrentGroupLatency() {
        if (_isBatchTesting.value) return
        val state = store.value
        val groupNodes = state.nodes.filter { it.groupId == state.selectedGroupId }
        if (groupNodes.isEmpty()) {
            emitMessage("当前分组没有节点")
            return
        }

        val appCtx = getApplication<Application>()
        viewModelScope.launch {
            _isBatchTesting.value = true
            try {
                for (n in groupNodes) {
                    repo.updateNodeLatency(n.id, ProxyNode.LATENCY_TESTING)
                }
                CoreController.runGroupRealLatencyTest(appCtx, groupNodes) { id, ms ->
                    repo.updateNodeLatency(id, ms)
                }
                val alive = store.value.nodes.count { it.groupId == state.selectedGroupId && it.latencyMs > 0 }
                emitMessage("全协议真连接测速完成: $alive / ${groupNodes.size} 节点可用")
            } finally {
                _isBatchTesting.value = false
            }
        }
    }

    fun testActiveRealUrlDelay() {
        if (telemetry.value.runState != CoreRunState.RUNNING) {
            emitMessage("请先启动连接后再测试端到端真延迟")
            return
        }
        viewModelScope.launch {
            val ms = CoreController.measureActiveRealDelay()
            if (ms > 0) {
                emitMessage("真连接 HTTP 204 延迟: ${ms} ms")
            } else {
                emitMessage("真连接测试超时，请检查节点配置或路由")
            }
        }
    }

    fun sortCurrentGroupByLatency() {
        repo.sortGroupByLatency(store.value.selectedGroupId)
        emitMessage("已按延迟从低到高排序")
    }

    fun cleanUnavailableAndDuplicateNodes() {
        val removed = repo.removeUnavailableAndDuplicates(store.value.selectedGroupId)
        emitMessage("已清理 $removed 个超时或重复节点")
    }

    fun saveSubscriptionGroup(group: SubscriptionGroup, fetchImmediately: Boolean) {
        repo.upsertGroup(group)
        if (fetchImmediately && group.isRemote) {
            refreshSubscriptionGroup(group)
        } else {
            emitMessage("已保存分组: ${group.name}")
        }
    }

    fun deleteSubscriptionGroup(groupId: String) {
        repo.deleteGroup(groupId)
        emitMessage("已删除分组")
    }

    fun refreshSubscriptionGroup(group: SubscriptionGroup) {
        if (!group.isRemote) {
            emitMessage("本地分组没有远程订阅 URL")
            return
        }
        viewModelScope.launch {
            _isUpdatingSubs.value = true
            try {
                val res = repo.refreshSubscription(group)
                res.onSuccess { count ->
                    emitMessage("「${group.name}」更新成功，共 $count 个节点")
                }.onFailure { err ->
                    emitMessage("更新「${group.name}」失败: ${err.message}")
                }
            } finally {
                _isUpdatingSubs.value = false
            }
        }
    }

    fun refreshAllRemoteSubscriptions() {
        val remotes = store.value.groups.filter { it.isRemote }
        if (remotes.isEmpty()) {
            emitMessage("暂无远程订阅分组")
            return
        }
        viewModelScope.launch {
            _isUpdatingSubs.value = true
            var totalUpdated = 0
            try {
                for (g in remotes) {
                    repo.refreshSubscription(g).onSuccess { totalUpdated += it }
                }
                emitMessage("全部订阅更新完成，共刷新 $totalUpdated 个节点")
            } finally {
                _isUpdatingSubs.value = false
            }
        }
    }

    fun updateSettings(context: Context, reloadIfRunning: Boolean = true, transform: (AppSettings) -> AppSettings) {
        repo.updateSettings(transform)
        if (reloadIfRunning && telemetry.value.runState == CoreRunState.RUNNING) {
            CoreController.reloadActiveService(context)
        }
    }

    fun switchRoutingMode(mode: RoutingMode) {
        CoreController.setRoutingModeLive(mode)
    }

    fun loadInstalledAppsIfNeeded(context: Context, force: Boolean = false) {
        if (_installedApps.value.isNotEmpty() && !force) return
        viewModelScope.launch(Dispatchers.IO) {
            val pm = context.packageManager
            val rawApps = runCatching {
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
            }.getOrDefault(emptyList())
            val myPkg = context.packageName
            val items = rawApps
                .asSequence()
                .filter { it.packageName != myPkg }
                .map { info ->
                    val label = runCatching { pm.getApplicationLabel(info).toString() }
                        .getOrDefault(info.packageName)
                    val isSys = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                        (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                    InstalledAppItem(
                        packageName = info.packageName,
                        appName = label,
                        uid = info.uid,
                        isSystemApp = isSys
                    )
                }
                .sortedWith(compareBy<InstalledAppItem> { it.isSystemApp }.thenBy { it.appName.lowercase() })
                .toList()
            withContext(Dispatchers.Main) {
                _installedApps.value = items
            }
        }
    }

    fun copyToClipboard(context: Context, label: String, content: String) {
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText(label, content))
    }
}
