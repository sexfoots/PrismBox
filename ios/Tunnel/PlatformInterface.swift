import Darwin
import Foundation
import Libbox
import Network
import NetworkExtension
import UIKit
import UserNotifications

public final class TunnelPlatformInterface: NSObject, LibboxPlatformInterfaceProtocol, LibboxCommandServerHandlerProtocol {

    private weak var tunnel: PacketTunnelProvider?
    private var networkSettings: NEPacketTunnelNetworkSettings?
    private var nwMonitor: NWPathMonitor?
    private var lastNetworkPath: String?

    public init(tunnel: PacketTunnelProvider?) {
        self.tunnel = tunnel
        super.init()
    }

    public func reset() {
        networkSettings = nil
        nwMonitor?.cancel()
        nwMonitor = nil
        lastNetworkPath = nil
    }

    // MARK: - Synchronous Bridge for Go Callback Threads

    private func runBlocking<T>(_ operation: @escaping () async throws -> T) throws -> T {
        let semaphore = DispatchSemaphore(value: 0)
        var result: Result<T, Error>?
        Task.detached(priority: .userInitiated) {
            do {
                let value = try await operation()
                result = .success(value)
            } catch {
                result = .failure(error)
            }
            semaphore.signal()
        }
        semaphore.wait()
        return try result!.get()
    }

    private func runBlockingNoThrow<T>(_ operation: @escaping () async -> T) -> T {
        let semaphore = DispatchSemaphore(value: 0)
        var output: T!
        Task.detached(priority: .userInitiated) {
            output = await operation()
            semaphore.signal()
        }
        semaphore.wait()
        return output
    }

    // MARK: - LibboxPlatformInterfaceProtocol (sing-box v1.14.7)

    public func localDNSTransport() -> (any LibboxLocalDNSTransportProtocol)? {
        nil
    }

    public func usePlatformAutoDetectInterfaceControl() -> Bool {
        false
    }

    public func autoDetectInterfaceControl(_ fd: Int32) throws {}

    // Forward-compat helpers for newer libbox revisions
    public func usePlatformAutoDetectControl() -> Bool {
        false
    }

    public func autoDetectControl(_ fd: Int32) throws {}

    public func openTun(_ options: (any LibboxTunOptionsProtocol)?, ret0_: UnsafeMutablePointer<Int32>?) throws {
        try runBlocking { [self] in
            try await openTunAsync(options, ret0_)
        }
    }

