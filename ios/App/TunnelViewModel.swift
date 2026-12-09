import Combine
import CoreImage
import CoreImage.CIFilterBuiltins
import Foundation
import NetworkExtension
import SwiftUI
import UIKit

@MainActor
public final class TunnelViewModel: ObservableObject {

    public static let tunnelBundleIdentifier = "dev.prismbox.ios.tunnel"

    @Published public var store: PersistedStore = PersistedStore()
    @Published public var vpnStatus: NEVPNStatus = .disconnected
    @Published public var isTestingLatency: Bool = false
    @Published public var isUpdatingSubscription: Bool = false
    @Published public var searchQuery: String = ""
    @Published public var toastMessage: String?
    @Published public var tunnelLogs: [String] = []
    @Published public var connectedSince: Date?

    private var tunnelManager: NETunnelProviderManager?
    private var statusObserver: NSObjectProtocol?

    public init() {
        loadPersistedStore()
        refreshLogs()
        observeVpnStatus()
        Task {
            await reloadTunnelManager()
        }
    }

    deinit {
        if let statusObserver {
            NotificationCenter.default.removeObserver(statusObserver)
        }
    }

    // MARK: - Computed Properties

    public var currentGroupNodes: [ProxyNode] {
        let q = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return store.nodes.filter { node in
            guard node.groupId == store.selectedGroupId else { return false }
            if q.isEmpty { return true }
            return node.name.lowercased().contains(q)
                || node.server.lowercased().contains(q)
                || node.protocolType.displayName.lowercased().contains(q)
        }
    }

    public var selectedNode: ProxyNode? {
        store.nodes.first(where: { $0.id == store.selectedNodeId })
            ?? store.nodes.first(where: { $0.groupId == store.selectedGroupId })
            ?? store.nodes.first
    }

    public var isConnected: Bool {
        vpnStatus == .connected
    }

    public var isTransitioning: Bool {
        vpnStatus == .connecting || vpnStatus == .disconnecting || vpnStatus == .reasserting
    }

    public var statusText: String {
        switch vpnStatus {
        case .connected:
            let activeName = AppGroup.defaults.string(forKey: AppGroup.Key.activeNodeName)
                ?? selectedNode?.name ?? "已连接"
            return "已连接 · \(activeName)"
        case .connecting:
            return "正在建立 TUN 隧道..."
        case .reasserting:
            return "正在热切换路由..."
        case .disconnecting:
            return "正在断开..."
        case .disconnected:
            return "未连接 · 就绪"
        case .invalid:
            return "VPN 配置未安装"
        @unknown default:
            return "未知状态"
        }
    }

    // MARK: - Persistence

    public func loadPersistedStore() {
        let url = AppGroup.storeFileURL
        if FileManager.default.fileExists(atPath: url.path),
           let data = try? Data(contentsOf: url),
           let decoded = try? JSONDecoder().decode(PersistedStore.self, from: data) {
            store = decoded
            ensureDefaultGroupAndSelection()
        } else {
            store = PersistedStore()
            saveStore()
        }
    }

    public func saveStore() {
        ensureDefaultGroupAndSelection()
        if let data = try? JSONEncoder().encode(store) {
            try? data.write(to: AppGroup.storeFileURL, options: .atomic)
        }
    }

    private func ensureDefaultGroupAndSelection() {
        if store.groups.isEmpty {
            store.groups = [SubscriptionGroup(id: ProxyNode.defaultGroupId, name: "默认分组")]
        }
        if !store.groups.contains(where: { $0.id == store.selectedGroupId }) {
            store.selectedGroupId = store.groups[0].id
        }
        if !store.nodes.contains(where: { $0.id == store.selectedNodeId }) {
            store.selectedNodeId = store.nodes.first(where: { $0.groupId == store.selectedGroupId })?.id
                ?? store.nodes.first?.id ?? ""
        }
    }

    // MARK: - VPN Tunnel Lifecycle

