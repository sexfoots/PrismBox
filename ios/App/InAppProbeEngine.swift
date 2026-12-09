import Foundation
import Libbox
import Network
import UIKit

/// Lightweight `LibboxPlatformInterfaceProtocol` used exclusively inside the foreground SwiftUI app
/// when the system VPN tunnel is disconnected, enabling full 13-protocol True 1-RTT batch probing
/// (including HY2/TUIC QUIC, VLESS-Reality, WireGuard, and Mieru) without starting the system TUN.
final class InAppProbePlatformInterface: NSObject, LibboxPlatformInterfaceProtocol, LibboxCommandServerHandlerProtocol {

    private var nwMonitor: NWPathMonitor?

    func localDNSTransport() -> (any LibboxLocalDNSTransportProtocol)? { nil }
    func usePlatformAutoDetectInterfaceControl() -> Bool { false }
    func autoDetectInterfaceControl(_ fd: Int32) throws {}
    func usePlatformAutoDetectControl() -> Bool { false }
    func autoDetectControl(_ fd: Int32) throws {}

    func openTun(_ options: (any LibboxTunOptionsProtocol)?, ret0_: UnsafeMutablePointer<Int32>?) throws {
        throw NSError(domain: "InAppProbe", code: -1, userInfo: [
            NSLocalizedDescriptionKey: "In-app probe config does not open TUN"
        ])
    }

    func findConnectionOwner(
        _ ipProtocol: Int32,
        sourceAddress: String?,
        sourcePort: Int32,
        destinationAddress: String?,
        destinationPort: Int32
    ) throws -> LibboxConnectionOwner {
        throw NSError(domain: "InAppProbe", code: -1, userInfo: nil)
    }

    private static func isVirtualInterface(_ name: String) -> Bool {
        let lower = name.lowercased()
        return lower.hasPrefix("utun")
            || lower.hasPrefix("ipsec")
            || lower.hasPrefix("ppp")
            || lower.hasPrefix("lo")
            || lower.hasPrefix("awdl")
            || lower.hasPrefix("llw")
    }

    private static func pickPhysicalInterface(_ path: Network.NWPath) -> Network.NWInterface? {
        let list = path.availableInterfaces.filter { !isVirtualInterface($0.name) }
        if let wifi = list.first(where: { $0.type == .wifi }) { return wifi }
        if let eth = list.first(where: { $0.type == .wiredEthernet }) { return eth }
        if let cell = list.first(where: { $0.type == .cellular }) { return cell }
        return list.first ?? path.availableInterfaces.first
    }

    func startDefaultInterfaceMonitor(_ listener: (any LibboxInterfaceUpdateListenerProtocol)?) throws {
        guard let listener else { return }
        let monitor = NWPathMonitor()
        nwMonitor = monitor
        let sem = DispatchSemaphore(value: 0)
        monitor.pathUpdateHandler = { path in
            if path.status != .unsatisfied, let chosen = Self.pickPhysicalInterface(path) {
                listener.updateDefaultInterface(
                    chosen.name,
                    interfaceIndex: Int32(chosen.index),
                    isExpensive: path.isExpensive,
                    isConstrained: path.isConstrained
                )
            }
            sem.signal()
            monitor.pathUpdateHandler = { updated in
                if updated.status != .unsatisfied, let f = Self.pickPhysicalInterface(updated) {
                    listener.updateDefaultInterface(
                        f.name,
                        interfaceIndex: Int32(f.index),
                        isExpensive: updated.isExpensive,
                        isConstrained: updated.isConstrained
                    )
                }
            }
        }
        monitor.start(queue: DispatchQueue.global(qos: .utility))
        _ = sem.wait(timeout: .now() + .milliseconds(800))
    }

    func closeDefaultInterfaceMonitor(_ listener: (any LibboxInterfaceUpdateListenerProtocol)?) throws {
        nwMonitor?.cancel()
        nwMonitor = nil
    }

    func getInterfaces() throws -> any LibboxNetworkInterfaceIteratorProtocol {
        guard let path = nwMonitor?.currentPath, path.status != .unsatisfied else {
            return ArrayIterator([])
        }
        let filtered = path.availableInterfaces.filter { !Self.isVirtualInterface($0.name) }
        let source = filtered.isEmpty ? path.availableInterfaces : filtered
        let items: [LibboxNetworkInterface] = source.map {
            let item = LibboxNetworkInterface()
            item.name = $0.name
            item.index = Int32($0.index)
            switch $0.type {
            case .wifi: item.type = LibboxInterfaceTypeWIFI
            case .cellular: item.type = LibboxInterfaceTypeCellular
            case .wiredEthernet: item.type = LibboxInterfaceTypeEthernet
            default: item.type = LibboxInterfaceTypeOther
            }
            return item
        }
        return ArrayIterator(items)
    }

