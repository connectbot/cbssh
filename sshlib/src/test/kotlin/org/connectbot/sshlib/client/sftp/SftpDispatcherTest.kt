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

package org.connectbot.sshlib.client.sftp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.SftpStatusCode
import org.connectbot.sshlib.protocol.SftpStateMachine
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

internal suspend fun readyDispatcher(transport: SftpPacketTransport): SftpDispatcher {
    val machine = SftpStateMachine()
    check(machine.sendInit())
    check(machine.receiveVersion())
    return SftpDispatcher(transport, machine)
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SftpDispatcherTest {
    private fun jumpTo(dispatcher: SftpDispatcher, allocated: Long) {
        val counter = dispatcher.javaClass.getDeclaredField("allocatedRequests").apply { isAccessible = true }
        counter.setLong(dispatcher, allocated)
    }

    @Test
    fun `the last two IDs are unique and exhaustion leaves all three siblings live`() = runTest {
        val io = FakePacketTransport()
        val dispatcher = readyDispatcher(io)
        dispatcher.startReadLoop(backgroundScope)
        val original = async { dispatcher.request(SSH_FXP_READ, byteArrayOf()) }
        runCurrent()
        jumpTo(dispatcher, 0xffff_fffeL)
        // Rejected operations do not spend an ID.
        assertIs<SftpResult.ProtocolError>(dispatcher.request(-1, byteArrayOf()))
        val high = async { dispatcher.request(SSH_FXP_READ, byteArrayOf()) }
        val zero = async { dispatcher.request(SSH_FXP_READ, byteArrayOf()) }
        runCurrent()
        repeat(2) {
            val failure = assertIs<SftpResult.ProtocolError>(dispatcher.request(SSH_FXP_READ, byteArrayOf()))
            assertEquals("SFTP request IDs exhausted for this session", failure.message)
        }
        assertEquals(listOf(1, -1, 0), io.writes.map { ByteBuffer.wrap(it.payload).int })
        for ((id, job) in listOf(0 to zero, 1 to original, -1 to high)) {
            val data = byteArrayOf(id.toByte())
            io.enqueue(SftpResult.Success(packet(SSH_FXP_DATA, id, data)))
            assertContentEquals(data, assertIs<SftpResult.Success<SftpRawPacket>>(job.await()).value.payload)
        }
        assertIs<SftpResult.ProtocolError>(dispatcher.request(SSH_FXP_READ, byteArrayOf()))
        assertEquals(3, io.writes.size)
        dispatcher.stop()
    }

    @Test
    fun `late packets cannot recycle cancelled or timed out IDs at exhaustion`() = runTest {
        val io = FakePacketTransport()
        val dispatcher = readyDispatcher(io)
        dispatcher.startReadLoop(backgroundScope)
        val cancelled = async { dispatcher.request(SSH_FXP_READ, byteArrayOf()) }
        runCurrent()
        cancelled.cancelAndJoin()
        jumpTo(dispatcher, 0xffff_fffeL)
        assertIs<SftpResult.IoError>(dispatcher.request(SSH_FXP_READ, byteArrayOf(), timeoutMs = 1))
        val zero = async { dispatcher.request(SSH_FXP_READ, byteArrayOf()) }
        runCurrent()
        for (id in listOf(1, -1, 1)) {
            io.enqueue(SftpResult.Success(packet(SSH_FXP_DATA, id, byteArrayOf(2))))
        }
        runCurrent()
        assertTrue(zero.isActive)
        assertIs<SftpResult.ProtocolError>(dispatcher.request(SSH_FXP_READ, byteArrayOf()))
        io.enqueue(SftpResult.Success(packet(SSH_FXP_DATA, 0, byteArrayOf(3))))
        assertContentEquals(byteArrayOf(3), assertIs<SftpResult.Success<SftpRawPacket>>(zero.await()).value.payload)
        assertEquals(3, io.writes.size)
        dispatcher.stop()
    }

    @Test
    fun `signed request ID boundary preserves all wire bits`() = runTest {
        val io = FakePacketTransport()
        val dispatcher = readyDispatcher(io)
        jumpTo(dispatcher, Int.MAX_VALUE - 1L)
        io.writeResult = SftpResult.ProtocolError("deliberate failed write")
        repeat(3) { assertIs<SftpResult.ProtocolError>(dispatcher.request(SSH_FXP_STAT, byteArrayOf())) }
        assertEquals(listOf(Int.MAX_VALUE, Int.MIN_VALUE, Int.MIN_VALUE + 1), io.writes.map { ByteBuffer.wrap(it.payload).int })
    }

    @Test
    fun `a response cannot consume a sibling slot of the matching kind`() = runTest {
        val io = FakePacketTransport()
        val dispatcher = readyDispatcher(io)
        dispatcher.startReadLoop(backgroundScope)
        val read = async { dispatcher.request(SSH_FXP_READ, byteArrayOf()) }
        val list = async { dispatcher.request(SSH_FXP_READDIR, byteArrayOf()) }
        runCurrent()
        val ids = io.writes.map { ByteBuffer.wrap(it.payload).int }
        io.enqueue(SftpResult.Success(packet(SSH_FXP_DATA, ids[1], byteArrayOf(7))))
        assertIs<SftpResult.ProtocolError>(list.await())
        assertTrue(!read.isCompleted)
        io.enqueue(SftpResult.Success(packet(SSH_FXP_STATUS, ids[1], byteArrayOf())))
        io.enqueue(SftpResult.Success(packet(SSH_FXP_DATA, ids[0], byteArrayOf(8))))
        assertContentEquals(byteArrayOf(8), assertIs<SftpResult.Success<SftpRawPacket>>(read.await()).value.payload)
        dispatcher.stop()
    }

    @Test
    fun `dispatcher cannot register before VERSION or after disconnect`() = runTest {
        val machine = SftpStateMachine()
        val io = FakePacketTransport()
        val dispatcher = SftpDispatcher(io, machine)
        assertIs<SftpResult.ProtocolError>(dispatcher.request(SSH_FXP_READ, byteArrayOf()))
        machine.sendInit()
        assertIs<SftpResult.ProtocolError>(dispatcher.request(SSH_FXP_OPEN, byteArrayOf()))
        machine.disconnect {}
        assertIs<SftpResult.ProtocolError>(dispatcher.request(SSH_FXP_REMOVE, byteArrayOf()))
        assertTrue(io.writes.isEmpty())
    }

    @Test
    fun `late cancelled responses cannot steal another request before or after receipt`() = runTest {
        for (beforeReceipt in listOf(false, true)) {
            val transport = FakePacketTransport()
            val receipt = CompletableDeferred<SftpResult<Unit>>()
            transport.queuedReceipt = receipt
            val dispatcher = readyDispatcher(transport)
            dispatcher.startReadLoop(backgroundScope)
            val first = async { dispatcher.request(5, byteArrayOf(1)) }
            val second = async { dispatcher.request(5, byteArrayOf(2)) }
            runCurrent()
            val ids = transport.writes.map { ByteBuffer.wrap(it.payload).int }
            assertEquals(2, ids.distinct().size)
            if (!beforeReceipt) receipt.complete(SftpResult.Success(Unit))
            runCurrent()
            first.cancel()
            first.join()
            transport.enqueue(SftpResult.Success(packet(103, ids[0], byteArrayOf(1))))
            runCurrent()
            assertTrue(!second.isCompleted)
            transport.enqueue(SftpResult.Success(packet(103, ids[1], byteArrayOf(2))))
            if (beforeReceipt) receipt.complete(SftpResult.Success(Unit))
            assertContentEquals(byteArrayOf(2), assertIs<SftpResult.Success<SftpRawPacket>>(second.await()).value.payload)
            dispatcher.stop()
        }
    }

    @Test
    fun `next request queues before first transport receipt and awaits its own reply`() = runTest {
        val transport = FakePacketTransport()
        val receipt = CompletableDeferred<SftpResult<Unit>>()
        transport.queuedReceipt = receipt
        val dispatcher = readyDispatcher(transport)
        dispatcher.startReadLoop(backgroundScope)
        val first = async { dispatcher.request(5, byteArrayOf(1)) }
        val second = async { dispatcher.request(5, byteArrayOf(2)) }
        runCurrent()
        assertEquals(2, transport.writes.size)
        val ids = transport.writes.map { ByteBuffer.wrap(it.payload).int }
        assertTrue(ids[0] != ids[1])
        transport.enqueue(SftpResult.Success(packet(103, ids[1], byteArrayOf(2))))
        transport.enqueue(SftpResult.Success(packet(103, ids[0], byteArrayOf(1))))
        runCurrent()
        assertTrue(!first.isCompleted && !second.isCompleted)
        receipt.complete(SftpResult.Success(Unit))
        runCurrent()
        assertContentEquals(byteArrayOf(1), assertIs<SftpResult.Success<SftpRawPacket>>(first.await()).value.payload)
        assertContentEquals(byteArrayOf(2), assertIs<SftpResult.Success<SftpRawPacket>>(second.await()).value.payload)
        dispatcher.stop()
    }

    @Test
    fun `disconnect does not wait for a suspended request write`() = runTest {
        val transport = FakePacketTransport()
        val release = CompletableDeferred<Unit>()
        transport.writeGate = release
        val machine = SftpStateMachine()
        machine.sendInit()
        machine.receiveVersion()
        val dispatcher = SftpDispatcher(transport, machine)
        val request = backgroundScope.async {
            dispatcher.request(5, byteArrayOf())
        }
        transport.awaitWrite()
        try {
            assertTrue(withTimeout(1_000) { machine.disconnect {} })
        } finally {
            release.complete(Unit)
            request.cancel()
            dispatcher.stop()
        }
    }

    @Test
    fun `request prepends request id and receives matching response`() = runBlocking {
        val packetIO = FakePacketTransport()
        val dispatcher = readyDispatcher(packetIO)
        dispatcher.startReadLoop(this)

        val response = async { dispatcher.request(5, byteArrayOf(7, 8)) }
        val write = packetIO.awaitWrite()
        val requestId = ByteBuffer.wrap(write.payload, 0, 4).int

        assertEquals(5, write.type)
        assertContentEquals(byteArrayOf(7, 8), write.payload.copyOfRange(4, write.payload.size))

        packetIO.enqueue(SftpResult.Success(packet(103, requestId, byteArrayOf(1, 2, 3))))

        val result = assertIs<SftpResult.Success<SftpRawPacket>>(response.await()).value
        assertEquals(103, result.type)
        assertContentEquals(byteArrayOf(1, 2, 3), result.payload)

        dispatcher.stop()
    }

    @Test
    fun `request returns write protocol server and io failures`() {
        runBlocking {
            val io = IllegalStateException("no channel")
            assertIs<SftpResult.IoError>(
                requestWithWriteResult(SftpResult.IoError(io)),
            )

            assertIs<SftpResult.ProtocolError>(
                requestWithWriteResult(SftpResult.ProtocolError("bad packet")),
            )

            assertIs<SftpResult.ServerError>(
                requestWithWriteResult(SftpResult.ServerError(SftpStatusCode.FAILURE, "server said no")),
            )
        }
    }

    @Test
    fun `read loop skips malformed and unknown responses before matching response`() = runBlocking {
        val packetIO = FakePacketTransport()
        val dispatcher = readyDispatcher(packetIO)
        dispatcher.startReadLoop(this)

        val response = async { dispatcher.request(11, ByteArray(0)) }
        val requestId = ByteBuffer.wrap(packetIO.awaitWrite().payload, 0, 4).int

        packetIO.enqueue(SftpResult.Success(SftpRawPacket(99, byteArrayOf(1, 2, 3))))
        packetIO.enqueue(SftpResult.Success(packet(99, requestId + 1, byteArrayOf(8))))
        packetIO.enqueue(SftpResult.Success(packet(102, requestId, byteArrayOf(9))))

        val result = assertIs<SftpResult.Success<SftpRawPacket>>(response.await()).value
        assertContentEquals(byteArrayOf(9), result.payload)

        dispatcher.stop()
    }

    @Test
    fun `read loop protocol error completes pending request`() = runBlocking {
        val packetIO = FakePacketTransport()
        val dispatcher = readyDispatcher(packetIO)
        dispatcher.startReadLoop(this)

        val response = async { dispatcher.request(12, ByteArray(0)) }
        packetIO.awaitWrite()
        packetIO.enqueue(SftpResult.ProtocolError("short packet"))

        val result = assertIs<SftpResult.IoError>(response.await())
        assertEquals("short packet", result.cause.message)
    }

    @Test
    fun `read loop io error completes pending request`() = runBlocking {
        val packetIO = FakePacketTransport()
        val dispatcher = readyDispatcher(packetIO)
        dispatcher.startReadLoop(this)

        val response = async { dispatcher.request(13, ByteArray(0)) }
        packetIO.awaitWrite()
        packetIO.enqueue(SftpResult.IoError(IllegalStateException("closed")))

        val result = assertIs<SftpResult.IoError>(response.await())
        assertEquals("closed", result.cause.message)
    }

    @Test
    fun `read loop server error exits and pending request times out`() {
        runBlocking {
            val packetIO = FakePacketTransport()
            val dispatcher = readyDispatcher(packetIO)
            dispatcher.startReadLoop(this)

            val response = async { dispatcher.request(14, ByteArray(0), timeoutMs = 50) }
            packetIO.awaitWrite()
            packetIO.enqueue(SftpResult.ServerError(SftpStatusCode.FAILURE, "framing server error"))

            assertIs<SftpResult.IoError>(response.await())
        }
    }

    @Test
    fun `read loop unexpected exception completes pending request`() = runBlocking {
        val packetIO = FakePacketTransport()
        val dispatcher = readyDispatcher(packetIO)
        dispatcher.startReadLoop(this)

        val response = async { dispatcher.request(15, ByteArray(0)) }
        packetIO.awaitWrite()
        packetIO.enqueueThrow(IllegalArgumentException("boom"))

        val result = assertIs<SftpResult.IoError>(response.await())
        assertEquals("boom", result.cause.message)
    }

    @Test
    fun `stop completes pending request`() = runBlocking {
        val packetIO = FakePacketTransport()
        val dispatcher = readyDispatcher(packetIO)

        val response = async { dispatcher.request(16, ByteArray(0)) }
        packetIO.awaitWrite()
        dispatcher.stop()

        val result = assertIs<SftpResult.IoError>(response.await())
        assertEquals("SFTP session closed", result.cause.message)
    }

    @Test
    fun `writeRaw and readRaw forward packet io results`() = runBlocking {
        val packetIO = FakePacketTransport()
        val dispatcher = readyDispatcher(packetIO)
        packetIO.enqueue(SftpResult.Success(SftpRawPacket(2, byteArrayOf(3))))

        assertEquals(SftpResult.Success(Unit), dispatcher.writeRaw(1, byteArrayOf(2)))
        assertEquals(SftpResult.Success(SftpRawPacket(2, byteArrayOf(3))), dispatcher.readRaw())
        assertEquals(Write(1, byteArrayOf(2)), packetIO.writes.single())
    }

    private suspend fun requestWithWriteResult(writeResult: SftpResult<Unit>): SftpResult<SftpRawPacket> {
        val packetIO = FakePacketTransport()
        packetIO.writeResult = writeResult
        return readyDispatcher(packetIO).request(5, ByteArray(0))
    }

    private fun packet(type: Int, requestId: Int, payload: ByteArray): SftpRawPacket {
        val fullPayload = ByteBuffer.allocate(4 + payload.size)
            .putInt(requestId)
            .put(payload)
            .array()
        return SftpRawPacket(type, fullPayload)
    }

    private data class Write(val type: Int, val payload: ByteArray) {
        override fun equals(other: Any?): Boolean = other is Write && type == other.type && payload.contentEquals(other.payload)

        override fun hashCode(): Int = 31 * type + payload.contentHashCode()
    }

    private sealed interface ReadEvent {
        data class Packet(val result: SftpResult<SftpRawPacket>) : ReadEvent
        data class Throw(val cause: Throwable) : ReadEvent
    }

    private class FakePacketTransport : SftpPacketTransport {
        private val readEvents = Channel<ReadEvent>(Channel.UNLIMITED)
        private val firstWrite = CompletableDeferred<Write>()
        val writes = mutableListOf<Write>()
        var writeResult: SftpResult<Unit> = SftpResult.Success(Unit)
        var writeGate: CompletableDeferred<Unit>? = null
        var queuedReceipt: Deferred<SftpResult<Unit>>? = null

        suspend fun awaitWrite(): Write = withTimeout(1_000) {
            while (!firstWrite.isCompleted) {
                delay(1)
            }
            firstWrite.await()
        }

        fun enqueue(result: SftpResult<SftpRawPacket>) {
            assertTrue(readEvents.trySend(ReadEvent.Packet(result)).isSuccess)
        }

        fun enqueueThrow(cause: Throwable) {
            assertTrue(readEvents.trySend(ReadEvent.Throw(cause)).isSuccess)
        }

        override suspend fun readPacket(): SftpResult<SftpRawPacket> = when (val event = readEvents.receive()) {
            is ReadEvent.Packet -> event.result
            is ReadEvent.Throw -> throw event.cause
        }

        override suspend fun queuePacket(type: Int, payload: ByteArray): Deferred<SftpResult<Unit>> {
            val queued = queuedReceipt ?: return super.queuePacket(type, payload)
            writePacket(type, payload)
            return queued
        }

        override suspend fun writePacket(type: Int, payload: ByteArray): SftpResult<Unit> {
            val write = Write(type, payload)
            writes += write
            firstWrite.complete(write)
            writeGate?.await()
            return writeResult
        }
    }
}
