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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.client.GlobalRequestStateMachine
import org.connectbot.sshlib.client.ProtocolExecutor
import org.connectbot.sshlib.client.sftp.SftpPacketTransport
import org.connectbot.sshlib.client.sftp.SftpRawPacket
import org.connectbot.sshlib.client.sftp.readyDispatcher
import org.connectbot.sshlib.protocol.DeferredIo
import org.connectbot.sshlib.protocol.SshChannelAcceptedTransition
import org.connectbot.sshlib.protocol.SshChannelState
import org.connectbot.sshlib.protocol.SshChannelStateMachine
import org.connectbot.sshlib.transport.TransportException
import java.nio.ByteBuffer
import kotlin.coroutines.CoroutineContext

/**
 * One instruction consumes one actual Runnable, including resumptions after suspension.
 * Reject unavailable choices, a second outstanding task for the same coroutine, and
 * forgotten work. Nothing runs on a wall-clock scheduler.
 */
internal class Choices : CoroutineDispatcher() {
    private val ready = mutableMapOf<String, Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        val name = checkNotNull(context[CoroutineName]).name
        check(ready.put(name, block) == null) { "Two runnable continuations for $name" }
    }

    fun step(name: String) {
        checkNotNull(ready.remove(name)) { "Cannot run $name with ${ready.keys} ready" }.run()
    }

    fun names(): String = ready.keys.sorted().joinToString("+").ifEmpty { "-" }

    fun finished() = check(ready.isEmpty()) { "Unscheduled continuations ${ready.keys}" }

    fun drainCancelled() {
        while (ready.isNotEmpty()) step(ready.keys.first())
    }
}

internal fun runChoices(program: suspend CoroutineScope.(Choices) -> Unit) = runBlocking {
    val scheduler = Choices()
    try {
        program(scheduler)
        scheduler.finished()
        check(coroutineContext.job.children.none()) { "A suspended coroutine outlived its schedule" }
    } catch (failure: Throwable) {
        // Let cancellation continuations finish before rethrowing the failing
        // step. Otherwise runBlocking could wait for them until the JVM timeout.
        coroutineContext.cancelChildren()
        scheduler.drainCancelled()
        throw failure
    }
}

private fun Deferred<*>.status() = when {
    !isCompleted -> "Waiting"
    isCancelled -> "Cancelled"
    else -> "Done"
}

