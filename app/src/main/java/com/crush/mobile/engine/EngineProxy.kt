package com.crush.mobile.engine

import com.crush.mobile.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore

/**
 * Loopback HTTP-CONNECT bridge that gives the bundled engine a working egress.
 *
 * ROOT CAUSE THIS CLOSES (measured 2026-11-02): the engine is a statically
 * linked Go binary running on Android, where /etc/resolv.conf does not exist.
 * Go's pure resolver then falls back to its compiled-in default nameservers
 * - 127.0.0.1:53 and [::1]:53 - and nothing on an Android phone serves DNS on
 * loopback (checked live: `ss -lntu` shows no :53 listener). Engine-egress
 * calls therefore died with `dial tcp: lookup opencode.ai on [::1]:53: read
 * udp ... connection refused` whenever no unrelated listener held :53 -
 * measured fenestration: turns succeeded only during tethering windows and
 * failed stand-alone (the "the app works while the phone is plugged into the
 * computer and fails on its own" defect). App-side JVM calls (catalogue,
 * probes, prices) were never affected: bionic resolves through netd.
 *
 * HOW THE BRIDGE FIXES IT: the engine's HTTP stack honours
 * HTTPS_PROXY/HTTP_PROXY env vars (Go stdlib `httpproxy`), and a proxy
 * addressed `http://127.0.0.1:<port>` needs NO DNS on the engine side at all.
 * So the app runs this bridge on an unprivileged loopback port and the engine
 * tunnels through it: the bridge resolves the CONNECT target host with the
 * JVM's own resolver (network-agnostic) and then relays raw bytes, so TLS
 * stays end-to-end between the engine and the provider - the bridge cannot
 * see plaintext, only `CONNECT host:port`.
 *
 * SECURITY MODEL (hardened 2026-12-10; the earlier version had none of this)
 *
 * Android loopback is HOST-WIDE, not per-UID: any app on the device can connect
 * to 127.0.0.1:<port>. Without controls this listener was an open CONNECT
 * proxy - usable as an egress laundering point and as an SSRF pivot into the
 * LAN, the device's own services and cloud metadata - and it outlived a dead
 * engine. The controls below are deliberately structural, not policy text:
 *
 *  1. PER-INSTANCE BASIC AUTH. [start] mints a 32-byte random token and the
 *     engine's proxy URL carries it as userinfo, so Go's httpproxy sends
 *     `Proxy-Authorization: Basic ...` on every CONNECT. A peer that cannot
 *     present the token gets 407 and never reaches the resolver. The token is
 *     per start generation, so a proxy left behind by a dead engine cannot be
 *     used by anything that did not receive that generation's URL.
 *  2. PUBLIC DESTINATIONS ONLY. The RESOLVED address is refused when it is
 *     loopback, any-local, link-local (cloud metadata), site-local (RFC1918),
 *     CGNAT, multicast or reserved. Rejecting after resolution is what stops
 *     DNS rebinding: whatever a hostile resolver answers is still checked.
 *  3. BOUNDED CONCURRENCY. At most [maxTunnels] live tunnels; beyond that the
 *     client gets 503 instead of another fd.
 *  4. BOUNDED HANDSHAKE. Total handshake budget, per-read timeout, header
 *     count and byte caps, so a slow or oversized client cannot pin a slot.
 *  5. RELAY PRUNING. Sockets leave the registry as soon as a tunnel ends, so a
 *     long session does not retain every closed pair until stop().
 *  6. OWNED LIFECYCLE. The listener, the token and the tunnels belong to one
 *     start generation; [stop] ends all of them and a later start mints a new
 *     token (a restarted engine gets a new URL, never a resurrected grant).
 *
 * Lifecycle: started by [CrushEngine.start] just before the child spawns, and
 * stopped in [CrushEngine.stopBlocking] once the child is gone. `start()` is
 * idempotent, so the supervisor's bounded retry ladder can re-enter it.
 */
