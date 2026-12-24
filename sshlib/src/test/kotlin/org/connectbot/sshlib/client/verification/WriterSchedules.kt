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
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.client.PacketWriter
import org.connectbot.sshlib.transport.ByteArrayTransport
import org.connectbot.sshlib.transport.PacketIO
import org.connectbot.sshlib.transport.SshProtocolTraceSink
import org.connectbot.sshlib.transport.Transport
import org.connectbot.sshlib.transport.TransportException

private class PacketEvents(private val history: History) : SshProtocolTraceSink {
    private var next = 0
    override fun nextId() = ++next
    override fun requestId(token: Any) = error("Unexpected request")
    override fun record(kind: String, id: Int, value: Int) = history.effect("$kind$id")
}

private val slots = PacketWriter::class.java.getDeclaredField("slots").apply { isAccessible = true }

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.writer(ops: List<String>) = runTest {
    val keys = CompletableDeferred<Unit>()
    val batch = CompletableDeferred<Unit>()
    val transport = object : Transport by ByteArrayTransport() {
        var writes = 0
        override suspend fun write(data: ByteArray) {
            val reader = PacketIO(ByteArrayTransport(data))
            val first = writes++ == 0
            repeat(if (first) 1 else 2) {
                effect("wire" + reader.readPacket()._raw_body().single())
            }
            if (first) keys.await() else batch.await()
        }
    }
    val writer = PacketWriter(
        backgroundScope,
        StandardTestDispatcher(testScheduler),
        PacketIO(transport),
        { effect("failure") },
        capacity = 2,
    )
    writer.trace = PacketEvents(this@writer)
    val callers = mutableMapOf<Int, Deferred<String>>()
    fun submit(id: Int) {
        callers[id] = backgroundScope.async {
            try {
                writer.writePacket(
                    if (id == 3) 21 else 94,
                    byteArrayOf(id.toByte()),
                    beforeWrite = { effect("before$id") },
                    afterWrite = {
                        effect("after$id")
                        if (id == 3) writer.completeKex()
                    },
                    discard = { effect("discard$id") },
                )
                "Done"
            } catch (_: TransportException) {
                "Failed"
            }
        }
    }

    fun outcome(id: Int): String {
        val caller = callers[id] ?: return "Idle"
        return when {
            caller.isCancelled -> "Cancelled"
            caller.isCompleted -> caller.getCompleted()
            else -> "Waiting"
        }
    }
    for (op in ops) {
        when (op) {
            "Hold" -> writer.beginKex()

            "Queue" -> {
                submit(1)
                submit(2)
            }

            "Control" -> submit(3)

            "Keys" -> keys.complete(Unit)

            "BrokenKeys" -> keys.completeExceptionally(TransportException("Control failed"))

            "Return" -> batch.complete(Unit)

            "Fault" -> batch.completeExceptionally(TransportException("Batch failed"))

            "Cancel" -> callers.getValue(1).cancel()

            "Stop" -> writer.close()

            else -> error(op)
        }
        runCurrent()
        observe(true, outcome(1), outcome(2), outcome(3), (slots.get(writer) as Semaphore).availablePermits)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.sustained(ops: List<String>) = runTest {
    var round = 0
    var fast = 0
    var slow = 0
    val transport = object : Transport by ByteArrayTransport() {
        override suspend fun write(data: ByteArray) {
            val token = PacketIO(ByteArrayTransport(data)).readPacket()._raw_body().single().toInt()
            val source = when (token) {
                1 -> "fast"
                2 -> "slow"
                3 -> "control"
                else -> error("Unknown packet $token")
            }
            effect("$source$round")
        }
    }
    val writer = PacketWriter(backgroundScope, StandardTestDispatcher(testScheduler), PacketIO(transport), { throw it }, capacity = 2)
    for (op in ops) {
        when (op) {
            "Gate" -> {
                round++
                writer.beginKex()
            }

            "Fast", "FastAgain" -> backgroundScope.async {
                writer.writePacket(94, byteArrayOf(1))
                fast++
            }

            "Slow", "SlowAgain" -> backgroundScope.async {
                writer.writePacket(95, byteArrayOf(2))
                slow++
            }

            "Release", "ReleaseAgain" -> backgroundScope.async {
                writer.writePacket(21, byteArrayOf(3), afterWrite = writer::completeKex)
            }

            "Stop" -> writer.close()

            else -> error(op)
        }
        runCurrent()
        observe(true, fast, slow)
    }
}

/** The transport has a result, but the writer has yet to observe it and publish receipts. */
internal fun History.writerTasks(ops: List<String>) = runChoices { scheduler ->
    val returned = CompletableDeferred<Unit>()
    val transport = object : Transport by ByteArrayTransport() {
        override suspend fun write(data: ByteArray) {
            val reader = PacketIO(ByteArrayTransport(data))
            repeat(2) { effect("wire" + reader.readPacket()._raw_body().single()) }
            returned.await()
        }
    }
    val writer = PacketWriter(
        CoroutineScope(coroutineContext + CoroutineName("Writer")),
        scheduler,
        PacketIO(transport),
        { effect("failure") },
        capacity = 2,
    )
    writer.trace = PacketEvents(this@writerTasks)
    val callers = listOf("A", "B").mapIndexed { index, name ->
        val id = index + 1
        async(scheduler + CoroutineName(name), start = CoroutineStart.UNDISPATCHED) {
            try {
                writer.writePacket(
                    94,
                    byteArrayOf(id.toByte()),
                    beforeWrite = { effect("before$id") },
                    afterWrite = { effect("after$id") },
                    discard = { effect("discard$id") },
                )
                "Done"
            } catch (_: TransportException) {
                "Failed"
            }
        }
    }
    scheduler.step("Writer")
    launch(scheduler + CoroutineName("Close")) { writer.close() }
    launch(scheduler + CoroutineName("Cancel")) { callers.first().cancel() }
    for (op in ops) {
        when (op) {
            "Released" -> returned.complete(Unit)
            "Fault" -> returned.completeExceptionally(TransportException("Batch failed"))
            else -> scheduler.step(op.removePrefix("Resume"))
        }
        observe(true, scheduler.names(), callers[0].outcome(), callers[1].outcome(), (slots.get(writer) as Semaphore).availablePermits)
    }
}
