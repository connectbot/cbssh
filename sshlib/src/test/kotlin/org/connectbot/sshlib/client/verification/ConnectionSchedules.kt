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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.SessionExit
import org.connectbot.sshlib.client.ConnectionBackpressureTest
import org.connectbot.sshlib.client.SessionChannel
import org.connectbot.sshlib.client.SshChannelDrainTest
import org.connectbot.sshlib.client.SshChannelRegistry
import org.connectbot.sshlib.client.SshConnection
import org.connectbot.sshlib.transport.SshProtocolTraceSink
import org.connectbot.sshlib.transport.TransportException

private val registryField = SshConnection::class.java.getDeclaredField("channelRegistry").apply { isAccessible = true }
internal val SshConnection.registry get() = registryField.get(this) as SshChannelRegistry

internal fun SshChannelRegistry.owners(): String = snapshot().sortedBy { it.localChannelNumber }.joinToString("+") { entry ->
    val local = entry.localChannelNumber
    val remote = entry.remoteChannelNumber
    val status = when (entry) {
        is SshChannelRegistry.Entry.Established -> {
            check(findByLocalRecipient(local) === entry && findByRemoteRecipient(entry.remoteChannelNumber) === entry)
            if (entry.isOpen) "live" else "closing"
        }

        is SshChannelRegistry.Entry.Pending -> "pending"
    }
    "$status$local.${remote ?: "-"}"
}.ifEmpty { "-" }

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.opening(ops: List<String>) = runTest {
    with(ConnectionBackpressureTest()) {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.autoDisconnectOnLastChannelClose = false
            server.observeChannel = ::effect
            lateinit var opening: Deferred<Result<Any?>>
            for (op in ops) {
                when (op) {
                    "Session", "Forward" -> opening = backgroundScope.async {
                        runCatching {
                            if (op == "Session") {
                                connection.openSessionChannel()
                            } else {
                                connection.openDirectTcpipChannel("localhost", 22, "127.0.0.1", 12345)
                            }
                        }
                    }

                    "Cancel" -> opening.cancel()

                    "Confirm", "Duplicate" -> server.sendChannelOpenConfirmation(0, 7)

                    "Invalid" -> server.sendChannelOpenConfirmation(0, 7, maximumPacketSize = 0)

                    "Refuse" -> server.sendChannelOpenFailure(0)

                    "Remote" -> server.sendChannelClose(0)

                    "Stop" -> connection.close()

                    else -> error(op)
                }
                runCurrent()
                val state = when {
                    !opening.isCompleted -> "Waiting"
                    opening.isCancelled -> "Cancelled"
                    opening.getCompleted().isFailure -> "Failed"
                    opening.getCompleted().getOrThrow() == null -> "Refused"
                    else -> "Open"
                }
                observe(true, state, connection.registry.owners(), transport.closed.isCompleted)
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun SessionChannel.report(): String {
    if (!exitInfo.isCompleted) return "Waiting"
    return when (val exit = exitInfo.getCompleted()) {
        is SessionExit.Status -> "status" + exit.code
        is SessionExit.Signal -> "signal" + exit.signalName + exit.coreDumped + exit.errorMessage
        null -> "None"
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.sessions(ops: List<String>) = runTest {
    with(ConnectionBackpressureTest()) {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.autoDisconnectOnLastChannelClose = false
            server.observeChannel = ::effect
            val sessions = mutableListOf<SessionChannel>()
            var global: Deferred<Result<Int?>>? = null
            for (op in ops) {
                when (op) {
                    "Pair" -> for (local in 0..1) {
                        val job = backgroundScope.async { connection.openSessionChannel() }
                        val request = server.awaitChannelOpen()
                        server.sendChannelOpenConfirmation(request.senderChannel().toInt(), local + 7)
                        sessions += checkNotNull(job.await())
                    }

                    "Status" -> server.sendChannelExitStatus(0, 23L, wantReply = true)

                    "Signal" -> server.sendChannelExitSignal(0, "TERM", true, "msg")

                    "Unknown", "Silent" -> server.sendUnknownChannelRequest(1, "test", op == "Unknown")

                    "Global" -> global = backgroundScope.async { runCatching { connection.sendTcpipForwardRequest("localhost", 2222) } }

                    "Success" -> server.sendRequestSuccess()

                    "Failure" -> server.sendRequestFailure()

                    "Rekey" -> server.initiateRekey()

                    "Left" -> server.sendChannelData(0, byteArrayOf(3))

                    "Right" -> server.sendChannelData(1, byteArrayOf(4))

                    "Error" -> server.sendChannelExtendedData(1, 1, byteArrayOf(5))

                    "LocalEof" -> sessions.first().sendEof()

                    "PeerEof" -> server.sendChannelEof(0)

                    "Remote" -> server.sendChannelClose(0)

                    "Stop" -> connection.close()

                    else -> error(op)
                }
                runCurrent()
                while (true) {
                    val request = server.pollGlobalRequest() ?: break
                    effect("global" + request.requestName().value() + request.wantReply())
                }
                val states = sessions.flatMap { channel ->
                    val stdout = channel.stdout.tryReceive()
                    val stderr = channel.stderr.tryReceive()
                    stdout.getOrNull()?.let { effect("out" + channel.localChannelNumber + "." + it.toHexString()) }
                    stderr.getOrNull()?.let { effect("err" + channel.localChannelNumber + "." + it.toHexString()) }
                    listOf<Any>(channel.report(), stdout.isClosed, stderr.isClosed)
                }
                val call = global?.let {
                    when {
                        !it.isCompleted -> "Pending"
                        it.getCompleted().isFailure -> "Failed"
                        else -> it.getCompleted().getOrThrow()?.let { port -> "Port$port" } ?: "Refused"
                    }
                } ?: "Idle"
                observe(true, connection.registry.owners(), transport.closed.isCompleted, server.rekeyCount.value, call, *states.toTypedArray())
            }
        }
    }
}

/** Hold only the caller's continuation while the peer and protocol owner keep running. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.exec(ops: List<String>) = runTest {
    with(SshChannelDrainTest()) {
        fixture { connection, server ->
            val caller = Choices()
            fun dispatchCaller() {
                while (caller.names() == "Caller") {
                    caller.step("Caller")
                    runCurrent()
                }
            }

            server.observeChannel = ::effect
            connection.autoDisconnectOnLastChannelClose = ops.first() != "Keep"
            val session = openSession(connection, server)
            val id = session.localChannelNumber
            val entry = connection.registry.findByLocalRecipient(id) as SshChannelRegistry.Entry.Established.Session
            val call = backgroundScope.async(caller + CoroutineName("Caller")) {
                runCatching { session.requestExec("echo ok") }
            }
            dispatchCaller()
            check(server.awaitChannelRequest().requestType().value() == "exec")
            var released = false
            try {
                for (op in ops) {
                    when (op) {
                        "Normal", "Keep" -> Unit
                        "Busy" -> fillLocalAdmissions(connection)
                        "Success" -> server.sendChannelSuccess(id)
                        "Refusal" -> server.sendChannelFailure(id)
                        "Remote" -> server.sendChannelClose(id)
                        "Cancel" -> call.cancel()
                        "Resume" -> released = true
                        "Stop" -> connection.close()
                        else -> error(op)
                    }
                    runCurrent()
                    if (released) dispatchCaller()
                    val result = when {
                        call.isCancelled -> "Cancelled"
                        !call.isCompleted -> "Waiting"
                        call.getCompleted().isFailure -> "Closed"
                        call.getCompleted().getOrThrow() -> "Success"
                        else -> "Refused"
                    }
                    observe(true, result, entry.requests.hasPending(), connection.protocolExecutor.isClosed)
                }
                caller.finished()
                // A leaked slot stays Waiting even after disconnect. Report
                // that state to the trace comparator before cancelling it.
            } finally {
                call.cancel()
                caller.drainCancelled()
            }
        }
    }
}

/**
 * Force a stale owner at the boundary between buffering and dispatch. Normal
 * caller admissions wait for the drain. This test injects a replacement on
 * the serial owner so the dispatch check is tested independently of that gate.
 */
internal suspend fun SshConnection.replaceBufferedOwner(localId: Int): Deferred<Boolean> = protocolExecutor.run(awaitWrites = false) {
    val requests = (registry.findByLocalRecipient(localId) as SshChannelRegistry.Entry.Established.Session).requests
    val original = checkNotNull(requests.issuedOwner())
    requests.abort(TransportException("Retired by test"))
    check(original.isCancelled)
    val replacement = CompletableDeferred<Boolean>()
    check(requests.admit("shell", replacement))
    requests.writing()
    check(requests.issuedOwner() === replacement)
    replacement
}

/** Distinguish an older blocked write, a selected write, and a received write. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.bufferedReplies(ops: List<String>) = runTest {
    with(ConnectionBackpressureTest()) {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            connection.disconnectTimeoutMs = 100
            val session = openSession(connection, server)
            val id = session.localChannelNumber
            val entry = connection.registry.findByLocalRecipient(id) as SshChannelRegistry.Entry.Established.Session
            connection.protocolTrace = object : SshProtocolTraceSink {
                private var next = 0
                override fun nextId() = ++next
                override fun requestId(token: Any) = 1
                override fun record(kind: String, id: Int, value: Int) {
                    if (kind == "Reply") effect("Settled")
                    if (value in 99..100 && kind in setOf("Buffered", "Dispatch", "Accepted")) {
                        effect(kind + if (value == 99) "Success" else "Refusal")
                    }
                }
            }

            val mode = ops.first()
            val gate = if (mode == "Sent") null else transport.pauseNextWrite(afterDelivery = mode == "Writing")
            if (mode == "Queued") {
                backgroundScope.async { runCatching { session.resizeTerminal(120, 30, 0, 0) } }
                checkNotNull(gate).entered.await()
            }
            val call = backgroundScope.async { runCatching { session.requestShell() } }
            runCurrent()
            if (mode != "Queued") server.awaitChannelRequest()
            val hold = gate ?: transport.pauseNextWrite(afterDelivery = false)
            var replacement: Deferred<Boolean>? = null
            for (op in ops) {
                when (op) {
                    "Queued", "Writing", "Sent" -> Unit
                    "Hold" -> server.initiateRekey()
                    "Success" -> server.sendChannelSuccess(id)
                    "Refusal", "Duplicate" -> server.sendChannelFailure(id)
                    "Replace" -> replacement = connection.replaceBufferedOwner(id)
                    "Release" -> hold.release.complete(Unit)
                    "Cancel" -> call.cancel()
                    "Expire" -> advanceTimeBy(101)
                    "Stop" -> connection.close()
                    else -> error(op)
                }
                runCurrent()
                val result = when {
                    call.isCancelled -> "Cancelled"
                    !call.isCompleted -> "Waiting"
                    call.getCompleted().isFailure -> "Failed"
                    call.getCompleted().getOrThrow() -> "Success"
                    else -> "Refusal"
                }
                val current = replacement
                if (current == null) {
                    observe(true, result, entry.requests.hasPending(), transport.closed.isCompleted)
                } else {
                    val owner = when {
                        !current.isCompleted -> "Waiting"
                        current.isCancelled -> "Failed"
                        current.getCompleted() -> "Success"
                        else -> "Refusal"
                    }
                    observe(true, result, entry.requests.hasPending(), transport.closed.isCompleted, owner)
                }
            }
            connection.protocolTrace = null
        }
    }
}
