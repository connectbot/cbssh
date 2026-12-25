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

import kotlinx.coroutines.runBlocking
import org.connectbot.sshlib.client.GlobalRequestStateMachine
import org.connectbot.sshlib.protocol.HostKeyUpdateStateMachine
import org.connectbot.sshlib.protocol.SftpEventId
import org.connectbot.sshlib.protocol.SshChannelEventId
import org.connectbot.sshlib.protocol.SshClientStateMachine
import org.connectbot.sshlib.protocol.SshClientStateMachineTest
import ru.nsk.kstatemachine.event.Event
import java.io.File

/** No expected values cross the JVM boundary. Serialize public outcomes and effects in observation order. */
internal class History(
    private val family: String,
    private val commands: List<String>,
    private val coverage: TransitionCoverage?,
) {
    private val rows = mutableListOf<String>()
    private val effects = mutableListOf<String>()

    fun track(machine: Any, field: String = "stateMachine") {
        coverage?.attach(family, machine, field) { commands[rows.size] }
    }

    private fun field(value: Any): String = value.toString().also {
        require(it.isNotEmpty() && it.none { c -> c in ",\r\n\t" }) { "Ambiguous observation field $it" }
    }

    fun effect(value: String) {
        effects += field(value)
    }

    fun observe(accepted: Boolean, vararg state: Any) {
        rows += listOf(accepted.toString(), state.joinToString(",", transform = ::field), effects.joinToString(",")).joinToString("\t")
        effects.clear()
    }

    fun finish(size: Int): List<String> {
        check(effects.isEmpty()) { "Unreported effects $effects" }
        check(rows.size == size) { "Expected $size observations, saw ${rows.size}" }
        return rows
    }
}

internal object Correspondence {
    // Cross-check the input alphabet only. Neither transitions nor expectations
    // are derived from the implementation. A new Kotlin event requires review.
    private fun verifyInputs(observed: Map<String, Set<String>>) {
        fun events(type: Class<*>) = type.declaredClasses.filter { Event::class.java.isAssignableFrom(it) }.map { it.simpleName }
        val client = SshClientStateMachine(SshClientStateMachineTest.RecordingCallbacks())
        val ssh = client.formalModel().transitions.flatMap {
            when (val name = it.meta.eventName) {
                "ReceiveInitialStrictKexInit" -> listOf("StrictInit")
                "ReceiveInitialNonStrictKexInit" -> listOf("PlainInit")
                "ReceiveRekeyKexInit" -> listOf("StrictInit", "PlainInit")
                "ReceiveServiceAccept" -> listOf(name, "WrongService")
                else -> listOf(name)
            }
        }
        val commands = mapOf(
            "Transport" to ssh,
            "Channel" to SshChannelEventId.entries.map { it.tlaName },
            "Sftp" to SftpEventId.entries.map { it.tlaName },
            "Global" to events(GlobalRequestStateMachine::class.java).map { if (it == "Register") "Submit" else it } + listOf("Select", "Receive"),
            "HostUpdate" to events(HostKeyUpdateStateMachine::class.java).map { if (it == "Advertisement") "Advertise" else it },
        )
        for ((family, inputs) in commands) {
            val exercised = observed[family].orEmpty()
            check(exercised == inputs.toSet()) {
                "Unreplayed $family inputs ${inputs.toSet() - exercised}, unknown inputs ${exercised - inputs.toSet()}"
            }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val (input, output) = args
        val controls = args.size == 3 && args.last() == "controls"
        require(controls || args.size == 2)
        val coverage = if (controls) null else TransitionCoverage()
        val observed = mutableMapOf<String, MutableSet<String>>()
        File(output).bufferedWriter().use { sink ->
            File(input).forEachLine { line ->
                val parts = line.split('\t')
                check(parts.size == if (controls) 4 else 3)
                val (id, family, commands) = parts
                if (controls) System.setProperty("cbssh.mutation", parts[3])
                val ops = commands.split(',')
                observed.getOrPut(family) { mutableSetOf() }.add(ops.last().substringBefore('@'))
                val history = History(family, ops, coverage)
                try {
                    when (family) {
                        "Transport" -> runBlocking { history.transport(ops) }
                        "Channel" -> runBlocking { history.channel(ops) }
                        "Sftp" -> runBlocking { history.sftp(ops) }
                        "HostUpdate" -> runBlocking { history.advertisements(ops) }
                        "Global" -> runBlocking { history.global(ops) }
                        "Dispatcher" -> history.dispatcher(ops)
                        "FrameQueue" -> history.frameQueue(ops)
                        "SessionSend" -> history.sessionSend(ops)
                        "ForwardSend" -> history.forwardSend(ops)
                        "Streams" -> history.streams(ops)
                        "Writer" -> history.writer(ops)
                        "Sustained" -> history.sustained(ops)
                        "Pipeline" -> history.pipeline(ops)
                        "File", "Handles", "Pending", "Wrap" -> history.files(ops)
                        "ChannelTasks" -> history.channelTasks(ops)
                        "SftpTasks" -> history.sftpTasks(ops)
                        "Exec" -> history.exec(ops)
                        "BufferedReplies" -> history.bufferedReplies(ops)
                        "Opening" -> history.opening(ops)
                        "Sessions" -> history.sessions(ops)
                        "Owner" -> history.owner(ops)
                        "Ownership" -> history.ownership(ops)
                        "RemoteForward" -> history.remoteForward(ops)
                        "Socks" -> history.socks(ops)
                        "Binding" -> history.binding(ops)
                        "Agent" -> history.agent(ops)
                        "Authentication" -> history.authentication(ops)
                        "Extensions" -> history.extensions(ops)
                        "Certificate" -> history.certificate(ops)
                        "Trust" -> history.trust(ops)
                        "Banner" -> history.banner(ops)
                        "Length" -> history.length(ops)
                        "Protection" -> history.protection(ops)
                        "Handshake" -> history.handshake(ops)
                        "Epochs" -> history.epochs(ops)
                        "Subsystem" -> history.subsystem(ops)
                        "Capacity" -> history.capacity(ops)
                        "GlobalTasks" -> history.globalTasks(ops)
                        "OwnerTasks" -> history.ownerTasks(ops)
                        "WriterTasks" -> history.writerTasks(ops)
                        else -> error(family)
                    }
                    history.finish(ops.size).forEachIndexed { i, value ->
                        sink.appendLine("$id\t$i\t${ops[i]}\t$value")
                    }
                } catch (cause: Throwable) {
                    throw IllegalStateException("Could not replay $line", cause)
                }
            }
        }
        if (!controls) {
            verifyInputs(observed)
            checkNotNull(coverage).finish(File("$output.transitions"))
        }
    }
}
