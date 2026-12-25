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

import io.kaitai.struct.ByteBufferKaitaiStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bouncycastle.pqc.crypto.ntruprime.SNTRUPrimeKEMGenerator
import org.bouncycastle.pqc.crypto.ntruprime.SNTRUPrimeParameters
import org.bouncycastle.pqc.crypto.ntruprime.SNTRUPrimePublicKeyParameters
import org.connectbot.sshlib.SshSigning
import org.connectbot.sshlib.crypto.CipherEntry
import org.connectbot.sshlib.crypto.EncryptionInstance
import org.connectbot.sshlib.crypto.KeyDerivation
import org.connectbot.sshlib.crypto.MacEntry
import org.connectbot.sshlib.crypto.MlKemTestServer
import org.connectbot.sshlib.crypto.SshPublicKeyEncoder
import org.connectbot.sshlib.crypto.X25519ProviderFactory
import org.connectbot.sshlib.crypto.encodeMpint
import org.connectbot.sshlib.crypto.encodeSshString
import org.connectbot.sshlib.protocol.ChannelRequestExitSignal
import org.connectbot.sshlib.protocol.ChannelRequestExitStatus
import org.connectbot.sshlib.protocol.InvalidMessage
import org.connectbot.sshlib.protocol.SshEnums
import org.connectbot.sshlib.protocol.SshMsgChannelClose
import org.connectbot.sshlib.protocol.SshMsgChannelData
import org.connectbot.sshlib.protocol.SshMsgChannelEof
import org.connectbot.sshlib.protocol.SshMsgChannelFailure
import org.connectbot.sshlib.protocol.SshMsgChannelOpen
import org.connectbot.sshlib.protocol.SshMsgChannelOpenConfirmation
import org.connectbot.sshlib.protocol.SshMsgChannelOpenFailure
import org.connectbot.sshlib.protocol.SshMsgChannelRequest
import org.connectbot.sshlib.protocol.SshMsgChannelSuccess
import org.connectbot.sshlib.protocol.SshMsgChannelWindowAdjust
import org.connectbot.sshlib.protocol.SshMsgDisconnect
import org.connectbot.sshlib.protocol.SshMsgExtInfo
import org.connectbot.sshlib.protocol.SshMsgGlobalRequest
import org.connectbot.sshlib.protocol.SshMsgIgnore
import org.connectbot.sshlib.protocol.SshMsgKexEcdhInit
import org.connectbot.sshlib.protocol.SshMsgKexEcdhReply
import org.connectbot.sshlib.protocol.SshMsgKexinit
import org.connectbot.sshlib.protocol.SshMsgPing
import org.connectbot.sshlib.protocol.SshMsgPong
import org.connectbot.sshlib.protocol.SshMsgServiceAccept
import org.connectbot.sshlib.protocol.SshMsgServiceRequest
import org.connectbot.sshlib.protocol.SshMsgUnimplemented
import org.connectbot.sshlib.protocol.SshMsgUserauthBanner
import org.connectbot.sshlib.protocol.SshMsgUserauthFailure
import org.connectbot.sshlib.protocol.SshMsgUserauthInfoRequest
import org.connectbot.sshlib.protocol.SshMsgUserauthInfoResponse
import org.connectbot.sshlib.protocol.SshMsgUserauthPkOk
import org.connectbot.sshlib.protocol.SshMsgUserauthRequest
import org.connectbot.sshlib.protocol.SshMsgUserauthSuccess
import org.connectbot.sshlib.protocol.createAsciiString
import org.connectbot.sshlib.protocol.createByteString
import org.connectbot.sshlib.protocol.createNameList
import org.connectbot.sshlib.protocol.createUtf8String
import org.connectbot.sshlib.protocol.toByteArray
import org.connectbot.sshlib.transport.PacketIO
import org.connectbot.sshlib.transport.PipedTransport
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

