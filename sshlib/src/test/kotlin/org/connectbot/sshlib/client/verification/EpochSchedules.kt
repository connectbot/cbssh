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

package org.connectbot.sshlib.client.verification

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.client.ConnectionBackpressureTest
import org.connectbot.sshlib.client.ConnectionBackpressureTest.PausedTransport.Gate
import org.connectbot.sshlib.client.PacketWriter
import org.connectbot.sshlib.client.SshConnection
import org.connectbot.sshlib.transport.PacketIO
import org.connectbot.sshlib.transport.SshProtocolTraceSink
import org.connectbot.sshlib.transport.TransportException

private class EpochTrace(private val history: History, private val connection: SshConnection) : SshProtocolTraceSink {
    private var next = 0
    private val packets = mutableMapOf<Int, String>()
    private val staged = mutableListOf<Any>()

    // A queued callback can retain protection after the connection has
    // cleared its staging field. Inspect both owners without reading key bytes.
    private fun retained(protection: Any, direction: String): Boolean {
        val fields = when (protection.javaClass.simpleName) {
            "PendingAeadProtection" -> listOf(direction)
            "PendingCipherProtection" -> listOf(direction + "Cipher", direction + "Mac")
            else -> error("Unknown protection representation")
        }
        val live = fields.map { protection.javaClass.getDeclaredField(it).apply { isAccessible = true }.get(protection) != null }
        return live.distinct().single()
    }

    fun outstanding(direction: String) = staged.count { retained(it, direction) }

    override fun nextId() = ++next
    override fun requestId(token: Any) = error("Unexpected global request")
    override fun record(kind: String, id: Int, value: Int) {
        when (kind) {
            "InboundKeys", "OutboundKeys" -> history.effect(kind)

            "Buffered", "Dispatch", "Accepted" -> if (value == 94) history.effect(kind + "Data")

            "Enqueued" -> {
                val packet = when (value) {
                    21 -> {
                        val protection = checkNotNull(connection.field("pendingProtection"))
                        check(staged.none { it === protection })
                        staged += protection
                        if (retained(protection, "outbound") && retained(protection, "inbound")) history.effect("Staged")
                        "Keys"
                    }

                    94 -> "Data"

                    else -> return
                }
                check(packets.put(id, packet) == null)
                history.effect(kind + packet)
            }

            "Write", "Written", "Receipt", "Failed" -> packets[id]?.let { history.effect(kind + it) }
        }
    }
}

private val gateCount = PacketWriter::class.java.getDeclaredField("keyExchanges").apply { isAccessible = true }

/** Pause after peer delivery but before transport return, once per rekey. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.epochs(ops: List<String>) = runTest {
    peer(configure = {
        strictExchange = ops.first().startsWith("Strict")
        if (ops.first().endsWith("Gcm")) encryptionAlgorithm = "aes128-gcm@openssh.com"
    }) { connection, server, transport ->
        check(connection.connect() == ConnectResult.Success)
        val login = backgroundScope.async { connection.authenticatePassword("user", "pass") }
        server.awaitUserauthRequest()
        server.sendUserauthSuccess()
        check(login.await() == AuthResult.Success)
        val session = with(ConnectionBackpressureTest()) { openSession(connection, server) }
        val io = connection.field("packetIO") as PacketIO
        val writer = connection.field("outboundPacketController") as PacketWriter
        val sessionId = server.sessionIdentifier
        val trace = EpochTrace(this@epochs, connection)
        connection.protocolTrace = trace
        server.observeChannel = { if (it.startsWith("bytes")) effect(it) }
        lateinit var first: Gate
        lateinit var second: Gate
        var call: Deferred<Result<Unit>>? = null
        for (op in ops) {
            when (op) {
                "Strict", "Plain", "StrictGcm", "PlainGcm" -> Unit

                "Hold" -> {
                    first = transport.pauseNextWrite(afterDelivery = true, skip = 2)
                    server.initiateRekey()
                }

                "Queue" -> call = backgroundScope.async { runCatching { session.write(byteArrayOf(5)) } }

                "Begin" -> server.initiateRekey()

                "Read" -> server.sendChannelData(session.localChannelNumber, byteArrayOf(9))

                "First" -> {
                    second = transport.pauseNextWrite(afterDelivery = true, skip = 2)
                    first.release.complete(Unit)
                }

                "Last" -> second.release.complete(Unit)

                "FailFirst" -> first.release.completeExceptionally(TransportException("First write failed"))

                "FailLast" -> second.release.completeExceptionally(TransportException("Second write failed"))

                "Cancel" -> checkNotNull(call).cancel()

                "Stop" -> connection.close()

                "Late" -> transport.releaseAll()

                else -> error(op)
            }
            runCurrent()
            while (true) {
                val received = session.stdout.tryReceive().getOrNull() ?: break
                effect("read" + received.toHexString())
            }
            val result = when {
                call == null -> "Idle"
                call.isCancelled -> "Cancelled"
                !call.isCompleted -> "Waiting"
                call.getCompleted().isSuccess -> "Done"
                else -> "Failed"
            }
            val closed = transport.closed.isCompleted
            val counters = if (closed) {
                emptyArray()
            } else {
                arrayOf<Any>(
                    connection.machine.isStrictKexEnabled(),
                    gateCount.getInt(writer),
                    io.counter("send"),
                    io.counter("receive"),
                    sessionId.contentEquals(connection.field("sessionId") as? ByteArray),
                )
            }
            observe(
                true,
                result,
                closed,
                server.rekeyCount.value,
                connection.field("pendingProtection") != null,
                trace.outstanding("outbound"),
                trace.outstanding("inbound"),
                *counters,
            )
        }
    }
}