class EngineProxy(
    /**
     * The seam that turns a CONNECT authority's host into an address.
     * The default is the JVM's own resolver (which works wherever ANY Android
     * network exists). Injectable so a unit test can pin both the "resolved"
     * and the "unresolvable -> 502" paths without a real network - and the
     * rebinding path, where a public-looking name answers a private address.
     */
    private val resolver: (String) -> InetAddress? = { runCatching { InetAddress.getByName(it) }.getOrNull() },
    /** Upstream TCP connect budget per tunnel. */
    private val connectTimeoutMs: Int = 10_000,
    /**
     * How many tunnels may be live at once. Injectable so the exhaustion path
     * is testable without opening 64 sockets.
     */
    private val maxTunnels: Int = 64,
    /**
     * Destination gate applied to the RESOLVED address. The default refuses
     * every non-public destination ([isPublicDestination]); the parameter is a
     * seam so the wire-shape tests can tunnel to a loopback fixture without
     * weakening production. NEVER pass anything else in production code.
     */
    private val destinationPolicy: (InetAddress) -> Boolean = ::isPublicDestination,
    /**
     * Where trace lines go. Defaults to the app file log; injectable because
     * the JVM unit tests must not touch android.util.Log via AppLog.
     */
    private val log: (String) -> Unit = { AppLog.d(TAG, it) },
) {
    private var scope: CoroutineScope? = null
    private val relays = ConcurrentHashMap<Socket, Boolean>()
    private val slots = Semaphore(maxTunnels)
    @Volatile private var server: ServerSocket? = null

    @Volatile
    private var boundPort: Int = -1

    /**
     * Basic-auth secret for this start generation, or "" when stopped.
     *
     * NEVER log this value. It travels to the child only inside the proxy URL
     * ([authorityUrlFor]) and is compared in constant time here.
     */
    @Volatile
    var token: String = ""
        private set

    /** TCP port the bridge listens on, or -1 when not running. */
    val port: Int get() = boundPort

    /** True while the bridge holds a live listener. */
    val isRunning: Boolean get() = boundPort > 0 && server?.isClosed == false

    /**
     * The proxy URL the engine child must use for this generation, e.g.
     * `http://crush:<token>@127.0.0.1:54321`.
     *
     * Go's `httpproxy` parses the userinfo and `net/http` turns it into a
     * `Proxy-Authorization: Basic` header on CONNECT, which is what
     * [authorized] verifies. Null when the bridge is not running.
     */
    fun authorityUrlFor(): String? {
        val t = token
        if (!isRunning || t.isEmpty()) return null
        return "http://crush:$t@127.0.0.1:$boundPort"
    }

    private fun badGateway() = "HTTP/1.1 502 Bad Gateway\r\n\r\n"
    private fun reply(code: String, extra: String = ""): String =
        "HTTP/1.1 $code\r\n$extra\r\n"

    /**
     * Binds a loopback-only listener on a free unprivileged port. Returns
     * false (and logs) if the bind itself fails; a bind failure leaves the
     * engine on the broken system resolver, which is degraded but not fatal,
     * so the caller proceeds rather than hard-failing the engine start.
     */
    @Synchronized
    fun start(): Boolean {
        if (isRunning) return true
        val s = try {
            ServerSocket().apply {
                reuseAddress = true
                // Strictly loopback. The backlog is small on purpose: this
                // listener serves ONE child process, not a service.
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16)
            }
        } catch (e: IOException) {
            log("bridge bind failed: ${e.message}")
            return false
        }
        server = s
        boundPort = s.localPort
        token = newToken()
        // One scope per START: stop() cancels it, so a later restart must not
        // reuse a cancelled scope (the deterministic restart test covers this).
        val cs = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = cs
        log("bridge up on 127.0.0.1:$boundPort (authenticated)")
        cs.launch {
            try {
                while (server === s && !s.isClosed) {
                    val client = s.accept()
                    // The slot is taken inside serve() so the accept loop never
                    // blocks on a slow peer; an exhausted pool answers 503.
                    cs.launch { serve(client, cs) }
                }
            } catch (e: IOException) {
                if (server === s && !s.isClosed) log("accept loop ended: ${e.message}")
            }
        }
        return true
    }

    /**
     * Closes the listener and every open tunnel. The child-side sockets are
     * dead anyway by the time this runs ([CrushEngine] calls it after the
     * process is destroyed), but cleaning up here keeps reusing the instance
     * (supervisor retry ladder) honest.
     */
    /** Test-only: sockets registered before the CONNECT handshake completes. */
    internal fun relayCountForTest(): Int = relays.size

    @Synchronized
    fun stop() {
        val s = server
        server = null
        boundPort = -1
        // The grant dies with the generation: a stale listener (or a peer that
        // learned the old URL) cannot present a token that still works.
        token = ""
        runCatching { s?.close() }
        relays.keys.forEach { runCatching { it.close() } }
        relays.clear()
        // The scope belongs to this start generation. Cancel it BEFORE a
        // possible restart creates a fresh one; never reuse a cancelled scope.
        scope?.cancel()
        scope = null
        log("bridge stop")
    }

    /**
     * Reads the CONNECT handshake off [client], verifies the per-instance
     * token, dials a PUBLIC target through [resolver], answers 200 or an
     * error, then relays bytes in both directions until either side closes.
     * Peer TLS is opaque here by construction.
     */
    private suspend fun serve(client: Socket, cs: CoroutineScope) {
        if (!slots.tryAcquire()) {
            // Bounded concurrency: refuse rather than allocate another pair of
            // sockets. 503 is honest - the caller may retry.
            log("rejecting CONNECT: tunnel limit reached")
            runCatching { writeReply(client, reply("503 Service Unavailable")) }
            runCatching { client.close() }
            return
        }
        var upstream: Socket? = null
        // Register before the handshake: stop() racing CONNECT must be able to
        // close this socket rather than leak it until GC.
        relays[client] = true
        try {
            client.tcpNoDelay = true
            val deadline = System.currentTimeMillis() + HANDSHAKE_BUDGET_MS
            val request = readLine(client, deadline, MAX_LINE_BYTES) ?: return
            if (!request.startsWith("CONNECT ")) {
                log("rejecting non-CONNECT request")
                writeReply(client, reply("405 Method Not Allowed"))
                return
            }
            val authority = request.removePrefix("CONNECT ").trim().substringBefore(" HTTP/")
            val headers = readHeaders(client, deadline)
            if (headers == null) {
                log("rejecting oversized or malformed headers")
                writeReply(client, reply("400 Bad Request"))
                return
            }
            if (!authorized(headers["proxy-authorization"])) {
                // 407 BEFORE resolution: an unauthenticated peer learns nothing
                // about what this bridge can reach.
                log("rejecting CONNECT: missing or wrong proxy credentials")
                writeReply(
                    client,
                    reply(
                        "407 Proxy Authentication Required",
                        "Proxy-Authenticate: Basic realm=\"crush\"\r\n",
                    ),
                )
                return
            }
            val target = parseTarget(authority)
            if (target == null) {
                log("malformed CONNECT authority")
                writeReply(client, badGateway())
                return
            }
            val (host, targetPort) = target
            val addr = resolver(host)
            if (addr == null) {
                log("CONNECT $host:$targetPort failed: unresolvable")
                writeReply(client, badGateway())
                return
            }
            if (!destinationPolicy(addr)) {
                // Post-resolution check: this is the DNS-rebinding defence AND
                // the SSRF pivot defence. Refused targets are named by class
                // only - the address itself is not worth logging.
                log("CONNECT $host:$targetPort refused: destination is not public")
                writeReply(client, reply("403 Forbidden"))
                return
            }
            val up = Socket()
            upstream = up
            relays[up] = true
            up.connect(InetSocketAddress(addr, targetPort), connectTimeoutMs)
            client.soTimeout = 0
            writeReply(client, "HTTP/1.1 200 Connection established\r\n\r\n")
            log("CONNECT $host:$targetPort ok")
            // Suspend until BOTH pumps end: the slot stays held for the
            // tunnel's life, and the finally below is the single cleanup point.
            relayAndWait(client, up)
        } catch (e: SocketTimeoutException) {
            log("handshake timeout")
            runCatching { writeReply(client, badGateway()) }
        } catch (e: IOException) {
            log("serve ended: ${e.message}")
        } finally {
            // If no tunnel took ownership, close and prune here.
            runCatching { client.close() }
            runCatching { upstream?.close() }
            relays.remove(client)
            if (upstream != null) relays.remove(upstream)
            slots.release()
        }
    }

    /** Host/port pair from a CONNECT authority (`host:port`, bracketed IPv6 allowed, default 443). */
    private fun parseTarget(authority: String): Pair<String, Int>? {
        if (authority.isEmpty() || authority.length > MAX_LINE_BYTES) return null
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return null
            val host = authority.substring(1, close)
            val rest = authority.substring(close + 1)
            val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: return null else 443
            return validPort(host, port)
        }
        val colon = authority.lastIndexOf(':')
        if (colon < 0) return validPort(authority, 443)
        val port = authority.substring(colon + 1).toIntOrNull() ?: return null
        return validPort(authority.substring(0, colon), port)
    }

    private fun validPort(host: String, port: Int): Pair<String, Int>? {
        if (host.isEmpty()) return null
        if (port !in 1..65535) return null
        // A CONNECT authority must not smuggle whitespace or control bytes.
        if (host.any { it.isWhitespace() || it.code < 0x21 }) return null
        return host to port
    }


    /** Constant-time check of `Proxy-Authorization: Basic base64("crush:<token>")`. */
    private fun authorized(header: String?): Boolean {
        val expectedToken = token
        if (expectedToken.isEmpty() || header == null) return false
        val value = header.trim()
        if (!value.startsWith("Basic ", ignoreCase = true)) return false
        val presented = value.substring(6).trim()
        val expected = Base64.getEncoder()
            .encodeToString("crush:$expectedToken".toByteArray(Charsets.UTF_8))
        return MessageDigest.isEqual(
            presented.toByteArray(Charsets.US_ASCII),
            expected.toByteArray(Charsets.US_ASCII),
        )
    }

    private fun newToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** CRLF line ends matter to wire clients, so replies are written verbatim. */
    private fun writeReply(client: Socket, reply: String) {
        runCatching {
            client.getOutputStream().apply {
                write(reply.toByteArray(Charsets.US_ASCII))
                flush()
            }
        }
    }

    /**
     * Both relay directions, awaited. [coroutineScope] returns only when both
     * pumps finish (EOF either way, reset, or stop() closing the sockets), so
     * the caller's finally is the ONE place that closes and prunes - and the
     * tunnel slot is released exactly then, not when the handshake returned.
     */
    private suspend fun relayAndWait(a: Socket, b: Socket) = coroutineScope {
        relays[a] = true
        relays[b] = true
        launch { copyOneWay(a, b) }
        launch { copyOneWay(b, a) }
    }

    /** One direction of the relay: raw byte copy until EOF or reset. */
    private suspend fun copyOneWay(from: Socket, to: Socket) = withContext(Dispatchers.IO) {
        try {
            val input = from.getInputStream()
            val output = to.getOutputStream()
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
            }
            // EOF from one side: announce EOF downstream without killing the
            // reverse direction's in-flight bytes.
            runCatching { to.shutdownOutput() }
        } catch (_: IOException) {
            // Hard reset on either side wakes the sibling pump's blocked read.
            runCatching { from.close() }
            runCatching { to.close() }
        }
    }

    /**
     * Byte-wise line reader. BufferedReader would over-read past the header
     * block into the tunneled payload (payloads can arrive in the same
     * segment), which would corrupt the first TLS bytes - so lines are
     * assembled one read() at a time and never beyond the header terminator.
     *
     * Bounded three ways: per-read timeout against the handshake deadline,
     * [maxBytes] per line, and a null return on any overrun so the caller can
     * answer 400 instead of growing a buffer.
     */
    private fun readLine(input: InputStream, deadline: Long, maxBytes: Int): String? {
        val sb = StringBuilder()
        while (true) {
            if (System.currentTimeMillis() >= deadline) return null
            if (sb.length > maxBytes) return null
            val c = try {
                input.read()
            } catch (_: IOException) {
                return null
            }
            if (c == -1) return null
            if (c == '\n'.code) return sb.toString()
            if (c == '\r'.code) continue
            sb.append(c.toChar())
        }
    }

    /** Convenience overload used by the handshake (30 s per read, wall-clock capped). */
    private fun readLine(client: Socket, deadline: Long, maxBytes: Int): String? {
        client.soTimeout = (deadline - System.currentTimeMillis()).coerceIn(1, HANDSHAKE_BUDGET_MS).toInt()
        return readLine(client.getInputStream(), deadline, maxBytes)
    }

    /**
     * Consumes the header block into a lower-cased name -> value map.
     *
     * Null means "too many bytes / too many headers / deadline exceeded" and is
     * answered with 400. The caps are what stop a slowloris or a header bomb
     * from pinning one of the [maxTunnels] slots.
     */
    private fun readHeaders(client: Socket, deadline: Long): Map<String, String>? {
        val out = HashMap<String, String>()
        var total = 0
        while (true) {
            client.soTimeout = (deadline - System.currentTimeMillis()).coerceIn(1, HANDSHAKE_BUDGET_MS).toInt()
            val line = readLine(client.getInputStream(), deadline, MAX_LINE_BYTES) ?: return null
            total += line.length + 2
            if (total > MAX_HEADER_BYTES) return null
            if (line.isEmpty()) return out
            if (out.size >= MAX_HEADERS) return null
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            // Duplicate security headers are ambiguous; the first wins and a
            // second identical name is ignored rather than concatenated.
            if (name !in out) out[name] = value
        }
    }

    private companion object {
        const val TAG = "EngineProxy"

        /** Wall-clock budget for CONNECT + headers, independent of read count. */
        const val HANDSHAKE_BUDGET_MS = 10_000L
        const val MAX_LINE_BYTES = 4 * 1024
        const val MAX_HEADER_BYTES = 16 * 1024
        const val MAX_HEADERS = 64
    }
}

    /**
     * A destination is usable only when it is a routable PUBLIC address.
     *
     * Refused: loopback (the device's own services, including this app's
     * sockets), any-local, link-local (169.254.0.0/16 and fe80::/10 - the
     * cloud-metadata range), site-local (RFC1918), CGNAT (100.64.0.0/10),
     * multicast and the reserved 240/4 block. IPv4-mapped IPv6 addresses are
     * unwrapped first so `::ffff:127.0.0.1` cannot slip through.
     */
