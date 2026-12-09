import SwiftUI
import UIKit

public struct RootView: View {
    @EnvironmentObject private var vm: TunnelViewModel

    @State private var selectedTab: Int = 0
    @State private var editingNode: ProxyNode?
    @State private var isAddingNewNode: Bool = false
    @State private var qrShareNode: ProxyNode?
    @State private var showTextImportSheet: Bool = false
    @State private var manualImportText: String = ""

    public init() {}

    public var body: some View {
        ZStack(alignment: .top) {
            TabView(selection: $selectedTab) {
                NodesTabView(
                    onAddNode: {
                        editingNode = ProxyNode(groupId: vm.store.selectedGroupId)
                        isAddingNewNode = true
                    },
                    onEditNode: { node in
                        editingNode = node
                        isAddingNewNode = false
                    },
                    onShowQR: { node in
                        qrShareNode = node
                    },
                    onOpenTextImport: {
                        manualImportText = ""
                        showTextImportSheet = true
                    }
                )
                .tabItem {
                    Label("节点", systemImage: "server.rack")
                }
                .tag(0)

                SubscriptionsTabView()
                    .tabItem {
                        Label("订阅", systemImage: "arrow.triangle.2.circlepath.circle")
                    }
                    .tag(1)

                RoutingSettingsTabView()
                    .tabItem {
                        Label("路由与内核", systemImage: "point.3.connected.trianglepath.dotted")
                    }
                    .tag(2)

                DiagnosticsTabView()
                    .tabItem {
                        Label("诊断日志", systemImage: "terminal")
                    }
                    .tag(3)
            }

            if let toast = vm.toastMessage {
                Text(toast)
                    .font(.subheadline.weight(.medium))
                    .foregroundColor(.white)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .background(Color.black.opacity(0.84))
                    .clipShape(Capsule())
                    .shadow(radius: 6)
                    .padding(.top, 8)
                    .transition(.move(edge: .top).combined(with: .opacity))
                    .zIndex(99)
            }
        }
        .animation(.easeInOut(duration: 0.2), value: vm.toastMessage)
        .sheet(item: $editingNode) { draft in
            NodeEditorSheet(
                initialNode: draft,
                isNew: isAddingNewNode,
                allNodes: vm.store.nodes
            ) { saved in
                vm.upsertNode(saved)
            }
        }
        .sheet(item: $qrShareNode) { node in
            QRCodeShareSheet(node: node)
        }
        .sheet(isPresented: $showTextImportSheet) {
            ManualImportSheet(text: $manualImportText) { submitted in
                vm.importRawTextOrSubscriptionUrl(submitted)
            }
        }
    }
}

// MARK: - Tab 1: Nodes

private struct NodesTabView: View {
    @EnvironmentObject private var vm: TunnelViewModel

    let onAddNode: () -> Void
    let onEditNode: (ProxyNode) -> Void
    let onShowQR: (ProxyNode) -> Void
    let onOpenTextImport: () -> Void

