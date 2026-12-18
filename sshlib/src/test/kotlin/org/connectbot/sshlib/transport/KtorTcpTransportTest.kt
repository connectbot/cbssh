/*
 * ConnectBot SSH Library
 * Copyright 2025-2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.connectbot.sshlib.transport

import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class KtorTcpTransportTest {

    @Test
    fun `failed final flush still closes the socket`() = runTest {
        val addr = InetAddress.getByName("127.0.0.1")
        val socket = MockSocket()
        val broken = object : TransportSocket by socket {
            override fun openWriteChannel(autoFlush: Boolean): ByteWriteChannel = object : ByteWriteChannel by ByteChannel(autoFlush = true) {
                override suspend fun flushAndClose(): Unit = throw IOException("simulated broken pipe")
            }
        }
        val resolver = MockAddressResolver(mapOf("example.com" to listOf(addr)))
        val factory = MockTcpSocketFactory(mapOf(addr to { broken }))
        val transport = KtorTcpTransport("example.com", 22, resolver, factory)
        transport.connect()
        assertFailsWith<IOException> { transport.close() }
        transport.close()
        assertTrue(socket.isClosed, "transport cleared its socket without closing it")
    }

    @Test
    fun `failed channel setup closes the connected socket`() = runTest {
        val address = InetAddress.getByName("127.0.0.1")
        val socket = MockSocket()
        val broken = object : TransportSocket by socket {
            override fun openWriteChannel(autoFlush: Boolean): ByteWriteChannel = error("channel setup failed")
        }
        val resolver = MockAddressResolver(mapOf("example.com" to listOf(address)))
        val factory = MockTcpSocketFactory(mapOf(address to { broken }))
        val transport = KtorTcpTransport("example.com", 22, resolver, factory)

        assertFailsWith<TransportException> { transport.connect() }
        assertTrue(socket.isClosed)
        assertNull(transport.remoteAddress)
    }

    @Test
    fun `failed input cancellation still closes the socket exactly once`() = runTest {
        val address = InetAddress.getLoopbackAddress()
        var closes = 0
        val socket = object : TransportSocket by MockSocket() {
            override fun openReadChannel(): ByteReadChannel = object : ByteReadChannel by ByteChannel() {
                override fun cancel(cause: Throwable?) = throw IOException("input cancellation failed")
            }

            override fun close() {
                closes++
            }
        }
        val resolver = MockAddressResolver(mapOf("example.com" to listOf(address)))
        val factory = MockTcpSocketFactory(mapOf(address to { socket }))
        val transport = KtorTcpTransport("example.com", 22, resolver, factory)
        transport.connect()

        assertFailsWith<IOException> { transport.close() }
        assertFalse(transport.isConnected)
        assertNull(transport.remoteAddress)
        transport.close()
        assertEquals(1, closes)
    }

    @Test
    fun `socket close failure does not mask channel setup failure`() = runTest {
        val address = InetAddress.getLoopbackAddress()
        val socket = object : TransportSocket by MockSocket() {
            override fun openReadChannel(): ByteReadChannel = throw IOException("setup failed")
            override fun close() = throw IOException("close failed")
        }
        val resolver = MockAddressResolver(mapOf("example.com" to listOf(address)))
        val factory = MockTcpSocketFactory(mapOf(address to { socket }))
        val transport = KtorTcpTransport("example.com", 22, resolver, factory)

        val failure = assertFailsWith<TransportException> { transport.connect() }
        assertEquals("setup failed", failure.cause?.message)
        assertEquals("close failed", failure.cause?.suppressed?.single()?.message)
        assertFalse(transport.isConnected)
        assertNull(transport.remoteAddress)
        transport.close()
    }

    @Test
    fun `connects successfully with single address`() = runTest {
        val addr = InetAddress.getByName("127.0.0.1")
        val socket = MockSocket()

        val resolver = MockAddressResolver(mapOf("example.com" to listOf(addr)))
        val factory = MockTcpSocketFactory(mapOf(addr to { socket }))

        val transport = KtorTcpTransport("example.com", 22, resolver, factory)
        transport.connect()

        assertTrue(transport.isConnected)
        assertEquals(1, factory.connectionAttempts.size)
        assertEquals(addr, factory.connectionAttempts[0])
    }

    @Test
    fun `local address is exposed for connected socket`() = runTest {
        val addr = InetAddress.getByName("127.0.0.1")
        val localAddress = InetSocketAddress(InetAddress.getByName("192.0.2.10"), 54321)
        val socket = MockSocket(localAddress)

        val resolver = MockAddressResolver(mapOf("example.com" to listOf(addr)))
        val factory = MockTcpSocketFactory(mapOf(addr to { socket }))

        val transport = KtorTcpTransport("example.com", 22, resolver, factory)

        assertNull(transport.getLocalAddress())
        assertNull(transport.remoteAddress)
        transport.connect()

        assertEquals(localAddress, transport.getLocalAddress())
        assertEquals(InetSocketAddress(addr, 22), transport.remoteAddress)

        transport.close()

        assertNull(transport.getLocalAddress())
        assertNull(transport.remoteAddress)
    }

    @Test
    fun `happy eyeballs prefers IPv6`() = runTest {
        val ipv4 = InetAddress.getByName("127.0.0.1")
        val ipv6 = InetAddress.getByName("::1")

        val resolver = MockAddressResolver(mapOf("example.com" to listOf(ipv4, ipv6)))
        val factory = MockTcpSocketFactory(
            mapOf(
                ipv4 to { MockSocket() },
                ipv6 to { MockSocket() },
            ),
        )

        val transport = KtorTcpTransport("example.com", 22, resolver, factory)
        transport.connect()

        // Should sort IPv6 first
        assertEquals(ipv6, factory.connectionAttempts[0])
    }

    @Test
    fun `happy eyeballs falls back to second address after delay`() = runTest {
        val ipv6 = InetAddress.getByName("::1") // Will delay
        val ipv4 = InetAddress.getByName("127.0.0.1") // Will succeed immediately

        val resolver = MockAddressResolver(mapOf("example.com" to listOf(ipv6, ipv4)))

        val factory = MockTcpSocketFactory(
            mapOf(
                ipv6 to {
                    delay(500) // Simulates timeout/slow connection
                    MockSocket()
                },
                ipv4 to { MockSocket() },
            ),
        )

        val transport = KtorTcpTransport("example.com", 22, resolver, factory)
        transport.connect()

        assertEquals(2, factory.connectionAttempts.size)
        assertEquals(ipv6, factory.connectionAttempts[0])
        assertEquals(ipv4, factory.connectionAttempts[1])
        assertEquals(InetSocketAddress(ipv4, 22), transport.remoteAddress)
        assertTrue(transport.isConnected)
    }

    @Test
    fun `happy eyeballs closes a late socket even if the attempt ignores cancellation`() = runTest {
        val ipv6 = InetAddress.getByName("::1")
        val ipv4 = InetAddress.getByName("127.0.0.1")

        val resolver = MockAddressResolver(mapOf("example.com" to listOf(ipv6, ipv4)))

        val socket6 = MockSocket()
        val socket4 = MockSocket()

        val factory = MockTcpSocketFactory(
            mapOf(
                ipv6 to {
                    withContext(NonCancellable) { delay(1000) }
                    socket6
                },
                ipv4 to {
                    delay(100)
                    socket4
                },
            ),
        )

        val transport = KtorTcpTransport("example.com", 22, resolver, factory)
        transport.connect()

        assertEquals(2, factory.connectionAttempts.size)
        assertTrue(transport.isConnected)
        assertTrue(socket6.isClosed)
        assertFalse(socket4.isClosed)
        transport.close()
        assertTrue(socket4.isClosed)
    }

    @Test
    fun `cancelling connect while a losing attempt finishes closes both sockets`() = runTest {
        val ipv6 = InetAddress.getByName("::1")
        val ipv4 = InetAddress.getByName("127.0.0.1")
        val resolver = MockAddressResolver(mapOf("example.com" to listOf(ipv6, ipv4)))
        val late = MockSocket()
        val winner = MockSocket()
        val factory = MockTcpSocketFactory(
            mapOf(
                ipv6 to {
                    withContext(NonCancellable) { delay(1000) }
                    late
                },
                ipv4 to { winner },
            ),
        )
        val transport = KtorTcpTransport("example.com", 22, resolver, factory)
        val connecting = async { transport.connect() }
        // The IPv4 socket has won, but connect still awaits the IPv6 attempt.
        advanceTimeBy(500)
        assertTrue(transport.isConnected)
        assertFalse(connecting.isCompleted)
        connecting.cancel()
        assertFailsWith<CancellationException> { connecting.await() }

        assertTrue(winner.isClosed)
        assertTrue(late.isClosed)
        assertFalse(transport.isConnected)
        assertNull(transport.remoteAddress)
    }

    @Test
    fun `throws exception if all attempts fail`() = runTest {
        val addr = InetAddress.getByName("127.0.0.1")

        val resolver = MockAddressResolver(mapOf("example.com" to listOf(addr)))
        val factory = MockTcpSocketFactory(
            mapOf(
                addr to { throw RuntimeException("Connection refused") },
            ),
        )

        val transport = KtorTcpTransport("example.com", 22, resolver, factory)
        assertFailsWith<TransportException> {
            transport.connect()
        }
    }

    @Test
    fun `IPv4_ONLY filters out IPv6 addresses`() = runTest {
        val ipv4 = InetAddress.getByName("127.0.0.1")
        val ipv6 = InetAddress.getByName("::1")

        val resolver = MockAddressResolver(mapOf("example.com" to listOf(ipv6, ipv4)))
        val factory = MockTcpSocketFactory(
            mapOf(
                ipv4 to { MockSocket() },
                ipv6 to { MockSocket() },
            ),
        )

        val transport = KtorTcpTransport("example.com", 22, resolver, factory, IpVersion.IPV4_ONLY)
        transport.connect()

        assertEquals(1, factory.connectionAttempts.size)
        assertEquals(ipv4, factory.connectionAttempts[0])
    }

    @Test
    fun `IPv6_ONLY filters out IPv4 addresses`() = runTest {
        val ipv4 = InetAddress.getByName("127.0.0.1")
        val ipv6 = InetAddress.getByName("::1")

        val resolver = MockAddressResolver(mapOf("example.com" to listOf(ipv4, ipv6)))
        val factory = MockTcpSocketFactory(
            mapOf(
                ipv4 to { MockSocket() },
                ipv6 to { MockSocket() },
            ),
        )

        val transport = KtorTcpTransport("example.com", 22, resolver, factory, IpVersion.IPV6_ONLY)
        transport.connect()

        assertEquals(1, factory.connectionAttempts.size)
        assertEquals(ipv6, factory.connectionAttempts[0])
    }

    @Test
    fun `IPv4_ONLY throws when no IPv4 addresses available`() = runTest {
        val ipv6 = InetAddress.getByName("::1")

        val resolver = MockAddressResolver(mapOf("example.com" to listOf(ipv6)))
        val factory = MockTcpSocketFactory(mapOf(ipv6 to { MockSocket() }))

        val transport = KtorTcpTransport("example.com", 22, resolver, factory, IpVersion.IPV4_ONLY)
        val ex = assertFailsWith<TransportException> {
            transport.connect()
        }
        assertTrue(ex.message!!.contains("No IPv4"))
    }

    @Test
    fun `IPv6_ONLY throws when no IPv6 addresses available`() = runTest {
        val ipv4 = InetAddress.getByName("127.0.0.1")

        val resolver = MockAddressResolver(mapOf("example.com" to listOf(ipv4)))
        val factory = MockTcpSocketFactory(mapOf(ipv4 to { MockSocket() }))

        val transport = KtorTcpTransport("example.com", 22, resolver, factory, IpVersion.IPV6_ONLY)
        val ex = assertFailsWith<TransportException> {
            transport.connect()
        }
        assertTrue(ex.message!!.contains("No IPv6"))
    }

    @Test
    fun `IPv4_ONLY connects with multiple IPv4 addresses`() = runTest {
        val ipv4a = InetAddress.getByName("10.0.0.1")
        val ipv4b = InetAddress.getByName("10.0.0.2")
        val ipv6 = InetAddress.getByName("::1")

        val resolver = MockAddressResolver(mapOf("example.com" to listOf(ipv6, ipv4a, ipv4b)))
        val factory = MockTcpSocketFactory(
            mapOf(
                ipv4a to { throw RuntimeException("refused") },
                ipv4b to { MockSocket() },
                ipv6 to { MockSocket() },
            ),
        )

        val transport = KtorTcpTransport("example.com", 22, resolver, factory, IpVersion.IPV4_ONLY)
        transport.connect()

        assertTrue(factory.connectionAttempts.all { it is Inet4Address })
        assertTrue(transport.isConnected)
    }

    @Test
    fun `AUTO mode interleaves IPv6 and IPv4`() = runTest {
        val ipv4 = InetAddress.getByName("127.0.0.1")
        val ipv6 = InetAddress.getByName("::1")

        val resolver = MockAddressResolver(mapOf("example.com" to listOf(ipv4, ipv6)))
        val factory = MockTcpSocketFactory(
            mapOf(
                ipv4 to { MockSocket() },
                ipv6 to { MockSocket() },
            ),
        )

        val transport = KtorTcpTransport("example.com", 22, resolver, factory, IpVersion.AUTO)
        transport.connect()

        assertEquals(ipv6, factory.connectionAttempts[0])
    }
}

class MockAddressResolver(private val hosts: Map<String, List<InetAddress>>) : AddressResolver {
    override suspend fun resolve(host: String): List<InetAddress> = hosts[host] ?: emptyList()
}

class MockTcpSocketFactory(
    private val behaviors: Map<InetAddress, suspend () -> TransportSocket>,
) : TcpSocketFactory {
    val connectionAttempts = mutableListOf<InetAddress>()

    override suspend fun connect(address: InetAddress, port: Int): TransportSocket {
        connectionAttempts.add(address)
        val behavior = behaviors[address] ?: throw RuntimeException("Unexpected address: $address")
        return behavior()
    }
}

class MockSocket(
    override val localAddress: InetSocketAddress? = null,
) : TransportSocket,
    LocalAddressProvider {
    private var closed = false

    override fun close() {
        closed = true
    }

    override val isClosed: Boolean
        get() = closed

    override fun openReadChannel(): ByteReadChannel = ByteChannel(autoFlush = true)
    override fun openWriteChannel(autoFlush: Boolean): ByteWriteChannel = ByteChannel(autoFlush = true)
}
