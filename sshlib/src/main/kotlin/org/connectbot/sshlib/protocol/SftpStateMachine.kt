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

package org.connectbot.sshlib.protocol

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.metainfo.MetaInfo
import ru.nsk.kstatemachine.state.IState
import ru.nsk.kstatemachine.state.State
import ru.nsk.kstatemachine.state.finalState
import ru.nsk.kstatemachine.state.initialState
import ru.nsk.kstatemachine.state.onEntry
import ru.nsk.kstatemachine.state.state
import ru.nsk.kstatemachine.state.transition
import ru.nsk.kstatemachine.statemachine.ProcessingResult
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.statemachine.createStdLibStateMachine
import ru.nsk.kstatemachine.transition.UnitGuardedTransitionBuilder
import ru.nsk.kstatemachine.transition.onTriggered

/**
 * Protocol lifecycle states for an SFTP session (draft-ietf-secsh-filexfer-02).
 */
internal enum class SftpState {
    UNINITIALIZED,
    WAIT_VERSION,
    READY,
    CLOSED,
}

/**
 * Lifecycle states for individual SFTP file/directory handles.
 */
internal enum class SftpHandleState {
    Unallocated,
    PendingFile,
    PendingDir,
    OpenFile,
    OpenDir,
    Closed,
}

internal enum class SftpEffect {
    SEND_INIT,
    RECEIVE_VERSION,
    SEND_OPEN_FILE,
    SEND_OPEN_DIR,
    SEND_READ,
    SEND_WRITE,
    SEND_READDIR,
    SEND_CLOSE_HANDLE,
    SEND_REQUEST,
    DELIVER_HANDLE,
    DELIVER_DATA,
    DELIVER_NAME,
    DELIVER_ATTRS,
    DELIVER_STATUS,
    DISCONNECT_SFTP,
}

internal enum class SftpEventId(val tlaName: String) {
    SEND_INIT("SendInit"),
    RECEIVE_VERSION("ReceiveVersion"),
    OPEN_FILE("OpenFile"),
    OPEN_DIR("OpenDir"),
    READ_FILE("ReadFile"),
    WRITE_FILE("WriteFile"),
    READ_DIR("ReadDir"),
    CLOSE_HANDLE("CloseHandle"),
    REQUEST("Request"),
    REQUEST_NAME("RequestName"),
    REQUEST_STATUS("RequestStatus"),
    RECEIVE_HANDLE("ReceiveHandle"),
    RECEIVE_DATA("ReceiveData"),
    RECEIVE_NAME("ReceiveName"),
    RECEIVE_ATTRS("ReceiveAttrs"),
    RECEIVE_STATUS("ReceiveStatus"),
    DISCONNECT("Disconnect"),
}

internal enum class SftpEventOrigin {
    LOCAL_COMMAND,
    PARSED_PACKET,
    CONNECTION_CONTROL,
}

internal enum class SftpTransitionId {
    SEND_INIT_UNINITIALIZED,
    RECEIVE_VERSION_WAIT_VERSION,
    OPEN_FILE_READY,
    OPEN_DIR_READY,
    READ_FILE_READY,
    WRITE_FILE_READY,
    READ_DIR_READY,
    CLOSE_HANDLE_READY,
    REQUEST_READY,
    REQUEST_NAME_READY,
    REQUEST_STATUS_READY,
    RECEIVE_HANDLE_READY,
    RECEIVE_DATA_READY,
    RECEIVE_NAME_READY,
    RECEIVE_ATTRS_READY,
    RECEIVE_STATUS_READY,
    DISCONNECT_UNINITIALIZED,
    DISCONNECT_WAIT_VERSION,
    DISCONNECT_READY,
}

internal enum class SftpPendingRequest(val tlaName: String) {
    OPEN("PendingOpen"),
    READ("PendingRead"),
    WRITE("PendingWrite"),
    NAME("PendingName"),
    STATUS("PendingStatus"),
    CLOSE("PendingClose"),
    REQUEST("PendingRequest"),
}

/**
 * A single-use response slot. The dispatcher owns the ID-to-slot table.
 * The state machine admits the request and checks the kind of that exact
 * slot before accepting a reply, including out-of-order status replies.
 */
internal open class SftpRequest {
    var kind: SftpPendingRequest? = null

    /** STATUS has no specific expected kind but still requires a live slot. */
    fun accepts(expected: SftpPendingRequest?): Boolean {
        val pending = kind ?: return false
        return expected == null || pending == expected
    }
}

internal data class SftpTransitionMeta(
    val id: SftpTransitionId,
    val eventId: SftpEventId,
    val source: SftpState,
    val target: SftpState,
    val effects: Set<SftpEffect>,
    val origin: SftpEventOrigin,
    val requiresReadySession: Boolean,
    val expectsPending: SftpPendingRequest? = null,
) : MetaInfo

