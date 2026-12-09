package dev.prismbox.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.prismbox.android.core.ActiveConnectionItem
import dev.prismbox.android.core.CoreController
import dev.prismbox.android.core.KernelLogLine

@Composable
fun DiagnosticsScreen(
    logs: List<KernelLogLine>,
    connections: List<ActiveConnectionItem>,
    onClearLogs: () -> Unit,
    onCopyText: (String) -> Unit,
    onCloseAllConnections: () -> Unit
) {
    val context = LocalContext.current
    var tabIndex by remember { mutableIntStateOf(0) }
    var filterKeyword by remember { mutableStateOf("") }

    Column(modifier = Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = tabIndex) {
            Tab(
                selected = tabIndex == 0,
                onClick = { tabIndex = 0 },
                text = { Text("实时日志 (${logs.size})") }
            )
            Tab(
                selected = tabIndex == 1,
                onClick = { tabIndex = 1 },
                text = { Text("活跃连接 (${connections.size})") }
            )
            Tab(
                selected = tabIndex == 2,
                onClick = { tabIndex = 2 },
                text = { Text("内核 JSON 预览") }
            )
        }

        when (tabIndex) {
            0 -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(12.dp)
                ) {
                    OutlinedTextField(
                        value = filterKeyword,
                        onValueChange = { filterKeyword = it },
                        placeholder = { Text("过滤日志关键字") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = {
                        val dump = logs.joinToString("\n") { "[${it.timestamp}] [${it.level}] ${it.message}" }
                        onCopyText(dump)
                    }) { Text("复制") }
                    OutlinedButton(onClick = onClearLogs) { Text("清空") }
                }

                val shownLogs = remember(logs, filterKeyword) {
                    val q = filterKeyword.trim().lowercase()
                    val base = if (q.isEmpty()) logs else logs.filter { it.message.lowercase().contains(q) || it.level.lowercase().contains(q) }
                    base.asReversed()
                }

                LazyColumn(
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(shownLogs) { line ->
                        val lvlColor = when (line.level) {
                            "ERROR" -> Color(0xFFEF4444)
                            "WARN" -> Color(0xFFF59E0B)
                            "INFO" -> Color(0xFF38BDF8)
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Text(
                            text = "${line.timestamp} [${line.level}] ${line.message}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = lvlColor
                        )
                    }
                }
            }

            1 -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth().padding(12.dp)
                ) {
                    Text(
                        text = "当前活跃套接字: ${connections.size}",
                        style = MaterialTheme.typography.titleSmall
                    )
                    OutlinedButton(onClick = onCloseAllConnections) {
                        Text("断开全部连接")
                    }
                }
                LazyColumn(
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(connections, key = { it.id }) { conn ->
                        Card(shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = conn.network,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = conn.destination,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
                                Text(
                                    text = "出站: ${conn.outbound}  ·  嗅探协议: ${conn.protocol.ifBlank { "raw" }}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            2 -> {
                val previewJson = remember(tabIndex) {
                    CoreController.previewCurrentCompiledConfig(context)
                }
                Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                    ) {
                        Text("Sing-box 1.14 编译产物", style = MaterialTheme.typography.titleSmall)
                        OutlinedButton(onClick = { onCopyText(previewJson) }) {
                            Text("复制完整 JSON")
                        }
                    }
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        Text(
                            text = previewJson,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(12.dp)
                                .verticalScroll(rememberScrollState())
                        )
                    }
                }
            }
        }
    }
}
