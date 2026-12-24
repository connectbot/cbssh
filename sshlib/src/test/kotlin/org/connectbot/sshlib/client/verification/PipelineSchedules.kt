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
import org.connectbot.sshlib.client.ConnectionBackpressureTest
import org.connectbot.sshlib.protocol.GlobalRequestTcpipForward
import org.connectbot.sshlib.transport.SshProtocolTraceSink

private class PipelineTrace(private val history: History) : SshProtocolTraceSink {
    private var next = 0
    private val packets = mutableMapOf<Int, Int>()
    val slots = mutableListOf<Deferred<*>>()
    override fun nextId() = ++next
    override fun requestId(token: Any): Int {
        if (token !in slots) slots += token as Deferred<*>
        return slots.indexOf(token) + 1
    }

    override fun record(kind: String, id: Int, value: Int) {
        if (kind == "Enqueued" && value == 80) packets[id] = packets.size + 1
        when (kind) {
            "Enqueued", "Write", "Written", "Receipt", "Failed" -> packets[id]?.let { history.effect("$kind$it") }

            "InboundKeys", "OutboundKeys" -> history.effect(kind)

            "Global" -> history.effect("register$id")

            "GlobalReply" -> history.effect("reply$id")

            "GlobalCancelled" -> history.effect("cancel$id")

            "Buffered" -> history.effect("buffer$value")

            "Dispatch" -> when (value) {
                20 -> history.effect("rekey")
                81, 82 -> history.effect("dispatch$value")
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.pipeline(ops: List<String>) = runTest {
    with(ConnectionBackpressureTest()) {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            val trace = PipelineTrace(this@pipeline)
            connection.protocolTrace = trace
            val gate = transport.pauseNextWrite(afterDelivery = true)
            fun request(port: Int) = backgroundScope.async {
                runCatching { connection.sendTcpipForwardRequest("localhost", port) }
            }
            fun slot(index: Int): String {
                val result = trace.slots[index]
                return when {
                    !result.isCompleted -> "Waiting"
                    result.isCancelled -> "Failed"
                    result.getCompleted() == null -> "Failure"
                    else -> "Success"
                }
            }
            fun caller(job: Deferred<Result<Int?>>) = when {
                !job.isCompleted -> "Waiting"
                job.isCancelled -> "Cancelled"
                job.getCompleted().isFailure -> "Failed"
                else -> job.getCompleted().getOrThrow()?.let { "Port$it" } ?: "Refused"
            }
            fun drain() {
                while (true) {
                    val packet = server.pollGlobalRequest() ?: break
                    check(packet.wantReply() == 1)
                    val forward = packet.requestSpecificFields() as GlobalRequestTcpipForward
                    effect("peer" + forward.portToBind())
                }
            }
            lateinit var first: Deferred<Result<Int?>>
            lateinit var second: Deferred<Result<Int?>>
            for (op in ops) {
                when (op) {
                    "Pair" -> {
                        first = request(2222)
                        runCurrent()
                        check(gate.entered.isCompleted)
                        drain()
                        second = request(2223)
                    }

                    "Freeze" -> server.initiateRekey()

                    "Cancel" -> first.cancel()

                    "First" -> server.sendRequestSuccess()

                    "Second" -> server.sendRequestFailure()

                    "Resume" -> gate.release.complete(Unit)

                    "Stop" -> connection.close()

                    else -> error(op)
                }
                runCurrent()
                drain()
                observe(true, slot(0), slot(1), caller(first), caller(second), transport.closed.isCompleted, server.rekeyCount.value)
            }
        }
    }
}
