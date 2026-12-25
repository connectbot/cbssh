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

package org.connectbot.sshlib.client

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer

@OptIn(ExperimentalCoroutinesApi::class)
class AgentChannelTest {
    private val handler = mockk<AgentProtocolHandler>()
    private val connection = mockk<SshConnection>(relaxed = true)
    private val localChannel = 100
    private val remoteChannel = 200
    private val maxPacketSize = 1024
    private val initialWindowSize = 4096L

    @Test
    fun `handleData calls handler and sends response`() = runTest {
        val agentChannel = newChannel(this)
        val request = buildAgentMessage(11, ByteArray(0))
        val response = byteArrayOf(4, 5, 6)

        coEvery { handler.handleRequest(request) } returns response

        agentChannel.handleData(request)
        advanceUntilIdle()

        coVerify { handler.handleRequest(request) }
        coVerify { connection.sendChannelData(remoteChannel, response) }
        agentChannel.onClose()
    }

    @Test
    fun `request split over several packets is handled once and as a whole`() = runTest {
        val agentChannel = newChannel(this)
        val request = buildAgentMessage(13, ByteArray(20) { it.toByte() })
        val response = byteArrayOf(4, 5, 6)
        coEvery { handler.handleRequest(any()) } returns response

        // The way OpenSSH writes it: the length first, then the rest.
        agentChannel.handleData(request.copyOf(4))
        advanceUntilIdle()
        coVerify(exactly = 0) { handler.handleRequest(any()) }
        coVerify(exactly = 0) { connection.sendChannelData(any(), any()) }
        coVerify(exactly = 1) { connection.sendWindowAdjust(remoteChannel, 4) }

        agentChannel.handleData(request.copyOfRange(4, request.size))
        advanceUntilIdle()
        coVerify(exactly = 1) { handler.handleRequest(request) }
        coVerify(exactly = 1) { connection.sendChannelData(remoteChannel, response) }
        coVerify(exactly = 1) { connection.sendWindowAdjust(remoteChannel, request.size - 4) }
        agentChannel.onClose()
    }

    @Test
    fun `requests in one packet are answered in order and return their credit once`() = runTest {
        val agentChannel = newChannel(this)
        val first = buildAgentMessage(11, ByteArray(0))
        val second = buildAgentMessage(13, byteArrayOf(1))
        coEvery { handler.handleRequest(first) } returns byteArrayOf(1)
        coEvery { handler.handleRequest(second) } returns byteArrayOf(2)

        agentChannel.handleData(first + second)
        advanceUntilIdle()

        coVerifyOrder {
            connection.sendWindowAdjust(remoteChannel, first.size + second.size)
            connection.sendChannelData(remoteChannel, byteArrayOf(1))
            connection.sendChannelData(remoteChannel, byteArrayOf(2))
        }
        coVerify(exactly = 1) { connection.sendWindowAdjust(any(), any()) }
        agentChannel.onClose()
    }

    @Test
    fun `requests may be split anywhere`() = runTest {
        val agentChannel = newChannel(this)
        val requests = listOf(buildAgentMessage(11, ByteArray(0)), buildAgentMessage(13, ByteArray(20) { it.toByte() }))
        val wire = requests.reduce(ByteArray::plus)
        val handled = mutableListOf<List<Byte>>()
        coEvery { handler.handleRequest(any()) } answers {
            handled += firstArg<ByteArray>().asList()
            byteArrayOf(1)
        }

        for (size in 1..wire.size) {
            for (packet in wire.asList().chunked(size)) agentChannel.handleData(packet.toByteArray())
            advanceUntilIdle()
        }

        assertEquals(List(wire.size) { requests.map(ByteArray::asList) }.flatten(), handled)
        agentChannel.onClose()
    }

