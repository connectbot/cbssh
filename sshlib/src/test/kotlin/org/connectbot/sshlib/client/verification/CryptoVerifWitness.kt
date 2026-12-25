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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.client.FakeSshServer
import org.connectbot.sshlib.client.SessionChannel
import org.connectbot.sshlib.client.SshConnection
import org.connectbot.sshlib.protocol.SshEnums
import org.connectbot.sshlib.transport.PacketIO
import org.connectbot.sshlib.transport.PipedTransport
import org.connectbot.sshlib.transport.SshProtocolTraceSink
import java.io.File

/** Called by isolated test copies of the client. The test dispatcher runs one trial at a time. */
object CryptoVerifInputs {
    private var pending: MutableMap<String, ByteArray>? = null
    internal var priorHash: ByteArray? = null

    // A private mutation substitutes the first rekey hash for the session ID.
    fun previousHash(): ByteArray = checkNotNull(priorHash).copyOf()

    fun record(name: String, bytes: ByteArray) {
        val active = pending ?: return
        check(active.put(name, bytes.copyOf()) == null) { "Duplicate input $name" }
    }

    internal fun during(enabled: Boolean, dispatch: () -> Unit): Map<String, ByteArray> {
        check(pending == null)
        if (enabled) pending = mutableMapOf()
        return try {
            dispatch()
            pending.orEmpty()
        } finally {
            pending = null
        }
    }
}

private val accepted = setOf("Accept", "AcceptRight", "PeerFirst", "PeerFirstRight")
private val traced = accepted + setOf("BadSignature", "BadRekeySignature", "ChangedHost", "BadSecondRekeySignature", "ChangedSecondHost")

private class Decision(
    private val observations: Observations,
    private val staged: () -> Boolean,
) : HostKeyVerifier,
    SshProtocolTraceSink {
    var release = CompletableDeferred<Boolean>()
    var offered: PublicKey? = null
    var inbound = 0
    var outbound = 0
    var newKeys = 0
    private var next = 0
    private var sent = 0

    override suspend fun verify(key: PublicKey): Boolean {
        check(offered == null)
        offered = key
        val accepted = release.await()
        if (accepted) observations.event("endC")
        return accepted
    }

    override fun nextId() = ++next
    override fun requestId(token: Any) = error("Unexpected request during exchange")

    override fun record(kind: String, id: Int, value: Int) {
        when (kind) {
            "Enqueued" -> if (value == SshEnums.MessageType.SSH_MSG_NEWKEYS.id().toInt()) {
                check(staged()) { "NEWKEYS queued without staged protection" }
                observations.event("Schedule")
                newKeys++
            }

            "Written" -> when (value) {
                SshEnums.MessageType.SSH_MSG_NEWKEYS.id().toInt() -> {
                    observations.event("SendNewKeys")
                    sent = 0
                }

                SshEnums.MessageType.SSH_MSG_CHANNEL_DATA.id().toInt() -> observations.event("Sent.C.${sent++}")
            }

            "InboundKeys" -> {
                observations.event("ReceiveNewKeysD")
                inbound++
                if (inbound == outbound) observations.event("InstalledC")
            }

            "OutboundKeys" -> {
                outbound++
                if (inbound == outbound) observations.event("InstalledC")
            }
        }
    }

    fun installed(count: Int) = !staged() && newKeys == count && inbound == count && outbound == count
}

