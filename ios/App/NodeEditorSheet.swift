import SwiftUI

public struct NodeEditorSheet: View {
    @Environment(\.dismiss) private var dismiss

    @State private var draft: ProxyNode
    private let isNew: Bool
    private let allNodes: [ProxyNode]
    private let onSave: (ProxyNode) -> Void

    @State private var portString: String
    @State private var upMbpsString: String
    @State private var downMbpsString: String
    @State private var wgMtuString: String
    @State private var mieruMtuString: String

    public init(
        initialNode: ProxyNode,
        isNew: Bool,
        allNodes: [ProxyNode],
        onSave: @escaping (ProxyNode) -> Void
    ) {
        _draft = State(initialValue: initialNode)
        self.isNew = isNew
        self.allNodes = allNodes
        self.onSave = onSave
        _portString = State(initialValue: "\(initialNode.port)")
        _upMbpsString = State(initialValue: "\(initialNode.upMbps)")
        _downMbpsString = State(initialValue: "\(initialNode.downMbps)")
        _wgMtuString = State(initialValue: "\(initialNode.wgMtu)")
        _mieruMtuString = State(initialValue: "\(initialNode.mieruMtu)")
    }

    public var body: some View {
        NavigationView {
            Form {
                Section("基础信息") {
                    TextField("节点名称", text: $draft.name)

                    Picker("协议类型", selection: $draft.protocolType) {
                        ForEach(ProtocolType.allCases) { proto in
                            Text(proto.displayName).tag(proto)
                        }
                    }
                    .onChange(of: draft.protocolType) { newProto in
                        if isNew {
                            draft.port = newProto.defaultPort
                            portString = "\(newProto.defaultPort)"
                            draft.tlsEnabled = newProto.defaultTls
                        }
                    }

                    if draft.protocolType != .customJson {
                        TextField("服务器域名或 IP", text: $draft.server)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()

                        TextField("端口 (1-65535)", text: $portString)
                            .keyboardType(.numberPad)
                    }
                }

                protocolSpecificSections

                if supportsStreamTransport(draft.protocolType) {
                    Section("传输层 (Transport)") {
                        Picker("传输协议", selection: $draft.transport) {
                            ForEach(TransportType.allCases) { t in
                                Text(t.rawValue.uppercased()).tag(t)
                            }
                        }
                        if draft.transport != .tcp {
                            TextField("伪装域名 (Host)", text: $draft.host)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                        }
                        if draft.transport == .ws || draft.transport == .http || draft.transport == .httpupgrade {
                            TextField("路径 (Path，如 /ws?ed=2048)", text: $draft.path)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                        }
                        if draft.transport == .grpc {
                            TextField("gRPC ServiceName", text: $draft.serviceName)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                        }
                    }
                }

                if supportsTlsSection(draft.protocolType) {
                    Section("TLS / REALITY 安全层") {
                        Toggle("启用 TLS", isOn: $draft.tlsEnabled)

                        if draft.protocolType == .vless || draft.protocolType == .trojan {
                            Toggle("启用 REALITY", isOn: $draft.realityEnabled)
                        }

                        if draft.tlsEnabled || draft.realityEnabled {
                            TextField("SNI (Server Name)", text: $draft.sni)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()

                            if !draft.realityEnabled {
                                TextField("ALPN (逗号分隔，如 h2,http/1.1)", text: $draft.alpn)
                                    .textInputAutocapitalization(.never)
                                    .autocorrectionDisabled()
                                Toggle("跳过证书验证 (Insecure)", isOn: $draft.allowInsecure)
                            }

                            Picker("uTLS 指纹", selection: $draft.utlsFingerprint) {
                                Text("Edge (推荐抗 PQ 分片)").tag("edge")
                                Text("Chrome").tag("chrome")
                                Text("Firefox").tag("firefox")
                                Text("Safari").tag("safari")
                                Text("iOS").tag("ios")
                                Text("Random").tag("random")
                                Text("关闭 uTLS").tag("none")
                            }

                            if draft.realityEnabled {
                                TextField("REALITY PublicKey (pbk)", text: $draft.realityPublicKey)
                                    .textInputAutocapitalization(.never)
                                    .autocorrectionDisabled()
                                TextField("REALITY ShortId (sid)", text: $draft.realityShortId)
                                    .textInputAutocapitalization(.never)
                                    .autocorrectionDisabled()
                            }
                        }
                    }
                }

                if draft.protocolType != .customJson && draft.protocolType != .mieru {
                    Section("链式前置代理 (Detour)") {
                        Picker("前置跳板节点", selection: $draft.detourNodeId) {
                            Text("直连出站（不使用前置代理）").tag("")
                            ForEach(allNodes.filter { $0.id != draft.id && $0.protocolType != .customJson }) { candidate in
                                Text("[\(candidate.badgeLabel())] \(candidate.name)").tag(candidate.id)
                            }
                        }
                    }
                }
            }
            .navigationTitle(isNew ? "新建节点" : "编辑节点")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("保存") {
                        commitAndSave()
                    }
                    .disabled(!isFormValid)
                }
            }
        }
    }

    @ViewBuilder
    private var protocolSpecificSections: some View {
        switch draft.protocolType {
        case .vless:
            Section("VLESS 认证") {
                TextField("UUID", text: $draft.uuid)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                Picker("XTLS 流控 (Flow)", selection: $draft.flow) {
                    Text("无").tag("")
                    Text("xtls-rprx-vision").tag("xtls-rprx-vision")
                }
                Picker("UDP 封装", selection: $draft.packetEncoding) {
                    Text("xudp").tag("xudp")
                    Text("packetaddr").tag("packetaddr")
                }
            }

        case .vmess:
            Section("VMess 认证") {
                TextField("UUID", text: $draft.uuid)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                Picker("加密方式", selection: $draft.method) {
                    ForEach(["auto", "aes-128-gcm", "chacha20-poly1305", "none", "zero"], id: \.self) { m in
                        Text(m).tag(m)
                    }
                }
                Stepper("AlterID: \(draft.alterId)", value: $draft.alterId, in: 0...64)
            }

        case .trojan, .anytls:
            Section("\(draft.protocolType.displayName) 认证") {
                TextField("密码 (Password)", text: $draft.password)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
            }

        case .shadowsocks:
            Section("Shadowsocks / SS2022") {
                Picker("加密方法", selection: $draft.method) {
                    ForEach([
                        "2022-blake3-aes-128-gcm",
                        "2022-blake3-aes-256-gcm",
                        "2022-blake3-chacha20-poly1305",
                        "aes-128-gcm",
                        "aes-256-gcm",
                        "chacha20-ietf-poly1305",
                        "none"
                    ], id: \.self) { m in
                        Text(m).tag(m)
                    }
                }
                TextField("密码 / Base64 密钥", text: $draft.password)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                Toggle("UDP over TCP (UoT)", isOn: $draft.udpOverTcp)
            }

        case .hysteria2:
            Section("Hysteria 2 参数") {
                TextField("认证密码", text: $draft.password)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                TextField("端口跳跃范围 (如 20000:50000，可选)", text: $draft.serverPorts)
                    .textInputAutocapitalization(.never)
                TextField("跳跃间隔 (默认 30s)", text: $draft.hopInterval)
                    .textInputAutocapitalization(.never)
                TextField("Salamander 混淆密码 (可选)", text: $draft.obfsPassword)
                    .textInputAutocapitalization(.never)
                TextField("上行带宽 Mbps (0=BBR自动)", text: $upMbpsString)
                    .keyboardType(.numberPad)
                TextField("下行带宽 Mbps (0=BBR自动)", text: $downMbpsString)
                    .keyboardType(.numberPad)
            }

        case .tuic:
            Section("TUIC v5 参数") {
                TextField("UUID", text: $draft.uuid)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                TextField("Password", text: $draft.password)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                Picker("拥塞控制", selection: $draft.congestionControl) {
                    ForEach(["bbr", "cubic", "new_reno"], id: \.self) { c in Text(c).tag(c) }
                }
                Picker("UDP 转发模式", selection: $draft.udpRelayMode) {
                    Text("native").tag("native")
                    Text("quic").tag("quic")
                }
                Toggle("0-RTT 握手", isOn: $draft.zeroRttHandshake)
            }

        case .wireguard:
            Section("WireGuard 接口与对端") {
                TextField("客户端私钥 (PrivateKey)", text: $draft.wgPrivateKey)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                TextField("服务端公钥 (PublicKey)", text: $draft.wgPublicKey)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                TextField("预共享密钥 (PreSharedKey，可选)", text: $draft.wgPreSharedKey)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                TextField("内网地址 (逗号分隔，如 10.0.0.2/32)", text: $draft.wgLocalAddresses)
                    .textInputAutocapitalization(.never)
                TextField("WARP Reserved (如 12,34,56，可选)", text: $draft.wgReserved)
                    .textInputAutocapitalization(.never)
                TextField("WireGuard MTU", text: $wgMtuString)
                    .keyboardType(.numberPad)
            }

        case .mieru:
            Section("Mieru v3 协议参数") {
                TextField("用户名 (Username)", text: $draft.username)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                TextField("密码 (Password)", text: $draft.password)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                Picker("底层传输", selection: $draft.mieruTransport) {
                    Text("TCP").tag("TCP")
                    Text("UDP").tag("UDP")
                }
                TextField("多端口/端口段绑定 (如 45487/TCP,2000-2010/UDP)", text: $draft.mieruPortBindings)
                    .textInputAutocapitalization(.never)
                Picker("握手模式", selection: $draft.mieruHandshakeMode) {
                    Text("HANDSHAKE_NO_WAIT (0-RTT)").tag("HANDSHAKE_NO_WAIT")
                    Text("HANDSHAKE_STANDARD").tag("HANDSHAKE_STANDARD")
                }
                Picker("多路复用级别", selection: $draft.mieruMultiplexing) {
                    Text("MULTIPLEXING_LOW").tag("MULTIPLEXING_LOW")
                    Text("MULTIPLEXING_MIDDLE").tag("MULTIPLEXING_MIDDLE")
                    Text("MULTIPLEXING_HIGH").tag("MULTIPLEXING_HIGH")
                    Text("MULTIPLEXING_OFF").tag("MULTIPLEXING_OFF")
                }
                TextField("Mieru MTU", text: $mieruMtuString)
                    .keyboardType(.numberPad)
            }

        case .naive, .socks, .http:
            Section("\(draft.protocolType.displayName) 认证") {
                TextField("用户名 (可选)", text: $draft.username)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                TextField("密码 (可选)", text: $draft.password)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
            }

        case .hysteria:
            Section("Hysteria v1 参数") {
                TextField("认证字符串 (auth_str)", text: $draft.password)
                    .textInputAutocapitalization(.never)
                TextField("混淆密码 (obfs，可选)", text: $draft.obfsPassword)
                    .textInputAutocapitalization(.never)
                TextField("上行带宽 Mbps", text: $upMbpsString)
                    .keyboardType(.numberPad)
                TextField("下行带宽 Mbps", text: $downMbpsString)
                    .keyboardType(.numberPad)
            }

        case .customJson:
            Section("Sing-box 完整 JSON 配置") {
                TextEditor(text: $draft.customConfigJson)
                    .font(.system(size: 12, design: .monospaced))
                    .frame(minHeight: 260)
            }
        }
    }

    private var isFormValid: Bool {
        if draft.protocolType == .customJson {
            return !draft.customConfigJson.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        }
        let port = Int(portString) ?? 0
        return !draft.server.trimmingCharacters(in: .whitespaces).isEmpty && (1...65535).contains(port)
    }

    private func commitAndSave() {
        var out = draft
        out.port = min(65535, max(1, Int(portString) ?? out.protocolType.defaultPort))
        out.upMbps = max(0, Int(upMbpsString) ?? 0)
        out.downMbps = max(0, Int(downMbpsString) ?? 0)
        out.wgMtu = min(1500, max(1200, Int(wgMtuString) ?? 1280))
        out.mieruMtu = min(1500, max(1280, Int(mieruMtuString) ?? 1400))
        if out.protocolType == .hysteria2 && !out.obfsPassword.isEmpty {
            out.obfsType = "salamander"
        }
        if out.name.trimmingCharacters(in: .whitespaces).isEmpty {
            out.name = "\(out.protocolType.badgeText)-\(out.server)"
        }
        onSave(out)
        dismiss()
    }

    private func supportsStreamTransport(_ proto: ProtocolType) -> Bool {
        [.vless, .vmess, .trojan].contains(proto)
    }

    private func supportsTlsSection(_ proto: ProtocolType) -> Bool {
        [.vless, .vmess, .trojan, .hysteria2, .tuic, .anytls, .naive, .hysteria, .http].contains(proto)
    }
}