    var body: some View {
        NavigationView {
            VStack(spacing: 0) {
                ConnectionHeaderCard()
                    .padding(.horizontal, 14)
                    .padding(.top, 8)
                    .padding(.bottom, 6)

                GroupSelectorBar()
                    .padding(.vertical, 6)

                if vm.currentGroupNodes.isEmpty {
                    EmptyNodesPlaceholder(
                        onPaste: { vm.importFromClipboard() },
                        onManualImport: onOpenTextImport,
                        onCreate: onAddNode
                    )
                } else {
                    List {
                        ForEach(vm.currentGroupNodes) { node in
                            NodeRowCard(
                                node: node,
                                isSelected: vm.selectedNode?.id == node.id,
                                onSelect: { vm.selectNode(node) },
                                onEdit: { onEditNode(node) },
                                onTestSingle: { vm.testSingleNodeLatency(node) },
                                onCopyUri: {
                                    let link = ProtocolUriCodec.exportLink(node)
                                    UIPasteboard.general.string = link
                                    vm.showToast("已复制节点链接")
                                },
                                onShowQR: { onShowQR(node) },
                                onDuplicate: { vm.duplicateNode(node) },
                                onDelete: { vm.deleteNode(node) }
                            )
                            .listRowInsets(EdgeInsets(top: 5, leading: 14, bottom: 5, trailing: 14))
                            .listRowSeparator(.hidden)
                            .listRowBackground(Color.clear)
                        }
                    }
                    .listStyle(.plain)
                    .searchable(text: $vm.searchQuery, prompt: "搜索节点 / 协议 / 域名 / IP")
                }
            }
            .background(Color(UIColor.systemGroupedBackground))
            .navigationTitle("PrismBox")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button {
                        vm.importFromClipboard()
                    } label: {
                        Image(systemName: "doc.on.clipboard")
                    }
                    .accessibilityLabel("剪贴板导入")
                }

                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    Button {
                        vm.testCurrentGroupLatency()
                    } label: {
                        if vm.isTestingLatency {
                            ProgressView()
                        } else {
                            Image(systemName: "bolt.horizontal.fill")
                        }
                    }
                    .disabled(vm.isTestingLatency)
                    .accessibilityLabel("测真延迟")

                    Menu {
                        Button {
                            vm.importFromClipboard()
                        } label: {
                            Label("从剪贴板导入", systemImage: "doc.on.clipboard")
                        }
                        Button {
                            onOpenTextImport()
                        } label: {
                            Label("粘贴链接 / 订阅文本导入", systemImage: "text.badge.plus")
                        }
                        Button {
                            onAddNode()
                        } label: {
                            Label("手动新建节点", systemImage: "plus.circle")
                        }
                        Divider()
                        Button {
                            vm.sortCurrentGroupByLatency()
                        } label: {
                            Label("按真延迟升序排序", systemImage: "arrow.up.arrow.down")
                        }
                        Button(role: .destructive) {
                            vm.removeTimeoutNodesInCurrentGroup()
                        } label: {
                            Label("清理当前分组超时节点", systemImage: "trash.slash")
                        }
                    } label: {
                        Image(systemName: "ellipsis.circle")
                    }
                }
            }
        }
        .navigationViewStyle(.stack)
    }
}

private struct ConnectionHeaderCard: View {
    @EnvironmentObject private var vm: TunnelViewModel

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 12) {
                Circle()
                    .fill(vm.isConnected ? Color.green : (vm.isTransitioning ? Color.orange : Color.secondary.opacity(0.5)))
                    .frame(width: 11, height: 11)

                VStack(alignment: .leading, spacing: 2) {
                    Text(vm.statusText)
                        .font(.subheadline.weight(.semibold))
                        .lineLimit(1)
                    Text("sing-box 1.14.7 · Mieru 3.40.0 · 巨魔 CoreTrust")
                        .font(.caption2)
                        .foregroundColor(.secondary)
                }

                Spacer()

                Button {
                    vm.toggleTunnel()
                } label: {
                    HStack(spacing: 6) {
                        Image(systemName: vm.isConnected ? "stop.fill" : "play.fill")
                            .font(.caption.weight(.bold))
                        Text(vm.isConnected ? "断开" : "启动代理")
                            .font(.subheadline.weight(.semibold))
                    }
                    .foregroundColor(.white)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 9)
                    .background(vm.isConnected ? Color.red : Color.blue)
                    .clipShape(Capsule())
                }
                .disabled(vm.isTransitioning)
            }

            HStack(spacing: 8) {
                Picker("路由模式", selection: Binding(
                    get: { vm.store.settings.routingMode },
                    set: { vm.updateRoutingMode($0) }
                )) {
                    ForEach(RoutingMode.allCases) { mode in
                        Text(mode.label).tag(mode)
                    }
                }
                .pickerStyle(.segmented)

                Button {
                    vm.testCurrentGroupLatency()
                } label: {
                    Text(vm.isTestingLatency ? "测速中" : "测真延迟")
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 10)
                        .padding(.vertical, 6)
                        .background(Color.blue.opacity(0.14))
                        .foregroundColor(.blue)
                        .clipShape(RoundedRectangle(cornerRadius: 8))
                }
                .disabled(vm.isTestingLatency)
            }
        }
        .padding(14)
        .background(Color(UIColor.secondarySystemGroupedBackground))
        .clipShape(RoundedRectangle(cornerRadius: 14))
    }
}

