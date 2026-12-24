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
import org.connectbot.sshlib.PingResult

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.extensions(ops: List<String>) = runTest {
    fun offer(algorithm: String, full: Boolean) = buildMap {
        put("server-sig-algs", algorithm.encodeToByteArray())
        if (full) {
            put("publickey-hostbound@openssh.com", "0".encodeToByteArray())
            put("ping@openssh.com", "0".encodeToByteArray())
        }
    }
    val full = ops.first() == "Full"
    val payloads = mutableListOf<ByteArray>()
    peer(configure = {
        advertiseExtInfo = true
        initialExtensions = offer("ssh-ed25519", full)
        onPing = { data ->
            payloads += data
            effect("ping" + data.toHexString())
        }
    }) { connection, server, transport ->
        val jobs = mutableListOf<Deferred<PingResult>>()
        fun outcome(probe: Deferred<PingResult>) = when {
            !probe.isCompleted -> "Waiting"

            probe.isCancelled -> "Cancelled"

            else -> when (val result = probe.getCompleted()) {
                is PingResult.Success -> if (result.elapsedNs >= 0) "Success" else "NegativeLatency"
                is PingResult.Failure -> "Failed"
                PingResult.NotSupported -> "Unsupported"
                PingResult.NotAuthenticated -> "Unauthenticated"
            }
        }
        for (op in ops) {
            when (op) {
                "Full", "Minimal" -> check(connection.connect() == ConnectResult.Success)

                "Update" -> server.sendCustomExtInfo(offer("rsa-sha2-256", !full))

                "Extra" -> server.sendCustomExtInfo(offer("rsa-sha2-512", !full))

                "Login" -> {
                    val login = backgroundScope.async { connection.authenticatePassword("user", "fixture") }
                    server.awaitUserauthRequest()
                    server.sendUserauthSuccess()
                    check(login.await() == AuthResult.Success)
                }

                "Pair" -> repeat(2) { jobs += backgroundScope.async { connection.ping() } }

                "Cancel" -> jobs.first().cancel()

                "One", "Duplicate" -> server.sendServerPong(payloads[0])

                "Two" -> server.sendServerPong(payloads[1])

                "Short" -> server.sendServerPong(byteArrayOf(0))

                "Other" -> server.sendServerPong(ByteArray(8) { 3 })

                "Rekey" -> server.initiateRekey()

                "Stop" -> connection.close()

                else -> error(op)
            }
            runCurrent()
            observe(
                true,
                connection.serverSupportsPing,
                connection.field("serverAdvertisesHostBound") as Boolean,
                (connection.field("serverSigAlgs") as Set<*>).joinToString("+"),
                transport.closed.isCompleted,
                (connection.field("pendingPings") as Map<*, *>).size,
                *jobs.map(::outcome).toTypedArray(),
            )
        }
    }
}