    @Test
    fun `invalid length is rejected instead of waiting for the rest`() = runTest {
        val agentChannel = newChannel(this)
        val valid = buildAgentMessage(11, ByteArray(0))
        coEvery { handler.handleRequest(any()) } returns byteArrayOf(1)

        for (length in listOf(0, 256 * 1024 + 1, -1)) {
            val invalid = ByteBuffer.allocate(6).putInt(length).put(11).put(1).array()
            agentChannel.handleData(invalid)
            advanceUntilIdle()
            coVerify(exactly = 1) { handler.handleRequest(invalid) }
        }

        // The next request starts anew.
        agentChannel.handleData(valid)
        advanceUntilIdle()
        coVerify(exactly = 1) { handler.handleRequest(valid) }
        coVerify(exactly = 4) { handler.handleRequest(any()) }
        agentChannel.onClose()
    }

    @Test
    fun `largest request is accepted`() = runTest {
        val agentChannel = newChannel(this)
        val request = buildAgentMessage(13, ByteArray(256 * 1024 - 1) { it.toByte() })
        coEvery { handler.handleRequest(any()) } returns byteArrayOf(1)

        for (packet in request.asList().chunked(32 * 1024)) {
            agentChannel.handleData(packet.toByteArray())
            advanceUntilIdle()
        }

        coVerify(exactly = 1) { handler.handleRequest(request) }
        agentChannel.onClose()
    }

    @Test
    fun `request larger than the local window arrives completely`() = runTest {
        val agentChannel = newChannel(this)
        val request = buildAgentMessage(13, ByteArray(100 * 1024) { it.toByte() })
        coEvery { handler.handleRequest(any()) } returns byteArrayOf(4)

        for (packet in request.asList().chunked(32 * 1024)) {
            agentChannel.handleData(packet.toByteArray())
            advanceUntilIdle()
        }

        coVerify(exactly = 1) { handler.handleRequest(request) }
        agentChannel.onClose()
    }

    @Test
    fun `onWindowAdjust increases window and allows more data to be sent`() = runTest {
        val smallWindowChannel = AgentChannel(
            handler,
            connection,
            this,
            localChannel,
            remoteChannel,
            maxPacketSize,
            0L,
        )

        val request = buildAgentMessage(11, ByteArray(0))
        val response = byteArrayOf(4, 5, 6)
        coEvery { handler.handleRequest(request) } returns response

        // Packet dispatch must return even while the response is blocked by the
        // peer's zero-sized send window.
        smallWindowChannel.handleData(request)
        coVerify(exactly = 0) { connection.sendChannelData(any(), any()) }

        smallWindowChannel.onWindowAdjust(10L)
        advanceUntilIdle()

        coVerify { connection.sendChannelData(remoteChannel, response) }
        smallWindowChannel.onClose()
    }

    @Test
    fun `onClose sends CHANNEL_CLOSE and closes channel`() = runTest {
        val agentChannel = newChannel(backgroundScope)
        assertTrue(agentChannel.isOpen)

        agentChannel.onClose()

        assertFalse(agentChannel.isOpen)
        coVerify { connection.sendChannelClose(remoteChannel) }
    }

    @Test
    fun `onClose only sends CHANNEL_CLOSE once`() = runTest {
        val agentChannel = newChannel(backgroundScope)
        agentChannel.onClose()
        agentChannel.onClose()

        coVerify(exactly = 1) { connection.sendChannelClose(remoteChannel) }
    }

    @Test
    fun `handleData does nothing if channel is closed`() = runTest {
        val agentChannel = newChannel(backgroundScope)
        agentChannel.onClose()
        agentChannel.handleData(byteArrayOf(1, 2, 3))

        coVerify(exactly = 0) { handler.handleRequest(any()) }
    }

    @Test
    fun `onEof does not throw`() = runTest {
        val agentChannel = newChannel(kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined))
        agentChannel.onEof()
    }

    @Test
    fun `remote packet size is rejected or safely bounded`() {
        assertNull(boundRemotePacketSize(0))
        assertNull(boundRemotePacketSize(-1))
        assertNull(boundRemotePacketSize(0x1_0000_0000L))
        assertEquals(1, boundRemotePacketSize(1))
        assertEquals(32 * 1024, boundRemotePacketSize(0xFFFFFFFFL))
    }

    private fun newChannel(scope: kotlinx.coroutines.CoroutineScope) = AgentChannel(
        handler,
        connection,
        scope,
        localChannel,
        remoteChannel,
        maxPacketSize,
        initialWindowSize,
    )
}