    private func openTunAsync(_ options: (any LibboxTunOptionsProtocol)?, _ ret0_: UnsafeMutablePointer<Int32>?) async throws {
        guard let tunnel else {
            throw NSError(domain: "PrismBoxTunnel", code: 1, userInfo: [
                NSLocalizedDescriptionKey: "openTun is only supported inside NEPacketTunnelProvider"
            ])
        }
        guard let options else {
            throw NSError(domain: "PrismBoxTunnel", code: 2, userInfo: [
                NSLocalizedDescriptionKey: "Nil LibboxTunOptions"
            ])
        }
        guard let ret0_ else {
            throw NSError(domain: "PrismBoxTunnel", code: 3, userInfo: [
                NSLocalizedDescriptionKey: "Nil TUN fd return pointer"
            ])
        }

        let settings = NEPacketTunnelNetworkSettings(tunnelRemoteAddress: "127.0.0.1")
        settings.mtu = NSNumber(value: options.getMTU())

        var ipv4Address: [String] = []
        var ipv4Mask: [String] = []
        var ipv4AddressPrefixes: [LibboxRoutePrefix] = []
        if let ipv4Iter = options.getInet4Address() {
            while ipv4Iter.hasNext() {
                if let prefix = ipv4Iter.next() {
                    ipv4Address.append(prefix.address())
                    ipv4Mask.append(prefix.mask())
                    ipv4AddressPrefixes.append(prefix)
                }
            }
        }

        var ipv6Address: [String] = []
        var ipv6Prefixes: [NSNumber] = []
        if let ipv6Iter = options.getInet6Address() {
            while ipv6Iter.hasNext() {
                if let prefix = ipv6Iter.next() {
                    ipv6Address.append(prefix.address())
                    ipv6Prefixes.append(NSNumber(value: prefix.prefix()))
                }
            }
        }

        if options.getAutoRoute() {
            var dnsSettings: NEDNSSettings?
            if options.getDNSMode()?.value != LibboxDNSModeDisabled {
                let dnsIter = try options.getDNSServerAddress()
                var servers: [String] = []
                while dnsIter.hasNext() {
                    let s = dnsIter.next()
                    if !s.isEmpty { servers.append(s) }
                }
                if !servers.isEmpty {
                    dnsSettings = NEDNSSettings(servers: servers)
                }
            }

            let ipv4Settings = NEIPv4Settings(addresses: ipv4Address, subnetMasks: ipv4Mask)
            var ipv4Routes: [NEIPv4Route] = []
            var ipv4ExcludeRoutes: [NEIPv4Route] = []

            if let routeIter = options.getInet4RouteAddress(), routeIter.hasNext() {
                while routeIter.hasNext() {
                    if let p = routeIter.next() {
                        ipv4Routes.append(NEIPv4Route(destinationAddress: p.address(), subnetMask: p.mask()))
                    }
                }
            } else {
                ipv4Routes.append(NEIPv4Route.default())
            }

            if let excludeIter = options.getInet4RouteExcludeAddress() {
                while excludeIter.hasNext() {
                    if let p = excludeIter.next() {
                        ipv4ExcludeRoutes.append(NEIPv4Route(destinationAddress: p.address(), subnetMask: p.mask()))
                    }
                }
            }

            // Exclude Apple Push Notification service (17.0.0.0/8) if desired so iMessage/APNs never stall
            ipv4Settings.includedRoutes = ipv4Routes
            ipv4Settings.excludedRoutes = ipv4ExcludeRoutes
            settings.ipv4Settings = ipv4Settings

            if !ipv6Address.isEmpty {
                let ipv6Settings = NEIPv6Settings(addresses: ipv6Address, networkPrefixLengths: ipv6Prefixes)
                var ipv6Routes: [NEIPv6Route] = []
                var ipv6ExcludeRoutes: [NEIPv6Route] = []

                if let route6Iter = options.getInet6RouteAddress(), route6Iter.hasNext() {
                    while route6Iter.hasNext() {
                        if let p = route6Iter.next() {
                            ipv6Routes.append(NEIPv6Route(destinationAddress: p.address(), networkPrefixLength: NSNumber(value: p.prefix())))
                        }
                    }
                } else {
                    ipv6Routes.append(NEIPv6Route.default())
                }

                if let exclude6Iter = options.getInet6RouteExcludeAddress() {
                    while exclude6Iter.hasNext() {
                        if let p = exclude6Iter.next() {
                            ipv6ExcludeRoutes.append(NEIPv6Route(destinationAddress: p.address(), networkPrefixLength: NSNumber(value: p.prefix())))
                        }
                    }
                }
                ipv6Settings.includedRoutes = ipv6Routes
                ipv6Settings.excludedRoutes = ipv6ExcludeRoutes
                settings.ipv6Settings = ipv6Settings
            }

            let hasDefaultRoute = ipv4Routes.contains {
                $0.destinationAddress == "0.0.0.0" && $0.destinationSubnetMask == "0.0.0.0"
            }
            if !hasDefaultRoute {
                dnsSettings?.matchDomains = [""]
                dnsSettings?.matchDomainsNoSearch = true
            }
            settings.dnsSettings = dnsSettings
        } else {
            if !ipv4Address.isEmpty {
                let ipv4Settings = NEIPv4Settings(addresses: ipv4Address, subnetMasks: ipv4Mask)
                var ipv4Routes: [NEIPv4Route] = []
                for p in ipv4AddressPrefixes where p.prefix() < 32 {
                    var addr = in_addr()
                    var mask = in_addr()
                    if inet_pton(AF_INET, p.address(), &addr) == 1,
                       inet_pton(AF_INET, p.mask(), &mask) == 1 {
                        var masked = in_addr(s_addr: addr.s_addr & mask.s_addr)
                        var buf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
                        if inet_ntop(AF_INET, &masked, &buf, socklen_t(INET_ADDRSTRLEN)) != nil {
                            ipv4Routes.append(NEIPv4Route(destinationAddress: String(cString: buf), subnetMask: p.mask()))
                        }
                    }
                }
                ipv4Settings.includedRoutes = ipv4Routes
                settings.ipv4Settings = ipv4Settings
            }
            if !ipv6Address.isEmpty {
                settings.ipv6Settings = NEIPv6Settings(addresses: ipv6Address, networkPrefixLengths: ipv6Prefixes)
            }
        }

        if options.isHTTPProxyEnabled() {
            let proxySettings = NEProxySettings()
            let server = NEProxyServer(address: options.getHTTPProxyServer(), port: Int(options.getHTTPProxyServerPort()))
            proxySettings.httpServer = server
            proxySettings.httpsServer = server
            proxySettings.httpEnabled = true
            proxySettings.httpsEnabled = true

            var bypassDomains: [String] = []
            if let bypassIter = options.getHTTPProxyBypassDomain() {
                while bypassIter.hasNext() {
                    let d = bypassIter.next()
                    if !d.isEmpty { bypassDomains.append(d) }
                }
            }
            if !bypassDomains.isEmpty {
                proxySettings.exceptionList = bypassDomains
            }

            var matchDomains: [String] = []
            if let matchIter = options.getHTTPProxyMatchDomain() {
                while matchIter.hasNext() {
                    let d = matchIter.next()
                    if !d.isEmpty { matchDomains.append(d) }
                }
            }
            if !matchDomains.isEmpty {
                proxySettings.matchDomains = matchDomains
            }
            settings.proxySettings = proxySettings
        }

        networkSettings = settings
        try await tunnel.setTunnelNetworkSettings(settings)

        if let tunFd = tunnel.packetFlow.value(forKeyPath: "socket.fileDescriptor") as? Int32, tunFd >= 0 {
            ret0_.pointee = tunFd
            return
        }

        let fallbackFd = LibboxGetTunnelFileDescriptor()
        if fallbackFd != -1 {
            ret0_.pointee = fallbackFd
            return
        }

        throw NSError(domain: "PrismBoxTunnel", code: 4, userInfo: [
            NSLocalizedDescriptionKey: "Unable to locate utun file descriptor"
        ])
    }