internal fun isPublicDestination(addr: InetAddress): Boolean {
    val a = unwrapMapped(addr)
    if (a.isLoopbackAddress || a.isAnyLocalAddress || a.isLinkLocalAddress) return false
    if (a.isSiteLocalAddress || a.isMulticastAddress) return false
    val b = a.address
    if (b.size == 4) return isPublicIpv4(b)
    if (b.size == 16) {
        val b0 = b[0].toInt() and 0xff
        val b1 = b[1].toInt() and 0xff
        // fc00::/7 unique-local (isSiteLocal covers only fec0::/10, not ULA)
        if ((b0 and 0xfe) == 0xfc) return false
        // ::/96 IPv4-compatible/deprecated range (includes :: and ::1)
        if ((0..11).all { b[it].toInt() == 0 }) return false
        // 2001:db8::/32 documentation
        if (b0 == 0x20 && b1 == 0x01 &&
            (b[2].toInt() and 0xff) == 0x0d && (b[3].toInt() and 0xff) == 0xb8
        ) return false
        // 2001:0000::/32 Teredo
        if (b0 == 0x20 && b1 == 0x01 && b[2].toInt() == 0 && b[3].toInt() == 0) return false
        // 2002::/16 6to4 embeds an IPv4 address in bytes 2..5
        if (b0 == 0x20 && b1 == 0x02 &&
            !isPublicIpv4(byteArrayOf(b[2], b[3], b[4], b[5]))
        ) return false
        // 64:ff9b::/96 NAT64 embeds an IPv4 address in the last 4 bytes
        if (b0 == 0 && b1 == 0x64 &&
            (b[2].toInt() and 0xff) == 0xff && (b[3].toInt() and 0xff) == 0x9b &&
            (4..11).all { b[it].toInt() == 0 } &&
            !isPublicIpv4(byteArrayOf(b[12], b[13], b[14], b[15]))
        ) return false
    }
    return true
}