    private final class ArrayIterator: NSObject, LibboxNetworkInterfaceIteratorProtocol {
        private var iter: IndexingIterator<[LibboxNetworkInterface]>
        private var curr: LibboxNetworkInterface?
        init(_ list: [LibboxNetworkInterface]) { self.iter = list.makeIterator() }
        func hasNext() -> Bool { curr = iter.next(); return curr != nil }
        func next() -> LibboxNetworkInterface? { curr }
    }

    func underNetworkExtension() -> Bool { false }
    func includeAllNetworks() -> Bool { false }
    func readWIFIState() -> LibboxWIFIState? { nil }
    func clearDNSCache() {}
    func send(_ notification: LibboxNotification?) throws {}
    func cancelNotification(_ identifier: String?, typeID: Int32) throws {}
    func startNeighborMonitor(_ listener: (any LibboxNeighborUpdateListenerProtocol)?) throws {}
    func closeNeighborMonitor(_ listener: (any LibboxNeighborUpdateListenerProtocol)?) throws {}
    func registerMyInterface(_ name: String?) {}
    func usePlatformShell() -> Bool { false }
    func checkPlatformShell() throws { throw NSError(domain: "InAppProbe", code: -1) }
    func openShellSession(
        _ user: LibboxPlatformUser?,
        command: String?,
        environ: (any LibboxStringIteratorProtocol)?,
        term: String?,
        rows: Int32,
        cols: Int32
    ) throws -> any LibboxShellSessionProtocol {
        throw NSError(domain: "InAppProbe", code: -1)
    }
    func lookupUser(_ username: String?) throws -> LibboxPlatformUser {
        throw NSError(domain: "InAppProbe", code: -1)
    }
    func lookupSFTPServer(_ error: NSErrorPointer) -> String {
        error?.pointee = NSError(domain: "InAppProbe", code: -1)
        return ""
    }
    func readSystemSSHHostKey(_ error: NSErrorPointer) -> String {
        error?.pointee = NSError(domain: "InAppProbe", code: -1)
        return ""
    }
    func tailscaleHostname() -> String { UIDevice.current.name }
    func usePlatformBridge() -> Bool { false }
    func createBridge(_ options: LibboxBridgeOptions?) throws -> any LibboxBridgeSessionProtocol {
        throw NSError(domain: "InAppProbe", code: -1)
    }
    func writeLog(_ message: String?) {}
    func systemCertificates() -> (any LibboxStringIteratorProtocol)? { nil }

    // MARK: - LibboxCommandServerHandlerProtocol
    func serviceStop() throws {}
    func serviceReload() throws {}
    func getSystemProxyStatus() throws -> LibboxSystemProxyStatus { LibboxSystemProxyStatus() }
    func setSystemProxyEnabled(_ enabled: Bool) throws {}
    func triggerNativeCrash() throws {}
    func writeDebugMessage(_ message: String?) {}
    func connectSSHAgent(_ ret0_: UnsafeMutablePointer<Int32>?) throws {
        throw NSError(domain: "InAppProbe", code: -1)
    }
}

enum InAppProbeEngine {

    private static var sharedServer: LibboxCommandServer?
    private static var sharedPlatform: InAppProbePlatformInterface?
    private static let setupLock = NSLock()

