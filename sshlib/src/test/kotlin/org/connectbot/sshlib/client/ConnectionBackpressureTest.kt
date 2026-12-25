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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.AgentIdentity
import org.connectbot.sshlib.AgentProvider
import org.connectbot.sshlib.AgentResult
import org.connectbot.sshlib.AgentSigningContext
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.Timeouts
import org.connectbot.sshlib.client.verification.replaceBufferedOwner
import org.connectbot.sshlib.protocol.SshEnums
import org.connectbot.sshlib.transport.PipedTransport
import org.connectbot.sshlib.transport.SshProtocolTraceSink
import org.connectbot.sshlib.transport.Transport
import org.connectbot.sshlib.transport.TransportException
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionBackpressureTest {
    @Test
    fun `invalid channel data closes the connection without waiting for another packet`() = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            val disconnected = backgroundScope.async { connection.disconnectedFlow.first() }
            runCurrent()
            server.sendChannelData(999, ByteArray(32_768))
            withTimeout(1_000) {
                transport.closed.await()
                val failure = assertNotNull(disconnected.await())
                assertTrue(failure.message.orEmpty().contains("unknown channel"))
            }
        }
    }

    @Test
    fun `unregistering remote forwarder cancels suspended handlers and releases resources`() = runTest {
        fixture { connection, server, _ ->
            val entered = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            connection.registerRemoteForwarder("127.0.0.1:8080") { _, _, _, _, _, _, _ ->
                try {
                    entered.complete(Unit)
                    awaitCancellation()
                } finally {
                    released.complete(Unit)
                }
            }
            server.sendForwardedTcpipChannelOpen(100, "127.0.0.1", 8080, "127.0.0.1", 12345)
            withTimeout(1_000) { entered.await() }
            connection.unregisterRemoteForwarder("127.0.0.1:8080")
            assertTrue(released.isCompleted)
            // Repeated removal must remain safe once the handler scope is gone.
            connection.unregisterRemoteForwarder("127.0.0.1:8080")
            server.sendForwardedTcpipChannelOpen(101, "127.0.0.1", 8080, "127.0.0.1", 12345)
            assertEquals(101L, withTimeout(1_000) { server.awaitChannelOpenFailure() }.recipientChannel())
        }
    }

    @Test
    fun `failed remote forward rejection disconnects without an uncaught retry`() = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.registerRemoteForwarder("127.0.0.1:8080") { _, _, _, _, sender, _, _ ->
                transport.failWrite = true
                connection.sendChannelOpenFailurePublic(sender, 2, "local connect failed", "")
            }
            val disconnected = backgroundScope.async { connection.disconnectedFlow.first() }
            runCurrent()
            server.sendForwardedTcpipChannelOpen(100, "127.0.0.1", 8080, "127.0.0.1", 12345)
            assertIs<TransportException>(withTimeout(1_000) { disconnected.await() })
            runCurrent()
            assertTrue(transport.closed.isCompleted)
        }
    }

    @Test
    fun `forwarding writers share credit across a reused remote recipient`() = runTest {
        fixture { connection, server, _ ->
            val old = ForwardingChannel(connection, backgroundScope, 1, 100, 1, 0)
            connection.registerForwardingChannel(old)
            val abandoned = backgroundScope.async { runCatching { old.sendData(byteArrayOf(9)) } }
            runCurrent()
            assertFalse(abandoned.isCompleted)
            old.onClose()
            val next = ForwardingChannel(connection, backgroundScope, 2, 100, 1, 1)
            connection.registerForwardingChannel(next)
            val first = backgroundScope.async { next.sendData(byteArrayOf(1)) }
            val second = backgroundScope.async { next.sendData(byteArrayOf(2)) }
            withTimeout(5_000) {
                assertTrue(abandoned.await().isFailure)
                first.await()
                assertContentEquals(byteArrayOf(1), server.awaitChannelData().data().data())
                assertFalse(second.isCompleted)
                server.sendChannelWindowAdjust(2, 1)
                second.await()
                val packet = server.awaitChannelData()
                assertEquals(100L, packet.recipientChannel())
                assertContentEquals(byteArrayOf(2), packet.data().data())
            }
            next.onClose()
            runCurrent()
            assertEquals(0, connection.deliveryResources.size)
        }
    }

    @Test
    fun `failed forwarding registration retires its delivery worker`() = runTest {
        fixture { connection, _, _ ->
            val first = ForwardingChannel(connection, backgroundScope, 1, 2, 32768, 32768)
            connection.registerForwardingChannel(first)
            val duplicate = ForwardingChannel(connection, backgroundScope, 1, 3, 32768, 32768)
            assertFailsWith<IllegalStateException> { connection.registerForwardingChannel(duplicate) }
            runCurrent()
            assertEquals(1, connection.deliveryResources.size)
            assertTrue(duplicate.delivery.isAborted)
        }
    }

    @Test
    fun `protocol output exhaustion closes connection and resolves outstanding operations`() = runTest {
        fixture(traceName = "exhausted", ignoreTransportErrors = true) { connection, server, transport ->
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = false)
            val resize = backgroundScope.async { runCatching { session.resizeTerminal(80, 24, 0, 0) } }
            gate.entered.await()
            val request = backgroundScope.async { runCatching { session.requestShell() } }
            val opening = backgroundScope.async { runCatching { connection.openSessionChannel() } }
            runCurrent()
            repeat(33) { server.sendUnknownPacket() }
            withTimeout(1_000) {
                transport.closed.await()
                assertTrue(resize.await().isFailure)
                assertTrue(request.await().isFailure)
                assertTrue(opening.await().isFailure)
            }
        }
    }

    @Test
    fun `timed out forwarding open still closes a late confirmation`() = runTest {
        fixture { connection, server, _ ->
            connection.autoDisconnectOnLastChannelClose = false
            val opening = backgroundScope.async {
                assertFailsWith<TimeoutCancellationException> {
                    connection.openDirectTcpipChannel("localhost", 22, "127.0.0.1", 12345)
                }
            }
            val request = server.awaitChannelOpen()
            advanceTimeBy(Timeouts.FORWARD_SETUP_TIMEOUT_MS + 1)
            opening.await()
            server.sendChannelOpenConfirmation(request.senderChannel().toInt(), senderChannel = 100)
            assertEquals(SshEnums.MessageType.SSH_MSG_CHANNEL_CLOSE, withTimeout(1_000) { server.awaitClosingPacket() })
            server.sendChannelClose(request.senderChannel().toInt())
        }
    }

    @Test
    fun `cancelled admitted opens consume late confirmations and close their channels`() = runTest {
        fixture { connection, server, _ ->
            connection.autoDisconnectOnLastChannelClose = false
            for (forwarding in listOf(false, true)) {
                val opening = backgroundScope.async {
                    if (forwarding) connection.openDirectTcpipChannel("localhost", 22, "127.0.0.1", 12345) else connection.openSessionChannel()
                }
                val request = server.awaitChannelOpen()
                opening.cancelAndJoin()
                server.sendChannelOpenConfirmation(request.senderChannel().toInt(), senderChannel = 100)
                withTimeout(1_000) {
                    assertEquals(SshEnums.MessageType.SSH_MSG_CHANNEL_CLOSE, server.awaitClosingPacket())
                }
                server.sendChannelClose(request.senderChannel().toInt())
                runCurrent()
            }
            val session = openSession(connection, server)
            server.sendChannelData(session.localChannelNumber, byteArrayOf(7))
            assertContentEquals(byteArrayOf(7), withTimeout(1_000) { session.stdout.receive() })
        }
    }

    @Test
    fun `byte rekey leaves reader available while outbound write is blocked`() = runTest {
        fixture(rekeyBytesLimit = 8_192L, ignoreTransportErrors = true) { connection, server, transport ->
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = true)
            val writing = backgroundScope.async { runCatching { session.write(ByteArray(16_384)) } }
            gate.entered.await()
            val blocked = List(15) {
                backgroundScope.async { runCatching { session.resizeTerminal(80, 24, 0, 0) } }
            }
            runCurrent()
            server.sendChannelData(session.localChannelNumber, ByteArray(16_384))
            runCurrent()
            val disconnected = backgroundScope.async { connection.disconnectedFlow.first() }
            runCurrent()
            server.sendDisconnect()
            withTimeout(1_000) { disconnected.await() }
            withTimeout(1_000) { writing.await() }
            withTimeout(1_000) { blocked.forEach { assertTrue(it.await().isFailure) } }
        }
    }

    @Test
    fun `auto disconnect sends channel close and disconnect before transport closes`() = runTest {
        fixture { connection, server, transport ->
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = false)
            server.sendChannelClose(session.localChannelNumber)
            runCurrent()
            assertFalse(transport.closed.isCompleted)
            gate.release.complete(Unit)
            withTimeout(1_000) {
                assertEquals(SshEnums.MessageType.SSH_MSG_CHANNEL_CLOSE, server.awaitClosingPacket())
                assertEquals(SshEnums.MessageType.SSH_MSG_DISCONNECT, server.awaitClosingPacket())
                transport.closed.await()
            }
        }
    }

    @Test
    fun `buffered channel data drains before another byte rekey`() = runTest {
        fixture(traceName = "buffered", rekeyBytesLimit = 8_192L) { connection, server, transport ->
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = false)
            val resize = backgroundScope.async { session.resizeTerminal(80, 24, 0, 0) }
            gate.entered.await()
            val writing = backgroundScope.async { session.write(ByteArray(16_384)) }
            runCurrent()
            server.initiateRekey()
            runCurrent()
            val first = ByteArray(1_024) { 1 }
            val second = ByteArray(1_024) { 2 }
            server.sendChannelData(session.localChannelNumber, first)
            server.sendChannelData(session.localChannelNumber, second)
            runCurrent()
            // Hold NEWKEYS after delivery so the inbound exchange and its byte
            // counter reset finish before the queued data starts the next epoch.
            val newKeys = transport.pauseNextWrite(afterDelivery = true, skip = 2)
            gate.release.complete(Unit)
            withTimeout(5_000) {
                newKeys.entered.await()
                runCurrent()
                newKeys.release.complete(Unit)
                assertContentEquals(first, session.stdout.receive())
                assertContentEquals(second, session.stdout.receive())
                resize.await()
                writing.await()
                server.sendIgnore()
                server.rekeyCount.first { it >= 2 }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(longs = [100, 5_000])
    fun `auto disconnect times out a stuck final write`(timeoutMs: Long) = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.disconnectTimeoutMs = timeoutMs
            val session = openSession(connection, server)
            transport.pauseNextWrite(afterDelivery = false)
            server.sendChannelClose(session.localChannelNumber)
            runCurrent()
            assertFalse(transport.closed.isCompleted)
            advanceTimeBy(timeoutMs - 1)
            runCurrent()
            assertFalse(transport.closed.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(transport.closed.isCompleted)
        }
    }

    @Test
    fun `unlimited disconnect deadline permits a slow final write`() = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.disconnectTimeoutMs = 0
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = false)
            server.sendChannelClose(session.localChannelNumber)
            runCurrent()
            advanceTimeBy(6_000)
            runCurrent()
            assertFalse(transport.closed.isCompleted)
            gate.release.complete(Unit)
            withTimeout(1_000) { transport.closed.await() }
        }
    }

    @Test
    fun `second rekey can start before first outbound NEWKEYS returns`() = runTest {
        fixture(traceName = "overlap") { connection, server, transport ->
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = true, skip = 2)
            server.initiateRekey()
            gate.entered.await()
            server.rekeyCount.first { it == 1 }
            server.initiateRekey()
            runCurrent()
            val writing = backgroundScope.async { session.write(byteArrayOf(1, 2, 3)) }
            gate.release.complete(Unit)
            withTimeout(5_000) {
                server.rekeyCount.first { it == 2 }
                writing.await()
                assertContentEquals(byteArrayOf(1, 2, 3), server.awaitChannelData().data().data())
                server.sendChannelData(session.localChannelNumber, byteArrayOf(4, 5))
                assertContentEquals(byteArrayOf(4, 5), session.stdout.receive())
            }
        }
    }

    @Test
    fun `failed outbound NEWKEYS while the next rekey starts fails queued channel data`() = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            val session = openSession(connection, server)
            val data = mutableListOf<String>()
            server.observeChannel = { if (it.startsWith("bytes")) data += it }
            val gate = transport.pauseNextWrite(afterDelivery = true, skip = 2)
            server.initiateRekey()
            gate.entered.await()
            server.rekeyCount.first { it == 1 }
            val write = backgroundScope.async { runCatching { session.write(byteArrayOf(7)) } }
            runCurrent()
            server.initiateRekey()
            runCurrent()
            assertFalse(write.isCompleted)
            gate.release.completeExceptionally(TransportException("NEWKEYS write failed after delivery"))
            withTimeout(5_000) {
                transport.closed.await()
                assertTrue(write.await().isFailure)
            }
            assertEquals(1, server.rekeyCount.value)
            assertTrue(data.isEmpty())
        }
    }

    @Test
    fun `shutdown bypasses local commands waiting for rekey`() = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            val gate = transport.pauseNextWrite(afterDelivery = false)
            server.initiateRekey()
            gate.entered.await()
            val openings = List(20) { backgroundScope.async { runCatching { connection.openSessionChannel() } } }
            runCurrent()
            withTimeout(5_000) { connection.close() }
            withTimeout(5_000) { openings.forEach { assertTrue(it.await().isFailure) } }
        }
    }

    @Test
    fun `cancelling a command waiting for rekey does not send it`() = runTest {
        fixture { connection, server, transport ->
            val gate = transport.pauseNextWrite(afterDelivery = false)
            server.initiateRekey()
            gate.entered.await()
            val opening = backgroundScope.async { connection.openSessionChannel() }
            runCurrent()
            opening.cancelAndJoin()
            gate.release.complete(Unit)
            withTimeout(5_000) { server.rekeyCount.first { it == 1 } }
            assertEquals(null, withTimeoutOrNull(100) { server.awaitChannelOpen() })
            assertNotNull(openSession(connection, server))
        }
    }

    @Test
    fun `cancelled request still consumes its own reply`() = runTest {
        fixture(traceName = "cancel") { connection, server, _ ->
            val session = openSession(connection, server)
            val request = backgroundScope.async { session.requestShell() }
            server.awaitChannelRequest()
            request.cancelAndJoin()
            connection.protocolTrace?.record("Cancelled", session.localChannelNumber)
            server.sendChannelSuccess(session.localChannelNumber)
            runCurrent()
            val payload = byteArrayOf(8, 9)
            server.sendChannelData(session.localChannelNumber, payload)
            assertContentEquals(payload, withTimeout(5_000) { session.stdout.receive() })
        }
    }

    @Test
    fun `new keys activate independently while outbound NEWKEYS is blocked`() = runTest {
        fixture { connection, server, transport ->
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = true, skip = 2)
            server.initiateRekey()
            withTimeout(5_000) { gate.entered.await() }
            withTimeout(5_000) { server.rekeyCount.first { it == 1 } }
            val payload = "encrypted with new inbound keys".encodeToByteArray()
            server.sendChannelData(session.localChannelNumber, payload)
            assertContentEquals(payload, withTimeout(5_000) { session.stdout.receive() })
            val writing = backgroundScope.async { session.write(byteArrayOf(4, 5, 6)) }
            runCurrent()
            assertFalse(writing.isCompleted)
            gate.release.complete(Unit)
            withTimeout(5_000) { writing.await() }
            assertContentEquals(byteArrayOf(4, 5, 6), server.awaitChannelData().data().data())
        }
    }

    @Test
    fun `channel open waits for rekey and is revalidated afterward`() = runTest {
        fixture { connection, server, transport ->
            val gate = transport.pauseNextWrite(afterDelivery = false)
            server.initiateRekey()
            gate.entered.await()
            val opening = backgroundScope.async { connection.openSessionChannel() }
            runCurrent()
            assertFalse(opening.isCompleted)
            gate.release.complete(Unit)
            val request = withTimeout(5_000) { server.awaitChannelOpen() }
            server.sendChannelOpenConfirmation(request.senderChannel().toInt(), senderChannel = 100)
            assertNotNull(withTimeout(5_000) { opening.await() })
        }
    }

    @Test
    fun `close cancels a suspended host key verifier`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (client, peer) = PipedTransport.create()
        val server = FakeSshServer(peer, backgroundScope, dispatcher)
        server.start(ignoreTransportErrors = true)
        val entered = CompletableDeferred<Unit>()
        val never = CompletableDeferred<Boolean>()
        val connection = SshConnection(
            transport = client,
            coroutineDispatcher = dispatcher,
            hostKeyVerifier = object : HostKeyVerifier {
                override suspend fun verify(key: PublicKey): Boolean {
                    entered.complete(Unit)
                    return never.await()
                }
            },
        )
        val connecting = backgroundScope.async { connection.connect() }
        try {
            entered.await()
            withTimeout(5_000) { connection.close() }
            assertFalse(withTimeout(5_000) { connecting.await() } is ConnectResult.Success)
        } finally {
            never.complete(false)
            connection.close()
        }
    }

    @Test
    fun `a reply cannot settle a request still queued behind another packet`() = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.disconnectTimeoutMs = 100
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = false)
            val resize = backgroundScope.async { runCatching { session.resizeTerminal(120, 30, 0, 0) } }
            gate.entered.await()
            val call = backgroundScope.async { runCatching { session.requestShell() } }
            val disconnected = backgroundScope.async { connection.disconnectedFlow.first() }
            runCurrent()
            server.sendChannelSuccess(session.localChannelNumber)
            runCurrent()
            advanceTimeBy(99)
            runCurrent()
            assertFalse(transport.closed.isCompleted)
            assertFalse(call.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(transport.closed.isCompleted)
            withTimeout(5_000) {
                assertTrue(disconnected.await()?.message.orEmpty().contains("no issued request"))
                assertTrue(call.await().isFailure)
                assertTrue(resize.await().isFailure)
            }
        }
    }

    @ParameterizedTest(name = "{displayName} [{index}]")
    @ValueSource(booleans = [true, false])
    fun `rekey cannot make a premature channel reply eligible`(success: Boolean) = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.disconnectTimeoutMs = 100
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = false)
            val resize = backgroundScope.async { runCatching { session.resizeTerminal(120, 30, 0, 0) } }
            gate.entered.await()
            val call = backgroundScope.async { runCatching { session.requestShell() } }
            val disconnected = backgroundScope.async { connection.disconnectedFlow.first() }
            runCurrent()
            server.initiateRekey()
            runCurrent()
            assertTrue(connection.isRekeying)
            if (success) server.sendChannelSuccess(session.localChannelNumber) else server.sendChannelFailure(session.localChannelNumber)
            runCurrent()
            gate.release.complete(Unit)
            withTimeout(5_000) {
                assertTrue(call.await().isFailure, "Premature reply reached the channel caller")
                assertTrue(disconnected.await()?.message.orEmpty().contains("no issued request"))
                resize.await()
                transport.closed.await()
            }
        }
    }

    @ParameterizedTest(name = "{displayName} [{index}]")
    @ValueSource(booleans = [true, false])
    fun `rekey preserves the selected channel reply until buffered dispatch`(success: Boolean) = runTest {
        fixture { connection, server, transport ->
            val session = openSession(connection, server)
            val call = backgroundScope.async { session.requestShell() }
            server.awaitChannelRequest()
            val gate = transport.pauseNextWrite(afterDelivery = false)
            server.initiateRekey()
            gate.entered.await()
            if (success) server.sendChannelSuccess(session.localChannelNumber) else server.sendChannelFailure(session.localChannelNumber)
            runCurrent()
            assertFalse(call.isCompleted)
            gate.release.complete(Unit)
            assertEquals(success, withTimeout(5_000) { call.await() })
        }
    }

    @ParameterizedTest(name = "{displayName} [{index}]")
    @ValueSource(booleans = [true, false])
    fun `a buffered channel reply cannot settle a replacement owner`(success: Boolean) = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.disconnectTimeoutMs = 100
            val session = openSession(connection, server)
            val disconnected = backgroundScope.async { connection.disconnectedFlow.first() }
            val call = backgroundScope.async { runCatching { session.requestShell() } }
            server.awaitChannelRequest()
            val gate = transport.pauseNextWrite(afterDelivery = false)
            server.initiateRekey()
            gate.entered.await()
            val id = session.localChannelNumber
            if (success) server.sendChannelSuccess(id) else server.sendChannelFailure(id)
            runCurrent()
            assertFalse(call.isCompleted)
            val replacement = connection.replaceBufferedOwner(id)
            assertTrue(call.await().isFailure)
            assertFalse(replacement.isCompleted)
            gate.release.complete(Unit)
            withTimeout(5_000) {
                assertTrue(disconnected.await()?.message.orEmpty().contains("no longer belongs"))
                transport.closed.await()
                replacement.join()
                assertTrue(replacement.isCancelled, "Stale reply reached the new owner")
            }
        }
    }

    @Test
    fun `two buffered channel replies cannot claim one issued request`() = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.disconnectTimeoutMs = 100
            val session = openSession(connection, server)
            val disconnected = backgroundScope.async { connection.disconnectedFlow.first() }
            val call = backgroundScope.async { runCatching { session.requestShell() } }
            server.awaitChannelRequest()
            val gate = transport.pauseNextWrite(afterDelivery = false)
            server.initiateRekey()
            gate.entered.await()
            server.sendChannelSuccess(session.localChannelNumber)
            runCurrent()
            assertFalse(call.isCompleted)
            server.sendChannelFailure(session.localChannelNumber)
            withTimeout(5_000) {
                assertTrue(disconnected.await()?.message.orEmpty().contains("Duplicate buffered channel reply"))
                assertTrue(call.await().isFailure)
                transport.closed.await()
            }
        }
    }

    @Test
    fun `a reply during a write is remembered before the receipt reaches the caller`() = runTest {
        fixture { connection, server, transport ->
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = true)
            val call = backgroundScope.async { session.requestShell() }
            gate.entered.await()
            server.awaitChannelRequest()
            server.sendChannelSuccess(session.localChannelNumber)
            runCurrent()
            assertFalse(call.isCompleted)
            assertFalse(session.requestExec("already started"))
            gate.release.complete(Unit)
            assertTrue(call.await())
        }
    }

    @Test
    fun `incoming data progresses while resize write has not returned`() = runTest {
        fixture { connection, server, transport ->
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = true)
            val resize = backgroundScope.async { session.resizeTerminal(100, 40, 0, 0) }
            gate.entered.await()
            val payload = "output while resize is blocked".encodeToByteArray()
            server.sendChannelData(session.localChannelNumber, payload)
            assertContentEquals(payload, withTimeout(5_000) { session.stdout.receive() })
            gate.release.complete(Unit)
            assertTrue(resize.await())
        }
    }

    @Test
    fun `incoming data progresses while another channel is opening`() = runTest {
        fixture { connection, server, transport ->
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = false)
            val opening = backgroundScope.async { connection.openSessionChannel() }
            gate.entered.await()
            val payload = byteArrayOf(1, 2, 3)
            server.sendChannelExtendedData(session.localChannelNumber, 1, payload)
            assertContentEquals(payload, withTimeout(5_000) { session.stderr.receive() })
            gate.release.complete(Unit)
            val request = server.awaitChannelOpen()
            server.sendChannelOpenConfirmation(request.senderChannel().toInt(), senderChannel = 101)
            assertNotNull(opening.await())
        }
    }

    @Test
    fun `close interrupts a transport write without waiting for its lock`() = runTest {
        fixture(traceName = "shutdown") { connection, server, transport ->
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = false)
            val resize = backgroundScope.async { runCatching { session.resizeTerminal(100, 40, 0, 0) } }
            gate.entered.await()
            // Rescue the old non-cancellable close path after the assertion's deadline.
            backgroundScope.launch {
                delay(6_000)
                gate.release.complete(Unit)
            }
            withTimeout(5_000) { connection.close() }
            assertTrue(withTimeout(5_000) { resize.await() }.isFailure)
        }
    }

    @ParameterizedTest(name = "{displayName} [{index}]")
    @ValueSource(booleans = [true, false])
    fun `unsolicited global response closes the connection`(success: Boolean) = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            val disconnected = backgroundScope.async { connection.disconnectedFlow.first() }
            runCurrent()
            if (success) server.sendRequestSuccess() else server.sendRequestFailure()
            withTimeout(1_000) {
                transport.closed.await()
                assertTrue(assertNotNull(disconnected.await()).message.orEmpty().contains("no pending global request"))
            }
        }
    }

    @ParameterizedTest(name = "{displayName} [{index}]")
    @CsvSource("true,false", "false,false", "true,true", "false,true")
    fun `a global response cannot claim a slot before writer selection`(success: Boolean, rekey: Boolean) = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.disconnectTimeoutMs = 100
            val session = openSession(connection, server)
            val gate = transport.pauseNextWrite(afterDelivery = false)
            val resize = backgroundScope.async { runCatching { session.resizeTerminal(120, 30, 0, 0) } }
            gate.entered.await()
            val disconnected = backgroundScope.async { connection.disconnectedFlow.first() }
            val forward = backgroundScope.async { runCatching { connection.sendTcpipForwardRequest("localhost", 2222) } }
            runCurrent()
            if (rekey) {
                server.initiateRekey()
                runCurrent()
            }
            assertNull(server.pollGlobalRequest())
            if (success) server.sendRequestSuccess() else server.sendRequestFailure()
            runCurrent()
            // Releasing the older write must never legitimize a premature reply.
            gate.release.complete(Unit)
            withTimeout(5_000) {
                assertTrue(forward.await().isFailure, "Premature reply reached the global request caller")
                assertTrue(disconnected.await()?.message.orEmpty().contains("no pending global request"))
                resize.await()
                transport.closed.await()
            }
        }
    }

    @ParameterizedTest(name = "{displayName} [{index}]")
    @ValueSource(booleans = [true, false])
    fun `global replies are eligible during a write before its receipt`(success: Boolean) = runTest {
        fixture { connection, server, transport ->
            val gate = transport.pauseNextWrite(afterDelivery = true)
            val forward = backgroundScope.async { connection.sendTcpipForwardRequest("localhost", 2222) }
            gate.entered.await()
            server.awaitGlobalRequest()
            if (success) server.sendRequestSuccess() else server.sendRequestFailure()
            runCurrent()
            assertFalse(forward.isCompleted)
            gate.release.complete(Unit)
            assertEquals(if (success) 2222 else null, withTimeout(5_000) { forward.await() })
        }
    }

    @Test
    fun `two buffered global replies cannot claim one selected slot`() = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.disconnectTimeoutMs = 100
            val disconnected = backgroundScope.async { connection.disconnectedFlow.first() }
            val forward = backgroundScope.async { runCatching { connection.sendTcpipForwardRequest("localhost", 2222) } }
            server.awaitGlobalRequest()
            val gate = transport.pauseNextWrite(afterDelivery = false)
            server.initiateRekey()
            gate.entered.await()
            server.sendRequestSuccess()
            runCurrent()
            assertFalse(forward.isCompleted)
            server.sendRequestFailure()
            withTimeout(5_000) {
                assertTrue(disconnected.await()?.message.orEmpty().contains("no pending global request"))
                assertTrue(forward.await().isFailure)
                transport.closed.await()
            }
        }
    }

    @Test
    fun `write failure after rekey drains cancelled and outstanding global requests`() = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            val slots = mutableListOf<Deferred<*>>()
            val events = mutableListOf<String>()
            val packets = mutableSetOf<Int>()
            connection.protocolTrace = object : SshProtocolTraceSink {
                private var next = 0
                override fun nextId() = ++next
                override fun requestId(token: Any): Int {
                    val slot = token as Deferred<*>
                    if (slot !in slots) slots += slot
                    return slots.indexOf(slot) + 1
                }

                override fun record(kind: String, id: Int, value: Int) {
                    if (kind == "Enqueued" && value == SshEnums.MessageType.SSH_MSG_GLOBAL_REQUEST.id().toInt()) {
                        packets += id
                    }
                    if (kind.startsWith("Global") || id in packets) events += kind
                }
            }
            val first = backgroundScope.async { connection.sendTcpipForwardRequest("localhost", 2222) }
            server.awaitGlobalRequest()
            first.cancelAndJoin()
            assertTrue(slots.single().isActive)
            server.initiateRekey()
            withTimeout(5_000) { server.rekeyCount.first { it == 1 } }
            runCurrent()
            transport.failWrite = true
            val second = backgroundScope.async { runCatching { connection.sendTcpipForwardRequest("localhost", 2223) } }
            withTimeout(5_000) {
                transport.closed.await()
                assertTrue(second.await().isFailure)
                assertEquals(2, slots.size)
                for (slot in slots) {
                    slot.join()
                    assertNotNull(slot.getCompletionExceptionOrNull())
                }
                assertEquals(
                    listOf("Global", "Enqueued", "Write", "Written", "Receipt", "GlobalCancelled", "Global", "Enqueued", "Write", "Failed"),
                    events,
                )
                assertTrue(first.isCancelled)
            }
        }
    }

    @Test
    fun `global reply slots survive rekey in request order`() = runTest {
        fixture { connection, server, _ ->
            val first = backgroundScope.async { connection.sendTcpipForwardRequest("localhost", 2222) }
            server.awaitGlobalRequest()
            server.initiateRekey()
            withTimeout(5_000) { server.rekeyCount.first { it == 1 } }
            val second = backgroundScope.async { connection.sendTcpipForwardRequest("localhost", 2223) }
            server.awaitGlobalRequest()
            server.sendRequestFailure()
            server.sendRequestSuccess()
            assertNull(first.await())
            assertEquals(2223, second.await())
        }
    }

    @Test
    fun `trace lifecycle with independent channels and late EOF`() = runTest {
        fixture(traceName = "lifecycle") { connection, server, _ ->
            connection.autoDisconnectOnLastChannelClose = false
            val first = openSession(connection, server)
            val opening = backgroundScope.async { connection.openSessionChannel() }
            server.sendChannelOpenConfirmation(server.awaitChannelOpen().senderChannel().toInt(), senderChannel = 101)
            val second = assertNotNull(opening.await())
            server.sendChannelExtendedData(second.localChannelNumber, 1, byteArrayOf(2))
            assertContentEquals(byteArrayOf(2), second.stderr.receive())
            first.close()
            runCurrent()
            server.sendChannelEof(first.localChannelNumber)
            server.sendChannelClose(first.localChannelNumber)
            server.sendChannelData(second.localChannelNumber, byteArrayOf(1))
            assertContentEquals(byteArrayOf(1), second.stdout.receive())
            val request = backgroundScope.async { connection.sendTcpipForwardRequest("localhost", 2222) }
            server.awaitGlobalRequest()
            val later = backgroundScope.async { connection.sendTcpipForwardRequest("localhost", 2223) }
            server.awaitGlobalRequest()
            request.cancelAndJoin()
            server.sendRequestFailure()
            server.sendRequestSuccess()
            assertEquals(2223, later.await())
            server.sendChannelEof(second.localChannelNumber)
            server.sendChannelClose(second.localChannelNumber)
            runCurrent()
        }
    }

    // Exercise both outcomes. Empty success and failure must remain distinct,
    // even for a caller that already stopped waiting.
    internal fun exerciseGlobals(observer: SshProtocolTraceSink, disconnect: Boolean) = runTest {
        fixture { connection, server, _ ->
            connection.protocolTrace = observer
            val first = backgroundScope.async { connection.sendTcpipForwardRequest("localhost", 2222) }
            server.awaitGlobalRequest()
            val second = backgroundScope.async { runCatching { connection.sendTcpipForwardRequest("localhost", 2223) } }
            server.awaitGlobalRequest()
            first.cancelAndJoin()
            if (disconnect) {
                connection.close()
            } else {
                server.sendRequestSuccess()
                server.sendRequestFailure()
                runCurrent()
            }
            second.await()
        }
    }

    internal suspend fun TestScope.openSession(connection: SshConnection, server: FakeSshServer): SessionChannel {
        val opening = backgroundScope.async { connection.openSessionChannel() }
        val request = server.awaitChannelOpen()
        server.sendChannelOpenConfirmation(request.senderChannel().toInt(), senderChannel = 100)
        return assertNotNull(opening.await())
    }

    @Test
    fun `agent reply write failure disconnects without escaping the worker`() = runTest {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.enableAgentForwarding(object : AgentProvider {
                override suspend fun getIdentities() = AgentResult.Success(emptyList<AgentIdentity>())
                override suspend fun signData(context: AgentSigningContext) = AgentResult.Success(null)
            })
            server.sendChannelOpen("auth-agent@openssh.com", senderChannel = 78)
            val confirmation = withTimeout(5_000) { server.awaitChannelOpenConfirmation() }
            runCurrent()
            val disconnected = backgroundScope.async { connection.disconnectedFlow.first() }
            runCurrent()
            transport.failWrite = true
            server.sendChannelData(confirmation.senderChannel().toInt(), ByteBuffer.allocate(5).putInt(1).put(11).array())
            runCurrent()
            assertIs<TransportException>(withTimeout(1_000) { disconnected.await() })
            assertTrue(transport.closed.isCompleted)
        }
    }

    @Test
    fun `timer rekey write failure disconnects once without escaping the worker`() = runTest {
        fixture(ignoreTransportErrors = true, interval = 60_000) { connection, _, transport ->
            val failures = mutableListOf<Throwable?>()
            backgroundScope.launch { connection.disconnectedFlow.collect { failures.add(it) } }
            runCurrent()
            transport.failWrite = true
            advanceTimeBy(60_001)
            runCurrent()
            assertIs<TransportException>(failures.single())
            assertTrue(transport.closed.isCompleted)
        }
    }

    internal suspend fun TestScope.fixture(traceName: String? = null, ignoreTransportErrors: Boolean = false, interval: Long = Long.MAX_VALUE, rekeyBytesLimit: Long = Long.MAX_VALUE, block: suspend TestScope.(SshConnection, FakeSshServer, PausedTransport) -> Unit) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (client, peer) = PipedTransport.create()
        val transport = PausedTransport(client)
        val server = FakeSshServer(peer, backgroundScope, dispatcher)
        server.start(ignoreTransportErrors = ignoreTransportErrors)
        val connection = SshConnection(
            transport = transport,
            hostKeyVerifier = object : HostKeyVerifier {
                override suspend fun verify(key: PublicKey): Boolean = true
            },
            coroutineDispatcher = dispatcher,
            rekeyIntervalMs = interval,
            rekeyBytesLimit = rekeyBytesLimit,
        )
        val recording = ProtocolRecording.start(traceName)
        connection.protocolTrace = recording
        try {
            assertIs<ConnectResult.Success>(connection.connect())
            if (traceName == "lifecycle") {
                val denied = backgroundScope.async { connection.authenticatePassword("user", "bad") }
                server.awaitUserauthRequest()
                server.sendUserauthFailure(setOf("password"), false)
                assertIs<AuthResult.Failure>(denied.await())
            }
            val auth = backgroundScope.async { connection.authenticatePassword("user", "pass") }
            server.awaitUserauthRequest()
            server.sendUserauthSuccess()
            assertEquals(AuthResult.Success, auth.await())
            block(connection, server, transport)
        } finally {
            transport.releaseAll()
            connection.close()
            recording?.finish()
        }
    }

    internal class PausedTransport(private val delegate: Transport) : Transport by delegate {
        val closed = CompletableDeferred<Unit>()

        override suspend fun close() {
            delegate.close()
            closed.complete(Unit)
        }

        class Gate(val afterDelivery: Boolean) {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
        }
        private var next: Gate? = null
        private var skip = 0
        private val gates = mutableListOf<Gate>()

        fun pauseNextWrite(afterDelivery: Boolean, skip: Int = 0): Gate = Gate(afterDelivery).also {
            check(next == null)
            next = it
            this.skip = skip
            gates += it
        }

        fun releaseAll() = gates.forEach { it.release.complete(Unit) }

        var failWrite = false

        override suspend fun write(data: ByteArray) {
            if (failWrite) throw TransportException("simulated socket write failure")
            if (skip > 0) {
                skip--
                delegate.write(data)
                return
            }
            val gate = next
            next = null
            if (gate?.afterDelivery == true) delegate.write(data)
            if (gate != null) {
                gate.entered.complete(Unit)
                gate.release.await()
            }
            if (gate?.afterDelivery != true) delegate.write(data)
        }
    }
}
