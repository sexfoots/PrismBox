import Foundation
import Libbox
import NetworkExtension

public final class PacketTunnelProvider: NEPacketTunnelProvider {

    private let serviceQueue = DispatchQueue(label: "dev.prismbox.ios.tunnel.service")
    private lazy var platformInterface = TunnelPlatformInterface(tunnel: self)
    private var commandServer: LibboxCommandServer?
    private var activeProbePorts: [String: Int] = [:]
    private var activeNodeIdToTag: [String: String] = [:]
    private var activeClashApiPort: Int = 9090
    private var activeNodeName: String = ""
    private var activeNodeId: String = ""
    private var isStopping: Bool = false

    public override init() {
        setenv("QUIC_GO_DISABLE_ECN", "true", 1)
        setenv("QUIC_GO_DISABLE_GSO", "true", 1)
        LibboxPrepareCrashSignalHandlers()
        LibboxReinstallCrashSignalHandlers()
        super.init()
    }

    public override func startTunnel(options: [String: NSObject]?) async throws {
        AppGroup.appendTunnelLog("INFO", "启动 PrismBox NEPacketTunnelProvider (sing-box 1.14.7 + Mieru 3.40.0)")
        AppGroup.defaults.set("", forKey: AppGroup.Key.lastTunnelError)

        let sharedDir = AppGroup.sharedDirectory
        let workingDir = sharedDir.appendingPathComponent("Working", isDirectory: true)
        let tempDir = sharedDir.appendingPathComponent("Temp", isDirectory: true)
        try? FileManager.default.createDirectory(at: workingDir, withIntermediateDirectories: true)
        try? FileManager.default.createDirectory(at: tempDir, withIntermediateDirectories: true)

        let setupOpts = LibboxSetupOptions()
        setupOpts.basePath = sharedDir.path
        setupOpts.workingPath = workingDir.path
        setupOpts.tempPath = tempDir.path
        setupOpts.logMaxLines = 1500
        setupOpts.debug = false
        setupOpts.crashReportSource = "PrismBoxTunnel"
        setupOpts.appVersion = "106"
        setupOpts.appMarketingVersion = "1.3.2"
        setupOpts.oomKillerEnabled = true

        var setupErr: NSError?
        LibboxSetup(setupOpts, &setupErr)
        if let setupErr {
            let msg = "LibboxSetup 失败: \(setupErr.localizedDescription)"
            recordFatalError(msg)
            throw setupErr
        }

        var serverErr: NSError?
        guard let server = LibboxNewCommandServer(platformInterface, platformInterface, &serverErr) else {
            let err = serverErr ?? NSError(domain: "PrismBoxTunnel", code: 10, userInfo: [
                NSLocalizedDescriptionKey: "LibboxNewCommandServer 返回为空"
            ])
            recordFatalError("创建 CommandServer 失败: \(err.localizedDescription)")
            throw err
        }
        if let serverErr {
            recordFatalError("创建 CommandServer 错误: \(serverErr.localizedDescription)")
            throw serverErr
        }

        do {
            try server.start()
        } catch {
            recordFatalError("启动 CommandServer 失败: \(error.localizedDescription)")
            throw error
        }
        self.commandServer = server

        do {
            try await runOnServiceQueue { [self] in
                try compileAndReloadLocked()
            }
            AppGroup.appendTunnelLog("INFO", "系统级 TUN 隧道已就绪，当前节点: \(activeNodeName)")
        } catch {
            recordFatalError("启动代理服务失败: \(error.localizedDescription)")
            LibboxStopAllMieruProxies()
            server.close()
            self.commandServer = nil
            throw error
        }
    }

    public override func stopTunnel(with reason: NEProviderStopReason) async {
        AppGroup.appendTunnelLog("INFO", "正在关闭 TUN 隧道 (reason=\(reason.rawValue))")
        _ = try? await runOnServiceQueue { [self] in
            isStopping = true
            stopServiceInternal()
        }
        if let server = commandServer {
            try? await Task.sleep(nanoseconds: 80_000_000)
            server.close()
            commandServer = nil
        }
        AppGroup.defaults.set("", forKey: AppGroup.Key.activeNodeId)
        AppGroup.defaults.set("", forKey: AppGroup.Key.activeNodeName)
    }

