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
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.connectbot.sshlib.SshException
import org.connectbot.sshlib.protocol.DeferredIo
import org.connectbot.sshlib.transport.TransportException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.ByteBuffer
import kotlin.test.assertFailsWith

@OptIn(ExperimentalCoroutinesApi::class)
class SessionChannelTest {

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `local close during an admitted window update cancels delivery without failing the connection`(buffered: Boolean) = runTest {
        val conn = mockk<SshConnection>(relaxed = true)
        val updateStarted = CompletableDeferred<Unit>()
        val finishUpdate = CompletableDeferred<Unit>()
        coEvery { conn.sendWindowAdjust(any(), any()) } coAnswers {
            updateStarted.complete(Unit)
            // Model PacketWriter admission: the receipt is awaited OUTSIDE the lifecycle lock.
            currentCoroutineContext()[DeferredIo]!!.add(finishUpdate)
        }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val (channel, _) = createChannel(conn, initialWindowSize = 128, bufferedStdout = buffered, connectionScope = scope)
        val stdout = channel.stdout
        try {
            channel.onData(ByteArray(100))
            channel.onData(byteArrayOf(1))
            assertEquals(100, stdout.receive().size)
            withTimeout(5_000) { updateStarted.await() }
            val deliveryJobs = channel.delivery.job.children.toList()

            channel.close()
            runCurrent()
            // Cancelling delivery does not cancel an already admitted packet's write receipt.
            assertFalse(finishUpdate.isCompleted)
            withTimeout(5_000) { deliveryJobs.forEach { it.join() } }
            assertTrue(deliveryJobs.all { it.isCancelled })
            finishUpdate.complete(Unit)
            assertTrue(stdout.receiveCatching().isClosed)
            assertTrue(scope.isActive)
            coVerify(exactly = 1) { conn.sendWindowAdjust(1, 100) }
            coVerify(exactly = 0) { conn.transportFailed(any()) }
        } finally {
            finishUpdate.complete(Unit)
            channel.close()
            scope.cancel()
        }
    }

    @Test
    fun `both stream credits remain owned until their independent receipts settle`() = runTest {
        for (closeFirst in listOf(false, true)) {
            val conn = mockk<SshConnection>(relaxed = true)
            val receipts = mutableListOf<CompletableDeferred<Unit>>()
            coEvery { conn.sendWindowAdjust(1, 64) } coAnswers {
                val receipt = CompletableDeferred<Unit>()
                receipts += receipt
                currentCoroutineContext()[DeferredIo]!!.add(receipt)
            }
            val (channel, _) = createChannel(conn, initialWindowSize = 128, connectionScope = backgroundScope)
            channel.onData(ByteArray(64))
            channel.onExtendedData(1, ByteArray(64))
            assertEquals(64, channel.stdout.receive().size)
            assertEquals(64, channel.stderr.receive().size)
            runCurrent()
            assertEquals(2, receipts.size)
            if (closeFirst) channel.close()
            for (receipt in receipts.asReversed()) {
                assertTrue(receipt.complete(Unit))
                runCurrent()
            }
            if (!closeFirst) {
                channel.onData(ByteArray(128))
                assertFailsWith<SshException> { channel.onData(byteArrayOf(1)) }
                channel.close()
            }
            coVerify(exactly = 2) { conn.sendWindowAdjust(1, 64) }
            coVerify(exactly = 0) { conn.transportFailed(any()) }
        }
    }

    @Test
    fun `failed window update closes stdout with its cause instead of escaping the worker`() = runTest {
        for (buffered in listOf(false, true)) {
            val conn = mockk<SshConnection>(relaxed = true)
            val failure = TransportException("Transport closed")
            coEvery { conn.sendWindowAdjust(any(), any()) } throws failure
            val (channel, _) = createChannel(connection = conn, initialWindowSize = 128, bufferedStdout = buffered)

            channel.onData(ByteArray(100))
            assertEquals(100, channel.stdout.receive().size)

            assertEquals(failure.message, channel.stdout.receiveCatching().exceptionOrNull()?.message)
            coVerify(exactly = 1) { conn.transportFailed(match { it.message == failure.message }) }
            channel.close()
        }
    }