    private func observeVpnStatus() {
        statusObserver = NotificationCenter.default.addObserver(
            forName: .NEVPNStatusDidChange,
            object: nil,
            queue: .main
        ) { [weak self] notification in
            guard let self,
                  let conn = notification.object as? NEVPNConnection else { return }
            Task { @MainActor in
                self.vpnStatus = conn.status
                self.connectedSince = conn.connectedDate
                self.refreshLogs()
                if conn.status == .disconnected,
                   let err = AppGroup.defaults.string(forKey: AppGroup.Key.lastTunnelError),
                   !err.isEmpty {
                    self.showToast(err)
                    AppGroup.defaults.set("", forKey: AppGroup.Key.lastTunnelError)
                }
            }
        }
    }

    public func reloadTunnelManager() async {
        do {
            let managers = try await NETunnelProviderManager.loadAllFromPreferences()
            if let existing = managers.first(where: {
                ($0.protocolConfiguration as? NETunnelProviderProtocol)?.providerBundleIdentifier == Self.tunnelBundleIdentifier
            }) {
                tunnelManager = existing
                vpnStatus = existing.connection.status
                connectedSince = existing.connection.connectedDate
            }
        } catch {
            AppGroup.appendTunnelLog("WARN", "加载 VPN 配置失败: \(error.localizedDescription)")
        }
    }

    private func ensureInstalledTunnelManager() async throws -> NETunnelProviderManager {
        let managers = try await NETunnelProviderManager.loadAllFromPreferences()
        let manager = managers.first(where: {
            ($0.protocolConfiguration as? NETunnelProviderProtocol)?.providerBundleIdentifier == Self.tunnelBundleIdentifier
        }) ?? NETunnelProviderManager()

        let proto = NETunnelProviderProtocol()
        proto.providerBundleIdentifier = Self.tunnelBundleIdentifier
        proto.serverAddress = "PrismBox sing-box 1.14.7"
        proto.disconnectOnSleep = false

        manager.protocolConfiguration = proto
        manager.localizedDescription = "PrismBox"
        manager.isEnabled = true

        try await manager.saveToPreferences()
        try await manager.loadFromPreferences()
        self.tunnelManager = manager
        return manager
    }

    public func toggleTunnel() {
        Task {
            if isConnected || vpnStatus == .connecting || vpnStatus == .reasserting {
                tunnelManager?.connection.stopVPNTunnel()
            } else {
                await startTunnel()
            }
        }
    }

    public func startTunnel() async {
        guard selectedNode != nil else {
            showToast("请先导入订阅或添加节点")
            return
        }
        saveStore()
        do {
            let manager = try await ensureInstalledTunnelManager()
            try manager.connection.startVPNTunnel()
            vpnStatus = manager.connection.status
        } catch {
            showToast("启动 VPN 失败: \(error.localizedDescription)")
            AppGroup.appendTunnelLog("ERROR", "startVPNTunnel 失败: \(error.localizedDescription)")
            refreshLogs()
        }
    }

    public func hotReloadIfConnected() {
        saveStore()
        guard isConnected,
              let session = tunnelManager?.connection as? NETunnelProviderSession else {
            return
        }
        guard let req = try? JSONSerialization.data(withJSONObject: ["action": "reload"]) else { return }
        do {
            try session.sendProviderMessage(req) { [weak self] responseData in
                Task { @MainActor in
                    guard let self else { return }
                    self.refreshLogs()
                    if let data = responseData,
                       let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                       (json["ok"] as? Bool) == false,
                       let errMsg = json["error"] as? String {
                        self.showToast("切换失败: \(errMsg)")
                    }
                }
            }
        } catch {
            showToast("发送热重载指令失败: \(error.localizedDescription)")
        }
    }

    // MARK: - Node Selection & CRUD

    public func selectNode(_ node: ProxyNode) {
        store.selectedNodeId = node.id
        saveStore()
        guard isConnected,
              let session = tunnelManager?.connection as? NETunnelProviderSession,
              let req = try? JSONSerialization.data(withJSONObject: [
                  "action": "select_node",
                  "nodeId": node.id
              ]) else {
            return
        }
        try? session.sendProviderMessage(req) { [weak self] responseData in
            Task { @MainActor in
                guard let self else { return }
                self.refreshLogs()
                if let data = responseData,
                   let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                   (json["ok"] as? Bool) == false,
                   let errMsg = json["error"] as? String {
                    self.showToast("切换失败: \(errMsg)")
                }
            }
        }
    }

