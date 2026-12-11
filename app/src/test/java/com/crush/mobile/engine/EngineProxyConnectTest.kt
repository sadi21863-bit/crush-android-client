package com.crush.mobile.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.DataInputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Pins the loopback CONNECT bridge the engine child tunnels its provider
 * egress through (see [EngineProxy] for the measured defect it closes: the
 * bundled Go engine cannot resolve DNS on Android - no /etc/resolv.conf,
 * fallback ::1:53, nothing serving it - so provider calls only survived
 * during tethering windows).
 *
 * These tests exercise the wire shape a Go `httpproxy` client expects:
 * the 200 handshake with CRLF ends, byte relay in BOTH directions afterwards,
 * the 502 path when the target is unresolvable, and the resolver seam being
 * called with the parsed host. The relay is ASYNCHRONOUS (coroutine pumps),
 * so every post-handshake assertion goes through a bounded wait instead of
 * racing the copy.
 */
class EngineProxyConnectTest {

    /** The header Go's httpproxy sends for `http://crush:<token>@host:port`. */
    private fun authHeader(proxy: EngineProxy): String {
        val b64 = java.util.Base64.getEncoder()
            .encodeToString("crush:${proxy.token}".toByteArray(Charsets.UTF_8))
        return "Proxy-Authorization: Basic $b64\r\n"
    }


