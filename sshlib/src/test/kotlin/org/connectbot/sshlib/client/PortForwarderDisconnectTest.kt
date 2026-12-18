/*
 * ConnectBot SSH Library
 * Copyright 2026 Kenny Root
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

package org.connectbot.sshlib.client

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PortForwarderDisconnectTest {
    @Test
    fun `SOCKS negotiation failure and cancelled open leave the listener available`() = runTest {
        withContext(Dispatchers.IO) {
            val connection = mockk<SshConnection>()
            coEvery { connection.openDirectTcpipChannel(any(), any(), any(), any()) } throws CancellationException("open cancelled")
            val forwarder = DynamicPortForwarder.create(this, connection, InetSocketAddress("127.0.0.1", 0))
            val address = InetSocketAddress(forwarder.boundHost, forwarder.boundPort)
            try {
                Socket().use { socket ->
                    socket.connect(address, 5_000)
                    socket.soTimeout = 5_000
                    socket.getOutputStream().write(byteArrayOf(5, 1, 2))
                    val input = socket.getInputStream()
                    assertContentEquals(byteArrayOf(5, -1), input.readNBytes(2))
                    assertEquals(-1, input.read())
                }
                Socket().use { socket ->
                    socket.connect(address, 5_000)
                    socket.soTimeout = 5_000
                    val output = socket.getOutputStream()
                    val input = socket.getInputStream()
                    output.write(byteArrayOf(5, 1, 0))
                    assertContentEquals(byteArrayOf(5, 0), input.readNBytes(2))
                    output.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, 0, 80))
                    assertEquals(-1, input.read(), "Cancellation must not send a SOCKS reply")
                }
                coVerify(exactly = 1) { connection.openDirectTcpipChannel(any(), any(), any(), any()) }
                assertEquals(true, forwarder.isActive)
            } finally {
                forwarder.stop()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `failed and rejected channel opens close only the accepted socket`(dynamic: Boolean) = runTest {
        withContext(Dispatchers.IO) {
            val connection = mockk<SshConnection>()
            coEvery { connection.openDirectTcpipChannel(any(), any(), any(), any()) } throws
                IllegalStateException("Channel registry is disconnected") andThen null
            val address = InetSocketAddress("127.0.0.1", 0)
            val forwarder = if (dynamic) {
                DynamicPortForwarder.create(this, connection, address)
            } else {
                LocalPortForwarder.create(this, connection, address, "localhost", 80)
            }
            try {
                repeat(2) {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(forwarder.boundHost, forwarder.boundPort), 5_000)
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream()
                        if (dynamic) {
                            val output = socket.getOutputStream()
                            output.write(byteArrayOf(5, 1, 0))
                            assertContentEquals(byteArrayOf(5, 0), input.readNBytes(2))
                            output.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, 0, 80))
                            assertContentEquals(byteArrayOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10))
                        }
                        assertEquals(-1, input.read())
                    }
                }
                coVerify(exactly = 2) { connection.openDirectTcpipChannel(any(), any(), any(), any()) }
            } finally {
                forwarder.stop()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `completed connections are released while the listener stays open`(dynamic: Boolean) = runTest {
        withContext(Dispatchers.IO) {
            val connection = mockk<SshConnection>()
            val channel = mockk<ForwardingChannel>(relaxed = true)
            every { channel.incomingData } returns Channel<ByteArray>().apply { close() }
            coEvery { connection.openDirectTcpipChannel(any(), any(), any(), any()) } returns channel
            val address = InetSocketAddress("127.0.0.1", 0)
            val forwarder = if (dynamic) {
                DynamicPortForwarder.create(this, connection, address)
            } else {
                LocalPortForwarder.create(this, connection, address, "localhost", 80)
            }
            try {
                repeat(24) {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(forwarder.boundHost, forwarder.boundPort), 5_000)
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream()
                        if (dynamic) {
                            val output = socket.getOutputStream()
                            output.write(byteArrayOf(5, 1, 0))
                            assertContentEquals(byteArrayOf(5, 0), input.readNBytes(2))
                            output.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, 0, 80))
                            assertContentEquals(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10))
                        }
                        assertEquals(-1, input.read())
                    }
                }
                withTimeout(5_000) {
                    while (forwarder.activeConnections != 0) delay(10)
                }
                coVerify(exactly = 24) { channel.close() }
                assertEquals(true, forwarder.isActive)
            } finally {
                forwarder.stop()
            }
        }
    }
}