private struct GroupSelectorBar: View {
    @EnvironmentObject private var vm: TunnelViewModel

    var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(vm.store.groups) { group in
                    let count = vm.store.nodes.filter { $0.groupId == group.id }.count
                    let active = vm.store.selectedGroupId == group.id
                    Button {
                        vm.selectGroup(group.id)
                    } label: {
                        Text("\(group.name) (\(count))")
                            .font(.caption.weight(active ? .bold : .medium))
                            .padding(.horizontal, 12)
                            .padding(.vertical, 6)
                            .background(active ? Color.blue : Color(UIColor.secondarySystemGroupedBackground))
                            .foregroundColor(active ? .white : .primary)
                            .clipShape(Capsule())
                    }
                }
            }
            .padding(.horizontal, 14)
        }
    }
}

private struct NodeRowCard: View {
    let node: ProxyNode
    let isSelected: Bool
    let onSelect: () -> Void
    let onEdit: () -> Void
    let onTestSingle: () -> Void
    let onCopyUri: () -> Void
    let onShowQR: () -> Void
    let onDuplicate: () -> Void
    let onDelete: () -> Void

    var body: some View {
        Button(action: onSelect) {
            HStack(spacing: 10) {
                VStack(alignment: .leading, spacing: 5) {
                    HStack(spacing: 6) {
                        Text(node.badgeLabel())
                            .font(.system(size: 10, weight: .bold))
                            .foregroundColor(.white)
                            .padding(.horizontal, 6)
                            .padding(.vertical, 2)
                            .background(badgeColor(for: node))
                            .clipShape(RoundedRectangle(cornerRadius: 5))

                        Text(node.name)
                            .font(.subheadline.weight(.semibold))
                            .foregroundColor(.primary)
                            .lineLimit(1)
                    }

                    Text(node.summarySubtitle())
                        .font(.caption)
                        .foregroundColor(.secondary)
                        .lineLimit(1)
                }

                Spacer(minLength: 6)

                latencyView(node.latencyMs)

                Button(action: onEdit) {
                    Image(systemName: "pencil")
                        .font(.caption)
                        .foregroundColor(.secondary)
                        .padding(6)
                }
                .buttonStyle(.borderless)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
            .background(Color(UIColor.secondarySystemGroupedBackground))
            .overlay(
                RoundedRectangle(cornerRadius: 12)
                    .stroke(isSelected ? Color.blue : Color.clear, lineWidth: 1.8)
            )
            .clipShape(RoundedRectangle(cornerRadius: 12))
        }
        .buttonStyle(.plain)
        .swipeActions(edge: .trailing, allowsFullSwipe: true) {
            Button(role: .destructive, action: onDelete) {
                Label("删除", systemImage: "trash")
            }
            Button(action: onTestSingle) {
                Label("测速", systemImage: "bolt.fill")
            }
            .tint(.blue)
        }
        .contextMenu {
            Button(action: onTestSingle) {
                Label("单独测真延迟", systemImage: "bolt")
            }
            Button(action: onEdit) {
                Label("编辑节点参数", systemImage: "slider.horizontal.3")
            }
            Button(action: onCopyUri) {
                Label("复制分享链接", systemImage: "doc.on.doc")
            }
            Button(action: onShowQR) {
                Label("生成二维码", systemImage: "qrcode")
            }
            Button(action: onDuplicate) {
                Label("克隆副本", systemImage: "plus.square.on.square")
            }
            Divider()
            Button(role: .destructive, action: onDelete) {
                Label("删除节点", systemImage: "trash")
            }
        }
    }

    @ViewBuilder
    private func latencyView(_ ms: Int) -> some View {
        if ms == ProxyNode.latencyTesting {
            ProgressView()
                .scaleEffect(0.75)
        } else if ms == ProxyNode.latencyTimeout {
            Text("超时")
                .font(.caption.weight(.semibold))
                .foregroundColor(.red)
        } else if ms > 0 {
            Text("\(ms) ms")
                .font(.system(.caption, design: .monospaced).weight(.bold))
                .foregroundColor(ms < 160 ? .green : (ms < 340 ? .orange : .red))
        } else {
            Text("--")
                .font(.caption)
                .foregroundColor(.secondary)
        }
    }

    private func badgeColor(for node: ProxyNode) -> Color {
        switch node.protocolType {
        case .vless: return node.realityEnabled ? Color(red: 0.05, green: 0.48, blue: 0.85) : .blue
        case .hysteria2, .hysteria: return .orange
        case .tuic: return .teal
        case .mieru: return .purple
        case .wireguard: return .indigo
        case .shadowsocks: return .cyan
        case .trojan: return .pink
        case .vmess: return .mint
        case .anytls, .naive: return .brown
        default: return .gray
        }
    }
}

private struct EmptyNodesPlaceholder: View {
    let onPaste: () -> Void
    let onManualImport: () -> Void
    let onCreate: () -> Void