    public func findConnectionOwner(
        _ ipProtocol: Int32,
        sourceAddress: String?,
        sourcePort: Int32,
        destinationAddress: String?,
        destinationPort: Int32
    ) throws -> LibboxConnectionOwner {
        throw NSError(domain: "PrismBoxTunnel", code: -1, userInfo: [
            NSLocalizedDescriptionKey: "Connection owner lookup is unsupported on iOS NetworkExtension"
        ])
    }

    public func startDefaultInterfaceMonitor(_ listener: (any LibboxInterfaceUpdateListenerProtocol)?) throws {
        guard let listener else { return }
        let monitor = NWPathMonitor()
        nwMonitor = monitor
        let semaphore = DispatchSemaphore(value: 0)
        monitor.pathUpdateHandler = { [weak self] path in
            self?.notifyInterfaceListener(listener, path: path)
            semaphore.signal()
            monitor.pathUpdateHandler = { [weak self] updatedPath in
                self?.notifyInterfaceListener(listener, path: updatedPath)
            }
        }
        monitor.start(queue: DispatchQueue.global(qos: .utility))
        _ = semaphore.wait(timeout: .now() + .seconds(2))
    }

    private static func isVirtualTunnelInterface(_ name: String) -> Bool {
        let lower = name.lowercased()
        return lower.hasPrefix("utun")
            || lower.hasPrefix("ipsec")
            || lower.hasPrefix("ppp")
            || lower.hasPrefix("lo")
            || lower.hasPrefix("awdl")
            || lower.hasPrefix("llw")
    }

    private static func selectPhysicalInterface(from path: Network.NWPath) -> Network.NWInterface? {
        let candidates = path.availableInterfaces.filter { !isVirtualTunnelInterface($0.name) }
        if let wifi = candidates.first(where: { $0.type == .wifi }) { return wifi }
        if let eth = candidates.first(where: { $0.type == .wiredEthernet }) { return eth }
        if let cell = candidates.first(where: { $0.type == .cellular }) { return cell }
        return candidates.first ?? path.availableInterfaces.first
    }

    private func notifyInterfaceListener(_ listener: any LibboxInterfaceUpdateListenerProtocol, path: Network.NWPath) {
        let desc = describePath(path)
        listener.updateNetworkPath(desc)
        if desc == lastNetworkPath { return }
        lastNetworkPath = desc
        guard path.status != .unsatisfied, let chosen = Self.selectPhysicalInterface(from: path) else {
            listener.updateDefaultInterface("", interfaceIndex: -1, isExpensive: false, isConstrained: false)
            return
        }
        listener.updateDefaultInterface(
            chosen.name,
            interfaceIndex: Int32(chosen.index),
            isExpensive: path.isExpensive,
            isConstrained: path.isConstrained
        )
    }

