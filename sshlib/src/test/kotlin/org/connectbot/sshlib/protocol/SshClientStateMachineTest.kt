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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SshClientStateMachineTest {
    @Test
    fun `lifecycle queries track initial exchange authentication rekey and disconnect`() = runTest {
        val machine = SshClientStateMachine(RecordingCallbacks())
        assertFalse(machine.isKexInProgress())
        assertFalse(machine.isPostAuthenticated())
        assertFalse(machine.isDisconnected())
        assertTrue(machine.connect())
        assertFalse(machine.isKexInProgress())
        assertTrue(machine.receiveVersion(IdBanner()))
        assertTrue(machine.isKexInProgress())
        assertTrue(machine.isWaitingForKexInit())
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))
        assertTrue(machine.isKexInProgress())
        assertFalse(machine.isWaitingForKexInit())
        assertTrue(machine.receiveKexEcdhReply(SshMsgKexEcdhReply()))
        assertTrue(machine.isKexInProgress())
        assertTrue(machine.hostKeyVerified())
        assertTrue(machine.isKexInProgress())
        assertTrue(machine.receiveNewKeys())
        assertFalse(machine.isKexInProgress())
        assertFalse(machine.isPostAuthenticated())
        assertTrue(machine.receiveServiceAccept("ssh-userauth"))
        assertTrue(machine.isPostAuthenticated())
        assertTrue(machine.beginAuthentication())
        assertTrue(machine.authenticationSuccess())
        assertTrue(machine.isPostAuthenticated())
        assertTrue(machine.requestByteLimitRekey())
        assertFalse(machine.isPostAuthenticated())
        assertTrue(machine.isKexInProgress())
        assertTrue(machine.isWaitingForKexInit())
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))
        assertTrue(machine.receiveKexEcdhReply(SshMsgKexEcdhReply()))
        assertTrue(machine.hostKeyVerified())
        assertTrue(machine.receiveNewKeys())
        assertFalse(machine.isKexInProgress())
        assertTrue(machine.isPostAuthenticated())
        assertTrue(machine.disconnect())
        assertTrue(machine.isDisconnected())
        assertFalse(machine.isPostAuthenticated())
        assertFalse(machine.isKexInProgress())
    }

    @Test
    fun `host key completion is required before NEWKEYS and cannot be replayed`() = runTest {
        val callbacks = RecordingCallbacks()
        val machine = SshClientStateMachine(callbacks)
        assertFalse(machine.hostKeyVerified())
        assertTrue(machine.connect())
        assertTrue(machine.receiveVersion(IdBanner()))
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))
        assertTrue(machine.receiveKexEcdhReply(SshMsgKexEcdhReply()))
        assertFalse("sendNewKeys" in callbacks.actions)
        assertFalse(machine.receiveNewKeys())
        assertFalse(machine.authorizeAuthenticatedPacket())
        assertTrue(machine.hostKeyVerified())
        assertFalse(machine.hostKeyVerified())
        assertEquals(1, callbacks.actions.count { it == "sendNewKeys" })
        assertTrue(machine.receiveNewKeys())
    }

    @Test
    fun `authorization waits for a suspended valid transition`() = runTest {
        val callbacks = RecordingCallbacks()
        val machine = authenticatedMachine(callbacks)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        callbacks.channelRequestHook = {
            entered.complete(Unit)
            release.await()
        }

        val request = async {
            machine.sendChannelRequest(7, "window-change", false, SshMsgChannelRequest())
        }
        entered.await()
        val authorization = async { machine.authorizeAuthenticatedPacket() }

        release.complete(Unit)

        assertTrue(request.await())
        assertTrue(authorization.await())
    }

    @Test
    fun `automatic rekey requires successful authentication`() = runTest {
        val callbacks = RecordingCallbacks()
        val machine = authenticationReadyMachine(callbacks)
        suspend fun assertDeferred() {
            callbacks.actions.clear()
            assertFalse(machine.requestByteLimitRekey())
            assertFalse(machine.requestTimerRekey())
            assertTrue(callbacks.actions.isEmpty())
            assertFalse(machine.isKexInProgress())
        }
        assertDeferred()
        assertTrue(machine.beginAuthentication())
        assertDeferred()
        assertTrue(machine.authenticationFailure())
        assertDeferred()
        assertTrue(machine.beginAuthentication())
        assertTrue(machine.authenticationSuccess())
        callbacks.actions.clear()
        assertTrue(machine.requestTimerRekey())
        assertEquals(listOf("rekeyStarted", "sendKexInit"), callbacks.actions)
    }

    @Test
    fun `pending authorization cannot bypass authentication`() = runTest {
        val callbacks = RecordingCallbacks()
        val machine = authenticationReadyMachine(callbacks)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        callbacks.kexInitHook = {
            entered.complete(Unit)
            release.await()
        }

        val rekey = async { machine.receivePeerRekey() }
        entered.await()
        val authorization = async { machine.authorizeAuthenticatedPacket() }

        release.complete(Unit)

        assertTrue(rekey.await())
        assertFalse(authorization.await())
    }

    @Test
    fun `network events cannot bypass authentication guards`() = runTest {
        val callbacks = RecordingCallbacks()
        val machine = SshClientStateMachine(callbacks)

        assertFalse(machine.authenticationSuccess())
        assertFalse(machine.authenticationFailure())
        assertFalse(machine.authorizeAuthenticationPacket())
        assertFalse(machine.authorizeAuthenticatedPacket())
        assertFalse(machine.openChannel("session", 0, 1024, 1024))
        assertFalse("authenticationSuccess" in callbacks.actions)
        assertFalse("sendChannelOpen" in callbacks.actions)
    }

    @Test
    fun `authentication success is an explicit state transition`() = runTest {
        val callbacks = RecordingCallbacks()
        val machine = SshClientStateMachine(callbacks)

        assertTrue(machine.connect())
        assertTrue(machine.receiveVersion(IdBanner()))
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))
        assertTrue(machine.receiveKexDhReply(SshMsgKexdhReply()))
        assertTrue(machine.hostKeyVerified())
        assertTrue(machine.receiveNewKeys())
        assertTrue(machine.receiveServiceAccept("ssh-userauth"))

        assertFalse(machine.authorizeAuthenticationPacket())
        assertFalse(machine.authorizeAuthenticatedPacket())
        assertFalse(machine.authenticationSuccess())
        assertTrue(machine.beginAuthentication())
        assertTrue(machine.authorizeAuthenticationPacket())
        assertTrue(machine.authenticationSuccess())
        assertFalse(machine.authenticationSuccess())
        assertFalse(machine.authorizeAuthenticationPacket())
        assertTrue(machine.authorizeAuthenticatedPacket())
        assertTrue(machine.openChannel("session", 0, 1024, 1024))
    }

    @Test
    fun `authentication requests cannot overlap without a server response`() = runTest {
        val callbacks = RecordingCallbacks()
        val machine = SshClientStateMachine(callbacks)

        assertTrue(machine.connect())
        assertTrue(machine.receiveVersion(IdBanner()))
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))
        assertTrue(machine.receiveKexDhReply(SshMsgKexdhReply()))
        assertTrue(machine.hostKeyVerified())
        assertTrue(machine.receiveNewKeys())
        assertTrue(machine.receiveServiceAccept("ssh-userauth"))

        assertTrue(machine.beginAuthentication())
        assertFalse(machine.beginAuthentication())
        assertTrue(machine.authorizeAuthenticationPacket())
        assertTrue(machine.beginAuthentication())
    }

    @Test
    fun `typed rekey guard restores the authenticated state`() = runTest {
        val callbacks = RecordingCallbacks()
        val machine = SshClientStateMachine(callbacks)

        assertTrue(machine.connect())
        assertTrue(machine.receiveVersion(IdBanner()))
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))
        assertTrue(machine.receiveKexEcdhReply(SshMsgKexEcdhReply()))
        assertTrue(machine.hostKeyVerified())
        assertTrue(machine.receiveNewKeys())
        assertTrue(machine.receiveServiceAccept("ssh-userauth"))
        assertTrue(machine.beginAuthentication())
        assertTrue(machine.authenticationSuccess())

        assertTrue(machine.requestByteLimitRekey())
        assertTrue(callbacks.rekeying)
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))
        assertTrue(machine.receiveKexEcdhReply(SshMsgKexEcdhReply()))
        assertTrue(machine.hostKeyVerified())
        assertTrue(machine.receiveNewKeys())

        assertFalse(callbacks.rekeying)
        assertTrue(machine.authorizeAuthenticatedPacket())
    }

    @Test
    fun `strict kex sequence resets remain enabled across rekey`() = runTest {
        val callbacks = RecordingCallbacks().apply { strictKexNegotiated = true }
        val machine = SshClientStateMachine(callbacks)

        assertTrue(machine.connect())
        assertTrue(machine.receiveVersion(IdBanner()))
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))
        assertTrue(machine.receiveKexEcdhReply(SshMsgKexEcdhReply()))
        assertTrue(machine.hostKeyVerified())
        assertTrue(machine.receiveNewKeys())
        assertTrue(machine.receiveServiceAccept("ssh-userauth"))
        assertTrue(machine.beginAuthentication())
        assertTrue(machine.authenticationSuccess())

        callbacks.strictKexNegotiated = false
        assertTrue(machine.requestByteLimitRekey())
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))
        assertTrue(machine.receiveKexEcdhReply(SshMsgKexEcdhReply()))
        assertTrue(machine.hostKeyVerified())
        assertTrue(machine.receiveNewKeys())

        assertTrue(machine.isStrictKexEnabled())
        assertEquals(listOf(true, true), callbacks.outboundSequenceResets)
        assertEquals(listOf(true, true), callbacks.inboundSequenceResets)
        assertEquals(listOf(true, false), callbacks.initialKexExchanges)
    }

    @Test
    fun `strict initial kex rejects every non-kex packet after kex init`() = runTest {
        val callbacks = RecordingCallbacks().apply { strictKexNegotiated = true }
        val machine = SshClientStateMachine(callbacks)

        assertTrue(machine.connect())
        assertTrue(machine.receiveVersion(IdBanner()))
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))

        assertFalse(machine.authorizeNonKexPacket("unexpected non-KEX packet"))
        assertTrue("sendProtocolError:unexpected non-KEX packet" in callbacks.actions)
        assertFalse(machine.receiveIgnore())
    }

    @Test
    fun `strict kex retrospectively rejects a kex init that was not first`() = runTest {
        val callbacks = RecordingCallbacks().apply { strictKexNegotiated = true }
        val machine = SshClientStateMachine(callbacks)

        assertTrue(machine.connect())
        assertTrue(machine.receiveVersion(IdBanner()))
        assertTrue(machine.authorizeNonKexPacket("early IGNORE"))
        assertTrue(machine.receiveIgnore())
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))

        assertTrue(machine.isDisconnected())
        assertTrue(
            "sendProtocolError:SSH_MSG_KEXINIT was not the first packet during strict initial key exchange" in callbacks.actions,
        )
    }

    @Test
    fun `non-strict initial kex allows non-kex packet handling`() = runTest {
        val callbacks = RecordingCallbacks()
        val machine = SshClientStateMachine(callbacks)

        assertTrue(machine.connect())
        assertTrue(machine.receiveVersion(IdBanner()))
        assertTrue(machine.authorizeNonKexPacket("early IGNORE"))
        assertTrue(machine.receiveIgnore())
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))
        assertTrue(machine.authorizeNonKexPacket("IGNORE during non-strict KEX"))
    }

    @Test
    fun `strict rekey allows non-kex packet handling`() = runTest {
        val callbacks = RecordingCallbacks().apply { strictKexNegotiated = true }
        val machine = SshClientStateMachine(callbacks)

        assertTrue(machine.connect())
        assertTrue(machine.receiveVersion(IdBanner()))
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))
        assertTrue(machine.receiveKexEcdhReply(SshMsgKexEcdhReply()))
        assertTrue(machine.hostKeyVerified())
        assertTrue(machine.receiveNewKeys())
        assertTrue(machine.receiveServiceAccept("ssh-userauth"))
        assertTrue(machine.beginAuthentication())
        assertTrue(machine.authenticationSuccess())

        assertTrue(machine.requestByteLimitRekey())
        assertTrue(machine.authorizeNonKexPacket("IGNORE during rekey"))
        assertTrue(machine.receiveIgnore())
    }

    @Test
    fun `a second kex init during key exchange is fatal`() = runTest {
        val callbacks = RecordingCallbacks()
        val machine = SshClientStateMachine(callbacks)

        assertTrue(machine.connect())
        assertTrue(machine.receiveVersion(IdBanner()))
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))
        assertTrue(machine.unexpectedKexInit("duplicate KEXINIT"))

        assertTrue("sendProtocolError:duplicate KEXINIT" in callbacks.actions)
        assertFalse(machine.receiveKexDhReply(SshMsgKexdhReply()))
        assertFalse(machine.receiveKexInit(SshMsgKexinit()))
    }

    @Test
    fun `reply bearing global requests and outcomes require authenticated state`() = runTest {
        val callbacks = RecordingCallbacks()
        val machine = authenticationReadyMachine(callbacks)
        val reply = CompletableDeferred<ByteArray?>()
        assertFalse(machine.sendGlobalRequest(byteArrayOf(), reply))
        assertFalse(machine.receiveGlobalSuccess(byteArrayOf()))
        assertFalse(machine.receiveGlobalFailure())
        assertTrue(machine.beginAuthentication())
        assertTrue(machine.authenticationSuccess())
        callbacks.actions.clear()
        assertTrue(machine.sendGlobalRequest(byteArrayOf(), reply))
        assertTrue(machine.receiveGlobalSuccess(byteArrayOf()))
        assertTrue(machine.receiveGlobalFailure())
        assertEquals(listOf("sendGlobalRequest", "completeGlobalRequestSuccess", "completeGlobalRequestFailure"), callbacks.actions)
        assertTrue(machine.requestByteLimitRekey())
        assertFalse(machine.sendGlobalRequest(byteArrayOf(), reply))
        assertFalse(machine.receiveGlobalFailure())
    }

    @Test
    fun `raw KStateMachine and event hierarchy are private`() {
        val machineField = SshClientStateMachine::class.java.getDeclaredField("stateMachine")
        assertTrue(Modifier.isPrivate(machineField.modifiers))

        val eventClass = SshClientStateMachine::class.java.declaredClasses.single { it.simpleName == "SshEvent" }
        assertTrue(Modifier.isPrivate(eventClass.modifiers))
        val processMethod = SshClientStateMachine::class.java.declaredMethods.single { it.name == "process" }
        assertTrue(Modifier.isPrivate(processMethod.modifiers))
    }

    private suspend fun authenticationReadyMachine(callbacks: RecordingCallbacks): SshClientStateMachine = SshClientStateMachine(callbacks).also { machine ->
        assertTrue(machine.connect())
        assertTrue(machine.receiveVersion(IdBanner()))
        assertTrue(machine.receiveKexInit(SshMsgKexinit()))
        assertTrue(machine.receiveKexDhReply(SshMsgKexdhReply()))
        assertTrue(machine.hostKeyVerified())
        assertTrue(machine.receiveNewKeys())
        assertTrue(machine.receiveServiceAccept("ssh-userauth"))
    }

    private suspend fun authenticatedMachine(callbacks: RecordingCallbacks): SshClientStateMachine = authenticationReadyMachine(callbacks).also { machine ->
        assertTrue(machine.beginAuthentication())
        assertTrue(machine.authenticationSuccess())
    }

    internal class RecordingCallbacks : SshClientCallbacks {
        val actions = mutableListOf<String>()
        var kexInitHook: suspend () -> Unit = {}
        var channelRequestHook: suspend () -> Unit = {}
        var rekeying = false
        var authenticationRequestPending = false
        var strictKexNegotiated = false
        val initialKexExchanges = mutableListOf<Boolean>()
        val outboundSequenceResets = mutableListOf<Boolean>()
        val inboundSequenceResets = mutableListOf<Boolean>()

        override fun sendVersion() {
            actions += "sendVersion"
        }
        override fun receiveVersion(banner: IdBanner) {
            actions += "receiveVersion"
        }
        override suspend fun sendKexInit() {
            actions += "sendKexInit"
            kexInitHook()
        }
        override fun receiveKexInit(msg: SshMsgKexinit, initialExchange: Boolean): Boolean {
            actions += "receiveKexInit"
            initialKexExchanges += initialExchange
            return strictKexNegotiated
        }
        override suspend fun sendKexExchangeInit() {
            actions += "sendKexExchangeInit"
        }
        override fun receiveKexDhReply(msg: SshMsgKexdhReply) {
            actions += "receiveKexDhReply"
        }
        override fun receiveKexEcdhReply(msg: SshMsgKexEcdhReply) {
            actions += "receiveKexEcdhReply"
        }
        override fun receiveKexDhGexReply(msg: SshMsgKexDhGexReply) {
            actions += "receiveKexDhGexReply"
        }
        override fun isRekeying(): Boolean = rekeying
        override fun isAuthenticationRequestPending(): Boolean = authenticationRequestPending
        override fun authenticationRequestStarted() {
            authenticationRequestPending = true
        }
        override fun authenticationRequestResponseReceived() {
            authenticationRequestPending = false
        }
        override fun rekeyStarted() {
            actions += "rekeyStarted"
            rekeying = true
        }
        override fun rekeyComplete() {
            actions += "rekeyComplete"
            rekeying = false
        }
        override suspend fun sendKexDhGexInit() {
            actions += "sendKexDhGexInit"
        }
        override suspend fun sendNewKeys(resetSequenceNumber: Boolean) {
            actions += "sendNewKeys"
            outboundSequenceResets += resetSequenceNumber
        }
        override fun receiveNewKeys(resetSequenceNumber: Boolean) {
            actions += "receiveNewKeys"
            inboundSequenceResets += resetSequenceNumber
        }
        override fun activateEncryption() {
            actions += "activateEncryption"
        }
        override suspend fun sendClientExtInfo() {
            actions += "sendClientExtInfo"
        }
        override suspend fun sendServiceRequest(service: String) {
            actions += "sendServiceRequest"
        }
        override fun receiveServiceAccept(service: String) {
            actions += "receiveServiceAccept"
        }
        override fun startAuthentication() {
            actions += "startAuthentication"
        }
        override fun authenticationSuccess() {
            actions += "authenticationSuccess"
            authenticationRequestPending = false
        }
        override fun authenticationFailure() {
            actions += "authenticationFailure"
            authenticationRequestPending = false
        }
        override fun receiveUserauthInfoRequest(msg: SshMsgUserauthInfoRequest) {
            actions += "receiveUserauthInfoRequest"
        }
        override fun receiveUserauthBanner(msg: SshMsgUserauthBanner) {
            actions += "receiveUserauthBanner"
        }
        override suspend fun sendChannelOpen(
            channelType: String,
            localChannelNumber: Int,
            initialWindowSize: Int,
            maxPacketSize: Int,
        ) {
            actions += "sendChannelOpen"
        }
        override suspend fun receiveChannelOpenConfirmation(msg: SshMsgChannelOpenConfirmation) {
            actions += "receiveChannelOpenConfirmation"
        }
        override suspend fun receiveChannelOpenFailure(msg: SshMsgChannelOpenFailure) {
            actions += "receiveChannelOpenFailure"
        }
        override suspend fun sendChannelRequest(
            recipientChannel: Int,
            requestType: String,
            wantReply: Boolean,
            message: SshMsgChannelRequest,
        ) {
            actions += "sendChannelRequest"
            channelRequestHook()
        }
        override fun receiveChannelSuccess(recipientChannel: Int) {
            actions += "receiveChannelSuccess"
        }
        override fun receiveChannelFailure(recipientChannel: Int) {
            actions += "receiveChannelFailure"
        }
        override suspend fun sendGlobalRequest(payload: ByteArray, reply: CompletableDeferred<ByteArray?>) {
            actions += "sendGlobalRequest"
        }
        override suspend fun completeGlobalRequestSuccess(payload: ByteArray) {
            actions += "completeGlobalRequestSuccess"
        }
        override suspend fun completeGlobalRequestFailure() {
            actions += "completeGlobalRequestFailure"
        }
        override suspend fun receiveGlobalRequest(msg: SshMsgGlobalRequest) {
            actions += "receiveGlobalRequest"
        }
        override fun debug(msg: SshMsgDebug) {
            actions += "debug"
        }
        override fun ignore() {
            actions += "ignore"
        }
        override suspend fun disconnect() {
            actions += "disconnect"
        }
        override suspend fun sendProtocolError(description: String) {
            actions += "sendProtocolError:$description"
        }
        var phase = "Unconnected"
        override fun onStateEnter(stateName: String) {
            phase = stateName
        }
        override fun onStateExit(stateName: String) = Unit
    }
}