    var body: some View {
        VStack(spacing: 14) {
            Spacer()
            Image(systemName: "network.badge.shield.half.filled")
                .font(.system(size: 46))
                .foregroundColor(.blue.opacity(0.8))
            Text("暂无节点")
                .font(.headline)
            Text("支持 VLESS-Reality、HY2、TUIC、Mieru、WireGuard、AnyTLS、VMess、Trojan、SS2022 等 13 种协议链接、Base64 订阅与 Clash YAML。")
                .font(.caption)
                .foregroundColor(.secondary)
                .multilineTextAlignment(.center)
                .padding(.horizontal, 32)

            HStack(spacing: 12) {
                Button(action: onPaste) {
                    Label("剪贴板导入", systemImage: "doc.on.clipboard")
                        .font(.subheadline.weight(.semibold))
                        .padding(.horizontal, 14)
                        .padding(.vertical, 9)
                        .background(Color.blue)
                        .foregroundColor(.white)
                        .clipShape(Capsule())
                }
                Button(action: onManualImport) {
                    Label("文本导入", systemImage: "text.badge.plus")
                        .font(.subheadline.weight(.medium))
                        .padding(.horizontal, 14)
                        .padding(.vertical, 9)
                        .background(Color.blue.opacity(0.14))
                        .foregroundColor(.blue)
                        .clipShape(Capsule())
                }
                Button(action: onCreate) {
                    Label("新建", systemImage: "plus")
                        .font(.subheadline.weight(.medium))
                        .padding(.horizontal, 14)
                        .padding(.vertical, 9)
                        .background(Color(UIColor.secondarySystemGroupedBackground))
                        .foregroundColor(.primary)
                        .clipShape(Capsule())
                }
            }
            Spacer()
        }
    }
}

// MARK: - Tab 2: Subscriptions

private struct SubscriptionsTabView: View {
    @EnvironmentObject private var vm: TunnelViewModel

    @State private var showAddRemoteSheet = false
    @State private var showAddLocalAlert = false
    @State private var newGroupName = ""
    @State private var newSubUrl = ""

