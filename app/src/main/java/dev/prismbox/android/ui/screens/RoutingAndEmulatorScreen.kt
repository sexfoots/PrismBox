package dev.prismbox.android.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.prismbox.android.core.DeviceEnvironmentReport
import dev.prismbox.android.model.AppSettings
import dev.prismbox.android.model.CustomRouteRule
import dev.prismbox.android.model.DnsMode
import dev.prismbox.android.model.EmulatorCompatMode
import dev.prismbox.android.model.PerAppMode
import dev.prismbox.android.model.RuleActionType
import dev.prismbox.android.model.RuleMatchType
import dev.prismbox.android.model.ServiceMode
import dev.prismbox.android.model.TunStackMode
import dev.prismbox.android.ui.InstalledAppItem

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RoutingAndEmulatorScreen(
    settings: AppSettings,
    envReport: DeviceEnvironmentReport,
    installedApps: List<InstalledAppItem>,
    onLoadApps: () -> Unit,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit
) {
    var showPerAppDialog by remember { mutableStateOf(false) }
    var showAddRuleDialog by remember { mutableStateOf(false) }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        item {
            Text("路由分流与模拟器调优", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }

        // 1. Service Mode & Ports
        item {
            Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("核心工作模式", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    ServiceMode.entries.forEach { mode ->
                        FilterChip(
                            selected = settings.serviceMode == mode,
                            onClick = { onUpdateSettings { it.copy(serviceMode = mode) } },
                            label = { Text(mode.label) }
                        )
                    }
                    Text(
                        text = settings.serviceMode.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = settings.mixedPort.toString(),
                            onValueChange = { v ->
                                v.toIntOrNull()?.let { p -> onUpdateSettings { it.copy(mixedPort = p) } }
                            },
                            label = { Text("本地 Mixed 端口 (HTTP+SOCKS5)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = settings.mtu.toString(),
                            onValueChange = { v ->
                                v.toIntOrNull()?.let { m -> onUpdateSettings { it.copy(mtu = m) } }
                            },
                            label = { Text("TUN MTU") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                    }

                    SettingToggleRow(
                        title = "允许局域网 / 宿主机连接 (0.0.0.0:${settings.mixedPort})",
                        subtitle = "开启后宿主机 Windows 或同局域网设备可直接把代理指向该端口",
                        checked = settings.allowLan,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(allowLan = v) } }
                    )
                }
            }
        }

        // 2. Android Emulator Engine Card
        item {
            Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("安卓手机 & 模拟器兼容引擎", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "当前识别: ${envReport.summaryText()} | 支持指令集: ${envReport.supportedAbis.joinToString()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )

                    Text("模拟器兼容策略", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        EmulatorCompatMode.entries.forEach { m ->
                            FilterChip(
                                selected = settings.emulatorCompatMode == m,
                                onClick = { onUpdateSettings { it.copy(emulatorCompatMode = m) } },
                                label = { Text(m.label) }
                            )
                        }
                    }

                    Text("TUN TCP/IP 协议栈", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TunStackMode.entries.forEach { s ->
                            FilterChip(
                                selected = settings.tunStackMode == s,
                                onClick = { onUpdateSettings { it.copy(tunStackMode = s) } },
                                label = { Text(s.label) }
                            )
                        }
                    }

                    SettingToggleRow(
                        title = "保护模拟器宿主机桥接与 ADB 不断连",
                        subtitle = "排除 10.0.2.0/24 与 10.0.3.0/24 虚拟网关并关闭 strict_route",
                        checked = settings.protectEmulatorHostAdb,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(protectEmulatorHostAdb = v) } }
                    )
                }
            }
        }

        // 3. DNS & Split-Tunneling
        item {
            Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("DNS 防污染与基础分流", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    DnsMode.entries.forEach { d ->
                        FilterChip(
                            selected = settings.dnsMode == d,
                            onClick = { onUpdateSettings { it.copy(dnsMode = d) } },
                            label = { Text(d.label) }
                        )
                    }
                    Text(
                        text = settings.dnsMode.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = settings.remoteDnsServer,
                            onValueChange = { v -> onUpdateSettings { it.copy(remoteDnsServer = v.trim()) } },
                            label = { Text("远端代理 DoH 服务器") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = settings.directDnsServer,
                            onValueChange = { v -> onUpdateSettings { it.copy(directDnsServer = v.trim()) } },
                            label = { Text("国内直连 DNS") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    OutlinedTextField(
                        value = settings.urlTestUrl,
                        onValueChange = { v -> onUpdateSettings { it.copy(urlTestUrl = v.trim()) } },
                        label = { Text("真连接测速地址 (推荐使用 HTTP 204 避免二次 TLS 握手虚高)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = settings.urlTestUrl == "http://www.gstatic.com/generate_204",
                            onClick = { onUpdateSettings { it.copy(urlTestUrl = "http://www.gstatic.com/generate_204") } },
                            label = { Text("Google 204 (HTTP 极速)") }
                        )
                        FilterChip(
                            selected = settings.urlTestUrl == "http://cp.cloudflare.com/generate_204",
                            onClick = { onUpdateSettings { it.copy(urlTestUrl = "http://cp.cloudflare.com/generate_204") } },
                            label = { Text("Cloudflare 204 (HTTP)") }
                        )
                        FilterChip(
                            selected = settings.urlTestUrl == "http://captive.apple.com/hotspot-detect.html",
                            onClick = { onUpdateSettings { it.copy(urlTestUrl = "http://captive.apple.com/hotspot-detect.html") } },
                            label = { Text("Apple Captive") }
                        )
                    }

                    SettingToggleRow(
                        title = "默认兼容自签 TLS 证书 (Allow Insecure，不影响 REALITY)",
                        subtitle = "开启后对裸 IP 自建 TUIC / Hysteria2 / Trojan 节点自动放行自签证书，与 v2rayN 一致",
                        checked = settings.allowInsecureDefault,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(allowInsecureDefault = v) } }
                    )
                    SettingToggleRow(
                        title = "REALITY 后量子分片兼容 (防旧版服务端握手 EOF)",
                        subtitle = "将超长双包 MLKEM768 指纹自动映射为单包 Chromium Edge 指纹，通吃新老 REALITY 服务端",
                        checked = settings.realityPostQuantumCompat,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(realityPostQuantumCompat = v) } }
                    )
                    SettingToggleRow(
                        title = "兼容适配局域网与中国大陆常见域名/IP",
                        subtitle = "国内应用与网段直连不消耗节点流量，境外流量自动走代理",
                        checked = settings.bypassLanAndChina,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(bypassLanAndChina = v) } }
                    )
                    SettingToggleRow(
                        title = "拦截常见广告与追踪域名",
                        subtitle = "在路由层直接阻断广告 SDK 请求",
                        checked = settings.blockAds,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(blockAds = v) } }
                    )
                    SettingToggleRow(
                        title = "启用 IPv6 虚拟网卡与解析",
                        subtitle = "如节点或本地网络不支持 IPv6 建议保持关闭防降速",
                        checked = settings.enableIpv6,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(enableIpv6 = v) } }
                    )
                    SettingToggleRow(
                        title = "系统开机自动启动代理",
                        subtitle = "设备或模拟器重启后自动恢复上次连接",
                        checked = settings.autoStartOnBoot,
                        onCheckedChange = { v -> onUpdateSettings { it.copy(autoStartOnBoot = v) } }
                    )
                }
            }
        }

        // 4. Per-App Proxy
        item {
            Card(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("分应用代理 (Per-App Proxy)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        PerAppMode.entries.forEach { m ->
                            FilterChip(
                                selected = settings.perAppMode == m,
                                onClick = { onUpdateSettings { it.copy(perAppMode = m) } },
                                label = { Text(m.label) }
                            )
                        }
                    }
                    OutlinedButton(onClick = {
                        onLoadApps()
                        showPerAppDialog = true
                    }) {
                        Icon(Icons.Default.Apps, contentDescription = null)
                        Text("选择应用 (已勾选 ${settings.perAppPackages.size} 个应用)")
                    }
                }
            }
        }

        // 5. Custom Route Rules
        item {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("自定义路由规则 (${settings.customRules.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                OutlinedButton(onClick = { showAddRuleDialog = true }) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Text("添加规则")
                }
            }
        }

        items(settings.customRules, key = { it.id }) { rule ->
            Card(shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(12.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${rule.name.ifBlank { rule.matchType.label }} · [${rule.action.label}]",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "${rule.matchType.label}: ${rule.value}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = rule.enabled,
                        onCheckedChange = { enabled ->
                            onUpdateSettings { st ->
                                st.copy(customRules = st.customRules.map { if (it.id == rule.id) it.copy(enabled = enabled) else it })
                            }
                        }
                    )
                    IconButton(onClick = {
                        onUpdateSettings { st ->
                            st.copy(customRules = st.customRules.filterNot { it.id == rule.id })
                        }
                    }) {
                        Icon(Icons.Default.DeleteOutline, contentDescription = "删除规则")
                    }
                }
            }
        }
    }

    if (showPerAppDialog) {
        PerAppSelectorDialog(
            apps = installedApps,
            selectedPackages = settings.perAppPackages,
            onTogglePackage = { pkg ->
                onUpdateSettings { st ->
                    val next = if (pkg in st.perAppPackages) st.perAppPackages - pkg else st.perAppPackages + pkg
                    st.copy(perAppPackages = next)
                }
            },
            onDismiss = { showPerAppDialog = false }
        )
    }

    if (showAddRuleDialog) {
        AddCustomRuleDialog(
            onDismiss = { showAddRuleDialog = false },
            onAdd = { newRule ->
                showAddRuleDialog = false
                onUpdateSettings { st -> st.copy(customRules = listOf(newRule) + st.customRules) }
            }
        )
    }
}