    private static func acquireProbeServer() -> LibboxCommandServer? {
        setupLock.lock()
        defer { setupLock.unlock() }
        if let existing = sharedServer {
            return existing
        }

        setenv("QUIC_GO_DISABLE_ECN", "true", 1)
        setenv("QUIC_GO_DISABLE_GSO", "true", 1)

        // Use short NSTemporaryDirectory() path + TCP listen port so Darwin 104-byte sockaddr_un sun_path is never touched
        let probeRoot = URL(fileURLWithPath: NSTemporaryDirectory(), isDirectory: true)
            .appendingPathComponent("pb", isDirectory: true)
        let working = probeRoot.appendingPathComponent("w", isDirectory: true)
        let temp = probeRoot.appendingPathComponent("t", isDirectory: true)
        try? FileManager.default.createDirectory(at: working, withIntermediateDirectories: true)
        try? FileManager.default.createDirectory(at: temp, withIntermediateDirectories: true)

        let cmdPort = LatencyTester.allocateFreeLoopbackPorts(count: 1).first ?? 49271

        let opts = LibboxSetupOptions()
        opts.basePath = probeRoot.path
        opts.workingPath = working.path
        opts.tempPath = temp.path
        opts.commandServerListenPort = Int32(cmdPort)
        opts.commandServerSecret = UUID().uuidString
        opts.logMaxLines = 500
        opts.debug = false
        opts.crashReportSource = "PrismBoxAppProbe"
        opts.appVersion = "106"
        opts.appMarketingVersion = "1.3.2"
        opts.oomKillerEnabled = false

        var setupErr: NSError?
        LibboxSetup(opts, &setupErr)
        if let setupErr {
            AppGroup.appendTunnelLog("ERROR", "离线测速初始化失败: \(setupErr.localizedDescription)")
            return nil
        }

        let platform = InAppProbePlatformInterface()
        var serverErr: NSError?
        guard let server = LibboxNewCommandServer(platform, platform, &serverErr), serverErr == nil else {
            AppGroup.appendTunnelLog("ERROR", "离线测速服务创建失败: \(serverErr?.localizedDescription ?? "unknown")")
            return nil
        }
        do {
            try server.start()
            sharedPlatform = platform
            sharedServer = server
            return server
        } catch {
            AppGroup.appendTunnelLog("ERROR", "离线测速服务监听失败: \(error.localizedDescription)")
            return nil
        }
    }

    static func probeBatch(
        targets: [ProxyNode],
        allNodes: [ProxyNode],
        settings: AppSettings,
        onEachResult: @escaping @MainActor @Sendable (String, Int) -> Void
    ) async {
        guard let server = acquireProbeServer() else {
            for t in targets { await onEachResult(t.id, ProxyNode.latencyTimeout) }
            return
        }

        // Split into chunks of 32 nodes per ephemeral sing-box instance to keep fd usage low
        let chunks = stride(from: 0, to: targets.count, by: 32).map {
            Array(targets[$0..<min($0 + 32, targets.count)])
        }

        for chunk in chunks {
            var mieruPorts: [String: Int] = [:]
            var startedMieruIds: [String] = []
            for n in chunk where n.protocolType == .mieru {
                let json = SingBoxConfigBuilder.buildMieruProfileJson(n)
                let port = Int(LibboxStartMieruProxy("probe-\(n.id)", json))
                if port > 0 {
                    mieruPorts[n.id] = port
                    startedMieruIds.append("probe-\(n.id)")
                }
            }

            let compiled = SingBoxConfigBuilder.buildStandaloneBatchProbeConfig(
                targetNodes: chunk,
                allNodes: allNodes,
                settings: settings,
                mieruLocalPorts: mieruPorts
            )

            guard !compiled.nodeIdToProbePort.isEmpty else {
                for mId in startedMieruIds { LibboxStopMieruProxy(mId) }
                for n in chunk { await onEachResult(n.id, ProxyNode.latencyTimeout) }
                continue
            }

            do {
                try server.startOrReloadService(compiled.configJson, options: LibboxOverrideOptions())
                // Allow physical interface binding and loopback listeners to settle
                try? await Task.sleep(nanoseconds: 260_000_000)

                let testUrl = settings.urlTestUrl
                await withTaskGroup(of: (String, Int).self) { group in
                    var running = 0
                    for node in chunk {
                        guard let localPort = compiled.nodeIdToProbePort[node.id], localPort > 0 else {
                            await onEachResult(node.id, ProxyNode.latencyTimeout)
                            continue
                        }
                        if running >= 8 {
                            if let (doneId, ms) = await group.next() {
                                await onEachResult(doneId, ms)
                                running -= 1
                            }
                        }
                        running += 1
                        group.addTask {
                            let ms = LatencyTester.measureRealDelay(
                                localSocksPort: localPort,
                                testUrl: testUrl,
                                timeoutMs: 4000
                            )
                            return (node.id, ms)
                        }
                    }
                    while let (doneId, ms) = await group.next() {
                        await onEachResult(doneId, ms)
                    }
                }
            } catch {
                AppGroup.appendTunnelLog("WARN", "离线测速实例异常: \(error.localizedDescription)")
                for n in chunk { await onEachResult(n.id, ProxyNode.latencyTimeout) }
            }

            try? server.closeService()
            for mId in startedMieruIds { LibboxStopMieruProxy(mId) }
        }
    }
}
