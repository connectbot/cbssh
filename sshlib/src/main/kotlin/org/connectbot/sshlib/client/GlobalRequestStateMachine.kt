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
 * the slot in the same operation as the write, and only a reply or teardown
 * consumes it. Cancelling a waiter never cancels its independent deferred.
 */
internal class GlobalRequestStateMachine {
    private class Register(val request: CompletableDeferred<ByteArray?>, val payload: ByteArray) : Event
    private class Success(val payload: ByteArray) : Event
    private object Failure : Event
    private class Disconnect(val cause: Throwable) : Event

    private val pending = ArrayDeque<CompletableDeferred<ByteArray?>>()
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
                guard = { pending.isNotEmpty() }
            }.onTriggered { completeHead(it.event.payload) }
            transition<Failure>("CompleteGlobalRequestFailure") {
                guard = { pending.isNotEmpty() }
            }.onTriggered { completeHead(null) }
            transition<Disconnect>("FailPendingGlobalRequests") {
                targetState = closed
            }.onTriggered { transition ->
                pending.forEach { it.completeExceptionally(transition.event.cause) }
                pending.clear()
                if (VERIFY_TRANSITIONS) (trace as? GlobalObserver)?.shutdown()
            }
        }
    }

    private fun completeHead(result: ByteArray?) {
        val request = pending.removeFirst()
        request.complete(result)
        if (VERIFY_TRANSITIONS) (trace as? GlobalObserver)?.replied(request)
        trace?.let { it.record("GlobalReply", it.requestId(request)) }
    }

    suspend fun register(request: CompletableDeferred<ByteArray?>, payload: ByteArray): Boolean = process(Register(request, payload))
    suspend fun success(payload: ByteArray): Boolean = process(Success(payload))
    suspend fun failure(): Boolean = process(Failure)
    suspend fun disconnect(cause: Throwable): Boolean = process(Disconnect(cause))

    private suspend fun process(event: Event): Boolean = machine.processEvent(event) == ProcessingResult.PROCESSED
}