    private fun createChannel(
        connection: SshConnection = mockk(relaxed = true),
        initialWindowSize: Int = 64 * 1024,
        bufferedStdout: Boolean = false,
        connectionScope: CoroutineScope = CoroutineScope(UnconfinedTestDispatcher()),
        remoteWindowSize: Long = 64 * 1024L,
    ): Pair<SessionChannel, SshConnection> {
        val channel = SessionChannel(
            connection = connection,
            connectionScope = connectionScope,
            localChannelNumber = 0,
            _remoteChannelNumber = 1,
            maxPacketSize = 32 * 1024,
            remoteWindowSizeInitial = remoteWindowSize,
            initialWindowSize = initialWindowSize,
            bufferedStdout = bufferedStdout,
        )
        return channel to connection
    }

    @Test
    fun `resizeTerminal sends window-change request with correct dimensions`() = runTest {
        val requestTypeSlot = slot<String>()
        val wantReplySlot = slot<Boolean>()
        val conn = mockk<SshConnection>(relaxed = true)
        coEvery {
            conn.beginChannelRequest(any(), capture(requestTypeSlot), capture(wantReplySlot), any())
        } returns null

        val (channel, _) = createChannel(conn)

        val result = channel.resizeTerminal(
            widthChars = 120,
            heightRows = 40,
            widthPixels = 960,
            heightPixels = 640,
        )

        assertTrue(result)
        assertEquals("window-change", requestTypeSlot.captured)
        assertFalse(wantReplySlot.captured)
    }

    @Test
    fun `resizeTerminal returns false when request fails`() = runTest {
        val conn = mockk<SshConnection>(relaxed = true)
        coEvery { conn.beginChannelRequest(any(), any(), any(), any()) } returns CompletableDeferred(false)

        val (channel, _) = createChannel(conn)

        val result = channel.resizeTerminal(
            widthChars = 80,
            heightRows = 24,
            widthPixels = 0,
            heightPixels = 0,
        )

        assertFalse(result)
    }

    @Test
    fun `resizeTerminal sends to correct remote channel`() = runTest {
        val channelSlot = slot<SessionChannel>()
        val conn = mockk<SshConnection>(relaxed = true)
        coEvery {
            conn.beginChannelRequest(capture(channelSlot), any(), any(), any())
        } returns null

        val (channel, _) = createChannel(conn)

        channel.resizeTerminal(80, 24, 0, 0)

        assertSame(channel, channelSlot.captured)
        assertEquals(1, channelSlot.captured.remoteChannelNumber)
    }

    @Test
    fun `buffer reads preserve bounds ownership and credit until consumption`() = runTest {
        val (channel, conn) = createChannel(initialWindowSize = 128, bufferedStdout = true)
        val backing = ByteArray(104) { it.toByte() }
        val input = ByteBuffer.wrap(backing).apply {
            position(2)
            limit(102)
        }
        channel.onData(input)
        input.clear()
        coVerify(exactly = 0) { conn.sendWindowAdjust(any(), any()) }
        val received = checkNotNull(channel.readBuffer())
        assertTrue(received.isReadOnly)
        received.clear()
        assertEquals(100, received.capacity())
        assertEquals(2.toByte(), received.get(0))
        // An alias proves this handoff did not materialize another array. Production
        // plaintext remains immutable; only this test deliberately modifies its owner.
        received.position(received.limit())
        backing[2] = 77
        assertEquals(77.toByte(), received.get(0))
        coVerify { conn.sendWindowAdjust(1, any()) }
        channel.onEof()
        assertEquals(null, channel.readBuffer())
    }

    @Test
    fun `cancelled buffer receiver releases undelivered credit without stalling following reads`() = runTest {
        val (channel, conn) = createChannel(initialWindowSize = 128, bufferedStdout = true)
        val read = async { channel.readBuffer() }
        runCurrent()
        channel.onData(ByteArray(100))
        read.cancel()
        runCurrent()
        coVerify { conn.sendWindowAdjust(1, 100) }
        channel.onData(byteArrayOf(7))
        assertEquals(7.toByte(), checkNotNull(channel.readBuffer()).get())
        channel.onDisconnected()
        assertEquals(null, channel.readBuffer())
    }

    @Test
    fun `buffered stdout array adapter withholds credit until public receive`() = runTest {
        val (channel, conn) = createChannel(initialWindowSize = 128, bufferedStdout = true)
        val stdout = channel.stdout
        channel.onData(ByteArray(100) { 7 })
        coVerify(exactly = 0) { conn.sendWindowAdjust(any(), any()) }
        assertArrayEquals(ByteArray(100) { 7 }, stdout.receive())
        coVerify { conn.sendWindowAdjust(1, any()) }
        channel.onClose()
        assertTrue(stdout.receiveCatching().isClosed)
    }

