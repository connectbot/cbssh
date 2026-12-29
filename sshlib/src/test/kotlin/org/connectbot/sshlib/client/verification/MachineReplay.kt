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
import org.connectbot.sshlib.client.GlobalRequestStateMachine
import org.connectbot.sshlib.protocol.HostKeyUpdateStateMachine
import org.connectbot.sshlib.protocol.IdBanner
import org.connectbot.sshlib.protocol.SftpRequest
import org.connectbot.sshlib.protocol.SftpStateMachine
import org.connectbot.sshlib.protocol.SshChannelAcceptedTransition
import org.connectbot.sshlib.protocol.SshChannelState
import org.connectbot.sshlib.protocol.SshChannelStateMachine
import org.connectbot.sshlib.protocol.SshClientCallbacks
import org.connectbot.sshlib.protocol.SshClientStateMachine
import org.connectbot.sshlib.protocol.SshClientStateMachineTest
import org.connectbot.sshlib.protocol.SshMsgChannelOpenConfirmation
import org.connectbot.sshlib.protocol.SshMsgChannelOpenFailure
import org.connectbot.sshlib.protocol.SshMsgChannelRequest
import org.connectbot.sshlib.protocol.SshMsgDebug
import org.connectbot.sshlib.protocol.SshMsgGlobalRequest
import org.connectbot.sshlib.protocol.SshMsgKexDhGexGroup
import org.connectbot.sshlib.protocol.SshMsgKexDhGexReply
import org.connectbot.sshlib.protocol.SshMsgKexEcdhReply
import org.connectbot.sshlib.protocol.SshMsgKexdhReply
import org.connectbot.sshlib.protocol.SshMsgKexinit
import org.connectbot.sshlib.protocol.SshMsgUserauthBanner
import org.connectbot.sshlib.protocol.SshMsgUserauthInfoRequest
import org.connectbot.sshlib.transport.SshProtocolTraceSink

// Read the pre-KEX flag from the ordinary, uninstrumented class.
private val early = SshClientStateMachine::class.java.getDeclaredField("receivedNonKexBeforeInitialKexInit").apply { isAccessible = true }