    var body: some View {
        NavigationView {
            List {
                ForEach(vm.store.groups) { group in
                    VStack(alignment: .leading, spacing: 8) {
                        HStack {
                            Text(group.name)
                                .font(.headline)
                            if group.isRemote {
                                Text("远程订阅")
                                    .font(.caption2.weight(.semibold))
                                    .padding(.horizontal, 6)
                                    .padding(.vertical, 2)
                                    .background(Color.blue.opacity(0.15))
                                    .foregroundColor(.blue)
                                    .clipShape(Capsule())
                            }
                            Spacer()
                            let nodeCount = vm.store.nodes.filter { $0.groupId == group.id }.count
                            Text("\(nodeCount) 节点")
                                .font(.caption)
                                .foregroundColor(.secondary)
                        }

                        if group.isRemote {
                            Text(group.url)
                                .font(.caption2)
                                .foregroundColor(.secondary)
                                .lineLimit(1)

                            if group.totalBytes > 0 {
                                let ratio = min(1.0, Double(group.usedBytes) / Double(group.totalBytes))
                                ProgressView(value: ratio)
                                    .tint(ratio > 0.85 ? .red : .blue)
                                Text("流量: \(formatBytes(group.usedBytes)) / \(formatBytes(group.totalBytes))")
                                    .font(.caption2)
                                    .foregroundColor(.secondary)
                            }

                            HStack {
                                if group.lastUpdatedAt > 0 {
                                    Text("更新于 \(formatTimestamp(group.lastUpdatedAt))")
                                        .font(.caption2)
                                        .foregroundColor(.secondary)
                                }
                                Spacer()
                                Button("立即更新") {
                                    Task {
                                        await vm.addOrUpdateRemoteSubscription(id: group.id, name: group.name, url: group.url)
                                    }
                                }
                                .font(.caption.weight(.semibold))
                                .buttonStyle(.borderless)
                            }
                        }
                    }
                    .padding(.vertical, 4)
                    .swipeActions {
                        if group.id != ProxyNode.defaultGroupId {
                            Button(role: .destructive) {
                                vm.deleteGroup(group)
                            } label: {
                                Label("删除", systemImage: "trash")
                            }
                        }
                    }
                }
            }
            .navigationTitle("订阅与分组")
            .toolbar {
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    Button {
                        vm.updateAllRemoteSubscriptions()
                    } label: {
                        if vm.isUpdatingSubscription {
                            ProgressView()
                        } else {
                            Image(systemName: "arrow.clockwise")
                        }
                    }
                    .disabled(vm.isUpdatingSubscription)

                    Menu {
                        Button {
                            newGroupName = ""
                            newSubUrl = ""
                            showAddRemoteSheet = true
                        } label: {
                            Label("添加远程 URL 订阅", systemImage: "link.badge.plus")
                        }
                        Button {
                            newGroupName = ""
                            showAddLocalAlert = true
                        } label: {
                            Label("新建本地分组", systemImage: "folder.badge.plus")
                        }
                    } label: {
                        Image(systemName: "plus")
                    }
                }
            }
            .sheet(isPresented: $showAddRemoteSheet) {
                NavigationView {
                    Form {
                        Section("订阅信息") {
                            TextField("备注名称（可选）", text: $newGroupName)
                            TextField("https://...", text: $newSubUrl)
                                .keyboardType(.URL)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                        }
                    }
                    .navigationTitle("添加远程订阅")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("取消") { showAddRemoteSheet = false }
                        }
                        ToolbarItem(placement: .confirmationAction) {
                            Button("拉取导入") {
                                let name = newGroupName
                                let url = newSubUrl
                                showAddRemoteSheet = false
                                Task {
                                    await vm.addOrUpdateRemoteSubscription(name: name, url: url)
                                }
                            }
                            .disabled(newSubUrl.trimmingCharacters(in: .whitespaces).isEmpty)
                        }
                    }
                }
            }
            .alert("新建本地分组", isPresented: $showAddLocalAlert) {
                TextField("分组名称", text: $newGroupName)
                Button("取消", role: .cancel) {}
                Button("创建") {
                    vm.addLocalGroup(name: newGroupName)
                }
            }
        }
        .navigationViewStyle(.stack)
    }

    private func formatBytes(_ bytes: Int64) -> String {
        let formatter = ByteCountFormatter()
        formatter.allowedUnits = [.useMB, .useGB, .useTB]
        formatter.countStyle = .binary
        return formatter.string(fromByteCount: bytes)
    }

    private func formatTimestamp(_ epoch: Int64) -> String {
        let df = DateFormatter()
        df.dateFormat = "MM-dd HH:mm"
        return df.string(from: Date(timeIntervalSince1970: TimeInterval(epoch)))
    }
}

// MARK: - Tab 3: Routing & Kernel Settings

private struct RoutingSettingsTabView: View {
    @EnvironmentObject private var vm: TunnelViewModel