internal data class SftpFormalTransition(
    val id: SftpTransitionId,
    val eventId: SftpEventId,
    val source: SftpState,
    val target: SftpState,
    val effects: Set<SftpEffect>,
    val origin: SftpEventOrigin,
    val requiresReadySession: Boolean,
    val expectsPending: SftpPendingRequest? = null,
)

internal data class SftpFormalModel(
    val states: Set<SftpState>,
    val transitions: List<SftpFormalTransition>,
)

/**
 * Source of truth for SFTP Client State Machine.
 */
internal class SftpStateMachine {
    private sealed class SftpEvent(
        val id: SftpEventId,
        val effects: Set<SftpEffect>,
        val origin: SftpEventOrigin,
        val action: (() -> Unit)? = null,
        val requiresReadySession: Boolean = true,
    ) : Event {
        object SendInit :
            SftpEvent(
                SftpEventId.SEND_INIT,
                setOf(SftpEffect.SEND_INIT),
                SftpEventOrigin.LOCAL_COMMAND,
                requiresReadySession = false,
            )

        object ReceiveVersion :
            SftpEvent(
                SftpEventId.RECEIVE_VERSION,
                setOf(SftpEffect.RECEIVE_VERSION),
                SftpEventOrigin.PARSED_PACKET,
                requiresReadySession = false,
            )

        class OpenFile(action: () -> Unit) :
            SftpEvent(
                SftpEventId.OPEN_FILE,
                setOf(SftpEffect.SEND_OPEN_FILE),
                SftpEventOrigin.LOCAL_COMMAND,
                action,
            )

        class OpenDir(action: () -> Unit) :
            SftpEvent(
                SftpEventId.OPEN_DIR,
                setOf(SftpEffect.SEND_OPEN_DIR),
                SftpEventOrigin.LOCAL_COMMAND,
                action,
            )

        class ReadFile(action: () -> Unit) :
            SftpEvent(
                SftpEventId.READ_FILE,
                setOf(SftpEffect.SEND_READ),
                SftpEventOrigin.LOCAL_COMMAND,
                action,
            )

        class WriteFile(action: () -> Unit) :
            SftpEvent(
                SftpEventId.WRITE_FILE,
                setOf(SftpEffect.SEND_WRITE),
                SftpEventOrigin.LOCAL_COMMAND,
                action,
            )

        class ReadDir(action: () -> Unit) :
            SftpEvent(
                SftpEventId.READ_DIR,
                setOf(SftpEffect.SEND_READDIR),
                SftpEventOrigin.LOCAL_COMMAND,
                action,
            )

        class CloseHandle(action: () -> Unit) :
            SftpEvent(
                SftpEventId.CLOSE_HANDLE,
                setOf(SftpEffect.SEND_CLOSE_HANDLE),
                SftpEventOrigin.LOCAL_COMMAND,
                action,
            )

        class Request(action: () -> Unit) :
            SftpEvent(
                SftpEventId.REQUEST,
                setOf(SftpEffect.SEND_REQUEST),
                SftpEventOrigin.LOCAL_COMMAND,
                action,
            )

        class RequestName(action: () -> Unit) :
            SftpEvent(
                SftpEventId.REQUEST_NAME,
                setOf(SftpEffect.SEND_REQUEST),
                SftpEventOrigin.LOCAL_COMMAND,
                action,
            )

        class RequestStatus(action: () -> Unit) :
            SftpEvent(
                SftpEventId.REQUEST_STATUS,
                setOf(SftpEffect.SEND_REQUEST),
                SftpEventOrigin.LOCAL_COMMAND,
                action,
            )

        object ReceiveHandle :
            SftpEvent(
                SftpEventId.RECEIVE_HANDLE,
                setOf(SftpEffect.DELIVER_HANDLE),
                SftpEventOrigin.PARSED_PACKET,
            )

        object ReceiveData :
            SftpEvent(
                SftpEventId.RECEIVE_DATA,
                setOf(SftpEffect.DELIVER_DATA),
                SftpEventOrigin.PARSED_PACKET,
            )

        object ReceiveName :
            SftpEvent(
                SftpEventId.RECEIVE_NAME,
                setOf(SftpEffect.DELIVER_NAME),
                SftpEventOrigin.PARSED_PACKET,
            )

        object ReceiveAttrs :
            SftpEvent(
                SftpEventId.RECEIVE_ATTRS,
                setOf(SftpEffect.DELIVER_ATTRS),
                SftpEventOrigin.PARSED_PACKET,
            )

        object ReceiveStatus :
            SftpEvent(
                SftpEventId.RECEIVE_STATUS,
                setOf(SftpEffect.DELIVER_STATUS),
                SftpEventOrigin.PARSED_PACKET,
            )

        class Disconnect(action: () -> Unit) :
            SftpEvent(
                SftpEventId.DISCONNECT,
                setOf(SftpEffect.DISCONNECT_SFTP),
                SftpEventOrigin.CONNECTION_CONTROL,
                action,
                requiresReadySession = false,
            )
    }