    @Test
    fun `buffered read returns a detached public array and close retains pending views`() = runTest {
        val (channel, _) = createChannel(bufferedStdout = true)
        val backing = byteArrayOf(1, 2, 3)
        channel.onData(ByteBuffer.wrap(backing))
        val copied = checkNotNull(channel.read())
        copied[0] = 9
        assertEquals(1.toByte(), backing[0])
        channel.onData(ByteBuffer.wrap(byteArrayOf(4, 5)))
        channel.onClose()
        assertArrayEquals(byteArrayOf(4, 5), checkNotNull(channel.readBuffer()).toByteArray())
        assertEquals(null, channel.readBuffer())
    }

    @Test
    fun `onData delivers data to stdout`() = runTest {
        val (channel, _) = createChannel()
        val testData = "hello".toByteArray()

        channel.onData(testData)

        val received = channel.stdout.tryReceive().getOrNull()
        assertArrayEquals(testData, received)
    }

    @Test
    fun `onData sends window adjust when local window drops below threshold`() = runTest {
        val (channel, conn) = createChannel(initialWindowSize = 128)

        channel.onData(ByteArray(100))
        coVerify(exactly = 0) { conn.sendWindowAdjust(any(), any()) }
        channel.stdout.receive()

        coVerify { conn.sendWindowAdjust(1, any()) }
    }

    @Test
    fun `unconsumed data does not refill local window`() = runTest {
        val (channel, _) = createChannel(initialWindowSize = 128)

        channel.onData(ByteArray(100))

        assertFailsWith<SshException> {
            channel.onData(ByteArray(29))
        }
    }

    @Test
    fun `onExtendedData delivers data to stderr for type 1`() = runTest {
        val (channel, _) = createChannel()
        val testData = "err".toByteArray()

        channel.onExtendedData(1, testData)

        val received = channel.stderr.tryReceive().getOrNull()
        assertArrayEquals(testData, received)
    }

    @Test
    fun `remote close preserves unread stdout until consumed`() = runTest {
        val (channel, conn) = createChannel()
        val first = "first".toByteArray()
        val second = "second".toByteArray()

        channel.onData(first)
        channel.onData(second)
        channel.onClose()

        assertArrayEquals(first, channel.stdout.receive())
        assertArrayEquals(second, channel.stdout.receive())
        assertTrue(channel.stdout.receiveCatching().isClosed)
        coVerify(exactly = 0) { conn.sendWindowAdjust(any(), any()) }
    }

    @Test
    fun `remote close preserves unread stderr and extended data`() = runTest {
        val (channel, _) = createChannel()
        val stderr = "error".toByteArray()
        val extended = "extended".toByteArray()

        channel.onExtendedData(1, stderr)
        channel.onExtendedData(7, extended)
        channel.onClose()

        assertArrayEquals(stderr, channel.stderr.receive())
        val receivedExtended = channel.readExtended()
        assertEquals(7, receivedExtended?.first)
        assertArrayEquals(extended, receivedExtended?.second)
        assertTrue(channel.stderr.receiveCatching().isClosed)
        assertEquals(null, channel.readExtended())
    }

    @Test
    fun `remote EOF preserves unread stdout until consumed`() = runTest {
        val (channel, _) = createChannel()
        val data = "tail".toByteArray()

        channel.onData(data)
        channel.onEof()

        assertArrayEquals(data, channel.stdout.receive())
        assertTrue(channel.stdout.receiveCatching().isClosed)
    }

    @Test
    fun `explicit close after remote close discards abandoned output`() = runTest {
        val (channel, _) = createChannel()

        channel.onData("abandoned".toByteArray())
        channel.onClose()
        channel.close()

        assertTrue(channel.stdout.receiveCatching().isClosed)
    }

    @Test
    fun `data arriving after local close is discarded until the peer closes`() = runTest {
        // RFC 4254 5.3: the peer may still send data until it answers CHANNEL_CLOSE.
        val (channel, conn) = createChannel()

        channel.close()
        channel.onData("late".toByteArray())
        channel.onExtendedData(1, "late err".toByteArray())
        channel.onExtendedData(7, "late ext".toByteArray())
        channel.onClose()

        assertTrue(channel.stdout.receiveCatching().isClosed)
        assertTrue(channel.stderr.receiveCatching().isClosed)
        coVerify(exactly = 0) { conn.sendWindowAdjust(any(), any()) }
    }