internal suspend fun History.transport(ops: List<String>) {
    val recorder = SshClientStateMachineTest.RecordingCallbacks()
    val actions = recorder.actions
    val payload = byteArrayOf(42)
    val reply = CompletableDeferred<ByteArray?>()
    val machine = SshClientStateMachine(object : SshClientCallbacks by recorder {
        override fun authenticationRequestStarted() {
            actions += "authenticationRequestStarted"
            recorder.authenticationRequestStarted()
        }

        override fun authenticationRequestResponseReceived() {
            actions += "authenticationRequestResponseReceived"
            recorder.authenticationRequestResponseReceived()
        }

        override fun receiveKexInit(msg: SshMsgKexinit, initialExchange: Boolean): Boolean {
            actions += if (initialExchange) "initialKex" else "rekeyInit"
            return recorder.strictKexNegotiated
        }

        override suspend fun sendNewKeys(resetSequenceNumber: Boolean) {
            actions += if (resetSequenceNumber) "sendNewKeysReset" else "sendNewKeys"
        }

        override fun receiveNewKeys(resetSequenceNumber: Boolean) {
            actions += if (resetSequenceNumber) "receiveNewKeysReset" else "receiveNewKeys"
        }

        override suspend fun sendGlobalRequest(payload: ByteArray, reply: CompletableDeferred<ByteArray?>) {
            check(reply === expectedReply && payload.contentEquals(byteArrayOf(42)))
            actions += "sendGlobalRequest." + payload.toHexString()
        }

        private val expectedReply = reply

        override suspend fun sendServiceRequest(service: String) {
            actions += "sendServiceRequest.$service"
        }

        override fun receiveServiceAccept(service: String) {
            actions += "receiveServiceAccept.$service"
        }

        override suspend fun sendChannelOpen(channelType: String, localChannelNumber: Int, initialWindowSize: Int, maxPacketSize: Int) {
            actions += "sendChannelOpen.$channelType.$localChannelNumber.$initialWindowSize.$maxPacketSize"
        }

        override suspend fun sendChannelRequest(recipientChannel: Int, requestType: String, wantReply: Boolean, message: SshMsgChannelRequest) {
            actions += "sendChannelRequest.$recipientChannel.$requestType.$wantReply"
        }

        override fun receiveChannelSuccess(recipientChannel: Int) {
            actions += "receiveChannelSuccess.$recipientChannel"
        }

        override fun receiveChannelFailure(recipientChannel: Int) {
            actions += "receiveChannelFailure.$recipientChannel"
        }

        override suspend fun completeGlobalRequestSuccess(payload: ByteArray) {
            actions += "completeGlobalRequestSuccess." + payload.toHexString()
        }
    })
    track(machine)
    for (op in ops) {
        actions.clear()
        val ok = when (op) {
            "Connect" -> machine.connect()

            "ReceiveVersion" -> machine.receiveVersion(IdBanner())

            "ReceiveNonKexPacket" -> machine.authorizeNonKexPacket("non-kex")

            "UnexpectedKexInit" -> machine.unexpectedKexInit("duplicate")

            "StrictInit", "PlainInit" -> {
                recorder.strictKexNegotiated = op == "StrictInit"
                machine.receiveKexInit(SshMsgKexinit())
            }

            "ReceiveKex.DhReply" -> machine.receiveKexDhReply(SshMsgKexdhReply())

            "ReceiveKex.DhGexGroup" -> machine.receiveKexDhGexGroup(SshMsgKexDhGexGroup())

            "ReceiveKex.DhGexReply" -> machine.receiveKexDhGexReply(SshMsgKexDhGexReply())

            "ReceiveKex.EcdhReply" -> machine.receiveKexEcdhReply(SshMsgKexEcdhReply())

            "HostKeyVerified" -> machine.hostKeyVerified { actions += "commit" }

            "ReceiveNewKeys" -> machine.receiveNewKeys()

            "ReceiveServiceAccept" -> machine.receiveServiceAccept("ssh-userauth")

            "WrongService" -> machine.receiveServiceAccept("unrelated")

            "BeginAuthentication" -> machine.beginAuthentication()

            "AuthenticationSuccess" -> machine.authenticationSuccess()

            "AuthenticationFailure" -> machine.authenticationFailure()

            "AuthorizeAuthenticationPacket" -> machine.authorizeAuthenticationPacket()

            "AuthorizeAuthenticatedPacket" -> machine.authorizeAuthenticatedPacket()

            "AuthorizeConnectionPacket" -> machine.authorizeConnectionPacket()

            "AuthorizeExtInfo" -> machine.authorizeExtInfo()

            "ReceiveUserauthInfoRequest" -> machine.receiveUserauthInfoRequest(SshMsgUserauthInfoRequest())

            "ReceiveUserauthBanner" -> machine.receiveUserauthBanner(SshMsgUserauthBanner())

            "OpenChannel" -> machine.openChannel("session", 7, 10, 4)

            "ReceiveChannelOpenConfirmation" -> machine.receiveChannelOpenConfirmation(SshMsgChannelOpenConfirmation())

            "ReceiveChannelOpenFailure" -> machine.receiveChannelOpenFailure(SshMsgChannelOpenFailure())

            "SendChannelRequest" -> machine.sendChannelRequest(7, "exec", true, SshMsgChannelRequest())

            "ReceiveChannelSuccess" -> machine.receiveChannelSuccess(7)

            "ReceiveChannelFailure" -> machine.receiveChannelFailure(7)

            "SendGlobalRequest" -> machine.sendGlobalRequest(payload, reply)

            "ReceiveGlobalRequest" -> machine.receiveGlobalRequest(SshMsgGlobalRequest())

            "ReceiveGlobalSuccess" -> machine.receiveGlobalSuccess(payload)

            "ReceiveGlobalFailure" -> machine.receiveGlobalFailure()

            "ReceiveIgnore" -> machine.receiveIgnore()

            "ReceiveDebug" -> machine.receiveDebug(SshMsgDebug())

            "Disconnect" -> machine.disconnect()

            "PeerRekey" -> machine.receivePeerRekey()

            "ByteLimitRekey" -> machine.requestByteLimitRekey()

            "TimerRekey" -> machine.requestTimerRekey()

            else -> error(op)
        }
        actions.forEach(::effect)
        val live = !machine.isDisconnected()
        observe(
            ok,
            machine.activeState("stateMachine"),
            machine.isStrictKexEnabled(),
            early.getBoolean(machine),
            live && recorder.authenticationRequestPending,
            live && recorder.rekeying,
            machine.isPostAuthenticated(),
            machine.isKexInProgress(),
        )
    }
}