    private val mutex = Mutex()

    @Volatile
    private var activeState: SftpState = SftpState.UNINITIALIZED

    private val stateMachine: StateMachine = createStdLibStateMachine {
        val uninitialized = initialState(SftpState.UNINITIALIZED.name)
        val waitVersion = state(SftpState.WAIT_VERSION.name)
        val ready = state(SftpState.READY.name)
        val closed = finalState(SftpState.CLOSED.name)

        bindState(uninitialized, SftpState.UNINITIALIZED)
        bindState(waitVersion, SftpState.WAIT_VERSION)
        bindState(ready, SftpState.READY)
        bindState(closed, SftpState.CLOSED)

        uninitialized.sftpTransition(
            SftpEvent.SendInit,
            SftpTransitionId.SEND_INIT_UNINITIALIZED,
            target = waitVersion,
        )
        waitVersion.sftpTransition(
            SftpEvent.ReceiveVersion,
            SftpTransitionId.RECEIVE_VERSION_WAIT_VERSION,
            target = ready,
        )

        ready.sftpTransition(
            SftpEvent.OpenFile {},
            SftpTransitionId.OPEN_FILE_READY,
            admits = SftpPendingRequest.OPEN,
        )
        ready.sftpTransition(
            SftpEvent.OpenDir {},
            SftpTransitionId.OPEN_DIR_READY,
            admits = SftpPendingRequest.OPEN,
        )
        ready.sftpTransition(
            SftpEvent.ReadFile {},
            SftpTransitionId.READ_FILE_READY,
            admits = SftpPendingRequest.READ,
        )
        ready.sftpTransition(
            SftpEvent.WriteFile {},
            SftpTransitionId.WRITE_FILE_READY,
            admits = SftpPendingRequest.WRITE,
        )
        ready.sftpTransition(
            SftpEvent.ReadDir {},
            SftpTransitionId.READ_DIR_READY,
            admits = SftpPendingRequest.NAME,
        )
        ready.sftpTransition(
            SftpEvent.CloseHandle {},
            SftpTransitionId.CLOSE_HANDLE_READY,
            admits = SftpPendingRequest.CLOSE,
        )
        ready.sftpTransition(
            SftpEvent.Request {},
            SftpTransitionId.REQUEST_READY,
            admits = SftpPendingRequest.REQUEST,
        )

        ready.sftpTransition(
            SftpEvent.RequestName {},
            SftpTransitionId.REQUEST_NAME_READY,
            admits = SftpPendingRequest.NAME,
        )

        ready.sftpTransition(
            SftpEvent.RequestStatus {},
            SftpTransitionId.REQUEST_STATUS_READY,
            admits = SftpPendingRequest.STATUS,
        )

        ready.sftpTransition(
            SftpEvent.ReceiveHandle,
            SftpTransitionId.RECEIVE_HANDLE_READY,
            expectsPending = SftpPendingRequest.OPEN,
            consumes = true,
        )
        ready.sftpTransition(
            SftpEvent.ReceiveData,
            SftpTransitionId.RECEIVE_DATA_READY,
            expectsPending = SftpPendingRequest.READ,
            consumes = true,
        )
        ready.sftpTransition(
            SftpEvent.ReceiveName,
            SftpTransitionId.RECEIVE_NAME_READY,
            expectsPending = SftpPendingRequest.NAME,
            consumes = true,
        )
        ready.sftpTransition(
            SftpEvent.ReceiveAttrs,
            SftpTransitionId.RECEIVE_ATTRS_READY,
            expectsPending = SftpPendingRequest.REQUEST,
            consumes = true,
        )
        ready.sftpTransition(
            SftpEvent.ReceiveStatus,
            SftpTransitionId.RECEIVE_STATUS_READY,
            expectsPending = null,
            consumes = true,
        )

        uninitialized.sftpTransition(
            SftpEvent.Disconnect {},
            SftpTransitionId.DISCONNECT_UNINITIALIZED,
            target = closed,
        )
        waitVersion.sftpTransition(
            SftpEvent.Disconnect {},
            SftpTransitionId.DISCONNECT_WAIT_VERSION,
            target = closed,
        )
        ready.sftpTransition(
            SftpEvent.Disconnect {},
            SftpTransitionId.DISCONNECT_READY,
            target = closed,
        )
    }

