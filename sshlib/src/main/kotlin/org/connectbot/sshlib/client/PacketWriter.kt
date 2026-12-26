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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.protocol.DeferredIo
import org.connectbot.sshlib.transport.PacketIO
import org.connectbot.sshlib.transport.SshProtocolTraceSink
import org.connectbot.sshlib.transport.TransportException
import kotlin.coroutines.ContinuationInterceptor

// The verification task enables this only in its private compiler output.
// Keep all snapshot construction inside the guard, including lambdas.
internal const val VERIFY_TRANSITIONS = false

internal interface GlobalObserver {
    fun registered(request: Deferred<*>, payload: ByteArray, pending: Collection<Deferred<*>>)
    fun bind(payload: ByteArray, packet: Int)
    fun sending(packet: Int)
    fun cancelled(request: Deferred<*>)
    fun received(request: Deferred<*>)
    fun replied(request: Deferred<*>)
    fun shutdown()
}

internal interface WriterObserver {
    fun watch(pending: () -> List<Int>, active: () -> List<Int>, depth: () -> Int, permits: () -> Int, closed: () -> Boolean)
    fun admitted(payload: ByteArray)
    fun enqueued(payload: ByteArray, id: Int, receipt: Deferred<Unit>)
    fun transition(action: String, id: Int = 0)
}

