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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.CryptoPolicyPreset
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.SshCryptoPolicy
import org.connectbot.sshlib.transport.PacketIO
import org.connectbot.sshlib.transport.SshProtocolTraceSink

private class ExchangeTrace(private val history: History) : SshProtocolTraceSink {
    private var next = 0
    override fun nextId() = ++next
    override fun requestId(token: Any) = error("Unexpected global request")
    override fun record(kind: String, id: Int, value: Int) {
        when (kind) {
            "Enqueued" -> history.effect("send$value")
            "InboundKeys", "OutboundKeys" -> history.effect(kind)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.handshake(ops: List<String>) = runTest {
    val mode = ops.first()
    val gate = CompletableDeferred<Unit>()
    val policy = if (mode in setOf("Restricted", "Hybrid")) SshCryptoPolicy.resolve(CryptoPolicyPreset.FUTURE) else null
    var busy = false
    val verifier = object : HostKeyVerifier {
        override suspend fun verify(key: PublicKey): Boolean {
            effect("trust" + key.type)
            if (mode == "Finite" || mode == "Unlimited") {
                busy = true
                try {
                    gate.await()
                } finally {
                    busy = false
                    effect("released")
                }
            }
            return mode != "Deny"
        }
    }
    peer(verifier, policy, configure = {
        initialIgnore = mode == "EarlyStrict" || mode == "EarlyPlain"
        strictExchange = mode == "EarlyStrict" || mode == "Strict"
        when (mode) {
            "Mismatch" -> kexAlgorithms = "unsupported-kex@example.com"

            "Hybrid" -> {
                kexAlgorithms = "mlkem768x25519-sha256"
                encryptionAlgorithm = "aes256-ctr"
            }

            "BadProof" -> corruptKexSignature = true

            "Truncated" -> truncateKexReply = true
        }
    }) { connection, server, transport ->
        connection.protocolTrace = ExchangeTrace(this@handshake)
        connection.handshakeTimeoutMs = if (mode == "Unlimited") 0L else 10L
        lateinit var handshake: Deferred<ConnectResult>
        for ((index, op) in ops.withIndex()) {
            when {
                index == 0 -> handshake = backgroundScope.async { connection.connect() }
                op == "Release" -> gate.complete(Unit)
                op == "Cancel" -> handshake.cancel()
                op == "Expire" -> advanceTimeBy(10)
                op == "Rekey" || op == "Again" -> server.initiateRekey()
                op == "Stop" -> connection.close()
                else -> error(op)
            }
            runCurrent()
            val result = when {
                !handshake.isCompleted -> "Waiting"

                handshake.isCancelled -> "Cancelled"

                else -> when (val reply = handshake.getCompleted()) {
                    is ConnectResult.Success -> "Connected"
                    is ConnectResult.AlgorithmMismatch -> "Mismatch"
                    is ConnectResult.TransportError -> if (reply.cause.message == "Connection timed out") "Expired" else "TransportError"
                    is ConnectResult.ProtocolError -> "ProtocolError"
                    is ConnectResult.HostKeyRejected -> "Rejected"
                }
            }
            val counters = if (result == "Connected" && op != "Stop") {
                val io = connection.field("packetIO") as PacketIO
                listOf<Any>(
                    checkNotNull(connection.connectionInfo).kexAlgorithm,
                    connection.machine.isStrictKexEnabled(),
                    io.counter("send"),
                    io.counter("receive"),
                    server.rekeyCount.value,
                    server.sessionIdentifier.contentEquals(connection.field("sessionId") as ByteArray),
                )
            } else {
                emptyList()
            }
            observe(true, result, busy, transport.closed.isCompleted, *counters.toTypedArray())
        }
    }
}
