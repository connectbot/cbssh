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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.transport.ByteArrayTransport
import org.connectbot.sshlib.transport.PacketIO
import org.connectbot.sshlib.transport.SshProtocolTraceSink
import org.connectbot.sshlib.transport.Transport
import java.nio.file.Files
import java.nio.file.Path
import java.util.IdentityHashMap

// Only the verification child JVM loads the observation-enabled classes.
// Payload references are short-lived identity keys and never serialized.
private abstract class Recording : SshProtocolTraceSink {
    private var next = 0
    override fun nextId() = ++next
    override fun requestId(token: Any) = 0
    override fun record(kind: String, id: Int, value: Int) = Unit

    val rows = mutableListOf<String>()
    val completions = mutableMapOf<Int, Deferred<*>>()
    fun done() = completions.filterValues { it.isCompleted && !it.isCancelled }.keys.joinToString(",", "{", "}")
    fun failed() = completions.filterValues { it.isCancelled }.keys.joinToString(",", "{", "}")
    fun List<Int>.sequence() = joinToString(",", "<<", ">>")
}

private class WriterRecording :
    Recording(),
    WriterObserver {
    private val admissions = IdentityHashMap<ByteArray, Int>()
    private val packets = mutableMapOf<Int, Int>()
    private lateinit var snapshot: () -> String
    private val callers = mutableMapOf<Int, Deferred<*>>()

    fun track(payload: ByteArray, caller: Deferred<*>) {
        val token = callers.size + 1
        callers[token] = caller
        check(admissions.put(payload, token) == null)
    }

    override fun watch(pending: () -> List<Int>, active: () -> List<Int>, depth: () -> Int, permits: () -> Int, closed: () -> Boolean) {
        snapshot = {
            val queued = pending().map(packets::getValue).sequence()
            val batch = active().map(packets::getValue).sequence()
            "$queued,$batch,${done()},${failed()},${permits()},${depth()},${closed().toString().uppercase()}"
        }
    }

    override fun admitted(payload: ByteArray) {
        transition("Admit", admissions.getValue(payload))
    }

    override fun enqueued(payload: ByteArray, id: Int, receipt: Deferred<Unit>) {
        val token = checkNotNull(admissions.remove(payload))
        packets[id] = token
        completions[token] = receipt
        transition("Enqueue", token)
    }

    override fun transition(action: String, id: Int) {
        val token = if (action == "Receipt") packets.getValue(id) else id
        val cancelled = callers.filterValues { it.isCancelled }.keys.joinToString(",", "{", "}")
        rows += """<<"$action",$token,${snapshot()},$cancelled>>"""
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private class RequestRecording :
    Recording(),
    GlobalObserver {
    private val requests = IdentityHashMap<Deferred<*>, Int>()
    private val payloads = IdentityHashMap<ByteArray, Int>()
    private val packets = mutableMapOf<Int, Int>()
    private lateinit var queue: Collection<Deferred<*>>

    private var response: Int? = null

    override fun record(kind: String, id: Int, value: Int) {
        if (kind == "Dispatch" && value in 81..82) response = value
    }

    override fun registered(request: Deferred<*>, payload: ByteArray, pending: Collection<Deferred<*>>) {
        queue = pending
        val token = requests.size + 1
        requests[request] = token
        completions[token] = request
        payloads[payload] = token
        observe("Submit", token)
    }

    override fun bind(payload: ByteArray, packet: Int) {
        payloads.remove(payload)?.let { packets[packet] = it }
    }

    override fun sending(packet: Int) {
        packets[packet]?.let { observe("Send", it) }
    }

    override fun cancelled(request: Deferred<*>) = observe("Cancel", requests.getValue(request))
    override fun received(request: Deferred<*>) = observe("Receive", requests.getValue(request))
    override fun replied(request: Deferred<*>) {
        // The packet determines the expected effect. Inspect the deferred independently.
        val action = when (response) {
            81 -> "Success"
            82 -> "Failure"
            else -> error("Global completion outside a response")
        }
        response = null
        observe(action, requests.getValue(request))
    }
    override fun shutdown() = observe("Shutdown", 0)

    private fun observe(action: String, token: Int) {
        val pending = queue.map(requests::getValue).sequence()
        val successes = completions.filterValues {
            it.isCompleted && !it.isCancelled && it.getCompleted() != null
        }.keys.joinToString(",", "{", "}")
        rows += """<<"$action",$token,$pending,${done()},${failed()},$successes>>"""
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal object RefinementRecording {
    @JvmStatic
    fun main(args: Array<String>) {
        val (scenario, file) = args
        val recording = when (scenario) {
            "batch", "blocked" -> WriterRecording().also { exerciseWriter(it, scenario == "blocked") }

            "requests", "disconnect" -> RequestRecording().also {
                ConnectionBackpressureTest().exerciseGlobals(it, scenario == "disconnect")
            }

            else -> error("Unknown scenario $scenario")
        }
        check(recording.rows.isNotEmpty())
        Files.writeString(Path.of(file), recording.rows.joinToString(",\n"))
    }

    private fun exerciseWriter(recording: WriterRecording, blocked: Boolean) = runTest {
        val entered = CompletableDeferred<Unit>()
        val transport = object : Transport by ByteArrayTransport() {
            override suspend fun write(data: ByteArray) {
                entered.complete(Unit)
                if (blocked) kotlinx.coroutines.awaitCancellation()
            }
        }
        val writer = PacketWriter(backgroundScope, StandardTestDispatcher(testScheduler), PacketIO(transport), { throw it }, capacity = 2)
        writer.trace = recording
        runCurrent()
        writer.beginKex()
        val one = byteArrayOf(1)
        val two = byteArrayOf(2)
        val first = backgroundScope.async { writer.writePacket(94, one) }
        val second = backgroundScope.async { runCatching { writer.writePacket(94, two) } }
        recording.track(one, first)
        recording.track(two, second)
        runCurrent()
        first.cancelAndJoin()
        if (first.isCancelled) recording.transition("Cancel", 1)
        writer.completeKex()
        entered.await()
        if (!blocked) check(second.await().isSuccess)
        writer.close()
        runCurrent()
        second.await()
    }
}
