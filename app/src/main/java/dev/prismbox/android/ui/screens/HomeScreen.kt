package dev.prismbox.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.prismbox.android.core.CoreRunState
import dev.prismbox.android.core.DeviceEnvironmentReport
import dev.prismbox.android.core.RuntimeTelemetry
import dev.prismbox.android.model.PersistedStore
import dev.prismbox.android.model.ProtocolType
import dev.prismbox.android.model.ProxyNode
import dev.prismbox.android.model.RoutingMode
import dev.prismbox.android.ui.dialogs.NodeEditorDialog
import dev.prismbox.android.ui.dialogs.QrShareDialog
import dev.prismbox.android.util.FormatUtils

@Composable
fun HomeScreen(
    store: PersistedStore,
    telemetry: RuntimeTelemetry,
    envReport: DeviceEnvironmentReport,
    kernelVersion: String,
    isBatchTesting: Boolean,
    isUpdatingSubs: Boolean,
    onToggleConnection: () -> Unit,
    onSelectGroup: (String) -> Unit,
    onSelectNode: (ProxyNode) -> Unit,
    onSwitchRoutingMode: (RoutingMode) -> Unit,
    onTestGroupLatency: () -> Unit,
    onTestRealUrlDelay: () -> Unit,
    onSortByLatency: () -> Unit,
    onCleanInvalidNodes: () -> Unit,
    onImportClipboard: () -> Unit,
    onImportRawText: (String) -> Unit,
    onRefreshCurrentGroup: () -> Unit,
    onSaveNode: (ProxyNode) -> Unit,
    onDeleteNode: (ProxyNode) -> Unit,
    onDuplicateNode: (ProxyNode) -> Unit,
    onCopyShareLink: (ProxyNode) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var editingNode by remember { mutableStateOf<ProxyNode?>(null) }
    var qrNode by remember { mutableStateOf<ProxyNode?>(null) }
    var showManualImportDialog by remember { mutableStateOf(false) }
    var overflowExpanded by remember { mutableStateOf(false) }

    val selectedGroup = store.groups.firstOrNull { it.id == store.selectedGroupId } ?: store.groups.first()
    val filteredNodes = remember(store.nodes, selectedGroup.id, searchQuery) {
        val q = searchQuery.trim().lowercase()
        store.nodes.filter { n ->
            n.groupId == selectedGroup.id &&
                (q.isEmpty() || n.name.lowercase().contains(q) || n.server.lowercase().contains(q) || n.protocol.displayName.lowercase().contains(q))
        }
    }

    val isRunning = telemetry.runState == CoreRunState.RUNNING || telemetry.runState == CoreRunState.STARTING

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Dashboard Header Card
            DashboardStatusCard(
                store = store,
                telemetry = telemetry,
                envReport = envReport,
                kernelVersion = kernelVersion,
                onSwitchRoutingMode = onSwitchRoutingMode,
                onTestRealUrlDelay = onTestRealUrlDelay
            )

            if (isBatchTesting || isUpdatingSubs) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            // Group Tabs
            val selectedTabIndex = store.groups.indexOfFirst { it.id == selectedGroup.id }.coerceAtLeast(0)
            ScrollableTabRow(
                selectedTabIndex = selectedTabIndex,
                edgePadding = 12.dp,
                containerColor = Color.Transparent
            ) {
                store.groups.forEach { group ->
                    val count = store.nodes.count { it.groupId == group.id }
                    Tab(
                        selected = group.id == selectedGroup.id,
                        onClick = { onSelectGroup(group.id) },
                        text = {
                            Text(
                                text = "${group.name} ($count)",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    )
                }
            }

            // Subscription quota bar if current group has traffic headers
            if (selectedGroup.totalBytes > 0L) {
                val ratio = (selectedGroup.usedBytes.toFloat() / selectedGroup.totalBytes.toFloat()).coerceIn(0f, 1f)
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "已用 ${FormatUtils.formatBytes(selectedGroup.usedBytes)} / ${FormatUtils.formatBytes(selectedGroup.totalBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "到期: ${FormatUtils.formatEpochDate(selectedGroup.expireEpochSec)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(3.dp))
                    LinearProgressIndicator(
                        progress = { ratio },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // Search & Quick Action Toolbar
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("搜索节点 / 协议 / 域名") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )

                IconButton(onClick = onImportClipboard) {
                    Icon(Icons.Default.ContentPaste, contentDescription = "剪贴板导入")
                }

                IconButton(onClick = {
                    editingNode = ProxyNode(groupId = selectedGroup.id)
                }) {
                    Icon(Icons.Default.Add, contentDescription = "新建节点")
                }

                IconButton(onClick = onTestGroupLatency) {
                    Icon(Icons.Default.Bolt, contentDescription = "批量测速")
                }

                Box {
                    IconButton(onClick = { overflowExpanded = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "更多操作")
                    }
                    DropdownMenu(
                        expanded = overflowExpanded,
                        onDismissRequest = { overflowExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("粘贴文本 / 链接 / Clash 配置导入") },
                            leadingIcon = { Icon(Icons.Default.ContentPaste, null) },
                            onClick = {
                                overflowExpanded = false
                                showManualImportDialog = true
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("按延迟从低到高排序") },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.Sort, null) },
                            onClick = {
                                overflowExpanded = false
                                onSortByLatency()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("清理超时与重复节点") },
                            leadingIcon = { Icon(Icons.Default.CleaningServices, null) },
                            onClick = {
                                overflowExpanded = false
                                onCleanInvalidNodes()
                            }
                        )
                        if (selectedGroup.isRemote) {
                            DropdownMenuItem(
                                text = { Text("立即更新当前订阅分组") },
                                leadingIcon = { Icon(Icons.Default.Refresh, null) },
                                onClick = {
                                    overflowExpanded = false
                                    onRefreshCurrentGroup()
                                }
                            )
                        }
                    }
                }
            }

            if (filteredNodes.isEmpty()) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp)
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "当前分组暂无节点",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "支持一键导入 vless / vmess / trojan / ss2022 / hysteria2 / tuic / wireguard / anytls / naive 分享链接、Base64 订阅、Clash YAML 与 Sing-box JSON",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = onImportClipboard) {
                                Text("从剪贴板导入")
                            }
                            AssistChip(
                                onClick = { editingNode = ProxyNode(groupId = selectedGroup.id) },
                                label = { Text("手动新建节点") }
                            )
                        }
                    }
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(filteredNodes, key = { it.id }) { node ->
                        val isSelected = node.id == store.selectedNodeId
                        NodeItemCard(
                            node = node,
                            isSelected = isSelected,
                            isRunningActive = isRunning && telemetry.activeNodeId == node.id,
                            onClick = { onSelectNode(node) },
                            onEdit = { editingNode = node },
                            onQrShare = { qrNode = node },
                            onCopyLink = { onCopyShareLink(node) },
                            onDuplicate = { onDuplicateNode(node) },
                            onDelete = { onDeleteNode(node) }
                        )
                    }
                }
            }
        }

        // Floating Connect / Disconnect Button
        ExtendedFloatingActionButton(
            onClick = onToggleConnection,
            containerColor = if (isRunning) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
            contentColor = if (isRunning) Color(0xFF022C22) else MaterialTheme.colorScheme.onPrimary,
            icon = {
                Icon(
                    imageVector = if (isRunning) Icons.Default.Stop else Icons.Default.PlayArrow,
                    contentDescription = null
                )
            },
            text = {
                Text(
                    text = when (telemetry.runState) {
                        CoreRunState.STARTING -> "正在连接…"
                        CoreRunState.RUNNING -> "断开代理"
                        CoreRunState.STOPPING -> "正在断开…"
                        else -> "启动代理"
                    },
                    fontWeight = FontWeight.Bold
                )
            },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(18.dp)
        )
    }

    editingNode?.let { target ->
        NodeEditorDialog(
            initialNode = target,
            availableRelayNodes = store.nodes.filter { it.protocol != ProtocolType.CUSTOM_JSON },
            onDismiss = { editingNode = null },
            onSave = { updated ->
                onSaveNode(updated)
                editingNode = null
            }
        )
    }

    qrNode?.let { target ->
        QrShareDialog(
            node = target,
            onCopyLink = { onCopyShareLink(target) },
            onDismiss = { qrNode = null }
        )
    }

    if (showManualImportDialog) {
        ManualImportTextDialog(
            onDismiss = { showManualImportDialog = false },
            onConfirm = { text ->
                showManualImportDialog = false
                onImportRawText(text)
            }
        )
    }
}