    val state: SftpState get() = activeState

    suspend fun sendInit() = process(SftpEvent.SendInit)
    suspend fun receiveVersion() = process(SftpEvent.ReceiveVersion)
    suspend fun openFile(slot: SftpRequest, action: () -> Unit) = process(SftpEvent.OpenFile(action), slot)
    suspend fun openDir(slot: SftpRequest, action: () -> Unit) = process(SftpEvent.OpenDir(action), slot)
    suspend fun readFile(slot: SftpRequest, action: () -> Unit) = process(SftpEvent.ReadFile(action), slot)
    suspend fun writeFile(slot: SftpRequest, action: () -> Unit) = process(SftpEvent.WriteFile(action), slot)
    suspend fun readDir(slot: SftpRequest, action: () -> Unit) = process(SftpEvent.ReadDir(action), slot)
    suspend fun closeHandle(slot: SftpRequest, action: () -> Unit) = process(SftpEvent.CloseHandle(action), slot)
    suspend fun request(slot: SftpRequest, action: () -> Unit) = process(SftpEvent.Request(action), slot)
    suspend fun requestName(slot: SftpRequest, action: () -> Unit) = process(SftpEvent.RequestName(action), slot)
    suspend fun requestStatus(slot: SftpRequest, action: () -> Unit) = process(SftpEvent.RequestStatus(action), slot)
    suspend fun receiveHandle(slot: SftpRequest) = process(SftpEvent.ReceiveHandle, slot)
    suspend fun receiveData(slot: SftpRequest) = process(SftpEvent.ReceiveData, slot)
    suspend fun receiveName(slot: SftpRequest) = process(SftpEvent.ReceiveName, slot)
    suspend fun receiveAttrs(slot: SftpRequest) = process(SftpEvent.ReceiveAttrs, slot)
    suspend fun receiveStatus(slot: SftpRequest) = process(SftpEvent.ReceiveStatus, slot)
    suspend fun disconnect(action: () -> Unit) = process(SftpEvent.Disconnect(action))

    internal fun formalModel(): SftpFormalModel {
        val states = collectStates(stateMachine)
        val transitions = states.flatMap { state ->
            state.transitions.mapNotNull { transition ->
                val meta = transition.metaInfo as? SftpTransitionMeta ?: return@mapNotNull null
                SftpFormalTransition(
                    meta.id,
                    meta.eventId,
                    meta.source,
                    meta.target,
                    meta.effects,
                    meta.origin,
                    meta.requiresReadySession,
                    meta.expectsPending,
                )
            }
        }
        return SftpFormalModel(
            states = states.mapNotNullTo(mutableSetOf()) { it.name?.let(SftpState::valueOf) },
            transitions = transitions,
        )
    }

    private suspend fun process(event: SftpEvent, slot: SftpRequest? = null): Boolean = mutex.withLock {
        stateMachine.processEvent(event, slot) == ProcessingResult.PROCESSED
    }

    private fun bindState(state: IState, lifecycleState: SftpState) {
        state.onEntry { activeState = lifecycleState }
    }

    private inline fun <reified E : SftpEvent> IState.sftpTransition(
        event: E,
        id: SftpTransitionId,
        target: State? = null,
        effects: Set<SftpEffect> = event.effects,
        expectsPending: SftpPendingRequest? = null,
        admits: SftpPendingRequest? = null,
        consumes: Boolean = false,
    ) {
        transition<E>(id.name) {
            targetState = target
            guardRequest(admits, consumes, expectsPending)
            metaInfo = SftpTransitionMeta(
                id = id,
                eventId = event.id,
                source = SftpState.valueOf(requireNotNull(this@sftpTransition.name)),
                target = target?.name?.let(SftpState::valueOf)
                    ?: SftpState.valueOf(requireNotNull(this@sftpTransition.name)),
                effects = effects,
                origin = event.origin,
                requiresReadySession = event.requiresReadySession,
                expectsPending = expectsPending,
            )
        }.onTriggered {
            if (admits != null || consumes) (it.argument as SftpRequest).kind = admits
            it.event.action?.invoke()
        }
    }

    // Only transition registration needs the reified event type.
    private fun <E : SftpEvent> UnitGuardedTransitionBuilder<E>.guardRequest(
        admits: SftpPendingRequest?,
        consumes: Boolean,
        expectsPending: SftpPendingRequest?,
    ) {
        if (admits != null) {
            guard = { (argument as SftpRequest).kind == null }
        } else if (consumes) {
            guard = { (argument as SftpRequest).accepts(expectsPending) }
        }
    }
}

private fun collectStates(root: IState): List<IState> = buildList {
    add(root)
    root.states.forEach { addAll(collectStates(it)) }
}
