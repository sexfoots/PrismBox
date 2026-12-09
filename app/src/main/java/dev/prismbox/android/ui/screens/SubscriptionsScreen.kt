package dev.prismbox.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.prismbox.android.model.PersistedStore
import dev.prismbox.android.model.ProxyNode
import dev.prismbox.android.model.SubscriptionGroup
import dev.prismbox.android.util.FormatUtils

@Composable
fun SubscriptionsScreen(
    store: PersistedStore,
    isUpdating: Boolean,
    onSaveGroup: (SubscriptionGroup, Boolean) -> Unit,
    onDeleteGroup: (String) -> Unit,
    onRefreshGroup: (SubscriptionGroup) -> Unit,
    onRefreshAll: () -> Unit,
    onExportBackup: () -> Unit,
    onImportBackup: (String) -> Unit
) {
    var editingGroup by remember { mutableStateOf<SubscriptionGroup?>(null) }
    var showRestoreDialog by remember { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            Column {
                Text("订阅与分组管理", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    "兼容 Base64、Clash Meta YAML、Sing-box JSON 与 SIP008 订阅源",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Button(onClick = { editingGroup = SubscriptionGroup(name = "") }) {
                Icon(Icons.Default.Add, contentDescription = null)
                Text("新增订阅")
            }
        }

        if (isUpdating) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
        ) {
            OutlinedButton(onClick = onRefreshAll) {
                Icon(Icons.Default.Refresh, contentDescription = null)
                Text("一键更新全部订阅")
            }
            OutlinedButton(onClick = onExportBackup) {
                Text("复制全量备份")
            }
            OutlinedButton(onClick = { showRestoreDialog = true }) {
                Text("恢复备份")
            }
        }

        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            items(store.groups, key = { it.id }) { group ->
                val nodeCount = store.nodes.count { it.groupId == group.id }
                Card(
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${group.name} ($nodeCount 节点)",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = if (group.isRemote) group.url else "本地自建分组",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Row {
                                if (group.isRemote) {
                                    IconButton(onClick = { onRefreshGroup(group) }) {
                                        Icon(Icons.Default.Refresh, contentDescription = "更新订阅")
                                    }
                                }
                                IconButton(onClick = { editingGroup = group }) {
                                    Icon(Icons.Default.Edit, contentDescription = "编辑分组")
                                }
                                if (group.id != ProxyNode.DEFAULT_GROUP_ID) {
                                    IconButton(onClick = { onDeleteGroup(group.id) }) {
                                        Icon(Icons.Default.DeleteOutline, contentDescription = "删除分组")
                                    }
                                }
                            }
                        }

                        if (group.totalBytes > 0L) {
                            Spacer(modifier = Modifier.height(8.dp))
                            val progress = (group.usedBytes.toFloat() / group.totalBytes.toFloat()).coerceIn(0f, 1f)
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "已用 ${FormatUtils.formatBytes(group.usedBytes)} / 总计 ${FormatUtils.formatBytes(group.totalBytes)} · 到期 ${FormatUtils.formatEpochDate(group.expireEpochSec)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }

    editingGroup?.let { initial ->
        SubscriptionEditDialog(
            group = initial,
            onDismiss = { editingGroup = null },
            onConfirm = { saved, fetchNow ->
                editingGroup = null
                onSaveGroup(saved, fetchNow)
            }
        )
    }

    if (showRestoreDialog) {
        var jsonInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showRestoreDialog = false },
            title = { Text("粘贴备份 JSON 恢复") },
            text = {
                OutlinedTextField(
                    value = jsonInput,
                    onValueChange = { jsonInput = it },
                    placeholder = { Text("粘贴 PrismBox 备份 JSON 内容") },
                    minLines = 6,
                    maxLines = 12,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showRestoreDialog = false
                        onImportBackup(jsonInput)
                    },
                    enabled = jsonInput.isNotBlank()
                ) { Text("恢复") }
            },
            dismissButton = {
                TextButton(onClick = { showRestoreDialog = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun SubscriptionEditDialog(
    group: SubscriptionGroup,
    onDismiss: () -> Unit,
    onConfirm: (SubscriptionGroup, Boolean) -> Unit
) {
    var name by remember(group.id) { mutableStateOf(group.name) }
    var url by remember(group.id) { mutableStateOf(group.url) }
    var ua by remember(group.id) { mutableStateOf(group.userAgent) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (group.name.isBlank()) "添加订阅 / 分组" else "编辑订阅分组") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("分组名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it.trim() },
                    label = { Text("订阅链接 URL (留空则为纯本地分组)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = ua,
                    onValueChange = { ua = it },
                    label = { Text("请求 User-Agent (决定机场返回协议格式)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = ua.contains("sing-box"),
                        onClick = { ua = "SFA/1.14.7 (sing-box 1.14.7; ClashMeta)" },
                        label = { Text("sing-box UA") }
                    )
                    FilterChip(
                        selected = ua.startsWith("clash.meta", true),
                        onClick = { ua = "clash.meta/v1.18.0" },
                        label = { Text("ClashMeta UA") }
                    )
                    FilterChip(
                        selected = ua.startsWith("v2rayNG", true),
                        onClick = { ua = "v2rayNG/1.9.0" },
                        label = { Text("v2rayNG UA") }
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val finalName = name.ifBlank { "订阅分组" }
                    val updated = group.copy(name = finalName, url = url, userAgent = ua)
                    onConfirm(updated, updated.isRemote)
                }
            ) {
                Text(if (url.startsWith("http")) "保存并拉取" else "保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