    /** Bounded wait for an asynchronous effect; fails with a clear message on tunnel death. */
    private fun await(queue: ArrayDeque<String>, timeoutMs: Long = 5_000): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            queue.removeFirstOrNull()?.let { return it }
            Thread.sleep(10)
        }
        return queue.removeFirstOrNull()
    }

    @Test(timeout = 15_000)
    fun `stop during CONNECT closes the pre-registered client socket`() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val proxy = EngineProxy(
            resolver = { _ ->
                entered.countDown()
                release.await()
                // Fail after the latch so no upstream socket is registered
                // after stop(); the serve coroutine takes its IOException
                // exit instead of continuing the handshake.
                throw java.io.IOException("injected resolver failure")
            },
            log = {},
        )
        assertTrue(proxy.start())
        val client = Socket("127.0.0.1", proxy.port)
        val handshake = Thread {
            runCatching {
                client.getOutputStream().write(
                    ("CONNECT example.com:443 HTTP/1.1\r\nHost: example.com:443\r\n" +
                        authHeader(proxy) + "\r\n")
                        .toByteArray(Charsets.US_ASCII),
                )
                client.getOutputStream().flush()
            }
        }
        handshake.start()
        assertTrue("resolver must be reached", entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(proxy.relayCountForTest() > 0)

        proxy.stop()
        release.countDown()
        handshake.join(3_000)

        // stop() closes the server-side accepted socket (not this client's own
        // object), so the observable contract is EOF on this end, plus no new
        // relay registered by the in-flight handshake.
        var eof = false
        runCatching {
            client.soTimeout = 2_000
            eof = client.getInputStream().read() == -1
        }
        assertTrue("client must observe the bridge-side close: eof=$eof", eof)
        assertEquals(0, proxy.relayCountForTest())
    }

    @Test(timeout = 15_000)
    fun `connect handshake relays bytes both ways through the resolver seam`() {
        val upstream = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val tunneled = ArrayDeque<String>()
        val resolverHosts = ArrayList<String>()
        Thread({
            runCatching {
                val s = upstream.accept()
                val buf = ByteArray(1024)
                val n = s.getInputStream().read(buf)
                tunneled.add(String(buf, 0, n, Charsets.US_ASCII))
                s.getOutputStream().write("PONG".toByteArray(Charsets.US_ASCII))
                s.getOutputStream().flush()
                s.close()
            }
        }).start()

        val proxy = EngineProxy(
            resolver = { host ->
                resolverHosts.add(host)
                InetAddress.getLoopbackAddress()
            },
            // Test-only: the fixture upstream is loopback, which the production
            // policy refuses on purpose. The default policy has its own test.
            destinationPolicy = { true },
            log = {}
        )
        assertTrue("bridge must start", proxy.start())
        assertTrue(
            "bridge must bind an unprivileged loopback port, was ${proxy.port}",
            proxy.port in 1024..65535
        )

        var client: Socket? = null
        try {
            client = Socket(InetAddress.getLoopbackAddress(), proxy.port)
            client.getOutputStream().apply {
                write(
                    ("CONNECT bridge.test:${upstream.localPort} HTTP/1.1\r\n" +
                        "Host: bridge.test:${upstream.localPort}\r\n" +
                        "User-Agent: engine-proxy-test\r\n" +
                        authHeader(proxy) + "\r\n").toByteArray(Charsets.US_ASCII)
                )
                flush()
            }
            val reader = BufferedReader(
                InputStreamReader(client.getInputStream(), Charsets.US_ASCII)
            )
            assertEquals("HTTP/1.1 200 Connection established", reader.readLine())
            assertEquals("200 reply ends with a blank header line", "", reader.readLine())

            client.getOutputStream().apply {
                write("HELLO".toByteArray(Charsets.US_ASCII))
                flush()
            }
            assertEquals("upstream must see the tunneled bytes", "HELLO", await(tunneled))
            client.soTimeout = 5_000
            val back = ByteArray(4)
            DataInputStream(client.getInputStream()).readFully(back)
            assertEquals("tunneled reply must reach the client", "PONG", String(back, Charsets.US_ASCII))
            assertEquals("resolver seam must get the parsed host", "bridge.test", resolverHosts.single())
        } finally {
            runCatching { client?.soTimeout = 0 }
            runCatching { client?.close() }
            runCatching { upstream.close() }
            proxy.stop()
        }
    }

    @Test(timeout = 15_000)
    fun `unresolvable target answers 502 and does not open a tunnel`() {
        val proxy = EngineProxy(resolver = { null }, log = {})
        assertTrue(proxy.start())
        try {
            val client = Socket(InetAddress.getLoopbackAddress(), proxy.port)
            client.getOutputStream().apply {
                write(("CONNECT dead.test:443 HTTP/1.1\r\n" + authHeader(proxy) + "\r\n").toByteArray(Charsets.US_ASCII))
                flush()
            }
            val reader = BufferedReader(
                InputStreamReader(client.getInputStream(), Charsets.US_ASCII)
            )
            assertEquals("HTTP/1.1 502 Bad Gateway", reader.readLine())
            runCatching { client.close() }
        } finally {
            proxy.stop()
        }
    }

    @Test(timeout = 15_000)
    fun `stop before start and repeated stop are safe`() {
        val proxy = EngineProxy(resolver = { null }, log = {})
        assertFalse(proxy.isRunning)
        proxy.stop()
        proxy.stop()
        assertFalse("stop must not manufacture a listener", proxy.isRunning)
    }

    @Test(timeout = 15_000)
    fun `restart after stop gets a fresh live accept loop`() {
        val proxy = EngineProxy(resolver = { null }, log = {})
        assertTrue(proxy.start())
        val firstPort = proxy.port
        proxy.stop()
        assertFalse("stop closes the first listener", proxy.isRunning)

        // A cancelled old scope must not be reused: this new accept loop is the
        // proof that start() built a fresh scope and listener.
        assertTrue("restart must bind", proxy.start())
        assertTrue(proxy.port in 1024..65535)
        var client: Socket? = null
        try {
            client = Socket(InetAddress.getLoopbackAddress(), proxy.port)
            client.getOutputStream().apply {
                write(("CONNECT dead.test:443 HTTP/1.1\r\n" + authHeader(proxy) + "\r\n").toByteArray(Charsets.US_ASCII))
                flush()
            }
            val reader = BufferedReader(
                InputStreamReader(client.getInputStream(), Charsets.US_ASCII)
            )
            assertEquals("HTTP/1.1 502 Bad Gateway", reader.readLine())
        } finally {
            runCatching { client?.close() }
            proxy.stop()
        }
        assertFalse("the restarted listener stops cleanly", proxy.isRunning)
        // The old port is informational, not an identity guarantee (the OS may
        // reuse it); the live handshake above is the actual assertion.
        assertTrue(firstPort in 1024..65535)
    }
    // ---------------------------------------------------------------------
    // Hardening (2026-12-10): the bridge used to be an UNAUTHENTICATED open
    // CONNECT proxy on host-wide loopback, with no destination policy, no
    // concurrency bound and no handshake budget. These pin each control.
    // ---------------------------------------------------------------------

    /** One CONNECT round trip, returning the status line. */
    private fun statusFor(
        proxy: EngineProxy,
        authority: String,
        auth: String? = null,
        extraHeaders: String = "",
    ): String {
        val client = Socket(InetAddress.getLoopbackAddress(), proxy.port)
        try {
            val authLine = auth?.let { "Proxy-Authorization: Basic $it\r\n" } ?: ""
            client.getOutputStream().apply {
                write(
                    ("CONNECT $authority HTTP/1.1\r\nHost: $authority\r\n" +
                        authLine + extraHeaders + "\r\n").toByteArray(Charsets.US_ASCII)
                )
                flush()
            }
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.US_ASCII))
            return reader.readLine() ?: ""
        } finally {
            runCatching { client.close() }
        }
    }

    private fun basic(proxy: EngineProxy): String = java.util.Base64.getEncoder()
        .encodeToString("crush:${proxy.token}".toByteArray(Charsets.UTF_8))

    @Test(timeout = 15_000)
    fun `an unauthenticated CONNECT is refused before resolution`() {
        var resolved = 0
        val proxy = EngineProxy(resolver = { resolved++; null }, log = {})
        assertTrue(proxy.start())
        try {
            assertEquals(
                "HTTP/1.1 407 Proxy Authentication Required",
                statusFor(proxy, "example.com:443"),
            )
            assertEquals("an unauthenticated peer must not reach the resolver", 0, resolved)
        } finally {
            proxy.stop()
        }
    }

    @Test(timeout = 15_000)
    fun `a wrong token is refused like no token`() {
        val proxy = EngineProxy(resolver = { null }, log = {})
        assertTrue(proxy.start())
        try {
            val wrong = java.util.Base64.getEncoder()
                .encodeToString("crush:not-this-generations-token".toByteArray())
            assertEquals("HTTP/1.1 407 Proxy Authentication Required", statusFor(proxy, "example.com:443", wrong))
        } finally {
            proxy.stop()
        }
    }

    @Test(timeout = 15_000)
    fun `loopback private link-local and CGNAT destinations are refused`() {
        val targets = listOf(
            "127.0.0.1",        // the device's own services
            "10.1.2.3",         // RFC1918
            "192.168.1.1",      // RFC1918 (router admin)
            "172.16.5.4",       // RFC1918
            "169.254.169.254",  // cloud metadata
            "100.64.0.1",       // CGNAT
            "0.0.0.0",          // any-local
        )
        for (literal in targets) {
            // The literal is used as the CONNECT host, so the resolver is the
            // JVM's address parser - exactly what a numeric target hits.
            val proxy = EngineProxy(resolver = { InetAddress.getByName(it) }, log = {})
            assertTrue(proxy.start())
            try {
                assertEquals(
                    "destination $literal must be forbidden",
                    "HTTP/1.1 403 Forbidden",
                    statusFor(proxy, "$literal:443", basic(proxy)),
                )
            } finally {
                proxy.stop()
            }
        }
    }

    @Test(timeout = 15_000)
    fun `a public name resolving to loopback is refused (DNS rebinding)`() {
        // The hostile-resolver shape: a harmless-looking name answers 127.0.0.1.
        // The check runs on the RESOLVED address, so the name cannot smuggle it.
        val proxy = EngineProxy(
            resolver = { InetAddress.getByName("127.0.0.1") },
            log = {},
        )
        assertTrue(proxy.start())
        try {
            assertEquals(
                "HTTP/1.1 403 Forbidden",
                statusFor(proxy, "totally-legit.example:443", basic(proxy)),
            )
        } finally {
            proxy.stop()
        }
    }

    @Test(timeout = 20_000)
    fun `the tunnel limit answers 503 instead of growing`() {
        val upstream = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        val accepted = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        Thread({
            runCatching {
                upstream.accept().use { s ->
                    accepted.countDown()
                    release.await()
                    s.getInputStream().read(ByteArray(16))
                }
            }
        }).start()

        // One slot: the first CONNECT holds it while its tunnel is open.
        val proxy = EngineProxy(
            resolver = { InetAddress.getLoopbackAddress() },
            maxTunnels = 1,
            destinationPolicy = { true },
            log = {},
        )
        assertTrue(proxy.start())
        val first = Socket(InetAddress.getLoopbackAddress(), proxy.port)
        try {
            first.getOutputStream().apply {
                write(
                    ("CONNECT fixture:${upstream.localPort} HTTP/1.1\r\n" +
                        "Proxy-Authorization: Basic ${basic(proxy)}\r\n\r\n").toByteArray(Charsets.US_ASCII)
                )
                flush()
            }
            val reader = BufferedReader(InputStreamReader(first.getInputStream(), Charsets.US_ASCII))
            assertEquals("HTTP/1.1 200 Connection established", reader.readLine())
            assertTrue("upstream must be dialled", accepted.await(5, java.util.concurrent.TimeUnit.SECONDS))

            assertEquals(
                "a second tunnel must be refused while the pool is full",
                "HTTP/1.1 503 Service Unavailable",
                statusFor(proxy, "fixture:${upstream.localPort}", basic(proxy)),
            )
        } finally {
            runCatching { first.close() }
            release.countDown()
            runCatching { upstream.close() }
            proxy.stop()
        }
    }

    @Test(timeout = 15_000)
    fun `an oversized header line is refused, not buffered`() {
        val proxy = EngineProxy(resolver = { null }, log = {})
        assertTrue(proxy.start())
        try {
            val huge = "X-Padding: " + "a".repeat(8 * 1024) + "\r\n"
            assertEquals(
                "HTTP/1.1 400 Bad Request",
                statusFor(proxy, "example.com:443", basic(proxy), huge),
            )
        } finally {
            proxy.stop()
        }
    }

    @Test(timeout = 15_000)
    fun `a token is minted per generation and revoked on stop`() {
        val proxy = EngineProxy(resolver = { null }, log = {})
        assertTrue(proxy.start())
        val first = proxy.token
        assertTrue("the token must be non-trivial", first.length >= 32)
        assertTrue(proxy.authorityUrlFor()!!.contains("crush:$first@127.0.0.1"))
        proxy.stop()
        assertTrue("stop must revoke the grant", proxy.token.isEmpty())
        assertEquals("a stopped bridge has no URL", null, proxy.authorityUrlFor())
        assertTrue(proxy.start())
        assertTrue("a restart must mint a new token", proxy.token != first)
        proxy.stop()
    }
}