    @State private var showAddRuleSheet = false
    @State private var ruleName = ""
    @State private var ruleMatchType: RuleMatchType = .domainSuffix
    @State private var ruleValue = ""
    @State private var ruleAction: RuleActionType = .proxy

    var body: some View {
        NavigationView {
            Form {
                Section("分流与防泄漏 DNS") {
                    Picker("路由模式", selection: Binding(
                        get: { vm.store.settings.routingMode },
                        set: { vm.updateRoutingMode($0) }
                    )) {
                        ForEach(RoutingMode.allCases) { m in
                            Text(m.label).tag(m)
                        }
                    }

                    Picker("DNS 模式", selection: Binding(
                        get: { vm.store.settings.dnsMode },
                        set: { var s = vm.store.settings; s.dnsMode = $0; vm.applySettings(s) }
                    )) {
                        ForEach(DnsMode.allCases) { d in
                            Text(d.label).tag(d)
                        }
                    }

                    TextField("远程代理 DoH 服务器", text: Binding(
                        get: { vm.store.settings.remoteDnsServer },
                        set: { var s = vm.store.settings; s.remoteDnsServer = $0; vm.applySettings(s) }
                    ))
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()

                    TextField("国内直连 DNS 服务器", text: Binding(
                        get: { vm.store.settings.directDnsServer },
                        set: { var s = vm.store.settings; s.directDnsServer = $0; vm.applySettings(s) }
                    ))
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()

                    Toggle("绕过局域网与中国大陆域名/IP", isOn: Binding(
                        get: { vm.store.settings.bypassLanAndChina },
                        set: { var s = vm.store.settings; s.bypassLanAndChina = $0; vm.applySettings(s) }
                    ))

                    Toggle("拦截常见广告域名", isOn: Binding(
                        get: { vm.store.settings.blockAds },
                        set: { var s = vm.store.settings; s.blockAds = $0; vm.applySettings(s) }
                    ))
                }

                Section("协议兼容与 TUN 参数") {
                    Toggle("REALITY 抗后量子分片兼容 (uTLS Edge)", isOn: Binding(
                        get: { vm.store.settings.realityPostQuantumCompat },
                        set: { var s = vm.store.settings; s.realityPostQuantumCompat = $0; vm.applySettings(s) }
                    ))

                    Toggle("默认跳过自签证书校验 (HY2/TUIC IP 节点)", isOn: Binding(
                        get: { vm.store.settings.allowInsecureDefault },
                        set: { var s = vm.store.settings; s.allowInsecureDefault = $0; vm.applySettings(s) }
                    ))

                    Toggle("启用 IPv6 双栈 TUN", isOn: Binding(
                        get: { vm.store.settings.enableIpv6 },
                        set: { var s = vm.store.settings; s.enableIpv6 = $0; vm.applySettings(s) }
                    ))

                    Stepper("TUN MTU: \(vm.store.settings.mtu)", value: Binding(
                        get: { vm.store.settings.mtu },
                        set: { var s = vm.store.settings; s.mtu = $0; vm.applySettings(s) }
                    ), in: 1280...1500, step: 20)

                    TextField("真延迟测速 URL", text: Binding(
                        get: { vm.store.settings.urlTestUrl },
                        set: { var s = vm.store.settings; s.urlTestUrl = $0; vm.applySettings(s) }
                    ))
                    .keyboardType(.URL)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                }

                Section {
                    ForEach(vm.store.settings.customRules) { rule in
                        HStack {
                            VStack(alignment: .leading, spacing: 3) {
                                Text(rule.name.isEmpty ? rule.matchType.label : rule.name)
                                    .font(.subheadline.weight(.medium))
                                Text("[\(rule.matchType.label)] \(rule.value) -> \(rule.action.label)")
                                    .font(.caption2)
                                    .foregroundColor(.secondary)
                                    .lineLimit(2)
                            }
                            Spacer()
                            Toggle("", isOn: Binding(
                                get: { rule.enabled },
                                set: { enabled in
                                    var s = vm.store.settings
                                    if let idx = s.customRules.firstIndex(where: { $0.id == rule.id }) {
                                        s.customRules[idx].enabled = enabled
                                        vm.applySettings(s)
                                    }
                                }
                            ))
                            .labelsHidden()
                        }
                        .swipeActions {
                            Button(role: .destructive) {
                                var s = vm.store.settings
                                s.customRules.removeAll { $0.id == rule.id }
                                vm.applySettings(s)
                            } label: {
                                Label("删除", systemImage: "trash")
                            }
                        }
                    }

                    Button {
                        ruleName = ""
                        ruleValue = ""
                        showAddRuleSheet = true
                    } label: {
                        Label("添加自定义分流规则", systemImage: "plus.circle")
                    }
                } header: {
                    Text("自定义分流规则")
                }
            }
            .navigationTitle("路由与内核")
            .sheet(isPresented: $showAddRuleSheet) {
                NavigationView {
                    Form {
                        TextField("规则名称", text: $ruleName)
                        Picker("匹配类型", selection: $ruleMatchType) {
                            ForEach(RuleMatchType.allCases) { t in Text(t.label).tag(t) }
                        }
                        TextField("匹配内容（多个用英文逗号分隔）", text: $ruleValue)
                            .textInputAutocapitalization(.never)
                            .autocorrectionDisabled()
                        Picker("出站动作", selection: $ruleAction) {
                            ForEach(RuleActionType.allCases) { a in Text(a.label).tag(a) }
                        }
                    }
                    .navigationTitle("新建分流规则")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) {
                            Button("取消") { showAddRuleSheet = false }
                        }
                        ToolbarItem(placement: .confirmationAction) {
                            Button("保存") {
                                var s = vm.store.settings
                                s.customRules.append(CustomRouteRule(
                                    name: ruleName,
                                    matchType: ruleMatchType,
                                    value: ruleValue,
                                    action: ruleAction
                                ))
                                vm.applySettings(s)
                                showAddRuleSheet = false
                            }
                            .disabled(ruleValue.trimmingCharacters(in: .whitespaces).isEmpty)
                        }
                    }
                }
            }
        }
        .navigationViewStyle(.stack)
    }
}

