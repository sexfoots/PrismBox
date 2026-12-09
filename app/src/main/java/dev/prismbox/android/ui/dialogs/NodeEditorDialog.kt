package dev.prismbox.android.ui.dialogs

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.prismbox.android.core.CoreController
import dev.prismbox.android.model.ProtocolType
import dev.prismbox.android.model.ProxyNode
import dev.prismbox.android.model.TransportType
import dev.prismbox.android.parser.ProtocolUriCodec
import dev.prismbox.android.util.FormatUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun NodeEditorDialog(
    initialNode: ProxyNode,
    availableRelayNodes: List<ProxyNode>,
    onDismiss: () -> Unit,
    onSave: (ProxyNode) -> Unit
) {
    var draft by remember(initialNode.id) { mutableStateOf(initialNode) }
    var portText by remember(initialNode.id) { mutableStateOf(initialNode.port.toString()) }
    var checkResultMsg by remember { mutableStateOf("") }
    var protoExpanded by remember { mutableStateOf(false) }
    var detourExpanded by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑代理节点 (${draft.protocol.displayName})") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 500.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Protocol selector
                ExposedDropdownMenuBox(
                    expanded = protoExpanded,
                    onExpandedChange = { protoExpanded = !protoExpanded }
                ) {
                    OutlinedTextField(
                        value = draft.protocol.displayName,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("代理协议") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = protoExpanded) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    )
                    ExposedDropdownMenu(
                        expanded = protoExpanded,
                        onDismissRequest = { protoExpanded = false }
                    ) {
                        ProtocolType.entries.forEach { proto ->
                            DropdownMenuItem(
                                text = { Text(proto.displayName) },
                                onClick = {
                                    protoExpanded = false
                                    portText = proto.defaultPort.toString()
                                    draft = draft.copy(
                                        protocol = proto,
                                        port = proto.defaultPort,
                                        tlsEnabled = proto.defaultTls
                                    )
                                }
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = draft.name,
                    onValueChange = { draft = draft.copy(name = it) },
                    label = { Text("节点名称 / 备注") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                if (draft.protocol == ProtocolType.CUSTOM_JSON) {
                    OutlinedTextField(
                        value = draft.customConfigJson,
                        onValueChange = { draft = draft.copy(customConfigJson = it) },
                        label = { Text("Sing-box 完整配置或单 Outbound JSON") },
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        minLines = 8,
                        maxLines = 14,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            CoreController.validateConfigText(draft.customConfigJson)
                                .onSuccess { formatted ->
                                    draft = draft.copy(customConfigJson = formatted)
                                    checkResultMsg = "校验通过，JSON 已自动格式化"
                                }
                                .onFailure { err ->
                                    checkResultMsg = "语法错误: ${err.message}"
                                }
                        }) {
                            Text("libbox 语法校验与格式化")
                        }
                    }
                    if (checkResultMsg.isNotBlank()) {
                        Text(
                            text = checkResultMsg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (checkResultMsg.startsWith("校验通过"))
                                MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error
                        )
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = draft.server,
                            onValueChange = { draft = draft.copy(server = it.trim()) },
                            label = { Text("服务器域名 / IP") },
                            singleLine = true,
                            modifier = Modifier.weight(2f)
                        )
                        OutlinedTextField(
                            value = portText,
                            onValueChange = {
                                portText = it.filter { ch -> ch.isDigit() }
                                portText.toIntOrNull()?.let { p -> draft = draft.copy(port = p) }
                            },
                            label = { Text("端口") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // Protocol-specific credentials
                    when (draft.protocol) {
                        ProtocolType.VLESS -> {
                            OutlinedTextField(
                                value = draft.uuid,
                                onValueChange = { draft = draft.copy(uuid = it.trim()) },
                                label = { Text("UUID") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = draft.flow,
                                onValueChange = { draft = draft.copy(flow = it.trim()) },
                                label = { Text("Flow 流控 (如 xtls-rprx-vision，留空不用)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        ProtocolType.VMESS -> {
                            OutlinedTextField(
                                value = draft.uuid,
                                onValueChange = { draft = draft.copy(uuid = it.trim()) },
                                label = { Text("UUID") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = draft.method,
                                onValueChange = { draft = draft.copy(method = it.trim()) },
                                label = { Text("加密方式 (auto / aes-128-gcm / chacha20-poly1305 / zero)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        ProtocolType.TROJAN, ProtocolType.ANYTLS -> {
                            OutlinedTextField(
                                value = draft.password,
                                onValueChange = { draft = draft.copy(password = it) },
                                label = { Text("密码 (Password)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        ProtocolType.SHADOWSOCKS -> {
                            OutlinedTextField(
                                value = draft.method,
                                onValueChange = { draft = draft.copy(method = it.trim()) },
                                label = { Text("加密算法 (如 2022-blake3-aes-128-gcm / aes-256-gcm)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = draft.password,
                                onValueChange = { draft = draft.copy(password = it) },
                                label = { Text("密钥 / 密码") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("UDP over TCP (UoT)")
                                Switch(
                                    checked = draft.udpOverTcp,
                                    onCheckedChange = { draft = draft.copy(udpOverTcp = it) }
                                )
                            }
                        }

                        ProtocolType.HYSTERIA2 -> {
                            OutlinedTextField(
                                value = draft.password,
                                onValueChange = { draft = draft.copy(password = it) },
                                label = { Text("认证密码 (Auth Password)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = draft.serverPorts,
                                onValueChange = { draft = draft.copy(serverPorts = it.trim()) },
                                label = { Text("端口跳跃范围 (可选，如 20000:30000)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = if (draft.upMbps > 0) draft.upMbps.toString() else "",
                                    onValueChange = { draft = draft.copy(upMbps = it.toIntOrNull() ?: 0) },
                                    label = { Text("上行 Mbps (可选)") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = if (draft.downMbps > 0) draft.downMbps.toString() else "",
                                    onValueChange = { draft = draft.copy(downMbps = it.toIntOrNull() ?: 0) },
                                    label = { Text("下行 Mbps (可选)") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = draft.obfsType,
                                    onValueChange = { draft = draft.copy(obfsType = it.trim()) },
                                    label = { Text("混淆类型 (salamander)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = draft.obfsPassword,
                                    onValueChange = { draft = draft.copy(obfsPassword = it) },
                                    label = { Text("混淆密码") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        ProtocolType.TUIC -> {
                            OutlinedTextField(
                                value = draft.uuid,
                                onValueChange = { draft = draft.copy(uuid = it.trim()) },
                                label = { Text("UUID") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = draft.password,
                                onValueChange = { draft = draft.copy(password = it) },
                                label = { Text("密码") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = draft.congestionControl,
                                    onValueChange = { draft = draft.copy(congestionControl = it.trim()) },
                                    label = { Text("拥塞控制 (bbr/cubic)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = draft.udpRelayMode,
                                    onValueChange = { draft = draft.copy(udpRelayMode = it.trim()) },
                                    label = { Text("UDP 模式 (native/quic)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        ProtocolType.WIREGUARD -> {
                            OutlinedTextField(
                                value = draft.wgPrivateKey,
                                onValueChange = { draft = draft.copy(wgPrivateKey = it.trim()) },
                                label = { Text("客户端私钥 (PrivateKey Base64)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = draft.wgPublicKey,
                                onValueChange = { draft = draft.copy(wgPublicKey = it.trim()) },
                                label = { Text("服务端公钥 (Peer PublicKey Base64)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = draft.wgLocalAddresses,
                                onValueChange = { draft = draft.copy(wgLocalAddresses = it.trim()) },
                                label = { Text("隧道内网地址 (如 10.0.0.2/32,fd00::2/128)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = draft.wgReserved,
                                    onValueChange = { draft = draft.copy(wgReserved = it.trim()) },
                                    label = { Text("WARP Reserved (如 1,2,3)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = draft.wgMtu.toString(),
                                    onValueChange = { draft = draft.copy(wgMtu = it.toIntOrNull() ?: 1280) },
                                    label = { Text("MTU") },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        ProtocolType.NAIVE, ProtocolType.SOCKS, ProtocolType.HTTP -> {
                            OutlinedTextField(
                                value = draft.username,
                                onValueChange = { draft = draft.copy(username = it.trim()) },
                                label = { Text("用户名 (可选)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = draft.password,
                                onValueChange = { draft = draft.copy(password = it) },
                                label = { Text("密码 (可选)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        ProtocolType.HYSTERIA -> {
                            OutlinedTextField(
                                value = draft.password,
                                onValueChange = { draft = draft.copy(password = it) },
                                label = { Text("认证串 (auth_str)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        ProtocolType.MIERU -> {
                            OutlinedTextField(
                                value = draft.username,
                                onValueChange = { draft = draft.copy(username = it.trim()) },
                                label = { Text("Mieru 用户名 (User)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = draft.password,
                                onValueChange = { draft = draft.copy(password = it) },
                                label = { Text("Mieru 密码 (Password)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = draft.mieruPortBindings.ifBlank { "${draft.port}/${draft.mieruTransport}" },
                                onValueChange = { raw ->
                                    val firstP = raw.substringBefore('/').substringBefore('-').trim().toIntOrNull()
                                    draft = draft.copy(
                                        mieruPortBindings = raw.trim(),
                                        port = firstP ?: draft.port
                                    )
                                },
                                label = { Text("端口绑定 (如 45487/TCP 或 2000-2010/UDP)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("TCP", "UDP").forEach { proto ->
                                    FilterChip(
                                        selected = draft.mieruTransport.equals(proto, true),
                                        onClick = {
                                            draft = draft.copy(
                                                mieruTransport = proto,
                                                mieruPortBindings = "${draft.port}/$proto"
                                            )
                                        },
                                        label = { Text(proto) }
                                    )
                                }
                                listOf("HANDSHAKE_NO_WAIT" to "0-RTT 免等待", "HANDSHAKE_STANDARD" to "标准握手").forEach { (mode, label) ->
                                    FilterChip(
                                        selected = draft.mieruHandshakeMode == mode,
                                        onClick = { draft = draft.copy(mieruHandshakeMode = mode) },
                                        label = { Text(label) }
                                    )
                                }
                            }
                        }

                        ProtocolType.CUSTOM_JSON -> Unit
                    }

                    // Transport selection for stream protocols
                    if (draft.protocol in setOf(ProtocolType.VLESS, ProtocolType.VMESS, ProtocolType.TROJAN)) {
                        Text("传输层协议 (Transport)", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TransportType.entries.forEach { t ->
                                FilterChip(
                                    selected = draft.transport == t,
                                    onClick = { draft = draft.copy(transport = t) },
                                    label = { Text(t.wireValue.uppercase()) }
                                )
                            }
                        }
                        if (draft.transport != TransportType.TCP) {
                            OutlinedTextField(
                                value = draft.host,
                                onValueChange = { draft = draft.copy(host = it.trim()) },
                                label = { Text("伪装域名 (Host Header)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            if (draft.transport == TransportType.GRPC) {
                                OutlinedTextField(
                                    value = draft.serviceName,
                                    onValueChange = { draft = draft.copy(serviceName = it.trim()) },
                                    label = { Text("gRPC ServiceName") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                OutlinedTextField(
                                    value = draft.path,
                                    onValueChange = { draft = draft.copy(path = it.trim()) },
                                    label = { Text("路径 (Path，如 /ws?ed=2048)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }

                    // TLS & REALITY settings
                    if (draft.protocol !in setOf(ProtocolType.SHADOWSOCKS, ProtocolType.WIREGUARD, ProtocolType.SOCKS, ProtocolType.MIERU)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("启用 TLS 加密")
                            Switch(
                                checked = draft.tlsEnabled || draft.realityEnabled,
                                onCheckedChange = { draft = draft.copy(tlsEnabled = it) }
                            )
                        }
                        if (draft.tlsEnabled || draft.realityEnabled) {
                            OutlinedTextField(
                                value = draft.sni,
                                onValueChange = { draft = draft.copy(sni = it.trim()) },
                                label = { Text("SNI (Server Name Indication)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(
                                    value = draft.utlsFingerprint,
                                    onValueChange = { draft = draft.copy(utlsFingerprint = it.trim()) },
                                    label = { Text("uTLS 指纹 (chrome/firefox/qq)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedTextField(
                                    value = draft.alpn,
                                    onValueChange = { draft = draft.copy(alpn = it.trim()) },
                                    label = { Text("ALPN (如 h2,http/1.1)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f)
                                )
                            }

                            if (draft.protocol in setOf(ProtocolType.VLESS, ProtocolType.TROJAN, ProtocolType.ANYTLS)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("启用 REALITY 抗审查无证伪装")
                                    Switch(
                                        checked = draft.realityEnabled,
                                        onCheckedChange = {
                                            draft = draft.copy(realityEnabled = it, tlsEnabled = it || draft.tlsEnabled)
                                        }
                                    )
                                }
                                if (draft.realityEnabled) {
                                    OutlinedTextField(
                                        value = draft.realityPublicKey,
                                        onValueChange = { draft = draft.copy(realityPublicKey = it.trim()) },
                                        label = { Text("REALITY 公钥 (PublicKey / pbk)") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedTextField(
                                        value = draft.realityShortId,
                                        onValueChange = { draft = draft.copy(realityShortId = it.trim()) },
                                        label = { Text("REALITY ShortId (sid)") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("跳过证书校验 (Allow Insecure)")
                                Switch(
                                    checked = draft.allowInsecure,
                                    onCheckedChange = { draft = draft.copy(allowInsecure = it) }
                                )
                            }
                        }
                    }

                    // Multiplex + Chain Proxy (Detour)
                    if (draft.protocol in setOf(ProtocolType.VLESS, ProtocolType.VMESS, ProtocolType.TROJAN, ProtocolType.SHADOWSOCKS)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("启用 Multiplex (h2mux 多路复用)")
                            Switch(
                                checked = draft.muxEnabled,
                                onCheckedChange = { draft = draft.copy(muxEnabled = it) }
                            )
                        }
                    }

                    // Chain Proxy selector
                    val currentRelay = availableRelayNodes.firstOrNull { it.id == draft.detourNodeId }
                    ExposedDropdownMenuBox(
                        expanded = detourExpanded,
                        onExpandedChange = { detourExpanded = !detourExpanded }
                    ) {
                        OutlinedTextField(
                            value = currentRelay?.let { "${it.name} (${it.badgeLabel()})" } ?: "无 (直接连接远端服务器)",
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("链式前置代理 (先过机场前置 -> 再进当前落地IP)") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = detourExpanded) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                        )
                        ExposedDropdownMenu(
                            expanded = detourExpanded,
                            onDismissRequest = { detourExpanded = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("无 (直连该节点)") },
                                onClick = {
                                    detourExpanded = false
                                    draft = draft.copy(detourNodeId = "")
                                }
                            )
                            availableRelayNodes.filter { it.id != draft.id }.forEach { relay ->
                                DropdownMenuItem(
                                    text = { Text("${relay.name} [${relay.badgeLabel()}]") },
                                    onClick = {
                                        detourExpanded = false
                                        draft = draft.copy(detourNodeId = relay.id)
                                    }
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val normalizedName = draft.name.ifBlank { "${draft.protocol.badgeText} ${draft.server}:${draft.port}" }
                    onSave(draft.copy(name = normalizedName))
                },
                enabled = draft.protocol == ProtocolType.CUSTOM_JSON || (draft.server.isNotBlank() && draft.port in 1..65535)
            ) {
                Text("保存节点")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
fun QrShareDialog(
    node: ProxyNode,
    onCopyLink: () -> Unit,
    onDismiss: () -> Unit
) {
    val shareLink = remember(node) { ProtocolUriCodec.exportLink(node) }
    var bitmap by remember(shareLink) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(shareLink) {
        bitmap = withContext(Dispatchers.Default) {
            FormatUtils.generateQrBitmap(shareLink, 620)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(node.name, maxLines = 1) },
        text = {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth()
            ) {
                val bmp = bitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "节点分享二维码",
                        modifier = Modifier
                            .size(230.dp)
                            .background(Color.White, RoundedCornerShape(12.dp))
                            .padding(10.dp)
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = shareLink.take(180) + if (shareLink.length > 180) "…" else "",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                onCopyLink()
                onDismiss()
            }) {
                Text("复制分享链接")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}