@Composable
private fun DashboardStatusCard(
    store: PersistedStore,
    telemetry: RuntimeTelemetry,
    envReport: DeviceEnvironmentReport,
    kernelVersion: String,
    onSwitchRoutingMode: (RoutingMode) -> Unit,
    onTestRealUrlDelay: () -> Unit
) {
    val running = telemetry.runState == CoreRunState.RUNNING
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
        ),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .background(
                                color = when (telemetry.runState) {
                                    CoreRunState.RUNNING -> Color(0xFF10B981)
                                    CoreRunState.STARTING, CoreRunState.STOPPING -> Color(0xFFF59E0B)
                                    CoreRunState.ERROR -> Color(0xFFEF4444)
                                    CoreRunState.STOPPED -> Color(0xFF64748B)
                                },
                                shape = CircleShape
                            )
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (running) "已连接 · ${telemetry.activeNodeName}" else "PrismBox · sing-box $kernelVersion",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Text(
                        text = if (envReport.isEmulator) "模拟器 · ${envReport.primaryAbi}" else envReport.primaryAbi,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }

            if (telemetry.lastError.isNotBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "错误: ${telemetry.lastError}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column {
                    Text(
                        text = "↑ ${FormatUtils.formatSpeed(telemetry.uplinkSpeed)}   ↓ ${FormatUtils.formatSpeed(telemetry.downlinkSpeed)}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium
                    )
                    Text(
                        text = "累计 ↑ ${FormatUtils.formatBytes(telemetry.uplinkTotal)} · ↓ ${FormatUtils.formatBytes(telemetry.downlinkTotal)} · 内存 ${FormatUtils.formatBytes(telemetry.memoryBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                TextButton(onClick = onTestRealUrlDelay) {
                    val delayLabel = when {
                        telemetry.realDelayMs == ProxyNode.LATENCY_TESTING -> "测速中…"
                        telemetry.realDelayMs > 0 -> "真延迟 ${telemetry.realDelayMs} ms"
                        telemetry.realDelayMs == ProxyNode.LATENCY_TIMEOUT -> "超时 (点按重测)"
                        else -> "测真延迟"
                    }
                    Text(delayLabel, style = MaterialTheme.typography.labelMedium)
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                RoutingMode.entries.forEach { mode ->
                    FilterChip(
                        selected = store.settings.routingMode == mode,
                        onClick = { onSwitchRoutingMode(mode) },
                        label = { Text(mode.label, style = MaterialTheme.typography.labelSmall) }
                    )
                }
            }
        }
    }
}

