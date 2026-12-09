import Darwin
import Foundation

public enum LatencyTester {

    public static let defaultHttp204Url = "http://www.gstatic.com/generate_204"
    public static let fallbackHttp204Url = "http://cp.cloudflare.com/generate_204"

    public static func allocateFreeLoopbackPorts(count: Int) -> [Int] {
        guard count > 0 else { return [] }
        var fds: [Int32] = []
        var ports: [Int] = []
        defer {
            for fd in fds { Darwin.close(fd) }
        }
        for _ in 0..<count {
            let fd = Darwin.socket(AF_INET, SOCK_STREAM, IPPROTO_TCP)
            if fd < 0 { continue }
            var yes: Int32 = 1
            setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))

            var addr = sockaddr_in()
            addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
            addr.sin_family = sa_family_t(AF_INET)
            addr.sin_port = 0
            addr.sin_addr.s_addr = inet_addr("127.0.0.1")

            let bindRes = withUnsafePointer(to: &addr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
            if bindRes == 0 {
                var bound = sockaddr_in()
                var len = socklen_t(MemoryLayout<sockaddr_in>.size)
                let nameRes = withUnsafeMutablePointer(to: &bound) {
                    $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        Darwin.getsockname(fd, $0, &len)
                    }
                }
                if nameRes == 0 {
                    ports.append(Int(UInt16(bigEndian: bound.sin_port)))
                    fds.append(fd)
                    continue
                }
            }
            Darwin.close(fd)
        }
        return ports
    }

    /// True 1-RTT proxy measurement over raw SOCKS5 CONNECT stream:
    /// Hop 1 absorbs VLESS/Reality/HY2/TUIC/WG/Mieru tunnel handshake; Hop 2 & 3 measure pure packet round-trip.
    public static func measureRealDelay(
        localSocksPort: Int,
        testUrl: String = defaultHttp204Url,
        timeoutMs: Int = 3800
    ) -> Int {
        let primary = testUrl.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? defaultHttp204Url : testUrl
        let perTryTimeout = max(2500, min(timeoutMs, 4200))
        let ms1 = measureOverPosixSocks5(localPort: localSocksPort, urlString: primary, timeoutMs: perTryTimeout)
        if ms1 > 0 { return ms1 }

        if primary.lowercased() != fallbackHttp204Url {
            let ms2 = measureOverPosixSocks5(localPort: localSocksPort, urlString: fallbackHttp204Url, timeoutMs: perTryTimeout)
            if ms2 > 0 { return ms2 }
        }
        return ProxyNode.latencyTimeout
    }

    private static func measureOverPosixSocks5(localPort: Int, urlString: String, timeoutMs: Int) -> Int {
        guard let url = URL(string: urlString),
              let host = url.host, !host.isEmpty else {
            return ProxyNode.latencyTimeout
        }
        let port = url.port ?? 80
        let pathPart = url.path.isEmpty ? "/generate_204" : url.path
        let fullPath = if let q = url.query, !q.isEmpty { "\(pathPart)?\(q)" } else { pathPart }
        let hostHeader = port == 80 ? host : "\(host):\(port)"

        let fd = Darwin.socket(AF_INET, SOCK_STREAM, IPPROTO_TCP)
        if fd < 0 { return ProxyNode.latencyTimeout }
        defer { Darwin.close(fd) }

        var one: Int32 = 1
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, socklen_t(MemoryLayout<Int32>.size))
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))

        var tv = timeval(
            tv_sec: timeoutMs / 1000,
            tv_usec: __darwin_suseconds_t((timeoutMs % 1000) * 1000)
        )
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = UInt16(localPort).bigEndian
        addr.sin_addr.s_addr = inet_addr("127.0.0.1")

        let connRes = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        if connRes != 0 { return ProxyNode.latencyTimeout }

        // 1. SOCKS5 Greeting + Domain CONNECT
        guard socks5ConnectDomain(fd: fd, domain: host, port: port) else {
            return ProxyNode.latencyTimeout
        }

        let keepAliveReq = Array("GET \(fullPath) HTTP/1.1\r\nHost: \(hostHeader)\r\nUser-Agent: Mozilla/5.0\r\nConnection: keep-alive\r\n\r\n".utf8)
        let closeReq = Array("GET \(fullPath) HTTP/1.1\r\nHost: \(hostHeader)\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n".utf8)

        // Hop 1: Warm-up handshake
        let warmT0 = DispatchTime.now().uptimeNanoseconds
        if !writeAll(fd: fd, bytes: keepAliveReq) { return ProxyNode.latencyTimeout }
        guard let warmResp = readHttpHead(fd: fd), (200...399).contains(warmResp.statusCode) else {
            return ProxyNode.latencyTimeout
        }
        let warmMs = max(1, Int((DispatchTime.now().uptimeNanoseconds - warmT0) / 1_000_000))
        if warmResp.closed { return warmMs }

        // Hop 2: Timed pure 1-RTT
        let hop2T0 = DispatchTime.now().uptimeNanoseconds
        if !writeAll(fd: fd, bytes: keepAliveReq) { return warmMs }
        guard let hop2Resp = readHttpHead(fd: fd), (200...399).contains(hop2Resp.statusCode) else {
            return warmMs
        }
        let hop2Ms = max(1, Int((DispatchTime.now().uptimeNanoseconds - hop2T0) / 1_000_000))
        if hop2Resp.closed { return hop2Ms }

        // Hop 3: Confirmation sample
        let hop3T0 = DispatchTime.now().uptimeNanoseconds
        if !writeAll(fd: fd, bytes: closeReq) { return hop2Ms }
        if let hop3Resp = readHttpHead(fd: fd), (200...399).contains(hop3Resp.statusCode) {
            let hop3Ms = max(1, Int((DispatchTime.now().uptimeNanoseconds - hop3T0) / 1_000_000))
            return min(hop2Ms, hop3Ms)
        }
        return hop2Ms
    }

    private static func socks5ConnectDomain(fd: Int32, domain: String, port: Int) -> Bool {
        if !writeAll(fd: fd, bytes: [0x05, 0x01, 0x00]) { return false }
        guard let greet = readExact(fd: fd, count: 2), greet[0] == 0x05, greet[1] == 0x00 else {
            return false
        }
        let hostBytes = Array(domain.utf8)
        if hostBytes.isEmpty || hostBytes.count > 255 { return false }
        var req: [UInt8] = [0x05, 0x01, 0x00, 0x03, UInt8(hostBytes.count)]
        req.append(contentsOf: hostBytes)
        req.append(UInt8((port >> 8) & 0xFF))
        req.append(UInt8(port & 0xFF))
        if !writeAll(fd: fd, bytes: req) { return false }

        guard let hdr = readExact(fd: fd, count: 4), hdr[0] == 0x05, hdr[1] == 0x00 else {
            return false
        }
        switch hdr[3] {
        case 0x01: return readExact(fd: fd, count: 6) != nil
        case 0x04: return readExact(fd: fd, count: 18) != nil
        case 0x03:
            guard let lenByte = readExact(fd: fd, count: 1) else { return false }
            return readExact(fd: fd, count: Int(lenByte[0]) + 2) != nil
        default:
            return false
        }
    }

    private static func readHttpHead(fd: Int32) -> (statusCode: Int, closed: Bool)? {
        var buf: [UInt8] = []
        var state = 0
        var oneByte: UInt8 = 0
        while buf.count < 16384 {
            let n = Darwin.recv(fd, &oneByte, 1, 0)
            if n <= 0 { return nil }
            buf.append(oneByte)
            if state == 0 && oneByte == 13 { state = 1 }
            else if state == 1 && oneByte == 10 { state = 2 }
            else if state == 2 && oneByte == 13 { state = 3 }
            else if state == 3 && oneByte == 10 { state = 4; break }
            else if oneByte == 13 { state = 1 }
            else { state = 0 }
        }
        if state != 4 { return nil }
        guard let text = String(bytes: buf, encoding: .isoLatin1) else { return nil }
        let lines = text.components(separatedBy: "\r\n")
        let firstParts = (lines.first ?? "").split(separator: " ")
        guard firstParts.count >= 2, let code = Int(firstParts[1]) else { return nil }

        var contentLen = 0
        var closed = (lines.first ?? "").lowercased().hasPrefix("http/1.0")
        for line in lines.dropFirst() {
            guard let colon = line.firstIndex(of: ":") else { continue }
            let k = String(line[..<colon]).trimmingCharacters(in: .whitespaces).lowercased()
            let v = String(line[line.index(after: colon)...]).trimmingCharacters(in: .whitespaces).lowercased()
            if k == "content-length" { contentLen = Int(v) ?? 0 }
            if k == "connection" {
                if v.contains("close") { closed = true }
                if v.contains("keep-alive") { closed = false }
            }
            if k == "transfer-encoding" && v.contains("chunked") { closed = true }
        }
        if code != 204 && code != 304 && contentLen > 0 && contentLen <= 65536 {
            _ = readExact(fd: fd, count: contentLen)
        }
        return (code, closed)
    }

    private static func writeAll(fd: Int32, bytes: [UInt8]) -> Bool {
        var sent = 0
        return bytes.withUnsafeBytes { rawPtr in
            guard let base = rawPtr.baseAddress else { return false }
            while sent < bytes.count {
                let n = Darwin.send(fd, base.advanced(by: sent), bytes.count - sent, 0)
                if n <= 0 { return false }
                sent += n
            }
            return true
        }
    }

    private static func readExact(fd: Int32, count: Int) -> [UInt8]? {
        var out = [UInt8](repeating: 0, count: count)
        var got = 0
        while got < count {
            let n = out.withUnsafeMutableBytes { rawPtr -> Int in
                guard let base = rawPtr.baseAddress else { return -1 }
                return Darwin.recv(fd, base.advanced(by: got), count - got, 0)
            }
            if n <= 0 { return nil }
            got += n
        }
        return out
    }
}