    @Test
    fun `buffered data arriving after local close is discarded`() = runTest {
        val (channel, _) = createChannel(bufferedStdout = true)

        channel.close()
        channel.onData(ByteBuffer.wrap("late".toByteArray()))

        assertTrue(channel.stdout.receiveCatching().isClosed)
    }

    @Test
    fun `close marks channel not open and sends channel close`() = runTest {
        val (channel, conn) = createChannel()
        assertTrue(channel.isOpen)

        channel.close()

        assertFalse(channel.isOpen)
        coVerify { conn.sendChannelClose(1) }
    }

    @Test
    fun `close is idempotent`() = runTest {
        val (channel, conn) = createChannel()

        channel.close()
        channel.close()

        coVerify(exactly = 1) { conn.sendChannelClose(1) }
    }

    @Test
    fun `onWindowAdjust throws when remote window would exceed max uint32`() = runTest {
        // Start with a large initial window and try to push it over 2^32-1
        val (channel, _) = createChannel(
            connection = mockk(relaxed = true),
            initialWindowSize = 64 * 1024,
        )
        // channel starts with remoteWindowSizeInitial = 64 * 1024; add enough to overflow uint32
        val overflow = (0xFFFFFFFFL - 64 * 1024L) + 1L
        assertFailsWith<SshException> {
            channel.onWindowAdjust(overflow)
        }
    }

    @Test
    fun `onWindowAdjust accepts legitimate adjustment within uint32 range`() = runTest {
        val (channel, _) = createChannel(
            connection = mockk(relaxed = true),
            initialWindowSize = 64 * 1024,
        )
        // Valid: bring window up to exactly 2^32-1
        val maxAdd = 0xFFFFFFFFL - 64 * 1024L
        channel.onWindowAdjust(maxAdd) // should not throw
    }

    @Test
    fun `onWindowAdjust rejects zero adjustment`() = runTest {
        val (channel, _) = createChannel(connection = mockk(relaxed = true))
        assertFailsWith<SshException> {
            channel.onWindowAdjust(0L)
        }
    }

    @Test
    fun `onWindowAdjust rejects negative adjustment`() = runTest {
        val (channel, _) = createChannel(connection = mockk(relaxed = true))
        assertFailsWith<SshException> {
            channel.onWindowAdjust(-1L)
        }
    }

    @Test
    fun `onData rejects data exceeding local window size`() = runTest {
        val (channel, _) = createChannel(initialWindowSize = 1024)
        assertFailsWith<SshException> {
            channel.onData(ByteArray(1025))
        }
    }

    @Test
    fun `onData accepts data exactly filling local window`() = runTest {
        val (channel, _) = createChannel(initialWindowSize = 1024)
        channel.onData(ByteArray(1024))
    }

    @Test
    fun `onExtendedData rejects data exceeding local window size`() = runTest {
        val (channel, _) = createChannel(initialWindowSize = 512)
        assertFailsWith<SshException> {
            channel.onExtendedData(1, ByteArray(513))
        }
    }

    @Test
    fun `data after remote EOF is rejected before delivery`() = runTest {
        val (channel, _) = createChannel()

        channel.onEof()

        assertFailsWith<SshException> {
            channel.onData(byteArrayOf(1))
        }
        assertTrue(channel.stdout.isClosedForReceive)
    }

    @Test
    fun `one window adjustment lets both blocked writers use available credit`() = runTest {
        val (channel, conn) = createChannel(remoteWindowSize = 0)
        val first = async { channel.write(byteArrayOf(1)) }
        val second = async { channel.write(byteArrayOf(2)) }
        runCurrent()
        assertFalse(first.isCompleted)
        assertFalse(second.isCompleted)

        channel.onWindowAdjust(2)

        withTimeout(1000) {
            first.await()
            second.await()
        }
        coVerify(exactly = 2) { conn.sendChannelData(1, any(), 0, 1) }
        channel.close()
    }

    @Test
    fun `local EOF releases writers waiting for credit`() = runTest {
        val (channel, conn) = createChannel(remoteWindowSize = 0)
        val writer = async { assertFailsWith<SshException> { channel.write(byteArrayOf(1)) } }
        runCurrent()
        assertFalse(writer.isCompleted)

        channel.sendEof()

        withTimeout(1000) { writer.await() }
        coVerify(exactly = 0) { conn.sendChannelData(1, any(), any(), any()) }
        channel.close()
    }

    @Test
    fun `duplicate local EOF sends only one packet`() = runTest {
        val (channel, conn) = createChannel()

        channel.sendEof()
        channel.sendEof()

        coVerify(exactly = 1) { conn.sendChannelEof(1) }
    }
}