/** Ordered outbound effects. All queue/gate operations run on [dispatcher]; only this worker writes packets. */
internal class PacketWriter(
    scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val packetIO: PacketIO,
    private val onFailure: suspend (Throwable) -> Unit,
    capacity: Int = 64,
) {
    internal var trace: SshProtocolTraceSink? = null

    private data class Write(
        val type: Int,
        val payload: ByteArray,
        val before: () -> Unit,
        val after: () -> Unit,
        val completion: CompletableDeferred<Unit>,
        val permits: Semaphore,
        val discard: () -> Unit,
        val id: Int,
    )
    private val pending = ArrayDeque<Write>()
    private val slots = Semaphore(capacity)

    // KEX and disconnect must still be admitted when ordinary traffic fills its queue.
    private val controlSlots = Semaphore(32)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var keyExchanges = 0
    private var closed: Throwable? = null
    private val worker = scope.launch(dispatcher) {
        val active = ArrayDeque<Write>()
        if (VERIFY_TRANSITIONS) {
            (trace as? WriterObserver)?.watch(
                { pending.map { it.id } },
                { active.map { it.id } },
                { keyExchanges },
                { slots.availablePermits },
                { closed != null },
            )
        }
        try {
            for (ignored in wake) {
                while (true) {
                    val next = pending.firstOrNull { eligible(keyExchanges, it.type) } ?: break
                    pending.remove(next)
                    active.addLast(next)
                    var bytes = next.payload.size
                    if (canStartBatch(keyExchanges, next.type)) {
                        while (true) {
                            val following = pending.firstOrNull() ?: break
                            if (!canAppendBatch(active.size, following.type, bytes, following.payload.size)) break
                            pending.removeFirst()
                            active.addLast(following)
                            bytes += following.payload.size
                        }
                    }
                    if (VERIFY_TRANSITIONS) (trace as? WriterObserver)?.transition("Select")
                    active.forEach { it.before() }
                    trace?.let { sink ->
                        active.forEach { sink.record("Write", it.id, it.type) }
                        if (VERIFY_TRANSITIONS) active.forEach { (sink as? GlobalObserver)?.sending(it.id) }
                    }
                    if (active.size == 1) {
                        packetIO.writePacket(next.type, next.payload)
                    } else {
                        packetIO.writePackets(active.map { it.type to it.payload })
                    }
                    trace?.let { sink ->
                        active.forEach { sink.record("Written", it.id, it.type) }
                    }
                    if (VERIFY_TRANSITIONS) (trace as? WriterObserver)?.transition("Write")
                    currentCoroutineContext().ensureActive()
                    while (active.isNotEmpty()) {
                        val completed = active.first()
                        completed.after()
                        completed.completion.complete(Unit)
                        trace?.record("Receipt", completed.id)
                        completed.permits.release()
                        active.removeFirst()
                        if (VERIFY_TRANSITIONS) (trace as? WriterObserver)?.transition("Receipt", completed.id)
                    }
                }
            }
        } catch (failure: Throwable) {
            val unexpected = closed == null
            val cause = closed ?: if (failure is CancellationException) TransportException("Packet writer stopped", failure) else failure
            closed = cause
            active.forEach {
                it.discard()
                it.completion.completeExceptionally(cause)
                trace?.record("Failed", it.id)
                it.permits.release()
            }
            active.clear()
            failPending(cause)
            if (VERIFY_TRANSITIONS) (trace as? WriterObserver)?.transition("Shutdown")
            if (unexpected) onFailure(cause)
        }
    }

    fun beginKex() {
        check(keyExchanges < Int.MAX_VALUE)
        keyExchanges++
        if (VERIFY_TRANSITIONS) (trace as? WriterObserver)?.transition("Hold")
    }

    private fun releaseGate() {
        check(keyExchanges > 0)
        keyExchanges--
    }

    fun completeKex() {
        releaseGate()
        if (VERIFY_TRANSITIONS) (trace as? WriterObserver)?.transition("Release")
        wake.trySend(Unit)
    }

    suspend fun writePacket(type: Int, payload: ByteArray = byteArrayOf(), beforeWrite: () -> Unit = {}, afterWrite: () -> Unit = {}, discard: () -> Unit = {}) {
        submitPacket(type, payload, beforeWrite, afterWrite, discard, copyPayload = true)
    }

    /** Disconnect also needs the receipt to finish the write before closing the transport. */
    suspend fun writePacketWithReceipt(type: Int, payload: ByteArray): Deferred<Unit> {
        val receipt = CompletableDeferred<Unit>()
        submitPacket(type, payload, {}, {}, {}, copyPayload = true, requestedReceipt = receipt)
        return receipt
    }

    /** Transfer an exclusively owned serialized buffer. The caller must never access it again. */
    suspend fun writeOwnedPacket(type: Int, payload: ByteArray) {
        submitPacket(type, payload, {}, {}, {}, copyPayload = false)
    }

    private suspend fun submitPacket(
        type: Int,
        payload: ByteArray,
        beforeWrite: () -> Unit,
        afterWrite: () -> Unit,
        discard: () -> Unit,
        copyPayload: Boolean,
        requestedReceipt: CompletableDeferred<Unit>? = null,
    ) {
        val batch = currentCoroutineContext()[DeferredIo]
        val permits = if (eligible(1, type)) controlSlots else slots

        fun enqueueAdmitted(): Deferred<Unit> {
            val receipt = requestedReceipt ?: CompletableDeferred<Unit>()
            val failure = closed
            if (failure != null) {
                receipt.completeExceptionally(failure)
                discard()
                permits.release()
                return receipt
            }
            val id = trace?.nextId() ?: 0
            val bytes = if (copyPayload) payload.copyOf() else payload
            enqueue(Write(type, bytes, beforeWrite, afterWrite, receipt, permits, discard, id), payload)
            return receipt
        }

        if (batch == null) {
            permits.acquire()
            if (VERIFY_TRANSITIONS) (trace as? WriterObserver)?.admitted(payload)
            // Acquiring the permit is admission. Cancellation after admission cannot retract
            // a packet whose peer may already have seen it.
            val receipt = withContext(dispatcher + NonCancellable) { enqueueAdmitted() }
            receipt.await()
            return
        }

        // The protocol owner must never wait for queue capacity or transport I/O.
        val receipt = onWriterDispatcher {
            if (!permits.tryAcquire()) failAdmission(discard)
            if (VERIFY_TRANSITIONS) (trace as? WriterObserver)?.admitted(payload)
            enqueueAdmitted()
        }
        batch.add(receipt)
    }

    private suspend inline fun onWriterDispatcher(crossinline admit: suspend () -> Deferred<Unit>): Deferred<Unit> {
        // On the writer dispatcher, successful admission and enqueue cannot be split by cancellation.
        if (currentCoroutineContext()[ContinuationInterceptor] === dispatcher) return admit()
        return withContext(dispatcher + NonCancellable) { admit() }
    }

    private suspend fun failAdmission(discard: () -> Unit): Nothing = withContext(NonCancellable) {
        trace?.record("Exhausted")
        val failure = TransportException("Outbound protocol queue exhausted")
        discard()
        onFailure(failure)
        throw failure
    }

    private fun enqueue(write: Write, payload: ByteArray) {
        pending.addLast(write)
        if (VERIFY_TRANSITIONS) (trace as? WriterObserver)?.enqueued(payload, write.id, write.completion)
        if (VERIFY_TRANSITIONS) (trace as? GlobalObserver)?.bind(payload, write.id)
        trace?.record("Enqueued", write.id, write.type)
        wake.trySend(Unit)
    }

    /** Closing is independent of a blocked transport write. */
    suspend fun close(cause: Throwable = TransportException("Transport closed")) = withContext(dispatcher) {
        closed = cause
        failPending(cause)
        worker.cancel()
        wake.close()
    }

    private fun failPending(cause: Throwable) {
        while (pending.isNotEmpty()) {
            val write = pending.removeFirst()
            write.discard()
            write.completion.completeExceptionally(cause)
            trace?.record("Failed", write.id)
            write.permits.release()
        }
    }
}

// Ordinary traffic resumes only after every overlapping exchange has released
// its gate. Testing with a held gate also identifies the reserved control class.
private fun eligible(gates: Int, type: Int): Boolean = gates == 0 || type in 1..4 || type in 7..49

private fun canStartBatch(gates: Int, type: Int): Boolean = gates == 0 && type == 94

private fun canAppendBatch(count: Int, type: Int, bytes: Int, next: Int): Boolean = count < 8 && type == 94 && next <= 256 * 1024 - bytes