@Composable
private fun NodeItemCard(
    node: ProxyNode,
    isSelected: Boolean,
    isRunningActive: Boolean,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onQrShare: () -> Unit,
    onCopyLink: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }

    val border = when {
        isRunningActive -> BorderStroke(1.8.dp, MaterialTheme.colorScheme.tertiary)
        isSelected -> BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
        else -> null
    }

    Card(
        shape = RoundedCornerShape(12.dp),
        border = border,
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected)
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
            else
                MaterialTheme.colorScheme.surface
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        color = protocolBadgeColor(node.protocol),
                        shape = RoundedCornerShape(5.dp)
                    ) {
                        Text(
                            text = node.badgeLabel(),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = node.name,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = node.summarySubtitle(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            // Latency Pill
            val (latencyStr, latencyColor) = when {
                node.latencyMs == ProxyNode.LATENCY_TESTING -> "测速…" to MaterialTheme.colorScheme.secondary
                node.latencyMs == ProxyNode.LATENCY_TIMEOUT -> "超时" to MaterialTheme.colorScheme.error
                node.latencyMs in 1..180 -> "${node.latencyMs} ms" to Color(0xFF10B981)
                node.latencyMs in 181..400 -> "${node.latencyMs} ms" to Color(0xFFF59E0B)
                node.latencyMs > 400 -> "${node.latencyMs} ms" to Color(0xFFEF4444)
                else -> "" to MaterialTheme.colorScheme.onSurfaceVariant
            }
            if (latencyStr.isNotEmpty()) {
                Text(
                    text = latencyStr,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = FontFamily.Monospace,
                    color = latencyColor,
                    fontWeight = FontWeight.SemiBold
                )
            }

            IconButton(onClick = onEdit) {
                Icon(Icons.Default.Edit, contentDescription = "编辑", modifier = Modifier.size(19.dp))
            }

            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "节点菜单", modifier = Modifier.size(19.dp))
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false }
                ) {
                    DropdownMenuItem(
                        text = { Text("二维码分享") },
                        leadingIcon = { Icon(Icons.Default.QrCode2, null) },
                        onClick = {
                            menuOpen = false
                            onQrShare()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("复制节点链接") },
                        leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                        onClick = {
                            menuOpen = false
                            onCopyLink()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("克隆副本") },
                        leadingIcon = { Icon(Icons.Default.Add, null) },
                        onClick = {
                            menuOpen = false
                            onDuplicate()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text("删除节点") },
                        leadingIcon = { Icon(Icons.Default.DeleteOutline, null) },
                        onClick = {
                            menuOpen = false
                            onDelete()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ManualImportTextDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var rawText by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("批量导入节点 / 订阅 / 配置") },
        text = {
            OutlinedTextField(
                value = rawText,
                onValueChange = { rawText = it },
                placeholder = {
                    Text("粘贴多行节点分享链接、Base64 订阅文本、远程 https:// 订阅 URL、WireGuard .conf、Clash YAML 或 Sing-box JSON")
                },
                minLines = 6,
                maxLines = 12,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(rawText) },
                enabled = rawText.isNotBlank()
            ) {
                Text("解析并导入")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

private fun protocolBadgeColor(protocol: ProtocolType): Color = when (protocol) {
    ProtocolType.VLESS -> Color(0xFF0284C7)
    ProtocolType.VMESS -> Color(0xFF7C3AED)
    ProtocolType.TROJAN -> Color(0xFFDB2777)
    ProtocolType.SHADOWSOCKS -> Color(0xFF059669)
    ProtocolType.HYSTERIA2, ProtocolType.HYSTERIA -> Color(0xFFEA580C)
    ProtocolType.TUIC -> Color(0xFF0D9488)
    ProtocolType.WIREGUARD -> Color(0xFFDC2626)
    ProtocolType.ANYTLS -> Color(0xFF4F46E5)
    ProtocolType.MIERU -> Color(0xFF9333EA)
    ProtocolType.NAIVE -> Color(0xFF2563EB)
    ProtocolType.SOCKS, ProtocolType.HTTP -> Color(0xFF475569)
    ProtocolType.CUSTOM_JSON -> Color(0xFF334155)
}