    public override func handleAppMessage(_ messageData: Data) async -> Data? {
        guard let payload = try? JSONSerialization.jsonObject(with: messageData) as? [String: Any],
              let action = payload["action"] as? String else {
            return encodeJson(["ok": false, "error": "invalid_message"])
        }

        switch action {
        case "reload":
            do {
                try await runOnServiceQueue { [self] in
                    try compileAndReloadLocked()
                }
                return encodeJson([
                    "ok": true,
                    "activeNodeId": activeNodeId,
                    "activeNodeName": activeNodeName,
                    "probePorts": activeProbePorts
                ])
            } catch {
                AppGroup.appendTunnelLog("ERROR", "热重载失败: \(error.localizedDescription)")
                return encodeJson(["ok": false, "error": error.localizedDescription])
            }

        case "select_node":
            let requestedId = (payload["nodeId"] as? String) ?? ""
            if !requestedId.isEmpty,
               let targetTag = activeNodeIdToTag[requestedId],
               await switchSelectorViaClashApi(port: activeClashApiPort, outboundTag: targetTag) {
                activeNodeId = requestedId
                activeNodeName = targetTag
                AppGroup.defaults.set(requestedId, forKey: AppGroup.Key.activeNodeId)
                AppGroup.defaults.set(targetTag, forKey: AppGroup.Key.activeNodeName)
                AppGroup.appendTunnelLog("INFO", "已无损秒切出站节点 -> \(targetTag)")
                return encodeJson([
                    "ok": true,
                    "activeNodeId": activeNodeId,
                    "activeNodeName": activeNodeName,
                    "probePorts": activeProbePorts
                ])
            }
            // Fallback to full config reload if newly added node is not yet in active selector
            do {
                try await runOnServiceQueue { [self] in
                    try compileAndReloadLocked()
                }
                return encodeJson([
                    "ok": true,
                    "activeNodeId": activeNodeId,
                    "activeNodeName": activeNodeName,
                    "probePorts": activeProbePorts
                ])
            } catch {
                AppGroup.appendTunnelLog("ERROR", "切换重载失败: \(error.localizedDescription)")
                return encodeJson(["ok": false, "error": error.localizedDescription])
            }

        case "status":
            return encodeJson([
                "ok": true,
                "activeNodeId": activeNodeId,
                "activeNodeName": activeNodeName,
                "probePorts": activeProbePorts
            ])

        case "probe_group":
            let testUrl = (payload["testUrl"] as? String) ?? LatencyTester.defaultHttp204Url
            let requestedIds = (payload["nodeIds"] as? [String]) ?? Array(activeProbePorts.keys)
            // If newly imported nodes don't have probe ports in the running tunnel yet, hot-reload first
            if requestedIds.contains(where: { activeProbePorts[$0] == nil }) {
                try? await runOnServiceQueue { [self] in
                    try compileAndReloadLocked()
                }
                try? await Task.sleep(nanoseconds: 180_000_000)
            }
            let snapshotPorts = activeProbePorts
            let results = await measureBatchInExtension(nodeIds: requestedIds, portMap: snapshotPorts, testUrl: testUrl)
            return encodeJson([
                "ok": true,
                "latencies": results
            ])

        default:
            return encodeJson(["ok": false, "error": "unknown_action"])
        }
    }

    public override func sleep() async {
        commandServer?.pause()
    }

    public override func wake() {
        commandServer?.wake()
    }

    // MARK: - Internal Service Management

    func stopServiceInternal() {
        do {
            try commandServer?.closeService()
        } catch {
            AppGroup.appendTunnelLog("WARN", "closeService: \(error.localizedDescription)")
        }
        LibboxStopAllMieruProxies()
        activeProbePorts = [:]
        platformInterface.reset()
    }

    func reloadServiceSync() throws {
        var caught: Error?
        serviceQueue.sync {
            do {
                try compileAndReloadLocked()
            } catch {
                caught = error
            }
        }
        if let caught { throw caught }
    }

