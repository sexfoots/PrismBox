package dev.prismbox.android.core

import dev.prismbox.android.model.ProxyNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.charset.StandardCharsets
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

object LatencyTester {

    const val DEFAULT_HTTP_204_URL = "http://www.gstatic.com/generate_204"
    const val FALLBACK_HTTP_204_URL = "http://cp.cloudflare.com/generate_204"
    private const val FALLBACK_HTTPS_204_URL = "https://cp.cloudflare.com/generate_204"

    fun allocateFreeLoopbackPorts(count: Int): List<Int> {
        if (count <= 0) return emptyList()
        val sockets = ArrayList<ServerSocket>(count)
        val ports = ArrayList<Int>(count)
        try {
            repeat(count) {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress("127.0.0.1", 0))
                ports += ss.localPort
                sockets += ss
            }
        } finally {
            for (s in sockets) {
                runCatching { s.close() }
            }
        }
        return ports
    }

    /**
     * Measures pure 1-RTT proxy forwarding delay aligned with desktop v2rayN:
     *
     * Crucial sing-box detail: sing-box's `mixed` inbound rewrites plain HTTP proxy responses to
     * `Connection: close`, which forces a full TCP/TLS/Reality reconnect on the second request and
     * inflates VLESS/Trojan latency by 2x-4.5x.
     *
     * By dialing `mixed` via SOCKS5 `CONNECT` (L4 raw byte stream tunnel), sing-box dials the remote
     * outbound ONCE and never touches inner HTTP headers:
     * - Hop 1 (Warm-up): Completes SOCKS5 CONNECT + VLESS/Reality/HY2/TUIC/WG handshake + remote server connect.
     * - Hop 2 & Hop 3 (Timed): Sends raw `GET /generate_204` over the ALREADY-OPEN end-to-end stream,
     *   measuring pure 1-RTT packet round-trip and taking the cleaner sample to eliminate emulator jitter.
     * - Tiered Fallback: Falls back to Cloudflare HTTP 204, and finally HTTPS 443 2-hop (for servers blocking port 80).
     */
    suspend fun measureActiveProxyRealDelay(
        mixedPort: Int,
        testUrl: String = DEFAULT_HTTP_204_URL,
        timeoutMs: Int = 5500
    ): Int = withContext(Dispatchers.IO) {
        val primaryUrl = testUrl.trim().ifBlank { DEFAULT_HTTP_204_URL }

        // Stage 1: Primary URL over SOCKS5 raw stream 2-hop
        val primaryMs = measureOverSocks5Tunnel(mixedPort, primaryUrl, timeoutMs)
        if (primaryMs > 0) return@withContext primaryMs

        // Stage 2: Fallback HTTP 204 (Cloudflare) in case gstatic is unreachable from that VPS region
        if (!primaryUrl.equals(FALLBACK_HTTP_204_URL, ignoreCase = true)) {
            val fbHttpMs = measureOverSocks5Tunnel(mixedPort, FALLBACK_HTTP_204_URL, timeoutMs)
            if (fbHttpMs > 0) return@withContext fbHttpMs
        }

        // Stage 3: Fallback HTTPS 443 2-hop in case the remote proxy server blocks outbound port 80
        if (!primaryUrl.startsWith("https://", ignoreCase = true)) {
            val fbHttpsMs = measureOverSocks5Tunnel(mixedPort, FALLBACK_HTTPS_204_URL, timeoutMs)
            if (fbHttpsMs > 0) return@withContext fbHttpsMs
        }

        ProxyNode.LATENCY_TIMEOUT
    }

    internal fun measureOverSocks5Tunnel(
        localSocksPort: Int,
        targetUrl: String,
        timeoutMs: Int
    ): Int {
        val parsed = runCatching { URL(targetUrl) }.getOrNull() ?: return ProxyNode.LATENCY_TIMEOUT
        val isHttps = parsed.protocol.equals("https", ignoreCase = true)
        val host = parsed.host.ifBlank { return ProxyNode.LATENCY_TIMEOUT }
        val port = when {
            parsed.port > 0 -> parsed.port
            isHttps -> 443
            else -> 80
        }
        val path = parsed.file.ifBlank { "/generate_204" }
        val hostHeader = if ((isHttps && port == 443) || (!isHttps && port == 80)) host else "$host:$port"

        return runCatching {
            Socket().use { rawSocket ->
                rawSocket.tcpNoDelay = true
                rawSocket.soTimeout = timeoutMs
                rawSocket.connect(InetSocketAddress("127.0.0.1", localSocksPort), 2000)

                // Perform SOCKS5 Greeting + Domain CONNECT (ATYP = 0x03) so DNS resolves cleanly on proxy side
                if (!performSocks5DomainConnect(rawSocket, host, port)) {
                    return ProxyNode.LATENCY_TIMEOUT
                }

                val streamSocket: Socket = if (isHttps) {
                    val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                    val ssl = sslFactory.createSocket(rawSocket, host, port, true) as SSLSocket
                    ssl.tcpNoDelay = true
                    ssl.soTimeout = timeoutMs
                    runCatching {
                        val params = ssl.sslParameters
                        params.serverNames = listOf(SNIHostName(host))
                        ssl.sslParameters = params
                    }
                    ssl.startHandshake()
                    ssl
                } else {
                    rawSocket
                }

                val out = streamSocket.getOutputStream()
                val input = BufferedInputStream(streamSocket.getInputStream(), 4096)

                val keepAliveReq = buildString {
                    append("GET ").append(path).append(" HTTP/1.1\r\n")
                    append("Host: ").append(hostHeader).append("\r\n")
                    append("User-Agent: Mozilla/5.0\r\n")
                    append("Connection: keep-alive\r\n\r\n")
                }.toByteArray(StandardCharsets.US_ASCII)

                // Hop 1 (Warm-up): Absorbs proxy TCP/TLS/Reality/QUIC handshake + remote TCP connect
                val warmT0 = System.nanoTime()
                out.write(keepAliveReq)
                out.flush()
                val warmResp = readHttpHeaderAndDrainBody(input) ?: return ProxyNode.LATENCY_TIMEOUT
                val warmMs = ((System.nanoTime() - warmT0) / 1_000_000L).toInt().coerceAtLeast(1)
                if (warmResp.statusCode !in 200..399) {
                    return ProxyNode.LATENCY_TIMEOUT
                }
                if (warmResp.connectionClosed) {
                    return warmMs
                }

                // Hop 2 (Timed pure 1-RTT on the open stream)
                val hop2T0 = System.nanoTime()
                out.write(keepAliveReq)
                out.flush()
                val hop2Resp = readHttpHeaderAndDrainBody(input)
                val hop2Ms = ((System.nanoTime() - hop2T0) / 1_000_000L).toInt().coerceAtLeast(1)
                if (hop2Resp == null || hop2Resp.statusCode !in 200..399) {
                    return warmMs
                }
                if (hop2Resp.connectionClosed) {
                    return hop2Ms
                }

                // Hop 3 (Quick confirmation sample to smooth out Android emulator scheduling spikes)
                val closeReq = buildString {
                    append("GET ").append(path).append(" HTTP/1.1\r\n")
                    append("Host: ").append(hostHeader).append("\r\n")
                    append("User-Agent: Mozilla/5.0\r\n")
                    append("Connection: close\r\n\r\n")
                }.toByteArray(StandardCharsets.US_ASCII)

                val hop3T0 = System.nanoTime()
                out.write(closeReq)
                out.flush()
                val hop3Resp = readHttpHeaderAndDrainBody(input)
                val hop3Ms = ((System.nanoTime() - hop3T0) / 1_000_000L).toInt().coerceAtLeast(1)

                if (hop3Resp != null && hop3Resp.statusCode in 200..399) {
                    minOf(hop2Ms, hop3Ms)
                } else {
                    hop2Ms
                }
            }
        }.getOrDefault(ProxyNode.LATENCY_TIMEOUT)
    }

    private fun performSocks5DomainConnect(socket: Socket, domain: String, port: Int): Boolean {
        val out = socket.getOutputStream()
        val din = DataInputStream(socket.getInputStream())

        // Client greeting: VER=5, NMETHODS=1, NO_AUTH=0
        out.write(byteArrayOf(0x05, 0x01, 0x00))
        out.flush()
        val ver = din.readByte().toInt() and 0xFF
        val method = din.readByte().toInt() and 0xFF
        if (ver != 0x05 || method != 0x00) return false

        // SOCKS5 CONNECT request with domain name (ATYP = 0x03)
        val hostBytes = domain.toByteArray(StandardCharsets.US_ASCII)
        if (hostBytes.isEmpty() || hostBytes.size > 255) return false
        val req = ByteArray(4 + 1 + hostBytes.size + 2)
        req[0] = 0x05 // VER
        req[1] = 0x01 // CMD = CONNECT
        req[2] = 0x00 // RSV
        req[3] = 0x03 // ATYP = DOMAINNAME
        req[4] = hostBytes.size.toByte()
        System.arraycopy(hostBytes, 0, req, 5, hostBytes.size)
        val portOffset = 5 + hostBytes.size
        req[portOffset] = ((port ushr 8) and 0xFF).toByte()
        req[portOffset + 1] = (port and 0xFF).toByte()
        out.write(req)
        out.flush()

        // Server reply: VER, REP, RSV, ATYP, BND.ADDR, BND.PORT
        val repVer = din.readByte().toInt() and 0xFF
        val repCode = din.readByte().toInt() and 0xFF
        din.readByte() // RSV
        val atyp = din.readByte().toInt() and 0xFF
        if (repVer != 0x05 || repCode != 0x00) return false

        when (atyp) {
            0x01 -> din.skipBytes(4 + 2) // IPv4 + port
            0x04 -> din.skipBytes(16 + 2) // IPv6 + port
            0x03 -> {
                val len = din.readByte().toInt() and 0xFF
                din.skipBytes(len + 2)
            }
            else -> return false
        }
        return true
    }

    private data class ParsedHttpHead(
        val statusCode: Int,
        val contentLength: Int,
        val connectionClosed: Boolean
    )

    private fun readHttpHeaderAndDrainBody(input: BufferedInputStream): ParsedHttpHead? {
        val headerBuf = ByteArrayOutputStream(512)
        var state = 0
        while (headerBuf.size() < 16384) {
            val b = input.read()
            if (b == -1) return null
            headerBuf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) break
        }
        if (state != 4) return null

        val headerStr = String(headerBuf.toByteArray(), StandardCharsets.ISO_8859_1)
        val lines = headerStr.split("\r\n")
        val statusLine = lines.firstOrNull().orEmpty()
        val parts = statusLine.split(' ')
        val code = parts.getOrNull(1)?.toIntOrNull() ?: return null

        var contentLen = 0
        var isChunked = false
        var closed = statusLine.startsWith("HTTP/1.0", ignoreCase = true)
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val k = line.substring(0, colon).trim().lowercase()
            val v = line.substring(colon + 1).trim().lowercase()
            when (k) {
                "content-length" -> contentLen = v.toIntOrNull() ?: 0
                "transfer-encoding" -> if (v.contains("chunked")) isChunked = true
                "connection" -> {
                    if (v.contains("close")) closed = true
                    if (v.contains("keep-alive")) closed = false
                }
            }
        }

        if (code != 204 && code != 304) {
            if (isChunked) {
                // Avoid chunk boundary complexity on non-204 captive pages: treat Hop 1 as closed after reading
                closed = true
            } else if (contentLen in 1..65536) {
                var remaining = contentLen
                val skipBuf = ByteArray(1024)
                while (remaining > 0) {
                    val n = input.read(skipBuf, 0, minOf(skipBuf.size, remaining))
                    if (n <= 0) {
                        closed = true
                        break
                    }
                    remaining -= n
                }
            }
        }
        return ParsedHttpHead(code, contentLen, closed)
    }
}