@Composable
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun PerAppSelectorDialog(
    apps: List<InstalledAppItem>,
    selectedPackages: Set<String>,
    onTogglePackage: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var search by remember { mutableStateOf("") }
    var showSystem by remember { mutableStateOf(false) }

    val filtered = remember(apps, search, showSystem) {
        val q = search.trim().lowercase()
        apps.filter { app ->
            (showSystem || !app.isSystemApp) &&
                (q.isEmpty() || app.appName.lowercase().contains(q) || app.packageName.lowercase().contains(q))
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("分应用代理列表 (${selectedPackages.size} 已选)") },
        text = {
            Column(modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp)) {
                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("搜索应用名称或包名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                ) {
                    Text("显示系统应用", style = MaterialTheme.typography.bodySmall)
                    Switch(checked = showSystem, onCheckedChange = { showSystem = it })
                }
                LazyColumn(modifier = Modifier.weight(1f)) {
                    items(filtered, key = { it.packageName }) { app ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        ) {
                            Checkbox(
                                checked = app.packageName in selectedPackages,
                                onCheckedChange = { onTogglePackage(app.packageName) }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(app.appName, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    app.packageName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) { Text("完成") }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddCustomRuleDialog(
    onDismiss: () -> Unit,
    onAdd: (CustomRouteRule) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var matchType by remember { mutableStateOf(RuleMatchType.DOMAIN_SUFFIX) }
    var action by remember { mutableStateOf(RuleActionType.PROXY) }
    var value by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加自定义分流规则") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("规则名称 (可选)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("匹配类型", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RuleMatchType.entries.forEach { t ->
                        FilterChip(
                            selected = matchType == t,
                            onClick = { matchType = t },
                            label = { Text(t.label) }
                        )
                    }
                }
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text("匹配内容 (多个用英文逗号分隔)") },
                    placeholder = { Text(matchType.placeholder) },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("执行动作", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RuleActionType.entries.forEach { a ->
                        FilterChip(
                            selected = action == a,
                            onClick = { action = a },
                            label = { Text(a.label) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onAdd(CustomRouteRule(name = name, matchType = matchType, value = value, action = action))
                },
                enabled = value.isNotBlank()
            ) {
                Text("添加")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