class FakeSshServer(
    private val serverTransport: PipedTransport,
    private val scope: CoroutineScope,
    private val coroutineContext: CoroutineContext = EmptyCoroutineContext,
) {
    private val _rekeyCount = MutableStateFlow(0)
    val rekeyCount: StateFlow<Int> = _rekeyCount.asStateFlow()

    private var hostKeyPair: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val hostKeyBlob: ByteArray get() = SshPublicKeyEncoder.encode(hostKeyPair.public, "ssh-ed25519")

    internal fun rotateHostKey() {
        hostKeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    }

    val serverHostKeyBlob: ByteArray
        get() = hostKeyBlob.copyOf()

    private lateinit var serverIo: PacketIO
    private lateinit var clientVersionStr: String
    private val serverVersionStr = "SSH-2.0-FakeServer_1.0"
    private val writeMutex = Mutex()

    private var sessionId: ByteArray? = null
    private var latestSharedSecret: ByteArray? = null
    private var latestExchangeHash: ByteArray? = null

    private val rekeyRequestChannel = Channel<Unit>(Channel.UNLIMITED)

    /** Test peer inputs before signing and the corresponding result. Never persisted. */
    internal class Exchange(
        val clientVersion: String,
        val serverVersion: String,
        val clientInit: ByteArray,
        val serverInit: ByteArray,
        val hostKey: ByteArray,
        val clientShare: ByteArray,
        val serverShare: ByteArray,
        val encodedSecret: ByteArray,
        val hash: ByteArray,
        val signingKey: java.security.PublicKey,
        val signature: ByteArray,
    )

    internal var observeExchange: ((Exchange) -> Unit)? = null
    internal var observeNewKeys: (() -> Unit)? = null
    internal var observeHybridSecrets: ((ByteArray, ByteArray) -> Unit)? = null
    internal var installAead: ((PacketIO) -> Unit)? = null
    internal var observeChannel: (String) -> Unit = {}
    internal var observeAuth: (String) -> Unit = {}
    internal var onPing: ((ByteArray) -> Unit)? = null
    var advertisePing: Boolean = false
    var advertiseExtInfo: Boolean = false
    var initialExtensions: Map<String, ByteArray> = emptyMap()
    var kexAlgorithms: String? = null
    internal var initialIgnore = false
    internal var strictExchange = false
    var encryptionAlgorithm: String = "aes128-ctr"

    private val kexHashAlgorithm: String
        get() = when (kexAlgorithms?.split(',')?.first()) {
            "mlkem1024nistp384-sha384", "mlkem1024-sha384" -> "SHA-384"
            "sntrup761x25519-sha512", "sntrup761x25519-sha512@openssh.com" -> "SHA-512"
            else -> "SHA-256"
        }
    var corruptKexSignature: Boolean = false
    internal var signOtherExchangeHash: Boolean = false
    var transformKexServerPublic: (ByteArray) -> ByteArray = { it }
    var truncateKexReply: Boolean = false
    private val receivedDisconnects = Channel<SshMsgDisconnect>(Channel.UNLIMITED)
    suspend fun awaitDisconnect(): SshMsgDisconnect = receivedDisconnects.receive()
    var sendDuplicateKexInitDuringRekey: Boolean = false
    val receivedIgnores = mutableListOf<SshMsgIgnore>()
    private val receivedPongs = Channel<ByteArray>(Channel.UNLIMITED)
    private val receivedExtInfo = Channel<SshMsgExtInfo>(Channel.UNLIMITED)
    private val receivedUserauthRequests = Channel<SshMsgUserauthRequest>(Channel.UNLIMITED)
    private val receivedClientKexInits = Channel<SshMsgKexinit>(Channel.UNLIMITED)
    private val receivedChannelOpens = Channel<SshMsgChannelOpen>(Channel.UNLIMITED)
    private val receivedChannelRequests = Channel<SshMsgChannelRequest>(Channel.UNLIMITED)
    private val receivedChannelReplies = Channel<Pair<SshEnums.MessageType, Long>>(Channel.UNLIMITED)
    private val receivedChannelOpenConfirmations = Channel<SshMsgChannelOpenConfirmation>(Channel.UNLIMITED)
    private val receivedChannelOpenFailures = Channel<SshMsgChannelOpenFailure>(Channel.UNLIMITED)
    private val receivedChannelData = Channel<SshMsgChannelData>(Channel.UNLIMITED)
    private val receivedChannelEofs = Channel<SshMsgChannelEof>(Channel.UNLIMITED)
    private val receivedChannelWindowAdjusts = Channel<SshMsgChannelWindowAdjust>(Channel.UNLIMITED)
    private val receivedUnimplemented = Channel<SshMsgUnimplemented>(Channel.UNLIMITED)
    private val receivedGlobalRequests = Channel<SshMsgGlobalRequest>(Channel.UNLIMITED)
    suspend fun awaitGlobalRequest(): SshMsgGlobalRequest = receivedGlobalRequests.receive()
    internal fun pollGlobalRequest(): SshMsgGlobalRequest? = receivedGlobalRequests.tryReceive().getOrNull()
    fun signHostKeyData(data: ByteArray): ByteArray = SshSigning.signWithKeyPair("ssh-ed25519", hostKeyPair, data)
    val sessionIdentifier: ByteArray get() = requireNotNull(sessionId).copyOf()

    private val receivedClosingPackets = Channel<SshEnums.MessageType>(Channel.UNLIMITED)

    suspend fun awaitClosingPacket(): SshEnums.MessageType = receivedClosingPackets.receive()

    fun start(ignoreTransportErrors: Boolean = false) {
        scope.launch(coroutineContext) {
            if (ignoreTransportErrors) {
                runCatching { serve() }
            } else {
                serve()
            }
        }
    }

    /**
     * Request that the server initiate a re-key. The re-key will happen when
     * the server receives the next packet from the client (or when sendIgnore is called).
     */
    fun initiateRekey() {
        rekeyRequestChannel.trySend(Unit)
    }

    fun sendIgnore() {
        scope.launch(coroutineContext) {
            val msg = SshMsgIgnore().apply {
                setData(createByteString(byteArrayOf()))
                _check()
            }
            writeMutex.withLock {
                serverIo.writePacket(SshEnums.MessageType.SSH_MSG_IGNORE.id().toInt(), msg.toByteArray())
            }
        }
    }

    private suspend fun serve() {
        serverIo = PacketIO(serverTransport)

        serverIo.writeBanner(serverVersionStr)
        val clientBanner = serverIo.readBanner()
        clientVersionStr = "SSH-" + clientBanner.protoVersion().trimEnd('\r', '\n')

        // Initial KEX: reads directly from serverIo (no reader coroutine yet)
        doFullKex(serverIo)
        val extensions = buildMap {
            putAll(initialExtensions)
            if (advertiseExtInfo && advertisePing) {
                put("ping@openssh.com", "0".toByteArray(Charsets.US_ASCII))
            }
        }
        if (extensions.isNotEmpty()) sendCustomExtInfo(extensions)

        // After initial KEX, the client MAY send SSH_MSG_EXT_INFO,
        // followed by a SERVICE_REQUEST (ssh-userauth).
        var serviceRequest: ByteArray? = null
        while (serviceRequest == null) {
            val (msgType, rawBytes) = readPacketWithType(serverIo)
            when (msgType) {
                SshEnums.MessageType.SSH_MSG_EXT_INFO -> {
                    val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                    val extMsg = SshMsgExtInfo(ByteBufferKaitaiStream(bodyBytes))
                    extMsg._read()
                    receivedExtInfo.trySend(extMsg)
                }

                SshEnums.MessageType.SSH_MSG_SERVICE_REQUEST -> {
                    serviceRequest = rawBytes
                }

                SshEnums.MessageType.SSH_MSG_DEBUG,
                SshEnums.MessageType.SSH_MSG_IGNORE,
                -> { /* skip */ }

                else -> throw IllegalStateException("Unexpected packet during handshake: $msgType")
            }
        }
        sendServiceAccept(serverIo)

        // After authentication, all packets are routed through this channel by the reader
        // coroutine. This ensures there is only one concurrent reader of serverIo at all
        // times, even during re-key.
        val incomingPackets = Channel<Pair<SshEnums.MessageType, ByteArray>>(Channel.UNLIMITED)
        val readerJob = scope.launch {
            try {
                while (true) {
                    val packet = readPacketWithType(serverIo)
                    if (packet.first == SshEnums.MessageType.SSH_MSG_NEWKEYS) {
                        activateEncryption(serverIo)
                    }
                    incomingPackets.send(packet)
                }
            } catch (_: Exception) {
                incomingPackets.close()
            }
        }

        // Main loop
        while (true) {
            val done = select {
                rekeyRequestChannel.onReceive {
                    // Server-initiated rekey: send KEXINIT to client now; read from incomingPackets
                    doServerInitiatedKex(serverIo, incomingPackets)
                    false
                }
                incomingPackets.onReceiveCatching { result ->
                    val (msgType, rawBytes) = result.getOrNull() ?: return@onReceiveCatching true
                    when (msgType) {
                        SshEnums.MessageType.SSH_MSG_KEXINIT ->
                            doClientInitiatedKex(serverIo, rawBytes, incomingPackets)

                        SshEnums.MessageType.SSH_MSG_DISCONNECT -> {
                            receivedClosingPackets.trySend(msgType)
                            return@onReceiveCatching true
                        }

                        SshEnums.MessageType.SSH_MSG_CHANNEL_CLOSE -> {
                            val msg = SshMsgChannelClose(ByteBufferKaitaiStream(rawBytes.copyOfRange(1, rawBytes.size))).apply { _read() }
                            observeChannel("close" + msg.recipientChannel())
                            receivedClosingPackets.trySend(msgType)
                        }

                        SshEnums.MessageType.SSH_MSG_CHANNEL_EOF -> {
                            val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                            val eof = SshMsgChannelEof(ByteBufferKaitaiStream(bodyBytes)).apply { _read() }
                            observeChannel("eof" + eof.recipientChannel())
                            receivedChannelEofs.trySend(eof)
                        }

                        SshEnums.MessageType.SSH_MSG_EXT_INFO -> {
                            val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                            val extMsg = SshMsgExtInfo(ByteBufferKaitaiStream(bodyBytes))
                            extMsg._read()
                            receivedExtInfo.trySend(extMsg)
                        }

                        SshEnums.MessageType.SSH_MSG_USERAUTH_REQUEST -> {
                            val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                            val request = SshMsgUserauthRequest(ByteBufferKaitaiStream(bodyBytes))
                            request._read()
                            observeAuth("request" + request.methodName().value())
                            receivedUserauthRequests.trySend(request)
                        }

                        SshEnums.MessageType.SSH_MSG_USERAUTH_METHOD_SPECIFIC_61 -> {
                            val body = ByteBufferKaitaiStream(rawBytes.copyOfRange(1, rawBytes.size))
                            val reply = SshMsgUserauthInfoResponse(body).apply { _read() }
                            observeAuth("response" + reply.numResponses())
                        }

                        SshEnums.MessageType.SSH_MSG_GLOBAL_REQUEST -> {
                            val request = SshMsgGlobalRequest(ByteBufferKaitaiStream(rawBytes.copyOfRange(1, rawBytes.size))).apply { _read() }
                            receivedGlobalRequests.trySend(request)
                        }

                        SshEnums.MessageType.SSH_MSG_CHANNEL_OPEN -> {
                            val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                            val request = SshMsgChannelOpen(ByteBufferKaitaiStream(bodyBytes))
                            request._read()
                            observeChannel("open" + request.channelType().value() + request.senderChannel())
                            receivedChannelOpens.trySend(request)
                        }

                        SshEnums.MessageType.SSH_MSG_CHANNEL_REQUEST -> {
                            val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                            val request = SshMsgChannelRequest(ByteBufferKaitaiStream(bodyBytes))
                            request._read()
                            observeChannel("request" + request.requestType().value() + request.recipientChannel() + "." + request.wantReply())
                            receivedChannelRequests.trySend(request)
                        }

                        SshEnums.MessageType.SSH_MSG_CHANNEL_SUCCESS,
                        SshEnums.MessageType.SSH_MSG_CHANNEL_FAILURE,
                        -> {
                            val body = rawBytes.copyOfRange(1, rawBytes.size)
                            val recipient = if (msgType == SshEnums.MessageType.SSH_MSG_CHANNEL_SUCCESS) {
                                SshMsgChannelSuccess(ByteBufferKaitaiStream(body))
                                    .apply { _read() }.recipientChannel()
                            } else {
                                SshMsgChannelFailure(ByteBufferKaitaiStream(body))
                                    .apply { _read() }.recipientChannel()
                            }
                            observeChannel("reply" + msgType.id() + "." + recipient)
                            receivedChannelReplies.trySend(msgType to recipient)
                        }

                        SshEnums.MessageType.SSH_MSG_CHANNEL_OPEN_CONFIRMATION -> {
                            val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                            val confirmation = SshMsgChannelOpenConfirmation(ByteBufferKaitaiStream(bodyBytes))
                            confirmation._read()
                            observeChannel("accept" + confirmation.recipientChannel() + "." + confirmation.senderChannel())
                            receivedChannelOpenConfirmations.trySend(confirmation)
                        }

                        SshEnums.MessageType.SSH_MSG_CHANNEL_OPEN_FAILURE -> {
                            val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                            val failure = SshMsgChannelOpenFailure(ByteBufferKaitaiStream(bodyBytes))
                            failure._read()
                            observeChannel("reject" + failure.recipientChannel() + "." + failure.reasonCode())
                            receivedChannelOpenFailures.trySend(failure)
                        }

                        SshEnums.MessageType.SSH_MSG_CHANNEL_DATA -> {
                            val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                            val data = SshMsgChannelData(ByteBufferKaitaiStream(bodyBytes))
                            data._read()
                            observeChannel("bytes" + data.recipientChannel() + "." + data.data().data().toHexString())
                            receivedChannelData.trySend(data)
                        }

                        SshEnums.MessageType.SSH_MSG_CHANNEL_WINDOW_ADJUST -> {
                            val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                            val adjust = SshMsgChannelWindowAdjust(ByteBufferKaitaiStream(bodyBytes))
                            adjust._read()
                            observeChannel("credit" + adjust.recipientChannel() + "." + adjust.bytesToAdd())
                            receivedChannelWindowAdjusts.trySend(adjust)
                        }

                        SshEnums.MessageType.SSH_MSG_PING -> {
                            val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                            val pingMsg = SshMsgPing(ByteBufferKaitaiStream(bodyBytes))
                            pingMsg._read()
                            val handler = onPing
                            if (handler != null) {
                                handler(pingMsg.data().data())
                                return@onReceiveCatching false
                            }
                            val pong = SshMsgPong()
                            pong.setData(createByteString(pingMsg.data().data()))
                            pong._check()
                            writeMutex.withLock {
                                serverIo.writePacket(SshEnums.MessageType.SSH_MSG_PONG.id().toInt(), pong.toByteArray())
                            }
                        }

                        SshEnums.MessageType.SSH_MSG_PONG -> {
                            val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                            val pongMsg = SshMsgPong(ByteBufferKaitaiStream(bodyBytes))
                            pongMsg._read()
                            receivedPongs.trySend(pongMsg.data().data())
                        }

                        SshEnums.MessageType.SSH_MSG_UNIMPLEMENTED -> {
                            val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                            val unimplemented = SshMsgUnimplemented(ByteBufferKaitaiStream(bodyBytes))
                            unimplemented._read()
                            observeAuth("unimplemented" + unimplemented.packetSequence())
                            receivedUnimplemented.trySend(unimplemented)
                        }

                        SshEnums.MessageType.SSH_MSG_IGNORE -> {
                            val msg = SshMsgIgnore(ByteBufferKaitaiStream(rawBytes.copyOfRange(1, rawBytes.size)))
                            msg._read()
                            receivedIgnores += msg
                        }

                        else -> { /* ignore */ }
                    }
                    false
                }
            }
            if (done) break
        }
        readerJob.cancel()
    }

    private suspend fun sendNewKeys(io: PacketIO) {
        writeMutex.withLock { io.writePacket(SshEnums.MessageType.SSH_MSG_NEWKEYS.id().toInt()) }
        observeNewKeys?.invoke()
    }

    private suspend fun doFullKex(io: PacketIO) {
        if (initialIgnore) {
            val ignore = SshMsgIgnore().apply {
                setData(createByteString(byteArrayOf()))
                _check()
            }
            io.writePacket(SshEnums.MessageType.SSH_MSG_IGNORE.id().toInt(), ignore.toByteArray())
        }
        val serverKexInitBytes = sendKexInit(io)
        val clientKexInitRaw = readPacketRaw(io)
        val clientKexInit = SshMsgKexinit(ByteBufferKaitaiStream(clientKexInitRaw.copyOfRange(1, clientKexInitRaw.size)))
        clientKexInit._read()
        receivedClientKexInits.trySend(clientKexInit)
        val ecdhInitRaw = readPacketRaw(io)
        val clientPublic = parseEcdhInit(ecdhInitRaw)
        sendEcdhReply(io, clientKexInitRaw, serverKexInitBytes, clientPublic)
        sendNewKeys(io)
        if (readPacketFiltering(io).first == SshEnums.MessageType.SSH_MSG_NEWKEYS) {
            activateEncryption(io)
        }
    }

    private suspend fun doServerInitiatedKex(
        io: PacketIO,
        packets: Channel<Pair<SshEnums.MessageType, ByteArray>>,
    ) {
        val serverKexInitBytes = sendKexInit(io)
        // After sending KEXINIT, wait for the client to send its KEXINIT
        val (firstType, firstRaw) = packets.receive()
        val clientKexInitRaw = if (firstType == SshEnums.MessageType.SSH_MSG_KEXINIT) {
            firstRaw
        } else {
            // Discard non-kexinit messages until we get KEXINIT
            var raw = firstRaw
            var type = firstType
            while (type != SshEnums.MessageType.SSH_MSG_KEXINIT) {
                val (t, r) = packets.receive()
                type = t
                raw = r
            }
            raw
        }
        if (sendDuplicateKexInitDuringRekey) {
            sendDuplicateKexInitDuringRekey = false
            sendKexInit(io)
            return
        }
        val (_, ecdhInitRaw) = packets.receive() // ECDH_INIT
        val clientPublic = parseEcdhInit(ecdhInitRaw)
        sendEcdhReply(io, clientKexInitRaw, serverKexInitBytes, clientPublic)
        sendNewKeys(io)
        packets.receive() // client NEWKEYS (encryption already activated by reader)
        _rekeyCount.update { it + 1 }
    }

    private suspend fun doClientInitiatedKex(
        io: PacketIO,
        clientKexInitRaw: ByteArray,
        packets: Channel<Pair<SshEnums.MessageType, ByteArray>>,
    ) {
        val serverKexInitBytes = sendKexInit(io)
        val (_, ecdhInitRaw) = packets.receive() // ECDH_INIT
        val clientPublic = parseEcdhInit(ecdhInitRaw)
        sendEcdhReply(io, clientKexInitRaw, serverKexInitBytes, clientPublic)
        sendNewKeys(io)
        packets.receive() // client NEWKEYS (encryption already activated by reader)
        _rekeyCount.update { it + 1 }
    }

    private suspend fun sendKexInit(io: PacketIO): ByteArray {
        val cookie = ByteArray(16).also { SecureRandom().nextBytes(it) }

        val kexAlgs = if (strictExchange && sessionId == null) {
            (kexAlgorithms ?: "curve25519-sha256") + ",kex-strict-s-v00@openssh.com"
        } else {
            kexAlgorithms ?: if (advertiseExtInfo) {
                "curve25519-sha256,ext-info-s"
            } else {
                "curve25519-sha256"
            }
        }

        val kexInit = SshMsgKexinit().apply {
            setCookie(cookie)
            setKexAlgorithms(createNameList(kexAlgs))
            setServerHostKeyAlgorithms(createNameList("ssh-ed25519"))
            setEncryptionAlgorithmsClientToServer(createNameList(encryptionAlgorithm))
            setEncryptionAlgorithmsServerToClient(createNameList(encryptionAlgorithm))
            setMacAlgorithmsClientToServer(createNameList("hmac-sha2-256-etm@openssh.com"))
            setMacAlgorithmsServerToClient(createNameList("hmac-sha2-256-etm@openssh.com"))
            setCompressionAlgorithmsClientToServer(createNameList("none"))
            setCompressionAlgorithmsServerToClient(createNameList("none"))
            setLanguagesClientToServer(createNameList(""))
            setLanguagesServerToClient(createNameList(""))
            setFirstKexPacketFollows(0)
            setReserved(0)
            _check()
        }

        val payload = kexInit.toByteArray()
        val rawBytes = byteArrayOf(SshEnums.MessageType.SSH_MSG_KEXINIT.id().toByte()) + payload
        writeMutex.withLock { io.writePacket(SshEnums.MessageType.SSH_MSG_KEXINIT.id().toInt(), payload) }
        return rawBytes
    }

    private suspend fun sendEcdhReply(
        io: PacketIO,
        clientKexInitRaw: ByteArray,
        serverKexInitBytes: ByteArray,
        clientPublic: ByteArray,
    ) {
        val x25519 = X25519ProviderFactory.provider
        val serverPrivate = x25519.generatePrivateKey()
        val serverX25519Public = x25519.publicFromPrivate(serverPrivate)

        val algorithm = kexAlgorithms?.split(',')?.first()
        val isMlKemX25519 = algorithm == "mlkem768x25519-sha256"
        val serverPublic: ByteArray
        val sharedSecret: ByteArray
        if (algorithm == "sntrup761x25519-sha512" || algorithm == "sntrup761x25519-sha512@openssh.com") {
            check(clientPublic.size == 1190)
            val publicKey = SNTRUPrimePublicKeyParameters(SNTRUPrimeParameters.sntrup761, clientPublic.copyOfRange(0, 1158))
            val encapsulation = SNTRUPrimeKEMGenerator(SecureRandom()).generateEncapsulated(publicKey)
            try {
                val classicalSecret = x25519.computeSharedSecret(serverPrivate, clientPublic.copyOfRange(1158, 1190))
                serverPublic = transformKexServerPublic(encapsulation.encapsulation + serverX25519Public)
                sharedSecret = encodeSshString(MessageDigest.getInstance("SHA-512").digest(encapsulation.secret + classicalSecret))
            } finally {
                encapsulation.destroy()
            }
        } else if (algorithm == "mlkem768-sha256" || algorithm == "mlkem1024-sha384") {
            val (reply, secret) = MlKemTestServer.pureReply(clientPublic, algorithm == "mlkem1024-sha384")
            serverPublic = transformKexServerPublic(reply)
            sharedSecret = secret
        } else if (algorithm == "mlkem768nistp256-sha256" || algorithm == "mlkem1024nistp384-sha384") {
            val (reply, secret) = MlKemTestServer.reply(clientPublic, algorithm == "mlkem1024nistp384-sha384", observeHybridSecrets)
            serverPublic = transformKexServerPublic(reply)
            sharedSecret = secret
        } else if (isMlKemX25519) {
            val (reply, secret) = MlKemTestServer.x25519Reply(clientPublic, observeHybridSecrets)
            serverPublic = transformKexServerPublic(reply)
            sharedSecret = secret
        } else {
            serverPublic = transformKexServerPublic(serverX25519Public)
            val sharedSecretRaw = x25519.computeSharedSecret(serverPrivate, clientPublic)
            sharedSecret = encodeMpint(BigInteger(1, sharedSecretRaw).toByteArray())
        }

        val exchangeHash = computeExchangeHash(
            clientVersion = clientVersionStr.toByteArray(Charsets.US_ASCII),
            serverVersion = serverVersionStr.toByteArray(Charsets.US_ASCII),
            clientKexInit = clientKexInitRaw,
            serverKexInit = serverKexInitBytes,
            serverHostKey = hostKeyBlob,
            clientPublicKey = clientPublic,
            serverPublicKey = serverPublic,
            sharedSecret = sharedSecret,
        )

        latestSharedSecret = sharedSecret
        latestExchangeHash = exchangeHash
        if (sessionId == null) {
            sessionId = exchangeHash
        }

        // Keep the wrong-message case distinct from an undecodable signature.
        val signedHash = if (signOtherExchangeHash) ByteArray(exchangeHash.size) else exchangeHash
        val signature = signExchangeHash(signedHash).also {
            if (corruptKexSignature) it[0] = (it[0].toInt() xor 1).toByte()
        }
        observeExchange?.invoke(
            Exchange(
                clientVersionStr, serverVersionStr, clientKexInitRaw, serverKexInitBytes, hostKeyBlob,
                clientPublic, serverPublic, sharedSecret, exchangeHash, hostKeyPair.public, signature,
            ),
        )
        val signatureBlob = buildSignatureBlob(signature)

        val reply = SshMsgKexEcdhReply().apply {
            setKS(createByteString(hostKeyBlob))
            setQS(createByteString(serverPublic))
            setSignatureH(createByteString(signatureBlob))
            _check()
        }

        val payload = reply.toByteArray().let { if (truncateKexReply) it.copyOf(it.size - 1) else it }
        writeMutex.withLock { io.writePacket(SshEnums.KexEcdh.SSH_MSG_KEX_ECDH_REPLY.id().toInt(), payload) }
    }

    private fun activateEncryption(io: PacketIO) {
        if (strictExchange) {
            io.resetSendSequenceNumber()
            io.resetReceiveSequenceNumber()
        }
        installAead?.let { return it(io) }

        val sharedSecret = latestSharedSecret ?: return
        val exchangeHash = latestExchangeHash ?: return
        val sid = sessionId ?: return

        val keyDerivation = KeyDerivation(sharedSecret, exchangeHash, sid, kexHashAlgorithm)
        val cipherEntry = CipherEntry.fromSshName(encryptionAlgorithm) ?: return
        val macEntry = MacEntry.fromSshName("hmac-sha2-256-etm@openssh.com") ?: return

        val keys = keyDerivation.deriveKeys(
            ivLength = cipherEntry.ivLength,
            keyLength = cipherEntry.keyLength,
            macKeyLength = macEntry.keyLength,
        )

        val c2sKey = keys.encryptionKeyClientToServer.copyOf(cipherEntry.keyLength)
        val s2cKey = keys.encryptionKeyServerToClient.copyOf(cipherEntry.keyLength)
        val c2sIv = keys.initialIvClientToServer.copyOf(cipherEntry.ivLength)
        val s2cIv = keys.initialIvServerToClient.copyOf(cipherEntry.ivLength)

        if (cipherEntry.isAead) {
            val receive = (cipherEntry.create(c2sKey, c2sIv, false) as EncryptionInstance.Aead).aead
            val send = (cipherEntry.create(s2cKey, s2cIv, true) as EncryptionInstance.Aead).aead
            io.enableAead(send, receive)
            return
        }

        // Server RECEIVES with C2S key (client encrypts, server decrypts with decrypt=false)
        val receiveCipher = (cipherEntry.create(c2sKey, c2sIv, false) as EncryptionInstance.Cipher).cipher
        // Server SENDS with S2C key (server encrypts, client decrypts)
        val sendCipher = (cipherEntry.create(s2cKey, s2cIv, true) as EncryptionInstance.Cipher).cipher

        val receiveMac = macEntry.create(keys.integrityKeyClientToServer)
        val sendMac = macEntry.create(keys.integrityKeyServerToClient)

        // PacketIO.enableEncryption parameters (from client perspective):
        //   clientToServerCipher -> PacketIO.sendCipher
        //   serverToClientCipher -> PacketIO.receiveCipher
        // For server: pass sendCipher as clientToServer, receiveCipher as serverToClient
        io.enableEncryption(
            clientToServerCipher = sendCipher,
            clientToServerMac = sendMac,
            serverToClientCipher = receiveCipher,
            serverToClientMac = receiveMac,
            clientToServerEtm = true,
            serverToClientEtm = true,
        )
    }

    private fun computeExchangeHash(
        clientVersion: ByteArray,
        serverVersion: ByteArray,
        clientKexInit: ByteArray,
        serverKexInit: ByteArray,
        serverHostKey: ByteArray,
        clientPublicKey: ByteArray,
        serverPublicKey: ByteArray,
        sharedSecret: ByteArray,
    ): ByteArray {
        val md = MessageDigest.getInstance(kexHashAlgorithm)
        val buf = ByteArrayOutputStream()

        fun writeString(data: ByteArray) {
            val len = data.size
            buf.write(ByteBuffer.allocate(4).putInt(len).array())
            buf.write(data)
        }

        writeString(clientVersion)
        writeString(serverVersion)
        writeString(clientKexInit)
        writeString(serverKexInit)
        writeString(serverHostKey)
        writeString(clientPublicKey)
        writeString(serverPublicKey)
        buf.write(sharedSecret)

        return md.digest(buf.toByteArray())
    }

    private fun signExchangeHash(hash: ByteArray): ByteArray {
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(hostKeyPair.private)
        signer.update(hash)
        return signer.sign()
    }

    private fun buildSignatureBlob(signature: ByteArray): ByteArray {
        val algBytes = "ssh-ed25519".toByteArray(Charsets.US_ASCII)
        val out = ByteArrayOutputStream()
        out.write(ByteBuffer.allocate(4).putInt(algBytes.size).array())
        out.write(algBytes)
        out.write(ByteBuffer.allocate(4).putInt(signature.size).array())
        out.write(signature)
        return out.toByteArray()
    }

    suspend fun sendCustomExtInfo(extensions: Map<String, ByteArray>) {
        val msg = SshMsgExtInfo()
        msg.setNumExtensions(extensions.size.toLong())
        val extList = extensions.map { (name, value) ->
            SshMsgExtInfo.Extension().apply {
                set_root(msg)
                set_parent(msg)
                setExtensionName(createAsciiString(name))
                setExtensionValue(createByteString(value))
                _check()
            }
        }
        msg.setExtensions(ArrayList(extList))
        msg._check()
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_EXT_INFO.id().toInt(), msg.toByteArray())
        }
    }

    private suspend fun sendServiceAccept(io: PacketIO) {
        val msg = SshMsgServiceAccept().apply {
            setServiceName(createAsciiString("ssh-userauth"))
            _check()
        }
        io.writePacket(SshEnums.MessageType.SSH_MSG_SERVICE_ACCEPT.id().toInt(), msg.toByteArray())
    }

    private suspend fun readPacketRaw(io: PacketIO): ByteArray {
        val packet = io.readPacket()
        return byteArrayOf(packet.messageType().id().toByte()) + packet._raw_body()
    }

    private suspend fun readPacketFiltering(io: PacketIO): Pair<SshEnums.MessageType, ByteArray> {
        while (true) {
            val (msgType, rawBytes) = readPacketWithType(io)
            when (msgType) {
                SshEnums.MessageType.SSH_MSG_EXT_INFO -> {
                    val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
                    val extMsg = SshMsgExtInfo(ByteBufferKaitaiStream(bodyBytes))
                    extMsg._read()
                    receivedExtInfo.trySend(extMsg)
                }

                SshEnums.MessageType.SSH_MSG_DEBUG,
                SshEnums.MessageType.SSH_MSG_IGNORE,
                -> { /* skip */ }

                else -> return msgType to rawBytes
            }
        }
    }

    private suspend fun readPacketWithType(io: PacketIO): Pair<SshEnums.MessageType, ByteArray> {
        val packet = io.readPacket()
        val msgType = packet.messageType()
        val rawBytes = byteArrayOf(msgType.id().toByte()) + packet._raw_body()
        if (msgType == SshEnums.MessageType.SSH_MSG_DISCONNECT) {
            val disconnect = SshMsgDisconnect(ByteBufferKaitaiStream(packet._raw_body()))
            disconnect._read()
            receivedDisconnects.trySend(disconnect)
        }
        return msgType to rawBytes
    }

    private fun parseEcdhInit(rawBytes: ByteArray): ByteArray {
        val bodyBytes = rawBytes.copyOfRange(1, rawBytes.size)
        val stream = ByteBufferKaitaiStream(bodyBytes)
        val msg = SshMsgKexEcdhInit(stream)
        msg._read()
        return msg.qC().data()
    }

    fun sendServerPing(data: ByteArray) {
        scope.launch(coroutineContext) {
            val ping = SshMsgPing()
            ping.setData(createByteString(data))
            ping._check()
            writeMutex.withLock {
                serverIo.writePacket(SshEnums.MessageType.SSH_MSG_PING.id().toInt(), ping.toByteArray())
            }
        }
    }

    suspend fun sendServerPong(data: ByteArray) {
        val pong = SshMsgPong()
        pong.setData(createByteString(data))
        pong._check()
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_PONG.id().toInt(), pong.toByteArray())
        }
    }

    suspend fun sendUnexpectedServiceRequest(service: String = "ssh-userauth") {
        val request = SshMsgServiceRequest().apply {
            setServiceName(createAsciiString(service))
            _check()
        }
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_SERVICE_REQUEST.id().toInt(), request.toByteArray())
        }
    }

    suspend fun sendUnknownPacket(messageNumber: Int = 191) {
        writeMutex.withLock {
            serverIo.writePacket(messageNumber, byteArrayOf())
        }
    }

    suspend fun awaitUnimplemented(): SshMsgUnimplemented = receivedUnimplemented.receive()

    suspend fun sendUserauthBanner(message: String) {
        val banner = SshMsgUserauthBanner()
        val utf8 = createUtf8String(message)
        banner.setMessage(utf8)
        banner.setLanguageTag(createByteString(ByteArray(0)))
        banner._check()
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_USERAUTH_BANNER.id().toInt(), banner.toByteArray())
        }
    }

    suspend fun sendUserauthFailure(allowedMethods: Set<String>, partialSuccess: Boolean) {
        val failure = SshMsgUserauthFailure()
        failure.setValidAuthentications(createNameList(allowedMethods.joinToString(",")))
        failure.setPartialSuccess(if (partialSuccess) 1 else 0)
        failure._check()
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_USERAUTH_FAILURE.id().toInt(), failure.toByteArray())
        }
    }

    suspend fun sendUserauthSuccess() {
        val success = SshMsgUserauthSuccess()
        success._check()
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_USERAUTH_SUCCESS.id().toInt(), success.toByteArray())
        }
    }

    suspend fun sendUserauthPkOk(algorithmName: String, publicKeyBlob: ByteArray) {
        val pkOk = SshMsgUserauthPkOk()
        pkOk.setPublicKeyAlgorithmName(createAsciiString(algorithmName))
        pkOk.setPublicKeyBlob(createByteString(publicKeyBlob))
        pkOk._check()
        writeMutex.withLock {
            serverIo.writePacket(
                SshEnums.MessageType.SSH_MSG_USERAUTH_METHOD_SPECIFIC_60.id().toInt(),
                pkOk.toByteArray(),
            )
        }
    }

    suspend fun sendUserauthInfoRequest(
        name: String,
        instruction: String,
        prompts: List<Pair<String, Boolean>>,
    ) {
        val request = SshMsgUserauthInfoRequest()
        request.setName(createByteString(name.toByteArray(Charsets.UTF_8)))
        request.setInstruction(createByteString(instruction.toByteArray(Charsets.UTF_8)))
        request.setLanguageTag(createByteString(ByteArray(0)))
        request.setNumPrompts(prompts.size.toLong())
        val promptMessages = prompts.map { (prompt, echo) ->
            SshMsgUserauthInfoRequest.Prompt().apply {
                set_root(request)
                set_parent(request)
                setPrompt(createByteString(prompt.toByteArray(Charsets.UTF_8)))
                setEcho(if (echo) 1 else 0)
                _check()
            }
        }
        request.setPrompts(ArrayList(promptMessages))
        request._check()
        writeMutex.withLock {
            serverIo.writePacket(
                SshEnums.MessageType.SSH_MSG_USERAUTH_METHOD_SPECIFIC_60.id().toInt(),
                request.toByteArray(),
            )
        }
    }

    suspend fun sendChannelOpenConfirmation(
        recipientChannel: Int,
        senderChannel: Int,
        initialWindowSize: Int = 64 * 1024,
        maximumPacketSize: Int = 32 * 1024,
    ) {
        val confirmation = SshMsgChannelOpenConfirmation()
        confirmation.setRecipientChannel(recipientChannel.toLong())
        confirmation.setSenderChannel(senderChannel.toLong())
        confirmation.setInitialWindowSize(initialWindowSize.toLong())
        confirmation.setMaximumPacketSize(maximumPacketSize.toLong())
        confirmation._check()
        writeMutex.withLock {
            serverIo.writePacket(
                SshEnums.MessageType.SSH_MSG_CHANNEL_OPEN_CONFIRMATION.id().toInt(),
                confirmation.toByteArray(),
            )
        }
    }

    suspend fun sendChannelOpenFailure(recipientChannel: Int) {
        val failure = SshMsgChannelOpenFailure()
        failure.setRecipientChannel(recipientChannel.toLong())
        failure.setReasonCode(2)
        failure.setDescription(createByteString("open failed".toByteArray(Charsets.UTF_8)))
        failure.setLanguageTag(createByteString(ByteArray(0)))
        failure._check()
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_CHANNEL_OPEN_FAILURE.id().toInt(), failure.toByteArray())
        }
    }

    suspend fun sendChannelSuccess(recipientChannel: Int) {
        val success = SshMsgChannelSuccess()
        success.setRecipientChannel(recipientChannel.toLong())
        success._check()
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_CHANNEL_SUCCESS.id().toInt(), success.toByteArray())
        }
    }

    suspend fun sendChannelFailure(recipientChannel: Int) {
        val failure = SshMsgChannelFailure()
        failure.setRecipientChannel(recipientChannel.toLong())
        failure._check()
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_CHANNEL_FAILURE.id().toInt(), failure.toByteArray())
        }
    }

    suspend fun sendChannelData(recipientChannel: Int, data: ByteArray) {
        val payload = ByteArrayOutputStream()
        payload.write(ByteBuffer.allocate(4).putInt(recipientChannel).array())
        payload.writeString(data)
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_CHANNEL_DATA.id().toInt(), payload.toByteArray())
        }
    }

    suspend fun sendChannelExtendedData(recipientChannel: Int, dataTypeCode: Int, data: ByteArray) {
        val payload = ByteArrayOutputStream()
        payload.write(ByteBuffer.allocate(4).putInt(recipientChannel).array())
        payload.write(ByteBuffer.allocate(4).putInt(dataTypeCode).array())
        payload.writeString(data)
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_CHANNEL_EXTENDED_DATA.id().toInt(), payload.toByteArray())
        }
    }

    suspend fun sendChannelWindowAdjust(recipientChannel: Int, bytesToAdd: Long) {
        require(bytesToAdd in 0..0xFFFF_FFFFL) { "bytesToAdd must fit SSH uint32" }
        val payload = ByteBuffer.allocate(8)
            .putInt(recipientChannel)
            .putInt(bytesToAdd.toInt())
            .array()
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_CHANNEL_WINDOW_ADJUST.id().toInt(), payload)
        }
    }

    /** SSH_MSG_CHANNEL_REQUEST `exit-status` (RFC 4254 section 6.10). */
    suspend fun sendChannelExitStatus(recipientChannel: Int, exitStatus: Long, wantReply: Boolean = false) {
        val statusReq = ChannelRequestExitStatus().apply {
            setExitStatus(exitStatus)
            _check()
        }
        val msg = SshMsgChannelRequest().apply {
            setRecipientChannel(recipientChannel.toLong())
            setRequestType(createAsciiString("exit-status"))
            setWantReply(if (wantReply) 1 else 0)
            setRequestSpecificFields(statusReq)
            _check()
        }
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_CHANNEL_REQUEST.id().toInt(), msg.toByteArray())
        }
    }

    /** SSH_MSG_CHANNEL_REQUEST `exit-signal` (RFC 4254 section 6.10). */
    suspend fun sendChannelExitSignal(
        recipientChannel: Int,
        signalName: String,
        coreDumped: Boolean = false,
        errorMessage: String = "",
    ) {
        val signalReq = ChannelRequestExitSignal().apply {
            setSignalName(createByteString(signalName.toByteArray(Charsets.US_ASCII)))
            setCoreDumped(if (coreDumped) 1 else 0)
            setErrorMessage(createUtf8String(errorMessage))
            setLanguageTag(createByteString(ByteArray(0)))
            _check()
        }
        val msg = SshMsgChannelRequest().apply {
            setRecipientChannel(recipientChannel.toLong())
            setRequestType(createAsciiString("exit-signal"))
            setWantReply(0)
            setRequestSpecificFields(signalReq)
            _check()
        }
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_CHANNEL_REQUEST.id().toInt(), msg.toByteArray())
        }
    }

    suspend fun sendChannelEof(recipientChannel: Int) {
        val payload = ByteBuffer.allocate(4).putInt(recipientChannel).array()
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_CHANNEL_EOF.id().toInt(), payload)
        }
    }

    suspend fun sendChannelClose(recipientChannel: Int) {
        val payload = ByteBuffer.allocate(4).putInt(recipientChannel).array()
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_CHANNEL_CLOSE.id().toInt(), payload)
        }
    }

    suspend fun sendRequestSuccess(payload: ByteArray = ByteArray(0)) {
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_REQUEST_SUCCESS.id().toInt(), payload)
        }
    }

    suspend fun sendRequestFailure() {
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_REQUEST_FAILURE.id().toInt())
        }
    }

    suspend fun sendDisconnect(description: String = "bye") {
        val msg = SshMsgDisconnect()
        msg.setReasonCode(SshEnums.DisconnectReason.SSH_DISCONNECT_BY_APPLICATION)
        msg.setDescription(createUtf8String(description))
        msg.setLanguage(createAsciiString(""))
        msg._check()
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_DISCONNECT.id().toInt(), msg.toByteArray())
        }
    }

    suspend fun sendGlobalRequest(requestName: String, wantReply: Boolean, data: ByteArray = byteArrayOf()) {
        val payload = ByteArrayOutputStream()
        payload.writeString(requestName.toByteArray(Charsets.US_ASCII))
        payload.write(if (wantReply) 1 else 0)
        payload.write(data)
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_GLOBAL_REQUEST.id().toInt(), payload.toByteArray())
        }
    }

    suspend fun sendChannelOpen(channelType: String, senderChannel: Int) {
        sendChannelOpenPacket(channelType, senderChannel, channelSpecificData = ByteArray(0))
    }

    suspend fun sendForwardedTcpipChannelOpen(
        senderChannel: Int,
        connectedAddress: String,
        connectedPort: Int,
        originatorAddress: String,
        originatorPort: Int,
    ) {
        val data = ByteArrayOutputStream()
        data.writeString(connectedAddress.toByteArray(Charsets.US_ASCII))
        data.write(ByteBuffer.allocate(4).putInt(connectedPort).array())
        data.writeString(originatorAddress.toByteArray(Charsets.US_ASCII))
        data.write(ByteBuffer.allocate(4).putInt(originatorPort).array())
        sendChannelOpenPacket("forwarded-tcpip", senderChannel, data.toByteArray())
    }

    private suspend fun sendChannelOpenPacket(channelType: String, senderChannel: Int, channelSpecificData: ByteArray) {
        val payload = ByteArrayOutputStream()
        payload.writeString(channelType.toByteArray(Charsets.US_ASCII))
        payload.write(ByteBuffer.allocate(4).putInt(senderChannel).array())
        payload.write(ByteBuffer.allocate(4).putInt(64 * 1024).array())
        payload.write(ByteBuffer.allocate(4).putInt(32 * 1024).array())
        payload.write(channelSpecificData)
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_CHANNEL_OPEN.id().toInt(), payload.toByteArray())
        }
    }

    private fun ByteArrayOutputStream.writeString(data: ByteArray) {
        write(ByteBuffer.allocate(4).putInt(data.size).array())
        write(data)
    }

    suspend fun awaitPong(): ByteArray = receivedPongs.receive()

    suspend fun awaitExtInfo(): SshMsgExtInfo = receivedExtInfo.receive()

    suspend fun awaitUserauthRequest(): SshMsgUserauthRequest = receivedUserauthRequests.receive()

    suspend fun awaitClientKexInit(): SshMsgKexinit = receivedClientKexInits.receive()

    suspend fun awaitChannelOpen(): SshMsgChannelOpen = receivedChannelOpens.receive()

    suspend fun awaitChannelRequest(): SshMsgChannelRequest = receivedChannelRequests.receive()

    suspend fun awaitChannelReply(): Pair<SshEnums.MessageType, Long> = receivedChannelReplies.receive()

    suspend fun sendUnknownChannelRequest(recipientChannel: Int, requestType: String, wantReply: Boolean) {
        val request = SshMsgChannelRequest().apply {
            setRecipientChannel(recipientChannel.toLong())
            setRequestType(createAsciiString(requestType))
            setWantReply(if (wantReply) 1 else 0)
            setRequestSpecificFields(InvalidMessage().apply { _check() })
            _check()
        }
        writeMutex.withLock {
            serverIo.writePacket(SshEnums.MessageType.SSH_MSG_CHANNEL_REQUEST.id().toInt(), request.toByteArray())
        }
    }

    suspend fun awaitChannelOpenConfirmation(): SshMsgChannelOpenConfirmation = receivedChannelOpenConfirmations.receive()

    suspend fun awaitChannelOpenFailure(): SshMsgChannelOpenFailure = receivedChannelOpenFailures.receive()

    suspend fun awaitChannelData(): SshMsgChannelData = receivedChannelData.receive()

    suspend fun awaitChannelEof(): SshMsgChannelEof = receivedChannelEofs.receive()

    suspend fun awaitChannelWindowAdjust(): SshMsgChannelWindowAdjust = receivedChannelWindowAdjusts.receive()
}