internal suspend fun History.channel(ops: List<String>) {
    val machine = SshChannelStateMachine(
        when (ops.first()) {
            "AllocateLocalOpen" -> SshChannelState.OPENING
            "AcceptRemoteOpen" -> SshChannelState.OPEN
            else -> error(ops.first())
        },
    )
    track(machine)
    observe(true, machine.state)
    val record: suspend (SshChannelAcceptedTransition) -> Unit = { step ->
        effect("callback")
        step.effects.map { it.name }.sorted().forEach(::effect)
    }
    for (op in ops.drop(1)) {
        val ok = when (op) {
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
            "Disconnect" -> machine.disconnect(record)
            else -> error(op)
        }
        observe(ok, machine.state)
    }
}

internal suspend fun History.sftp(ops: List<String>) {
    val machine = SftpStateMachine()
    track(machine)
    val slots = arrayOf(SftpRequest(), SftpRequest())
    val action = { effect("action") }
    for (command in ops) {
        val op = command.substringBefore('@')
        val slot = slots[command.substringAfter('@', "1").toInt() - 1]
        val ok = when (op) {
            "SendInit" -> machine.sendInit()

            "ReceiveVersion" -> machine.receiveVersion()

            "OpenFile" -> machine.openFile(slot, action)

            "OpenDir" -> machine.openDir(slot, action)

            "ReadFile" -> machine.readFile(slot, action)

            "ReadDir" -> machine.readDir(slot, action)

            "WriteFile" -> machine.writeFile(slot, action)

            "CloseHandle" -> machine.closeHandle(slot, action)

            "Request" -> machine.request(slot, action)

            "RequestName" -> machine.requestName(slot, action)

            "RequestStatus" -> machine.requestStatus(slot, action)

            "ReceiveData" -> machine.receiveData(slot)

            "ReceiveHandle" -> machine.receiveHandle(slot)

            "ReceiveName" -> machine.receiveName(slot)

            "ReceiveAttrs" -> machine.receiveAttrs(slot)

            "ReceiveStatus" -> machine.receiveStatus(slot)

            "Disconnect" -> machine.disconnect {
                slots.fill(SftpRequest())
                action()
            }

            else -> error(op)
        }
        observe(ok, machine.state, slots[0].kind ?: "None", slots[1].kind ?: "None")
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal suspend fun History.global(ops: List<String>) {
    val machine = GlobalRequestStateMachine()
    track(machine, "machine")
    val requests = mutableListOf<CompletableDeferred<ByteArray?>>()
    val cause = IllegalStateException("disconnected")
    machine.trace = object : SshProtocolTraceSink {
        override fun nextId() = error("Unexpected packet")
        override fun requestId(token: Any) = requests.indexOf(token) + 1
        override fun record(kind: String, id: Int, value: Int) {
            if (kind == "Global") effect("registered")
        }
    }
    for (op in ops) {
        val ok = when (op) {
            "Submit" -> {
                val request = CompletableDeferred<ByteArray?>()
                val id = requests.size + 1
                machine.register(request, byteArrayOf()).also {
                    if (it) {
                        requests += request
                        request.invokeOnCompletion { error ->
                            val outcome = when {
                                error != null -> "closed"
                                request.getCompleted() == null -> "Failure"
                                else -> "Success"
                            }
                            effect("$outcome$id")
                        }
                    } else {
                        check(!request.isCompleted)
                    }
                }
            }

            "Select@1", "Select@2" -> machine.writing(requests.getOrNull(op.last().digitToInt() - 1) ?: CompletableDeferred())

            "Receive" -> machine.receiveReply()

            "Success" -> machine.success(byteArrayOf(42))

            "Failure" -> machine.failure()

            "Disconnect" -> machine.disconnect(cause)

            else -> error(op)
        }
        fun prefix(name: String) = machine.javaClass.getDeclaredField(name).apply { isAccessible = true }.getInt(machine)
        var index = 0
        val states = requests.map { result ->
            when {
                !result.isCompleted -> when (index++) {
                    in 0 until prefix("received") -> "Received"
                    in 0 until prefix("selected") -> "Selected"
                    else -> "Registered"
                }

                result.isCancelled -> {
                    check(runCatching { result.await() }.exceptionOrNull() === cause)
                    "Closed"
                }

                result.await() == null -> "Failure"

                else -> {
                    check(result.await().contentEquals(byteArrayOf(42)))
                    "Success"
                }
            }
        }
        observe(ok, machine.activeState("machine"), *states.toTypedArray())
    }
}

internal suspend fun History.advertisements(ops: List<String>) {
    val machine = HostKeyUpdateStateMachine()
    track(machine, "machine")
    for (op in ops) {
        check(op == "Advertise")
        val ok = machine.receive { effect("begin") }
        observe(ok, machine.activeState("machine"))
    }
}