    public func selectGroup(_ groupId: String) {
        store.selectedGroupId = groupId
        saveStore()
    }

    public func upsertNode(_ node: ProxyNode) {
        if let idx = store.nodes.firstIndex(where: { $0.id == node.id }) {
            store.nodes[idx] = node
        } else {
            var inserted = node
            inserted.groupId = store.selectedGroupId
            store.nodes.append(inserted)
            if store.selectedNodeId.isEmpty {
                store.selectedNodeId = inserted.id
            }
        }
        if store.selectedNodeId == node.id {
            hotReloadIfConnected()
        } else {
            saveStore()
        }
    }

    public func deleteNode(_ node: ProxyNode) {
        store.nodes.removeAll { $0.id == node.id }
        hotReloadIfConnected()
    }

    public func duplicateNode(_ node: ProxyNode) {
        var copy = node
        copy.id = UUID().uuidString
        copy.name = "\(node.name) (副本)"
        copy.latencyMs = ProxyNode.latencyUntested
        store.nodes.append(copy)
        hotReloadIfConnected()
        showToast("已复制节点")
    }

    public func sortCurrentGroupByLatency() {
        let groupId = store.selectedGroupId
        let groupNodes = store.nodes.filter { $0.groupId == groupId }.sorted { a, b in
            let la = a.latencyMs > 0 ? a.latencyMs : Int.max
            let lb = b.latencyMs > 0 ? b.latencyMs : Int.max
            if la != lb { return la < lb }
            return a.name < b.name
        }
        var rebuilt: [ProxyNode] = []
        var inserted = false
        for n in store.nodes {
            if n.groupId == groupId {
                if !inserted {
                    rebuilt.append(contentsOf: groupNodes)
                    inserted = true
                }
            } else {
                rebuilt.append(n)
            }
        }
        store.nodes = rebuilt
        saveStore()
        showToast("已按真实延迟升序排列")
    }

    public func removeTimeoutNodesInCurrentGroup() {
        let before = store.nodes.count
        store.nodes.removeAll { $0.groupId == store.selectedGroupId && $0.latencyMs == ProxyNode.latencyTimeout }
        let removed = before - store.nodes.count
        saveStore()
        showToast(removed > 0 ? "已清理 \(removed) 个超时节点" : "当前分组没有超时节点")
    }

    // MARK: - Clipboard & Deep-Link Import

    public func importFromClipboard() {
        guard let raw = UIPasteboard.general.string?.trimmingCharacters(in: .whitespacesAndNewlines),
              !raw.isEmpty else {
            showToast("剪贴板为空")
            return
        }
        importRawTextOrSubscriptionUrl(raw)
    }

    public func importRawTextOrSubscriptionUrl(_ raw: String) {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }

        // Check if clipboard is a single HTTP(S) subscription link without proxy userinfo
        if (trimmed.lowercased().hasPrefix("https://") || trimmed.lowercased().hasPrefix("http://"))
            && !trimmed.contains("\n")
            && !trimmed.contains("@") {
            let hostTitle = URL(string: trimmed)?.host ?? "远程订阅"
            Task {
                await addOrUpdateRemoteSubscription(name: hostTitle, url: trimmed)
            }
            return
        }

