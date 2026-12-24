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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.AgentDestinationConstraintTest
import org.connectbot.sshlib.AgentIdentity
import org.connectbot.sshlib.AgentProvider
import org.connectbot.sshlib.AgentResult
import org.connectbot.sshlib.AgentSigningContext
import org.connectbot.sshlib.client.AgentProtocolHandler
import org.connectbot.sshlib.client.AgentSessionInfo
import org.connectbot.sshlib.client.ConnectionBackpressureTest
import org.connectbot.sshlib.client.SessionBindVerifier

/** Synthetic provider and verifier. The handler alone decides whether to call them. */
internal fun History.binding(ops: List<String>) = runBlocking {
    with(AgentDestinationConstraintTest()) {
        var calls = 0
        var data = byteArrayOf()
        var op = ""
        val provider = object : AgentProvider {
            override suspend fun getIdentities(): AgentResult<List<AgentIdentity>> {
                effect("lookup")
                val exposed = AgentIdentity(keyBlob, "test", destinationConstraints())
                return AgentResult.Success(if (op == "Hidden") emptyList() else listOf(exposed))
            }

            override suspend fun signData(context: AgentSigningContext): AgentResult<ByteArray?> {
                check(context.publicKeyBlob.contentEquals(keyBlob))
                check(context.dataToSign.contentEquals(data))
                calls++
                effect("sign" + context.sessionId.toHexString() + "." + context.serverHostKey.toHexString() + "." + context.isBound + "." + context.flags)
                return when (op) {
                    "Deny" -> AgentResult.Success(null)
                    "Failure" -> error("Provider unavailable")
                    else -> AgentResult.Success(byteArrayOf(7))
                }
            }
        }
        val verifier = SessionBindVerifier { host, proof, session ->
            effect("verify" + host.toHexString() + "." + proof.toHexString() + "." + session.toHexString())
            op != "BadProof"
        }
        val origin = if (ops.first() == "WrongHop") byteArrayOf(9) else hostKeyA
        val handler = AgentProtocolHandler(provider, AgentSessionInfo(byteArrayOf(1), origin), verifier)
        for (command in ops) {
            op = command
            val request = when (op) {
                "Bind", "WrongHop", "BadProof", "Forward", "Replay" -> buildSessionBindRequest(hostKeyB, byteArrayOf(2), if (op == "Forward") 1 else 0)

                "Malformed" -> byteArrayOf(0, 0, 0, 2, 13)

                else -> {
                    data = buildSignedData(
                        sessionId = byteArrayOf(if (op == "WrongSession") 3 else 2),
                        methodName = if (op == "Unbound") "publickey" else "publickey-hostbound-v00@openssh.com",
                        username = if (op == "WrongUser") "other" else "user",
                        serverHostKey = when (op) {
                            "WrongKey" -> hostKeyA
                            "Unbound" -> null
                            else -> hostKeyB
                        },
                    )
                    buildSignRequest(keyBlob, data)
                }
            }
            val response = handler.handleRequest(request)
            effect("answer" + response.toHexString())
            observe(true, calls)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.agent(ops: List<String>) = runTest {
    with(ConnectionBackpressureTest()) {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            server.observeChannel = ::effect
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            var busy = false
            val provider = object : AgentProvider {
                override suspend fun getIdentities(): AgentResult<List<AgentIdentity>> {
                    effect("begin")
                    calls++
                    busy = true
                    try {
                        gate.await()
                        return AgentResult.Success(emptyList())
                    } finally {
                        busy = false
                        effect("end")
                    }
                }

                override suspend fun signData(context: AgentSigningContext) = error("Unexpected signing request")
            }
            for (op in ops) {
                when (op) {
                    "Allow" -> connection.enableAgentForwarding(provider)

                    "Open" -> server.sendChannelOpen("auth-agent@openssh.com", 7)

                    "Ask", "Again" -> server.sendChannelData(0, byteArrayOf(0, 0, 0, 1, 11))

                    "Return" -> gate.complete(Unit)

                    "Throw" -> gate.completeExceptionally(IllegalStateException("Provider offline"))

                    "WriteFault" -> {
                        transport.failWrite = true
                        gate.complete(Unit)
                    }

                    "Close" -> server.sendChannelClose(0)

                    "Stop" -> connection.close()

                    else -> error(op)
                }
                runCurrent()
                observe(true, calls, busy, connection.registry.owners(), transport.closed.isCompleted)
            }
        }
    }
}
