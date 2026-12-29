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

package org.connectbot.sshlib.protocol

import kotlinx.coroutines.runBlocking
import org.connectbot.sshlib.SshException
import org.connectbot.sshlib.client.LocalChannelWindow
import org.connectbot.sshlib.client.sftp.SftpClientImplTest
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Inputs, refusal sets and effects come from the handwritten reference modules. */
internal object SystemReplay {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        for (path in args) {
            println("Replaying $path")
            val rows = File(path).readLines().map { it.split(" ") }
            when (File(path).name.substringBefore("-")) {
                "Channel" -> rows.forEach { channel(it) }
                "Window" -> window(rows)
                "Transport" -> transport(rows)
                "Sftp" -> SftpClientImplTest().replayFile(rows)
                else -> error(path)
            }
        }
    }

    private fun String.items() = if (this == "-") emptyList() else split(",")

    private suspend fun channel(row: List<String>) {
        val machine = SshChannelStateMachine(SshChannelState.OPENING)
        val callbacks = mutableListOf<Set<String>>()
        val record: suspend (SshChannelAcceptedTransition) -> Unit = { step ->
            callbacks += step.effects.map { it.name }.toSet()
        }
        suspend fun run(op: String) = when (op) {
            "OpenConfirmed" -> machine.openConfirmed(record)
            "OpenFailed" -> machine.openFailed(record)
            "SendData" -> machine.sendData(record)
            "ReceiveData" -> machine.receiveData(record)
            "SendRequest" -> machine.sendRequest(record)
            "ReceiveRequest" -> machine.receiveRequest(true, record)
            "ReceiveRequestWithoutReply" -> machine.receiveRequest(false, record)
            "ReceiveWindowAdjust" -> machine.receiveWindowAdjust(record)
            "SendWindowAdjust" -> machine.sendWindowAdjust(record)
            "SendEof" -> machine.sendEof(record)
            "ReceiveEof" -> machine.receiveEof(record)
            "SendClose" -> machine.sendClose(record)
            "ReceiveClose" -> machine.receiveClose(record)
            else -> error(op)
        }
        for (op in row[0].items()) check(run(op))
        callbacks.clear()
        assertEquals(row[1], machine.state.name)
        val accepted = row[3].lowercase().toBooleanStrict()
        assertEquals(accepted, run(row[2]), row.toString())
        assertEquals(row[4], machine.state.name, row.toString())
        assertEquals(if (accepted) listOf(row[5].items().toSet()) else emptyList(), callbacks, row.toString())
    }

    private fun window(rows: List<List<String>>) {
        val window = LocalChannelWindow(initialSize = 4, remoteInitial = 1, adjustmentThreshold = 2)
        var adjustment = 0
        var remaining = 0
        for ((op, size, available, due, remote) in rows) {
            val bytes = size.toInt()
            when (op) {
                "Start" -> Unit

                "Begin" -> remaining = bytes

                "Send" -> {
                    assertEquals(bytes, window.sendChunkSize(remaining, 2))
                    window.consumeRemote(bytes)
                    remaining -= bytes
                }

                "Grant" -> {
                    assertEquals(0, window.sendChunkSize(remaining, 2))
                    window.adjustRemote(bytes.toLong())
                }

                "Receive" -> window.consumeLocal(bytes)

                "Consume" -> adjustment = window.releaseLocal(bytes)

                "Advertise" -> {
                    assertEquals(bytes, adjustment)
                    adjustment = 0
                }

                else -> error(op)
            }
            // releaseLocal restores credit at the callback before advertisement.
            assertEquals(remote.toLong(), window.remoteRemaining)
            assertFailsWith<SshException> { window.adjustRemote(0) }
            assertFailsWith<SshException> { window.adjustRemote(0x100000000L - remote.toLong()) }
            assertEquals(remote.toLong(), window.remoteRemaining)
            assertEquals(due.toInt(), adjustment)
            assertFailsWith<SshException> { window.consumeLocal(available.toInt() + adjustment + 1) }
        }
    }

    private suspend fun transport(rows: List<List<String>>) {
        val callbacks = SshClientStateMachineTest.RecordingCallbacks()
        val machine = SshClientStateMachine(callbacks)
        suspend fun run(op: String) = when (op) {
            "Start" -> true

            "Connect" -> machine.connect()

            "ReceiveVersion" -> machine.receiveVersion(IdBanner())

            "ReceiveNonKexPacket" -> machine.authorizeNonKexPacket("early IGNORE")

            "ReceiveInitialStrictKexInit", "ReceiveRekeyKexInit" -> {
                callbacks.strictKexNegotiated = op == "ReceiveInitialStrictKexInit"
                machine.receiveKexInit(SshMsgKexinit())
            }

            "ReceiveKex.DhReply" -> machine.receiveKexDhReply(SshMsgKexdhReply())

            "ReceiveKex.DhGexGroup" -> machine.receiveKexDhGexGroup(SshMsgKexDhGexGroup())

            "ReceiveKex.DhGexReply" -> machine.receiveKexDhGexReply(SshMsgKexDhGexReply())

            "ReceiveKex.EcdhReply" -> machine.receiveKexEcdhReply(SshMsgKexEcdhReply())

            "HostKeyVerified" -> machine.hostKeyVerified()

            "ReceiveNewKeys" -> machine.receiveNewKeys()

            "ReceiveServiceAccept" -> machine.receiveServiceAccept("ssh-userauth")

            "BeginAuthentication" -> machine.beginAuthentication()

            "AuthenticationSuccess" -> machine.authenticationSuccess()

            "AuthenticationFailure" -> machine.authenticationFailure()

            "PeerRekey" -> machine.receivePeerRekey()

            "ByteLimitRekey" -> machine.requestByteLimitRekey()

            "TimerRekey" -> machine.requestTimerRekey()

            else -> error(op)
        }
        val internal = setOf(
            "EnableStrictKex", "ClearNonKexBeforeInitialKexInit", "RecordNonKexBeforeInitialKexInit",
            "ActivateOutboundProtection", "ActivateInboundProtection", "VerifyHostKeyPossession",
            "VerifyKexTranscript", "Disconnect", "SendUserauthRequest",
        )
        for (row in rows) {
            callbacks.actions.clear()
            callbacks.inboundSequenceResets.clear()
            callbacks.outboundSequenceResets.clear()
            check(run(row[0])) { row }
            for (op in row[6].items()) check(!run(op)) { "Accepted $op after $row" }
            assertEquals(row[1], if (machine.isDisconnected()) "Disconnected" else callbacks.phase, row.toString())
            assertEquals(row[2].lowercase(), callbacks.authenticationRequestPending.toString())
            assertEquals(row[3].lowercase(), callbacks.rekeying.toString())
            assertEquals(row[4].lowercase(), machine.isStrictKexEnabled().toString())
            val effects = callbacks.actions.map { it.substringBefore(":").replaceFirstChar(Char::uppercase) }.toMutableList()
            for (reset in callbacks.inboundSequenceResets) if (reset) effects += "ResetInboundSequence"
            for (reset in callbacks.outboundSequenceResets) if (reset) effects += "ResetOutboundSequence"
            assertEquals(row[5].items().filterNot { it in internal }.sorted(), effects.sorted(), row.toString())
        }
    }
}
