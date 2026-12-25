/*
 * ConnectBot SSH Library
 * Copyright 2025-2026 Kenny Root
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
import org.connectbot.sshlib.transport.SshProtocolTraceSink
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.state.finalState
import ru.nsk.kstatemachine.state.initialState
import ru.nsk.kstatemachine.state.transition
import ru.nsk.kstatemachine.statemachine.ProcessingResult
import ru.nsk.kstatemachine.statemachine.createStdLibStateMachine
import ru.nsk.kstatemachine.statemachine.throwingPendingEventHandler
import ru.nsk.kstatemachine.transition.onTriggered

/**
 * RFC 4254 section 4. Replies have no request ID. The protocol owner registers
 * a slot before enqueue. The writer selects a FIFO prefix. Incoming replies
 * claim a prefix of those selections before any rekey buffering. Dispatch
 * consumes the claim and its slot together. Cancelling a waiter never
 * retracts a request or cancels its independent deferred.
 */
internal class GlobalRequestStateMachine {
    private class Register(val request: CompletableDeferred<ByteArray?>, val payload: ByteArray) : Event
    private class Success(val payload: ByteArray) : Event
    private object Failure : Event
    private class Disconnect(val cause: Throwable) : Event

    private val pending = ArrayDeque<CompletableDeferred<ByteArray?>>()

    // The protocol owner and the writer share a serial dispatcher. Neither
    // transition below suspends or runs a callback while changing the prefix.
    private var selected = 0
    private var received = 0
    private val hasReply: Boolean get() = received > 0
    var trace: SshProtocolTraceSink? = null
    val hasCapacity: Boolean get() = pending.size < 128

    private val machine = createStdLibStateMachine {
        pendingEventHandler = throwingPendingEventHandler()
        val closed = finalState("Closed")
        initialState("Active") {
            transition<Register>("RegisterGlobalRequest") {
                guard = { hasCapacity }
            }.onTriggered {
                val request = it.event.request
                pending.addLast(request)
                trace?.let { sink -> sink.record("Global", sink.requestId(request)) }
                if (VERIFY_TRANSITIONS) (trace as? GlobalObserver)?.registered(request, it.event.payload, pending)
            }
            transition<Success>("CompleteGlobalRequestSuccess") {
                guard = { hasReply }
            }.onTriggered { completeHead(it.event.payload) }
            transition<Failure>("CompleteGlobalRequestFailure") {
                guard = { hasReply }
            }.onTriggered { completeHead(null) }
            transition<Disconnect>("FailPendingGlobalRequests") {
                targetState = closed
            }.onTriggered { transition ->
                pending.forEach { it.completeExceptionally(transition.event.cause) }
                pending.clear()
                selected = 0
                received = 0
                if (VERIFY_TRANSITIONS) (trace as? GlobalObserver)?.shutdown()
            }
        }
    }

    /** Called immediately before starting the packet write, not on receipt. */
    fun writing(request: CompletableDeferred<ByteArray?>): Boolean {
        if (selected >= pending.size || pending[selected] !== request) return false
        selected++
        return true
    }

    /** Called once at the first owner observation, including buffered replies. */
    fun receiveReply(): Boolean {
        if (received >= selected) return false
        received++
        if (VERIFY_TRANSITIONS) (trace as? GlobalObserver)?.received(pending[received - 1])
        return true
    }

    private fun settle(result: ByteArray?): CompletableDeferred<ByteArray?> {
        received--
        selected--
        val request = pending.removeFirst()
        request.complete(result)
        return request
    }

    private fun completeHead(result: ByteArray?) {
        val request = settle(result)
        if (VERIFY_TRANSITIONS) (trace as? GlobalObserver)?.replied(request)
        trace?.let { it.record("GlobalReply", it.requestId(request)) }
    }

    suspend fun register(request: CompletableDeferred<ByteArray?>, payload: ByteArray): Boolean = process(Register(request, payload))
    suspend fun success(payload: ByteArray): Boolean = process(Success(payload))
    suspend fun failure(): Boolean = process(Failure)
    suspend fun disconnect(cause: Throwable): Boolean = process(Disconnect(cause))

    private suspend fun process(event: Event): Boolean = machine.processEvent(event) == ProcessingResult.PROCESSED
}