// MARK: - Tab 4: Diagnostics & Runtime Logs

private struct DiagnosticsTabView: View {
    @EnvironmentObject private var vm: TunnelViewModel
    @State private var showActiveConfigSheet = false
    @State private var activeConfigPreview = ""

    var body: some View {
        NavigationView {
            VStack(spacing: 0) {
                if vm.tunnelLogs.isEmpty {
                    Spacer()
                    Text("暂无隧道运行日志")
                        .font(.subheadline)
                        .foregroundColor(.secondary)
                    Spacer()
                } else {
                    ScrollViewReader { proxy in
                        ScrollView {
                            LazyVStack(alignment: .leading, spacing: 4) {
                                ForEach(Array(vm.tunnelLogs.enumerated()), id: \.offset) { idx, line in
                                    Text(line)
                                        .font(.system(size: 11, design: .monospaced))
                                        .foregroundColor(
                                            (line.contains("[ERROR]") || line.contains("ERROR ")) ? .red :
                                            ((line.contains("[WARN]") || line.contains("WARN ")) ? .orange : .primary)
                                        )
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                        .id(idx)
                                }
                            }
                            .padding(12)
                        }
                        .onAppear {
                            if !vm.tunnelLogs.isEmpty {
                                proxy.scrollTo(vm.tunnelLogs.count - 1, anchor: .bottom)
                            }
                        }
                        .onChange(of: vm.tunnelLogs.count) { newCount in
                            if newCount > 0 {
                                proxy.scrollTo(newCount - 1, anchor: .bottom)
                            }
                        }
                    }
                }
            }
            .background(Color(UIColor.systemGroupedBackground))
            .navigationTitle("诊断日志")
            .toolbar {
                ToolbarItem(placement: .navigationBarLeading) {
                    Button("复制日志") {
                        UIPasteboard.general.string = vm.tunnelLogs.joined(separator: "\n")
                        vm.showToast("已复制全部诊断日志")
                    }
                    .disabled(vm.tunnelLogs.isEmpty)
                }
                ToolbarItemGroup(placement: .navigationBarTrailing) {
                    Button("配置预览") {
                        if let node = vm.selectedNode {
                            activeConfigPreview = SingBoxConfigBuilder.buildTunnelConfig(
                                selectedNode: node,
                                allNodes: vm.store.nodes,
                                settings: vm.store.settings
                            ).configJson
                        } else {
                            activeConfigPreview = (try? String(contentsOf: AppGroup.activeConfigFileURL, encoding: .utf8)) ?? "{}"
                        }
                        showActiveConfigSheet = true
                    }
                    Button {
                        vm.refreshLogs()
                    } label: {
                        Image(systemName: "arrow.clockwise")
                    }
                    Button(role: .destructive) {
                        vm.clearLogs()
                    } label: {
                        Image(systemName: "trash")
                    }
                }
            }
            .onAppear {
                vm.refreshLogs()
            }
            .sheet(isPresented: $showActiveConfigSheet) {
                NavigationView {
                    ScrollView {
                        Text(activeConfigPreview)
                            .font(.system(size: 11, design: .monospaced))
                            .padding(14)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .navigationTitle("sing-box 编译配置")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .navigationBarLeading) {
                            Button("复制 JSON") {
                                UIPasteboard.general.string = activeConfigPreview
                                vm.showToast("已复制 sing-box JSON")
                            }
                        }
                        ToolbarItem(placement: .confirmationAction) {
                            Button("关闭") { showActiveConfigSheet = false }
                        }
                    }
                }
            }
        }
        .navigationViewStyle(.stack)
    }
}

