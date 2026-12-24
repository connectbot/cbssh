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
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpFileHandle
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.client.ConnectionBackpressureTest
import org.connectbot.sshlib.client.sftp.SftpClientImpl
import org.connectbot.sshlib.client.sftp.SftpClientImplTest
import org.connectbot.sshlib.client.sftp.SftpPacketIO
import org.connectbot.sshlib.protocol.GlobalRequestTcpipForward

/** Exercise SFTP over the real session, channel window, writer, and rekey implementation. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.subsystem(ops: List<String>) = runTest {
    with(ConnectionBackpressureTest()) {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.autoDisconnectOnLastChannelClose = false
            server.observeChannel = ::effect
            val factory = SftpClientImplTest()
            lateinit var client: SftpClient
            val reads = mutableListOf<Deferred<SftpResult<ByteArray?>>>()
            for (op in ops) {
                when (op) {
                    "Start" -> {
                        val session = openSession(connection, server)
                        val request = backgroundScope.async { session.requestSubsystem("sftp") }
                        runCurrent()
                        server.sendChannelSuccess(0)
                        check(request.await())
                        val init = backgroundScope.async { SftpClientImpl.create(session, SftpPacketIO(session), backgroundScope) }
                        runCurrent()
                        val version = factory.packet(2, factory.versionPayloadWithExtensions(3))
                        // A version frame may straddle SSH data packets.
                        server.sendChannelData(0, version.copyOfRange(0, 2))
                        server.sendChannelData(0, version.copyOfRange(2, version.size))
                        client = (init.await() as SftpResult.Success).value
                    }

                    "Pair" -> for (id in 1..2) {
                        reads += backgroundScope.async { client.read(SftpFileHandle(byteArrayOf(id.toByte())), id.toLong(), 1) }
                    }

                    "First", "Second" -> {
                        val id = if (op == "First") 1 else 2
                        val data = factory.stringPayload(byteArrayOf(id.toByte()))
                        server.sendChannelData(0, factory.responsePacket(103, id, data))
                    }

                    "Rekey" -> server.initiateRekey()

                    "Cancel" -> reads.first().cancel()

                    "Remote" -> server.sendChannelClose(0)

                    "Stop" -> connection.close()

                    else -> error(op)
                }
                runCurrent()
                val results = reads.map {
                    when {
                        !it.isCompleted -> "Waiting"
                        it.isCancelled -> "Cancelled"
                        else -> it.getCompleted().outcome()
                    }
                }
                observe(true, client.protocolVersion, client.isOpen, server.rekeyCount.value, transport.closed.isCompleted, *results.toTypedArray())
            }
            client.close()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.capacity(ops: List<String>) = runTest {
    with(ConnectionBackpressureTest()) {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            val calls = mutableListOf<Deferred<Result<Int?>>>()
            fun submit() {
                val port = calls.size + 1
                calls += backgroundScope.async { runCatching { connection.sendTcpipForwardRequest("localhost", port) } }
            }
            for (op in ops) {
                when (op) {
                    "Fill" -> repeat(128) { submit() }
                    "Probe", "Retry" -> submit()
                    "Cancel" -> calls.first().cancel()
                    "Success" -> server.sendRequestSuccess()
                    "Failure" -> server.sendRequestFailure()
                    "Stop" -> connection.close()
                    else -> error(op)
                }
                runCurrent()
                while (true) {
                    val request = server.pollGlobalRequest() ?: break
                    val payload = request.requestSpecificFields() as GlobalRequestTcpipForward
                    effect("request" + payload.portToBind() + "." + request.wantReply())
                }
                val results = calls.map {
                    when {
                        !it.isCompleted -> "Waiting"
                        it.isCancelled -> "Cancelled"
                        it.getCompleted().isFailure -> "Failed"
                        else -> it.getCompleted().getOrThrow()?.let { port -> "Port$port" } ?: "Refused"
                    }
                }
                observe(true, transport.closed.isCompleted, *results.toTypedArray())
            }
        }
    }
}