    private func compileAndReloadLocked() throws {
        guard !isStopping, let server = commandServer else {
            throw NSError(domain: "PrismBoxTunnel", code: 11, userInfo: [
                NSLocalizedDescriptionKey: "CommandServer 已停止"
            ])
        }

        let store = try loadStore()
        guard let selected = resolveSelectedNode(in: store) else {
            throw NSError(domain: "PrismBoxTunnel", code: 12, userInfo: [
                NSLocalizedDescriptionKey: "未找到可用节点，请先在客户端导入订阅或节点"
            ])
        }

        // Start in-process Mieru bridges for all Mieru nodes in the active group (and selected node)
        LibboxStopAllMieruProxies()
        var mieruPorts: [String: Int] = [:]
        let groupMieruNodes = store.nodes.filter {
            $0.protocolType == .mieru && ($0.groupId == selected.groupId || $0.id == selected.id)
        }
        for mNode in groupMieruNodes {
            let profileJson = SingBoxConfigBuilder.buildMieruProfileJson(mNode)
            let localPort = Int(LibboxStartMieruProxy(mNode.id, profileJson))
            if localPort > 0 {
                mieruPorts[mNode.id] = localPort
                AppGroup.appendTunnelLog("INFO", "Mieru 桥接就绪 [\(mNode.name)] -> 127.0.0.1:\(localPort)")
            } else {
                let reason = LibboxGetLastMieruError()
                AppGroup.appendTunnelLog("ERROR", "Mieru 启动失败 [\(mNode.name)]: \(reason)")
                if mNode.id == selected.id {
                    throw NSError(domain: "PrismBoxTunnel", code: 13, userInfo: [
                        NSLocalizedDescriptionKey: "Mieru 启动失败: \(reason)"
                    ])
                }
            }
        }

        let compiled = SingBoxConfigBuilder.buildTunnelConfig(
            selectedNode: selected,
            allNodes: store.nodes,
            settings: store.settings,
            mieruLocalPorts: mieruPorts,
            allocateProbePorts: true
        )

        try? compiled.configJson.write(to: AppGroup.activeConfigFileURL, atomically: true, encoding: .utf8)

        reasserting = true
        defer { reasserting = false }

        let overrideOpts = LibboxOverrideOptions()
        try server.startOrReloadService(compiled.configJson, options: overrideOpts)

        activeNodeId = selected.id
        activeNodeName = selected.name
        activeProbePorts = compiled.nodeIdToProbePort
        activeNodeIdToTag = compiled.nodeIdToTag
        activeClashApiPort = store.settings.clashApiPort
        AppGroup.defaults.set(selected.id, forKey: AppGroup.Key.activeNodeId)
        AppGroup.defaults.set(selected.name, forKey: AppGroup.Key.activeNodeName)
    }

    private func switchSelectorViaClashApi(port: Int, outboundTag: String) async -> Bool {
        guard let url = URL(string: "http://127.0.0.1:\(port)/proxies/proxy"),
              let body = try? JSONSerialization.data(withJSONObject: ["name": outboundTag]) else {
            return false
        }
        var req = URLRequest(url: url, timeoutInterval: 2.0)
        req.httpMethod = "PUT"
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        req.httpBody = body
        do {
            let (_, resp) = try await URLSession.shared.data(for: req)
            if let http = resp as? HTTPURLResponse {
                return (200...299).contains(http.statusCode)
            }
        } catch {
            AppGroup.appendTunnelLog("WARN", "Clash API 切换回退重载: \(error.localizedDescription)")
        }
        return false
    }

    private func measureBatchInExtension(
        nodeIds: [String],
        portMap: [String: Int],
        testUrl: String
    ) async -> [String: Int] {
        await withTaskGroup(of: (String, Int).self) { group in
            var activeTasks = 0
            var results: [String: Int] = [:]

            for nodeId in nodeIds {
                guard let port = portMap[nodeId], port > 0 else {
                    results[nodeId] = ProxyNode.latencyTimeout
                    continue
                }
                if activeTasks >= 6 {
                    if let (finishedId, ms) = await group.next() {
                        results[finishedId] = ms
                        activeTasks -= 1
                    }
                }
                activeTasks += 1
                group.addTask {
                    let ms = LatencyTester.measureRealDelay(localSocksPort: port, testUrl: testUrl, timeoutMs: 5500)
                    return (nodeId, ms)
                }
            }
            while let (finishedId, ms) = await group.next() {
                results[finishedId] = ms
            }
            return results
        }
    }

    private func loadStore() throws -> PersistedStore {
        let url = AppGroup.storeFileURL
        guard FileManager.default.fileExists(atPath: url.path) else {
            throw NSError(domain: "PrismBoxTunnel", code: 14, userInfo: [
                NSLocalizedDescriptionKey: "共享存储文件不存在，请先打开 PrismBox 主界面"
            ])
        }
        let data = try Data(contentsOf: url)
        return try JSONDecoder().decode(PersistedStore.self, from: data)
    }

    private func resolveSelectedNode(in store: PersistedStore) -> ProxyNode? {
        if let match = store.nodes.first(where: { $0.id == store.selectedNodeId }) {
            return match
        }
        if let groupFirst = store.nodes.first(where: { $0.groupId == store.selectedGroupId }) {
            return groupFirst
        }
        return store.nodes.first
    }

    private func recordFatalError(_ message: String) {
        AppGroup.appendTunnelLog("ERROR", message)
        AppGroup.defaults.set(message, forKey: AppGroup.Key.lastTunnelError)
    }

    private func runOnServiceQueue<T>(_ block: @escaping () throws -> T) async throws -> T {
        try await withCheckedThrowingContinuation { continuation in
            serviceQueue.async {
                continuation.resume(with: Result { try block() })
            }
        }
    }

    private func encodeJson(_ dict: [String: Any]) -> Data? {
        try? JSONSerialization.data(withJSONObject: dict)
    }
}
