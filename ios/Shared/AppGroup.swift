import Foundation

public enum AppGroup {
    public static let identifier = "group.dev.prismbox.ios"

    public static var sharedDirectory: URL {
        if let container = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: identifier) {
            return container
        }
        return FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
    }

    public static var defaults: UserDefaults {
        UserDefaults(suiteName: identifier) ?? .standard
    }

    public static var storeFileURL: URL {
        sharedDirectory.appendingPathComponent("prismbox_ios_store.json")
    }

    public static var activeConfigFileURL: URL {
        sharedDirectory.appendingPathComponent("active_singbox_config.json")
    }

    public static var activeMieruNodesFileURL: URL {
        sharedDirectory.appendingPathComponent("active_mieru_nodes.json")
    }

    public static var tunnelLogFileURL: URL {
        sharedDirectory.appendingPathComponent("tunnel_runtime.log")
    }

    public static var singBoxCoreLogFileURL: URL {
        sharedDirectory.appendingPathComponent("singbox_core.log")
    }

    public enum Key {
        public static let activeNodeId = "active_node_id"
        public static let activeNodeName = "active_node_name"
        public static let lastTunnelError = "last_tunnel_error"
    }

    public static func appendTunnelLog(_ level: String, _ message: String) {
        let formatter = DateFormatter()
        formatter.dateFormat = "HH:mm:ss"
        let line = "[\(formatter.string(from: Date()))] [\(level)] \(message)\n"
        let url = tunnelLogFileURL
        guard let data = line.data(using: .utf8) else { return }
        if FileManager.default.fileExists(atPath: url.path),
           let handle = try? FileHandle(forWritingTo: url) {
            defer { try? handle.close() }
            _ = try? handle.seekToEnd()
            try? handle.write(contentsOf: data)
        } else {
            try? data.write(to: url, options: .atomic)
        }
    }

    public static func readTunnelLogs() -> [String] {
        var combined: [String] = []
        if let text = try? String(contentsOf: tunnelLogFileURL, encoding: .utf8) {
            combined.append(contentsOf: text.components(separatedBy: .newlines).filter { !$0.isEmpty }.suffix(150))
        }
        if let coreText = try? String(contentsOf: singBoxCoreLogFileURL, encoding: .utf8) {
            let coreLines = coreText.components(separatedBy: .newlines).filter { !$0.isEmpty }.suffix(150)
            if !coreLines.isEmpty {
                combined.append("--- sing-box 内核日志 ---")
                combined.append(contentsOf: coreLines)
            }
        }
        return combined
    }

    public static func clearTunnelLogs() {
        try? "".write(to: tunnelLogFileURL, atomically: true, encoding: .utf8)
        try? "".write(to: singBoxCoreLogFileURL, atomically: true, encoding: .utf8)
    }
}