// MARK: - Auxiliary Sheets

private struct QRCodeShareSheet: View {
    let node: ProxyNode
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        let uri = ProtocolUriCodec.exportLink(node)
        NavigationView {
            VStack(spacing: 16) {
                Text(node.name)
                    .font(.headline)
                if let img = TunnelViewModel.generateQRCodeImage(from: uri) {
                    Image(uiImage: img)
                        .interpolation(.none)
                        .resizable()
                        .scaledToFit()
                        .frame(width: 240, height: 240)
                        .padding(12)
                        .background(Color.white)
                        .clipShape(RoundedRectangle(cornerRadius: 14))
                }
                Text(uri)
                    .font(.system(size: 11, design: .monospaced))
                    .foregroundColor(.secondary)
                    .lineLimit(4)
                    .padding(.horizontal, 20)

                Button {
                    UIPasteboard.general.string = uri
                    dismiss()
                } label: {
                    Label("复制分享链接", systemImage: "doc.on.doc")
                        .font(.subheadline.weight(.semibold))
                        .padding(.horizontal, 20)
                        .padding(.vertical, 10)
                        .background(Color.blue)
                        .foregroundColor(.white)
                        .clipShape(Capsule())
                }
                Spacer()
            }
            .padding(.top, 24)
            .navigationTitle("分享节点")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("完成") { dismiss() }
                }
            }
        }
    }
}

private struct ManualImportSheet: View {
    @Binding var text: String
    let onSubmit: (String) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationView {
            VStack(alignment: .leading, spacing: 10) {
                Text("粘贴单条或多行节点链接 (vless://, hy2://, tuic://, mierus://, vmess://, trojan://, ss://, wg://, anytls://)、Base64 订阅文本、Clash YAML、WireGuard .conf 或远程 https:// 订阅地址：")
                    .font(.caption)
                    .foregroundColor(.secondary)

                TextEditor(text: $text)
                    .font(.system(size: 12, design: .monospaced))
                    .padding(8)
                    .background(Color(UIColor.secondarySystemGroupedBackground))
                    .clipShape(RoundedRectangle(cornerRadius: 10))
            }
            .padding(16)
            .navigationTitle("批量文本导入")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("取消") { dismiss() }
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button("解析导入") {
                        let raw = text
                        dismiss()
                        onSubmit(raw)
                    }
                    .disabled(text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }
        }
    }
}
