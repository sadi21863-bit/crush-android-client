package com.crush.mobile.engine

import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gate C: the loopback CONNECT bridge must only ever dial routable public
 * destinations. Rejecting AFTER DNS resolution is the rebinding defence, so
 * every special-use range must be refused on the resolved address itself.
 */
class DestinationPolicyTest {

    private fun literal(host: String): InetAddress = InetAddress.getByName(host)

    private fun ip(a: Int, b: Int, c: Int, d: Int): ByteArray =
        byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())

    @Test
    fun `every private loopback link-local cgnat and reserved IPv4 range is refused`() {
        val blocked = listOf(
            ip(0, 0, 0, 0) to "0.0.0.0/8",
            ip(0, 1, 2, 3) to "0.1.2.3",
            ip(10, 0, 0, 1) to "10/8",
            ip(100, 64, 0, 1) to "CGNAT low",
            ip(100, 127, 255, 254) to "CGNAT high",
            ip(127, 0, 0, 1) to "loopback",
            ip(169, 254, 169, 254) to "metadata link-local",
            ip(172, 16, 0, 1) to "172.16/12 low",
            ip(172, 31, 255, 254) to "172.16/12 high",
            ip(192, 0, 0, 1) to "192.0.0.0/24",
            ip(192, 0, 2, 1) to "TEST-NET-1",
            ip(192, 88, 99, 1) to "6to4 relay",
            ip(192, 168, 1, 1) to "private 192.168/16",
            ip(198, 18, 0, 1) to "benchmark low",
            ip(198, 19, 255, 254) to "benchmark high",
            ip(198, 51, 100, 1) to "TEST-NET-2",
            ip(203, 0, 113, 1) to "TEST-NET-3",
            ip(224, 0, 0, 1) to "multicast",
            ip(239, 255, 255, 255) to "multicast high",
            ip(240, 0, 0, 1) to "reserved 240/4",
            ip(255, 255, 255, 255) to "broadcast",
        )
        blocked.forEach { (bytes, label) ->
            val addr = InetAddress.getByAddress(bytes)
            assertFalse("IPv4 $label must be refused", isPublicDestination(addr))
        }
    }

    @Test
    fun `ipv6 unique-local link-local mapped and embedded private ranges are refused`() {
        val blocked = listOf(
            "::", "::1", "fe80::1", "fc00::1", "fd12:3456:789a::1",
            "fec0::1", "ff02::1",
            "::ffff:127.0.0.1", "::ffff:10.0.0.1", "::ffff:192.168.1.1",
            "::127.0.0.1",
            "2001:db8::1",
            "2001::1",
            "2002:7f00:1::1", // 6to4 embedding 127.0.0.1
            "2002:a00:1::1", // 6to4 embedding 10.0.0.1
            "64:ff9b::192.168.0.1",
            "64:ff9b::10.0.0.1",
        )
        blocked.forEach { host ->
            assertFalse("IPv6 $host must be refused", isPublicDestination(literal(host)))
        }
    }

    @Test
    fun `public IPv4 and IPv6 controls remain allowed`() {
        val allowedV4 = listOf(
            ip(1, 1, 1, 1),
            ip(8, 8, 8, 8),
            ip(93, 184, 216, 34),
            ip(100, 63, 255, 254),
            ip(100, 128, 0, 1),
        )
        allowedV4.forEach { bytes ->
            val host = bytes.joinToString(".") { (it.toInt() and 0xff).toString() }
            assertTrue("$host must be allowed", isPublicDestination(InetAddress.getByAddress(bytes)))
        }
        listOf("2606:4700:4700::1111", "2001:4860:4860::8888").forEach { host ->
            assertTrue("$host must be allowed", isPublicDestination(literal(host)))
        }
    }
}