internal fun History.channelTasks(ops: List<String>) = runChoices { scheduler ->
    val machine = SshChannelStateMachine(SshChannelState.OPEN)
    val receipt = CompletableDeferred<Unit>()
    suspend fun record(event: SshChannelAcceptedTransition) {
        event.effects.map { it.name }.sorted().forEach(::effect)
    }
    val writer = async(scheduler + CoroutineName("Write"), start = CoroutineStart.UNDISPATCHED) {
        machine.sendData {
            record(it)
            checkNotNull(kotlinx.coroutines.currentCoroutineContext()[DeferredIo]).add(receipt)
        }.also { effect("sent$it") }
    }
    launch(scheduler + CoroutineName("End")) { effect("end" + machine.sendEof(::record)) }
    launch(scheduler + CoroutineName("Close")) { effect("close" + machine.receiveClose(::record)) }
    launch(scheduler + CoroutineName("Cancel")) { writer.cancel() }
    for (op in ops) {
        if (op == "Ready") receipt.complete(Unit) else scheduler.step(op)
        observe(true, scheduler.names(), machine.state, writer.status())
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.sftpTasks(ops: List<String>) = runChoices { scheduler ->
    val incoming = kotlinx.coroutines.channels.Channel<SftpRawPacket>(2)
    val receipts = List(2) { CompletableDeferred<SftpResult<Unit>>() }
    val io = object : SftpPacketTransport {
        override suspend fun readPacket() = SftpResult.Success(incoming.receive())
        override suspend fun writePacket(type: Int, payload: ByteArray) = error("unexpected write")
        override suspend fun queueRequest(type: Int, requestId: Int, payload: List<ByteArray>): Deferred<SftpResult<Unit>> {
            effect("request$requestId")
            return receipts[requestId - 1]
        }
    }
    val dispatcher = readyDispatcher(io)
    dispatcher.startReadLoop(CoroutineScope(coroutineContext + scheduler + CoroutineName("Reader")))
    scheduler.step("Reader")
    val jobs = listOf("A", "B").map { name ->
        async(scheduler + CoroutineName(name), start = CoroutineStart.UNDISPATCHED) {
            val result = dispatcher.request(5, byteArrayOf(), 0)
            val packet = (result as SftpResult.Success).value
            effect(name + packet.type + "." + packet.payload.toHexString())
        }
    }
    for (op in ops) {
        when (op) {
            "Ready", "Buffered" -> {
                for (id in 2 downTo 1) {
                    incoming.trySend(SftpRawPacket(103, ByteBuffer.allocate(5).putInt(id).put(id.toByte()).array())).getOrThrow()
                }
                if (op == "Buffered") {
                    scheduler.step("Reader")
                    launch(scheduler + CoroutineName("Cancel")) { jobs.first().cancel() }
                }
                receipts.forEach { it.complete(SftpResult.Success(Unit)) }
            }

            "Stop" -> {
                dispatcher.stop()
                scheduler.step("Reader")
            }

            else -> scheduler.step(op.removePrefix("Resume"))
        }
        observe(true, scheduler.names(), jobs[0].status(), jobs[1].status())
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun Deferred<String>.outcome(): String = if (isCompleted && !isCancelled) getCompleted() else status()

/** A cancelled caller must leave both FIFO slots intact, even after the next reply becomes runnable. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.globalTasks(ops: List<String>) = runChoices { scheduler ->
    val machine = GlobalRequestStateMachine()
    val stop = TransportException("closed")
    val slots = listOf(CompletableDeferred<ByteArray?>(), CompletableDeferred<ByteArray?>())
    fun value(data: ByteArray?) = data?.let { "Data" + it.toHexString() } ?: "Failure"
    fun slot(result: Deferred<ByteArray?>) = when {
        !result.isCompleted -> "Waiting"
        result.getCompletionExceptionOrNull() === stop -> "Closed"
        else -> value(result.getCompleted())
    }
    val callers = listOf("A", "B").mapIndexed { index, name ->
        val request = slots[index]
        effect("register$name" + machine.register(request, byteArrayOf(index.toByte())))
        check(machine.writing(request))
        async(scheduler + CoroutineName(name), start = CoroutineStart.UNDISPATCHED) {
            try {
                value(request.await())
            } catch (_: TransportException) {
                "Closed"
            }
        }
    }
    launch(scheduler + CoroutineName("Finish")) {
        effect("success" + (machine.receiveReply() && machine.success(byteArrayOf(42))))
        effect("failure" + (machine.receiveReply() && machine.failure()))
    }
    launch(scheduler + CoroutineName("Close")) { effect("disconnect" + machine.disconnect(stop)) }
    launch(scheduler + CoroutineName("Cancel")) { callers.first().cancel() }
    for (op in ops) {
        if (op != "Ready") scheduler.step(op)
        observe(true, scheduler.names(), slot(slots[0]), slot(slots[1]), callers[0].outcome(), callers[1].outcome())
    }
}

/** Distinguish buffered work from the first command already handed to a suspended receiver. */
internal fun History.ownerTasks(ops: List<String>) = runChoices { scheduler ->
    val executor = ProtocolExecutor(CoroutineScope(coroutineContext + CoroutineName("Owner")), scheduler)
    if (ops.first() == "Handed") scheduler.step("Owner")
    val callers = listOf("A", "B").map { name ->
        async(scheduler + CoroutineName(name), start = CoroutineStart.UNDISPATCHED) {
            try {
                executor.run(awaitWrites = false) { effect("run$name") }
                "Done"
            } catch (_: TransportException) {
                "Failed"
            }
        }
    }
    launch(scheduler + CoroutineName("Cancel")) { callers.first().cancel() }
    launch(scheduler + CoroutineName("Halt")) { executor.cancel() }
    for (op in ops) {
        if (op != "Buffered" && op != "Handed") scheduler.step(op.removePrefix("Resume"))
        observe(true, scheduler.names(), executor.isClosed, callers[0].outcome(), callers[1].outcome())
    }
}