        let parsed = SubscriptionParser.parseContent(trimmed, groupId: store.selectedGroupId)
        guard !parsed.isEmpty else {
            showToast("未识别到有效节点或订阅链接")
            return
        }
        store.nodes.append(contentsOf: parsed)
        if store.selectedNodeId.isEmpty, let first = parsed.first {
            store.selectedNodeId = first.id
        }
        hotReloadIfConnected()
        showToast("成功导入 \(parsed.count) 个节点")
    }

    public func handleIncomingURL(_ url: URL) {
        let abs = url.absoluteString
        if let single = ProtocolUriCodec.parseSingleLink(abs, groupId: store.selectedGroupId) {
            store.nodes.append(single)
            hotReloadIfConnected()
            showToast("已导入节点: \(single.name)")
            return
        }

        guard let comps = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return }
        var queryMap: [String: String] = [:]
        for item in comps.queryItems ?? [] {
            if let val = item.value {
                queryMap[item.name.lowercased()] = val
            }
        }
        if let remoteUrl = queryMap["url"] ?? queryMap["config"] {
            let subName = queryMap["name"] ?? URL(string: remoteUrl)?.host ?? "外部导入订阅"
            Task {
                await addOrUpdateRemoteSubscription(name: subName, url: remoteUrl)
            }
        }
    }

    // MARK: - Subscriptions

    public func addLocalGroup(name: String) {
        let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        let group = SubscriptionGroup(name: clean)
        store.groups.append(group)
        store.selectedGroupId = group.id
        saveStore()
    }

    public func addOrUpdateRemoteSubscription(id: String? = nil, name: String, url: String) async {
        let cleanUrl = url.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let reqUrl = URL(string: cleanUrl) else {
            showToast("订阅 URL 格式无效")
            return
        }

        isUpdatingSubscription = true
        defer { isUpdatingSubscription = false }

        var group: SubscriptionGroup
        if let id, let existing = store.groups.first(where: { $0.id == id }) {
            group = existing
            group.name = name.isEmpty ? existing.name : name
            group.url = cleanUrl
        } else if let existingByUrl = store.groups.first(where: { $0.url == cleanUrl }) {
            group = existingByUrl
            if !name.isEmpty { group.name = name }
        } else {
            group = SubscriptionGroup(name: name.isEmpty ? (reqUrl.host ?? "远程订阅") : name, url: cleanUrl)
            store.groups.append(group)
        }

        var request = URLRequest(url: reqUrl, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 20)
        request.setValue(group.userAgent, forHTTPHeaderField: "User-Agent")

        do {
            let (data, response) = try await URLSession.shared.data(for: request)
            guard let httpResp = response as? HTTPURLResponse, (200...299).contains(httpResp.statusCode) else {
                let code = (response as? HTTPURLResponse)?.statusCode ?? -1
                showToast("订阅拉取失败 (HTTP \(code))")
                return
            }
            let body = String(data: data, encoding: .utf8) ?? String(decoding: data, as: UTF8.self)
            let parsedNodes = SubscriptionParser.parseContent(body, groupId: group.id)
            guard !parsedNodes.isEmpty else {
                showToast("订阅内容未解析出可用节点")
                return
            }

            if let headerVal = httpResp.value(forHTTPHeaderField: "Subscription-Userinfo"),
               let info = SubscriptionParser.parseUserInfoHeader(headerVal) {
                group.uploadBytes = info.uploadBytes
                group.downloadBytes = info.downloadBytes
                group.totalBytes = info.totalBytes
                group.expireEpochSec = info.expireEpochSec
            }
            group.lastUpdatedAt = Int64(Date().timeIntervalSince1970)

            if let gIdx = store.groups.firstIndex(where: { $0.id == group.id }) {
                store.groups[gIdx] = group
            }
            store.nodes.removeAll { $0.groupId == group.id }
            store.nodes.append(contentsOf: parsedNodes)
            store.selectedGroupId = group.id
            store.selectedNodeId = parsedNodes[0].id
            hotReloadIfConnected()
            showToast("订阅更新成功：共 \(parsedNodes.count) 个节点")
        } catch {
            showToast("订阅请求错误: \(error.localizedDescription)")
        }
    }

    public func updateAllRemoteSubscriptions() {
        Task {
            let remotes = store.groups.filter(\.isRemote)
            guard !remotes.isEmpty else {
                showToast("当前没有远程订阅分组")
                return
            }
            for g in remotes {
                await addOrUpdateRemoteSubscription(id: g.id, name: g.name, url: g.url)
            }
        }
    }

    public func deleteGroup(_ group: SubscriptionGroup) {
        guard group.id != ProxyNode.defaultGroupId else {
            showToast("默认分组不可删除")
            return
        }
        store.nodes.removeAll { $0.groupId == group.id }
        store.groups.removeAll { $0.id == group.id }
        store.selectedGroupId = ProxyNode.defaultGroupId
        saveStore()
    }

    // MARK: - True 1-RTT Latency Testing (Connected & Disconnected)

    public func testCurrentGroupLatency() {
        let targets = currentGroupNodes.filter { $0.protocolType != .customJson }
        guard !targets.isEmpty, !isTestingLatency else { return }
        runLatencyProbe(for: targets)
    }

    public func testSingleNodeLatency(_ node: ProxyNode) {
        guard node.protocolType != .customJson, !isTestingLatency else { return }
        runLatencyProbe(for: [node])
    }

    private func runLatencyProbe(for targets: [ProxyNode]) {
        isTestingLatency = true
        let targetIds = Set(targets.map(\.id))
        for idx in store.nodes.indices where targetIds.contains(store.nodes[idx].id) {
            store.nodes[idx].latencyMs = ProxyNode.latencyTesting
        }

        Task {
            defer {
                isTestingLatency = false
                saveStore()
            }

            if isConnected, let session = tunnelManager?.connection as? NETunnelProviderSession {
                let reqDict: [String: Any] = [
                    "action": "probe_group",
                    "nodeIds": targets.map(\.id),
                    "testUrl": store.settings.urlTestUrl
                ]
                if let reqData = try? JSONSerialization.data(withJSONObject: reqDict),
                   let respData = await sendTunnelMessageAsync(session: session, data: reqData),
                   let json = try? JSONSerialization.jsonObject(with: respData) as? [String: Any],
                   let latencies = json["latencies"] as? [String: Int] {
                    for (nodeId, ms) in latencies {
                        updateNodeLatency(id: nodeId, ms: ms)
                    }
                    let missing = targets.filter { latencies[$0.id] == nil }
                    if missing.isEmpty {
                        return
                    }
                    // Probe any overflow nodes (>48) using in-app engine rather than marking timeout
                    let allSnapshot = store.nodes
                    let cfgSnapshot = store.settings
                    await InAppProbeEngine.probeBatch(
                        targets: missing,
                        allNodes: allSnapshot,
                        settings: cfgSnapshot
                    ) { [weak self] nId, ms in
                        self?.updateNodeLatency(id: nId, ms: ms)
                    }
                    return
                }
            }

            // Disconnected (or fallback): use in-app multi-port sing-box + Mieru probe engine
            let allNodesSnapshot = store.nodes
            let settingsSnapshot = store.settings
            await InAppProbeEngine.probeBatch(
                targets: targets,
                allNodes: allNodesSnapshot,
                settings: settingsSnapshot
            ) { [weak self] nodeId, ms in
                self?.updateNodeLatency(id: nodeId, ms: ms)
            }
        }
    }

    private func updateNodeLatency(id: String, ms: Int) {
        if let idx = store.nodes.firstIndex(where: { $0.id == id }) {
            store.nodes[idx].latencyMs = ms
        }
    }

    private func sendTunnelMessageAsync(session: NETunnelProviderSession, data: Data) async -> Data? {
        await withCheckedContinuation { continuation in
            do {
                try session.sendProviderMessage(data) { resp in
                    continuation.resume(returning: resp)
                }
            } catch {
                continuation.resume(returning: nil)
            }
        }
    }

    // MARK: - Routing Settings & Logs

    public func updateRoutingMode(_ mode: RoutingMode) {
        store.settings.routingMode = mode
        hotReloadIfConnected()
    }

    public func applySettings(_ newSettings: AppSettings) {
        store.settings = newSettings
        hotReloadIfConnected()
    }

    public func refreshLogs() {
        tunnelLogs = AppGroup.readTunnelLogs()
    }

    public func clearLogs() {
        AppGroup.clearTunnelLogs()
        tunnelLogs = []
    }

    public func showToast(_ text: String) {
        toastMessage = text
        Task {
            try? await Task.sleep(nanoseconds: 2_800_000_000)
            if toastMessage == text {
                toastMessage = nil
            }
        }
    }

    // MARK: - QR Code Generation

    public static func generateQRCodeImage(from text: String) -> UIImage? {
        let context = CIContext()
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage else { return nil }
        let scaled = output.transformed(by: CGAffineTransform(scaleX: 8, y: 8))
        guard let cgImg = context.createCGImage(scaled, from: scaled.extent) else { return nil }
        return UIImage(cgImage: cgImg)
    }
}
