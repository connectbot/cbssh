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

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.connectbot.sshlib.SessionExit
import org.connectbot.sshlib.client.ConnectionBackpressureTest
import org.connectbot.sshlib.client.FakeSshServer
import org.connectbot.sshlib.client.SessionChannel
import org.connectbot.sshlib.client.SshChannelRegistry
import org.connectbot.sshlib.protocol.ChannelRequestAuthAgentReqOpenssh
import org.connectbot.sshlib.protocol.ChannelRequestEnv
import org.connectbot.sshlib.protocol.ChannelRequestExec
import org.connectbot.sshlib.protocol.ChannelRequestPtyReq
import org.connectbot.sshlib.protocol.ChannelRequestShell
import org.connectbot.sshlib.protocol.ChannelRequestSubsystem
import org.connectbot.sshlib.protocol.ChannelRequestWindowChange
import org.connectbot.sshlib.transport.TransportException
import java.io.File

/** Replay inputs only. No expected values are supplied to the JVM. */
@OptIn(ExperimentalCoroutinesApi::class)
internal object ChannelRequestReplay {
    private fun observe(entry: SshChannelRegistry.Entry.Established.Session, promises: MutableList<Deferred<*>>): String {
        val requests = entry.requests
        fun field(name: String) = requests.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(requests)
        val owner = field("pending") as Deferred<*>?
        // Retain the actual promise even after slot reuse, caller cancellation or disconnect.
        if (owner != null && promises.none { it === owner }) promises.add(owner)
        val pending = when {
            owner == null -> "free"
            field("issued") == true -> "owed"
            else -> "queued"
        }
        val program = if (field("starting") == true) "-start" else ""
        val started = if (field("started") == true) "started" else "idle"
        val exit = entry.channel.exitInfo
        val report = when {
            exit.isCancelled -> "cancelled"

            !exit.isCompleted -> "waiting"

            else -> when (val result = exit.getCompleted()) {
                null -> "unknown"
                is SessionExit.Status -> "status-${result.code}"
                is SessionExit.Signal -> "${result.signalName}-${result.coreDumped}-${result.errorMessage}"
            }
        }
        return "$pending$program/$started/$report"
    }

    private fun outcome(job: Deferred<Result<Boolean>>): String = when {
        job.isCancelled -> "cancelled"
        !job.isCompleted -> "waiting"
        job.getCompleted().isFailure -> "failed-${job.getCompleted().exceptionOrNull()!!.javaClass.simpleName}"
        job.getCompleted().getOrThrow() -> "yes"
        else -> "no"
    }

    private fun settlement(promise: Deferred<*>): String {
        if (!promise.isCompleted) return "waiting"
        val error = promise.getCompletionExceptionOrNull()
        if (error != null) return "failed-${error.javaClass.simpleName}"
        return if (promise.getCompleted() as Boolean) "yes" else "no"
    }

    private suspend fun FakeSshServer.packet(request: Boolean): String {
        if (!request) {
            val (type, peer) = awaitChannelReply()
            return "reply/$peer/${type.id()}"
        }
        val msg = awaitChannelRequest()
        val detail = when (val fields = msg.requestSpecificFields()) {
            is ChannelRequestExec -> fields.command().data().decodeToString()

            is ChannelRequestEnv -> fields.variableName().data().decodeToString() + "=" + fields.variableValue().data().decodeToString()

            is ChannelRequestSubsystem -> fields.subsystemName().data().decodeToString()

            is ChannelRequestPtyReq -> with(fields) {
                "${term().data().decodeToString()}/${terminalWidth()}x${terminalHeight()}/" +
                    "${terminalWidthPixels()}x${terminalHeightPixels()}/${terminalModes().data().toHexString()}"
            }

            is ChannelRequestWindowChange -> with(fields) {
                "${terminalWidth()}x${terminalHeight()}/${terminalWidthPixels()}x${terminalHeightPixels()}"
            }

            is ChannelRequestAuthAgentReqOpenssh, is ChannelRequestShell -> "-"

            else -> error("Unrecognized channel request ${msg.requestType().value()}")
        }
        return "${msg.requestType().value()}/${msg.recipientChannel()}/${msg.wantReply()}/$detail"
    }

    private suspend fun SessionChannel.invoke(op: String, id: Int): Boolean = when (op) {
        "exec", "held" -> requestExec("cmd$id")
        "shell", "before", "submitted" -> requestShell()
        "subsystem" -> requestSubsystem("sftp")
        "env", "silent" -> sendEnv("LANG", "value$id", wantReply = op == "env")
        "invalid" -> requestEnv("LANG", "bad\u0000value")
        "agent" -> requestAgentForwarding()
        "resize" -> resizeTerminal(80 + id, 24, 0, 0)
        "pty" -> requestPty(terminalType = "tty$id")
        else -> error("Unknown operation $op")
    }