/** Exercise the real client, with only the test server and the trust callback under test control. */
@OptIn(ExperimentalCoroutinesApi::class)
private class ExchangeTrial(
    private val profile: VerificationProfile,
    private val scenario: String,
    private val capture: Boolean,
    private val fault: String,
) {
    val observations = Observations()
    private lateinit var connection: SshConnection
    private val decision = Decision(observations) { connection.field("pendingProtection") != null }
    private lateinit var server: FakeSshServer
    private var exchange: FakeSshServer.Exchange? = null
    private var protection: CryptoVerifEpoch? = null
    private var beforeReply: Long? = null
    private var afterNewKeys: Long? = null
    private var installed = 0
    private var combined: ByteArray? = null

    // Only the private JVM copies read this property. A rekey record control
    // must leave the old-key exchange packets untouched.
    private fun selectFault(records: Boolean = false) {
        val site = fault.substringAfter('.')
        val enabled = fault.startsWith("${observations.epoch}.") && site.startsWith("record-") == records
        System.setProperty("cbssh.crypto.fault", if (enabled) site else "-")
    }

    private fun install(io: PacketIO) {
        val keys = checkNotNull(protection)
        // The peer calls this only after reading the client's NEWKEYS.
        observations.event("ReceiveNewKeys")
        // PacketIO's first argument is always its sending direction.
        io.enableAead(keys.toClient, keys.fromClient)
        installed++
        observations.event("InstalledS")
    }

    private fun configurePeer() {
        server.kexAlgorithms = profile.kex
        server.encryptionAlgorithm = profile.cipher
        server.strictExchange = true
        server.observeExchange = {
            exchange = it
            beforeReply = protection?.toClient?.count
            observations.event("endS")
        }
        server.observeNewKeys = {
            afterNewKeys = protection?.toClient?.count
            observations.event("SendNewKeysD")
        }
        if (capture) server.observeHybridSecrets = { pq, classical -> combined = pq + classical }
        server.installAead = ::install
        server.signOtherExchangeHash = scenario == "BadSignature"
        server.transformKexServerPublic = { share ->
            when (scenario) {
                "Short" -> share.copyOf(share.size - 1)
                "Long" -> share.copyOf(share.size + 1)
                "InvalidPoint" -> share.copyOf().also { it.fill(0, if (profile.hash == "SHA-384") 1568 else 1088) }
                else -> share
            }
        }
    }

    private suspend fun open(scope: TestScope): SessionChannel {
        val channel = scope.backgroundScope.async { connection.openSessionChannel() }
        val request = server.awaitChannelOpen()
        server.sendChannelOpenConfirmation(request.senderChannel().toInt(), 42)
        return checkNotNull(channel.await())
    }

    private suspend fun transfer(session: SessionChannel, keys: CryptoVerifEpoch) = with(observations) {
        val sent = keys.fromClient.count
        val received = keys.toClient.count
        fun payload(text: String): ByteArray {
            val data = text.encodeToByteArray()
            if (scenario.endsWith("Right")) data.fill(0)
            return data
        }

        fun delivered(direction: Char, index: Int, actual: ByteArray) {
            val choice = if (actual.all { it == 0.toByte() }) "right" else "left"
            event("Delivered.$direction.$index.$choice.${actual.size}")
        }

        suspend fun fromClient(index: Int) {
            val outgoing = payload("$epoch request $index")
            session.write(outgoing)
            val actual = server.awaitChannelData().data().data()
            expect("clientData$index", outgoing.contentEquals(actual) && keys.fromClient.count == sent + index + 1)
            delivered('C', index, actual)
        }

        suspend fun fromServer(index: Int) {
            val incoming = payload("$epoch reply $index")
            server.sendChannelData(session.localChannelNumber, incoming)
            check(keys.toClient.count == received + index + 1)
            event("Sent.D.$index")
            val actual = checkNotNull(session.read())
            expect("serverData$index", incoming.contentEquals(actual) && keys.toClient.count == received + index + 1)
            delivered('D', index, actual)
        }

        repeat(2) { index ->
            if (scenario.startsWith("PeerFirst")) {
                fromServer(index)
                fromClient(index)
            } else {
                fromClient(index)
                fromServer(index)
            }
        }
    }

    private fun beforeDecision(
        pin: ByteArray,
        history: List<CryptoVerifEpoch>,
    ): CryptoVerifEpoch = with(observations) {
        val next = CryptoVerifEpoch(profile, checkNotNull(exchange), this, history.lastOrNull())
        val prior = history.size
        next.checkTranscript()
        expect("trust", decision.offered != null)
        expect("held", decision.installed(prior) && installed == prior)
        next.verifyInputs(connection, pin, checkNotNull(decision.offered))
        next.verifyDerivation()
        selectFault(records = true)
        next.verifyRecords(history)
        selectFault()
        protection = next
        next
    }

    // A missing reset can already prevent the first protected service request
    // or reply. Check each wire counter before asking whether connect succeeded.
    private fun counters(keys: CryptoVerifEpoch) = with(observations) {
        val io = connection.field("packetIO") as PacketIO
        expect("sendSequence", io.counter("send") == keys.fromClient.count)
        expect("receiveSequence", io.counter("receive") == keys.toClient.count)
    }

    private fun active(keys: CryptoVerifEpoch, count: Int) = with(observations) {
        expect("activation", decision.installed(count) && installed == count)
        expect("strict", connection.machine.isStrictKexEnabled())
        expect("sessionId", keys.sessionId.contentEquals(connection.field("sessionId") as? ByteArray))
        expect("retired", connection.field("sharedSecret") == null && connection.field("exchangeHash") == null)
        event("Active")
    }

    private suspend fun refused(prior: Int) = with(observations) {
        expect("untrusted", decision.offered == null)
        expect("noInstall", decision.installed(prior) && installed == prior)
        val disconnect = server.awaitDisconnect()
        expect("disconnect", disconnect.reasonCode() == SshEnums.DisconnectReason.SSH_DISCONNECT_KEY_EXCHANGE_FAILED)
        if (scenario in traced) {
            val cause = when (disconnect.description().value()) {
                "Host key changed during re-key" -> "pin"
                "Server signature verification failed" -> "signature"
                else -> error("Unexpected reason for rejecting the exchange")
            }
            event("Rejected.$cause")
        }
    }

    private suspend fun TestScope.exchangeAndTransfer() {
        selectFault()
        val pin = server.serverHostKeyBlob
        val handshake = backgroundScope.async { connection.connect() }
        val initialInputs = CryptoVerifInputs.during(capture) { runCurrent() }
        if (scenario in setOf("Short", "Long", "InvalidPoint", "BadSignature")) {
            val reply = checkNotNull(exchange)
            val offered = CryptoVerifEpoch(profile, reply, observations, null)
            val share = reply.serverShare
            val intended = when (scenario) {
                "Short" -> share.size == profile.serverSize - 1
                "Long" -> share.size == profile.serverSize + 1
                "InvalidPoint" -> share.size == profile.serverSize && share.takeLast(32).all { it == 0.toByte() }
                else -> share.size == profile.serverSize
            }
            val wrongHash = scenario == "BadSignature"
            observations.expect(
                "fixture",
                intended && offered.signatureValid() != wrongHash && (!wrongHash || offered.signatureValid(otherHash = true)),
            )
            observations.expect("protocolError", handshake.isCompleted && handshake.await() is ConnectResult.ProtocolError)
            refused(0)
            return
        }
        val initial = beforeDecision(pin, emptyList())
        decision.release.complete(scenario != "RejectHost")
        val initialKeys = CryptoVerifInputs.during(capture) { runCurrent() }
        if (scenario == "RejectHost") {
            observations.expect("rejected", handshake.isCompleted && handshake.await() is ConnectResult.HostKeyRejected)
            observations.expect("noInstall", installed == 0 && decision.installed(0))
            return
        }
        counters(initial)
        observations.expect("connected", handshake.isCompleted && handshake.await() is ConnectResult.Success)
        active(initial, 1)
        if (capture) initial.checkObservedBytes(initialInputs, initialKeys, checkNotNull(combined))
        val auth = backgroundScope.async { connection.authenticatePassword("user", "pass") }
        server.awaitUserauthRequest()
        server.sendUserauthSuccess()
        check(auth.await() == AuthResult.Success)
        val session = open(this)
        transfer(session, initial)

        val history = mutableListOf(initial)
        for (epoch in listOf("rekey", "rekey2")) {
            observations.epoch = epoch
            val next = rekey(pin, history) ?: return
            transfer(session, next)
            history.add(next)
        }
        check(scenario in accepted)
    }

    private suspend fun TestScope.rekey(pin: ByteArray, history: List<CryptoVerifEpoch>): CryptoVerifEpoch? {
        val prior = history.size
        val previous = history.last()
        val rotate = scenario == if (prior == 1) "ChangedHost" else "ChangedSecondHost"
        val badSignature = scenario == if (prior == 1) "BadRekeySignature" else "BadSecondRekeySignature"
        val decline = scenario == if (prior == 1) "RejectRekey" else "RejectSecondRekey"
        if (fault == "rekey2.previous-session-id" && prior == 2) CryptoVerifInputs.priorHash = previous.hash
        selectFault()
        exchange = null
        decision.offered = null
        decision.release = CompletableDeferred()
        beforeReply = null
        afterNewKeys = null
        if (rotate) server.rotateHostKey()
        server.signOtherExchangeHash = badSignature
        combined = null
        server.initiateRekey()
        val nextInputs = CryptoVerifInputs.during(capture) { runCurrent() }
        if (rotate || badSignature) {
            val reply = checkNotNull(exchange)
            val offered = CryptoVerifEpoch(profile, reply, observations, previous)
            observations.expect(
                "binding",
                offered.signatureValid() == rotate && (!badSignature || offered.signatureValid(otherHash = true)) &&
                    pin.contentEquals(reply.hostKey) == badSignature,
            )
            refused(prior)
            return null
        }

        val next = beforeDecision(pin, history)
        observations.expect("fresh", history.none { it.hash.contentEquals(next.hash) })
        // The peer has already sent NEWKEYS. The next and last old-key packet
        // in the other direction must be the client's NEWKEYS.
        val oldSent = previous.fromClient.count
        val oldReceived = previous.toClient.count
        decision.release.complete(!decline)
        val nextKeys = CryptoVerifInputs.during(capture) { runCurrent() }
        if (decline) {
            observations.expect("rejected", connection.protocolExecutor.isClosed)
            observations.expect("noInstall", installed == prior && decision.installed(prior))
            return null
        }
        // The server sent exactly its signed reply and NEWKEYS under the old key.
        observations.expect(
            "serverSwitch",
            checkNotNull(beforeReply) + 2 == oldReceived && afterNewKeys == oldReceived && decision.inbound == prior + 1,
        )
        observations.expect(
            "switch",
            previous.fromClient.count == oldSent + 1 && previous.toClient.count == oldReceived &&
                server.rekeyCount.value == prior && next.fromClient.count == 0L && next.toClient.count == 0L,
        )
        counters(next)
        active(next, prior + 1)
        if (capture) next.checkObservedBytes(nextInputs, nextKeys, checkNotNull(combined))
        return next
    }

    fun run() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (clientSide, serverSide) = PipedTransport.create()
        server = FakeSshServer(serverSide, backgroundScope, dispatcher)
        configurePeer()
        server.start(ignoreTransportErrors = scenario !in accepted)
        connection = SshConnection(
            transport = clientSide,
            hostKeyVerifier = decision,
            kexAlgorithms = profile.kex + ",kex-strict-c-v00@openssh.com",
            hostKeyAlgorithms = "ssh-ed25519",
            encryptionAlgorithms = profile.cipher,
            coroutineDispatcher = dispatcher,
            rekeyIntervalMs = Long.MAX_VALUE,
        )
        connection.protocolTrace = decision
        try {
            withTimeout(5000) { this@runTest.exchangeAndTransfer() }
        } finally {
            CryptoVerifInputs.priorHash = null
            combined?.fill(0)
            connection.close()
            serverSide.close()
        }
    }
}

/** Input carries only public profile parameters. Never serialize a transcript, key, or packet. */
internal object CryptoVerifWitness {
    @JvmStatic
    fun main(args: Array<String>) {
        val capture = args.size == 3 && args.last() == "capture"
        require(args.size == 2 || capture)
        val (input, output) = args
        File(output).bufferedWriter().use { sink ->
            File(input).forEachLine { line ->
                val parts = line.split('\t')
                val (id, scenario, fault) = parts
                require(parts.size == 10)
                require(!capture || (scenario in accepted && fault == "-"))
                val trial = ExchangeTrial(VerificationProfile(parts.drop(3)), scenario, capture, fault)
                val result = try {
                    trial.run()
                    trial.observations.passed.joinToString(",")
                } catch (failure: Divergence) {
                    "Divergence=" + failure.observation
                } catch (failure: Throwable) {
                    throw AssertionError("Incomplete crypto observation $id $scenario", failure)
                }
                val trace = if (scenario in traced && fault == "-") {
                    "\t" + trial.observations.trace.joinToString(",")
                } else {
                    ""
                }
                sink.appendLine("$id\t$result$trace")
            }
        }
    }
}