    private func describePath(_ path: Network.NWPath) -> String {
        var parts: [String] = ["\(path.status)"]
        if !path.availableInterfaces.isEmpty {
            parts.append("if=" + path.availableInterfaces.map { "\($0.name)#\($0.index)" }.joined(separator: ","))
        }
        if path.supportsIPv4 { parts.append("v4") }
        if path.supportsIPv6 { parts.append("v6") }
        if path.isExpensive { parts.append("exp") }
        if path.isConstrained { parts.append("con") }
        return parts.joined(separator: " ")
    }

    public func closeDefaultInterfaceMonitor(_ listener: (any LibboxInterfaceUpdateListenerProtocol)?) throws {
        nwMonitor?.cancel()
        nwMonitor = nil
        lastNetworkPath = nil
    }

    public func getInterfaces() throws -> any LibboxNetworkInterfaceIteratorProtocol {
        let path: Network.NWPath
        if let nwMonitor {
            path = nwMonitor.currentPath
        } else {
            let temp = NWPathMonitor()
            let sem = DispatchSemaphore(value: 0)
            var captured: Network.NWPath?
            temp.pathUpdateHandler = { p in
                captured = p
                sem.signal()
            }
            temp.start(queue: DispatchQueue.global(qos: .utility))
            _ = sem.wait(timeout: .now() + .milliseconds(500))
            temp.cancel()
            guard let captured else { return NetworkInterfaceIteratorBox([]) }
            path = captured
        }

        if path.status == .unsatisfied {
            return NetworkInterfaceIteratorBox([])
        }
        var items: [LibboxNetworkInterface] = []
        let physicalList = path.availableInterfaces.filter { !Self.isVirtualTunnelInterface($0.name) }
        let effectiveList = physicalList.isEmpty ? path.availableInterfaces : physicalList
        for it in effectiveList {
            let netIf = LibboxNetworkInterface()
            netIf.name = it.name
            netIf.index = Int32(it.index)
            switch it.type {
            case .wifi: netIf.type = LibboxInterfaceTypeWIFI
            case .cellular: netIf.type = LibboxInterfaceTypeCellular
            case .wiredEthernet: netIf.type = LibboxInterfaceTypeEthernet
            default: netIf.type = LibboxInterfaceTypeOther
            }
            items.append(netIf)
        }
        return NetworkInterfaceIteratorBox(items)
    }

    private final class NetworkInterfaceIteratorBox: NSObject, LibboxNetworkInterfaceIteratorProtocol {
        private var iterator: IndexingIterator<[LibboxNetworkInterface]>
        private var current: LibboxNetworkInterface?

        init(_ list: [LibboxNetworkInterface]) {
            self.iterator = list.makeIterator()
        }

        func hasNext() -> Bool {
            current = iterator.next()
            return current != nil
        }

        func next() -> LibboxNetworkInterface? {
            current
        }
    }

    public func underNetworkExtension() -> Bool {
        tunnel != nil
    }

    public func includeAllNetworks() -> Bool {
        false
    }

    public func readWIFIState() -> LibboxWIFIState? {
        let network = runBlockingNoThrow {
            await NEHotspotNetwork.fetchCurrent()
        }
        guard let network else { return nil }
        return LibboxWIFIState(network.ssid, wifiBSSID: network.bssid)
    }

    public func clearDNSCache() {
        guard let tunnel, let networkSettings else { return }
        runBlockingNoThrow {
            tunnel.reasserting = true
            defer { tunnel.reasserting = false }
            await withCheckedContinuation { cont in
                tunnel.setTunnelNetworkSettings(nil) { _ in cont.resume() }
            }
            await withCheckedContinuation { cont in
                tunnel.setTunnelNetworkSettings(networkSettings) { _ in cont.resume() }
            }
        }
    }

    public func send(_ notification: LibboxNotification?) throws {
        guard let notification else { return }
        let content = UNMutableNotificationContent()
        content.title = notification.title
        content.subtitle = notification.subtitle
        content.body = notification.body
        let req = UNNotificationRequest(identifier: notification.identifier, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req, withCompletionHandler: nil)
    }