/** Explicit IPv4 special-use table (see [isPublicDestination]). */
private fun isPublicIpv4(b: ByteArray): Boolean {
    if (b.size != 4) return false
    val v0 = b[0].toInt() and 0xff
    val v1 = b[1].toInt() and 0xff
    val v2 = b[2].toInt() and 0xff
    // 0.0.0.0/8 "this network"
    if (v0 == 0) return false
    if (v0 == 10) return false
    if (v0 == 127) return false
    // 100.64.0.0/10 CGNAT
    if (v0 == 100 && v1 in 64..127) return false
    // 169.254.0.0/16 link-local / cloud metadata
    if (v0 == 169 && v1 == 254) return false
    // 172.16.0.0/12 + 192.168.0.0/16 private
    if (v0 == 172 && v1 in 16..31) return false
    if (v0 == 192 && v1 == 168) return false
    // 192.0.0.0/24 IETF protocol assignments
    if (v0 == 192 && v1 == 0 && v2 == 0) return false
    // 192.0.2.0/24 TEST-NET-1
    if (v0 == 192 && v1 == 0 && v2 == 2) return false
    // 192.88.99.0/24 formerly 6to4 relay anycast
    if (v0 == 192 && v1 == 88 && v2 == 99) return false
    // 198.18.0.0/15 benchmarking
    if (v0 == 198 && (v1 == 18 || v1 == 19)) return false
    // 198.51.100.0/24 TEST-NET-2
    if (v0 == 198 && v1 == 51 && v2 == 100) return false
    // 203.0.113.0/24 TEST-NET-3
    if (v0 == 203 && v1 == 0 && v2 == 113) return false
    // 224/4 multicast + 240/4 reserved (includes broadcast)
    if (v0 >= 224) return false
    return true
}

/** Unwraps `::ffff:a.b.c.d` to its IPv4 form; anything else is returned as-is. */
private fun unwrapMapped(addr: InetAddress): InetAddress {
    if (addr is Inet4Address) return addr
    if (addr !is Inet6Address) return addr
    val b = addr.address
    if (b.size != 16) return addr
    val mapped = (0..9).all { b[it].toInt() == 0 } &&
        (b[10].toInt() and 0xff) == 0xff && (b[11].toInt() and 0xff) == 0xff
    if (!mapped) return addr
    return runCatching {
        InetAddress.getByAddress(byteArrayOf(b[12], b[13], b[14], b[15]))
    }.getOrDefault(addr)
}