    private fun replay(steps: List<String>, record: (String) -> Unit) = runTest {
        with(ConnectionBackpressureTest()) {
            fixture(ignoreTransportErrors = true) { connection, server, transport ->
                connection.autoDisconnectOnLastChannelClose = false
                connection.disconnectTimeoutMs = 100
                val sessions = mutableListOf<SshChannelRegistry.Entry.Established.Session>()
                val jobs = mutableListOf<Deferred<Result<Boolean>>>()
                val promises = mutableListOf<Deferred<*>>()
                val caller = Choices()
                var canResume = false
                val packets = mutableListOf<Boolean>()
                var error = "-"
                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    connection.disconnectedFlow.collect { cause ->
                        if (cause != null) error = cause.javaClass.simpleName
                    }
                }
                var gate: ConnectionBackpressureTest.PausedTransport.Gate? = null
                server.observeChannel = {
                    if (it.startsWith("request") || it.startsWith("reply")) packets += it.startsWith("request")
                }
                suspend fun runStep(step: String) {
                    val (_, op, arg) = step.split('\t')
                    val n = arg.toUInt().toInt()
                    when (op) {
                        "open" -> {
                            val job = backgroundScope.async { connection.openSessionChannel() }
                            val local = server.awaitChannelOpen().senderChannel().toInt()
                            server.sendChannelOpenConfirmation(local, senderChannel = n)
                            val opened = checkNotNull(job.await())
                            val entry = connection.registry.findByLocalRecipient(local) as SshChannelRegistry.Entry.Established.Session
                            check(local == sessions.size && entry.channel === opened)
                            sessions += entry
                        }

                        "cancel" -> jobs[n].cancel()

                        "cancelExit" -> sessions[n].channel.exitInfo.cancel()

                        "success" -> server.sendChannelSuccess(n)

                        "failure" -> server.sendChannelFailure(n)

                        "status" -> server.sendChannelExitStatus(n, 23, wantReply = true)

                        "signal" -> server.sendChannelExitSignal(n, "TERM", coreDumped = true, errorMessage = "done")

                        "unknown", "quiet" -> server.sendUnknownChannelRequest(n, "unknown@example.com", wantReply = op == "unknown")

                        "local" -> sessions[n].channel.close()

                        "remote" -> server.sendChannelClose(n)

                        "stop" -> connection.close()

                        "timeout" -> advanceTimeBy(connection.disconnectTimeoutMs)

                        "pause" -> gate = transport.pauseNextWrite(afterDelivery = true)

                        "held" -> {
                            val id = jobs.size
                            val channel = sessions[n].channel
                            jobs += backgroundScope.async(caller + CoroutineName("Exec"), start = CoroutineStart.UNDISPATCHED) {
                                runCatching { channel.invoke(op, id) }
                            }
                        }

                        "resume" -> canResume = true

                        "stale" -> {
                            val original = sessions[n].channel
                            jobs += backgroundScope.async {
                                runCatching {
                                    val reply = connection.beginChannelRequest(original, "shell", wantReply = true) {
                                        it.setRequestSpecificFields(ChannelRequestShell().apply { _check() })
                                    }
                                    checkNotNull(reply).await()
                                }
                            }
                        }

                        "release" -> {
                            checkNotNull(gate).release.complete(Unit)
                            gate = null
                        }

                        "writeError" -> {
                            val stopped = checkNotNull(gate)
                            check(stopped.entered.isCompleted)
                            check(stopped.release.completeExceptionally(TransportException("Write failed after delivery")))
                            gate = null
                        }

                        else -> {
                            val id = jobs.size
                            val channel = sessions[n].channel
                            // Enter the API and suspend on the command result before the owner runs.
                            val start = if (op == "submitted") CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT
                            val job = backgroundScope.async(start = start) { runCatching { channel.invoke(op, id) } }
                            jobs += job
                            if (op == "before" || op == "submitted") {
                                check(!job.isCompleted)
                                job.cancel()
                            }
                        }
                    }
                    runCurrent()
                    if (op == "held") check(caller.names() == "Exec")
                    while (canResume && caller.names() == "Exec") {
                        caller.step("Exec")
                        runCurrent()
                    }
                    val wire = withTimeout(5_000) { packets.map { server.packet(it) }.joinToString(",") }
                    val results = jobs.joinToString(",", transform = ::outcome)
                    val channels = sessions.joinToString(",") { observe(it, promises) }
                    val decisions = promises.joinToString(",", transform = ::settlement)
                    record("$step\t$wire\t$results\t$channels\t$error\t$decisions")
                    packets.clear()
                }
                try {
                    for (step in steps) runStep(step)
                    caller.finished()
                    check(jobs.all { it.isCompleted }) { "Unresolved caller after ${steps.last()}" }
                } finally {
                    jobs.forEach { it.cancel() }
                    caller.drainCancelled()
                }
            }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val histories = File(args[0]).readLines().groupBy { it.substringBefore('\t') }
        File(args[1]).bufferedWriter().use { sink ->
            for (steps in histories.values) replay(steps) { sink.appendLine(it) }
        }
    }
}