    public func cancelNotification(_ identifier: String?, typeID: Int32) throws {
        guard let identifier else { return }
        let center = UNUserNotificationCenter.current()
        center.removePendingNotificationRequests(withIdentifiers: [identifier])
        center.removeDeliveredNotifications(withIdentifiers: [identifier])
    }

    public func startNeighborMonitor(_ listener: (any LibboxNeighborUpdateListenerProtocol)?) throws {}

    public func closeNeighborMonitor(_ listener: (any LibboxNeighborUpdateListenerProtocol)?) throws {}

    public func registerMyInterface(_ name: String?) {}

    public func usePlatformShell() -> Bool {
        false
    }

    public func checkPlatformShell() throws {
        throw NSError(domain: "PrismBoxTunnel", code: -1, userInfo: [
            NSLocalizedDescriptionKey: "Platform shell is disabled on iOS"
        ])
    }

    public func openShellSession(
        _ user: LibboxPlatformUser?,
        command: String?,
        environ: (any LibboxStringIteratorProtocol)?,
        term: String?,
        rows: Int32,
        cols: Int32
    ) throws -> any LibboxShellSessionProtocol {
        throw NSError(domain: "PrismBoxTunnel", code: -1, userInfo: [
            NSLocalizedDescriptionKey: "Platform shell is disabled on iOS"
        ])
    }

    public func lookupUser(_ username: String?) throws -> LibboxPlatformUser {
        throw NSError(domain: "PrismBoxTunnel", code: -1, userInfo: [
            NSLocalizedDescriptionKey: "lookupUser is disabled on iOS"
        ])
    }

    public func lookupSFTPServer(_ error: NSErrorPointer) -> String {
        error?.pointee = NSError(domain: "PrismBoxTunnel", code: -1, userInfo: [
            NSLocalizedDescriptionKey: "SFTP server unsupported on iOS"
        ])
        return ""
    }

    public func readSystemSSHHostKey(_ error: NSErrorPointer) -> String {
        error?.pointee = NSError(domain: "PrismBoxTunnel", code: -1, userInfo: [
            NSLocalizedDescriptionKey: "SSH host key unsupported on iOS"
        ])
        return ""
    }

    public func tailscaleHostname() -> String {
        UIDevice.current.name
    }

    public func usePlatformBridge() -> Bool {
        false
    }

    public func createBridge(_ options: LibboxBridgeOptions?) throws -> any LibboxBridgeSessionProtocol {
        throw NSError(domain: "PrismBoxTunnel", code: -1, userInfo: [
            NSLocalizedDescriptionKey: "Layer-2 bridge unsupported on iOS"
        ])
    }

    public func writeLog(_ message: String?) {
        guard let message, !message.isEmpty else { return }
        AppGroup.appendTunnelLog("BOX", message)
    }

    public func systemCertificates() -> (any LibboxStringIteratorProtocol)? {
        nil
    }

    // MARK: - LibboxCommandServerHandlerProtocol

    public func serviceStop() throws {
        tunnel?.stopServiceInternal()
    }

    public func serviceReload() throws {
        try tunnel?.reloadServiceSync()
    }

    public func getSystemProxyStatus() throws -> LibboxSystemProxyStatus {
        let status = LibboxSystemProxyStatus()
        guard let proxySettings = networkSettings?.proxySettings, proxySettings.httpServer != nil else {
            return status
        }
        status.available = true
        status.enabled = proxySettings.httpEnabled
        return status
    }

    public func setSystemProxyEnabled(_ enabled: Bool) throws {
        guard let tunnel,
              let networkSettings,
              let proxySettings = networkSettings.proxySettings,
              proxySettings.httpServer != nil else {
            return
        }
        if proxySettings.httpEnabled == enabled { return }
        proxySettings.httpEnabled = enabled
        proxySettings.httpsEnabled = enabled
        networkSettings.proxySettings = proxySettings
        try runBlocking {
            try await tunnel.setTunnelNetworkSettings(networkSettings)
        }
    }

    public func triggerNativeCrash() throws {}

    public func writeDebugMessage(_ message: String?) {
        guard let message, !message.isEmpty else { return }
        AppGroup.appendTunnelLog("DEBUG", message)
    }

    public func connectSSHAgent(_ ret0_: UnsafeMutablePointer<Int32>?) throws {
        throw NSError(domain: "PrismBoxTunnel", code: -1, userInfo: [
            NSLocalizedDescriptionKey: "SSH agent unsupported on iOS"
        ])
    }
}
