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

import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.client.FakeSshServer.Exchange
import org.connectbot.sshlib.client.SshConnection
import org.connectbot.sshlib.crypto.CipherEntry
import org.connectbot.sshlib.crypto.EncryptionInstance
import org.connectbot.sshlib.crypto.KexEntry
import org.connectbot.sshlib.crypto.KeyDerivation
import org.connectbot.sshlib.crypto.PacketAead
import org.connectbot.sshlib.transport.TransportException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.Signature

internal class VerificationProfile(row: List<String>) {
    val kex = row[0]
    val hash = row[1]
    val clientSize = row[2].toInt()
    val serverSize = row[3].toInt()
    val cipher = row[4]
    val ivSize = row[5].toInt()
    val keySize = row[6].toInt()
}

internal class Divergence(val observation: String) : AssertionError(observation)

internal class Observations {
    val passed = linkedSetOf<String>()
    val trace = mutableListOf<String>()
    var epoch = "initial"

    fun event(name: String) {
        trace.add("$epoch.$name")
    }

    fun expect(name: String, holds: Boolean) {
        val id = "$epoch.$name"
        if (!holds) throw Divergence(id)
        check(passed.add(id)) { "Duplicate observation $id" }
    }
}

/** Independent encoding of RFC 10042 section 2.5 and RFC 4253 section 7.2. */
internal class CryptoVerifEpoch(
    private val profile: VerificationProfile,
    private val exchange: Exchange,
    private val observations: Observations,
    previous: CryptoVerifEpoch?,
) {
    private fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance(profile.hash).digest(bytes)
    private fun string(bytes: ByteArray) = ByteBuffer.allocate(4).putInt(bytes.size).array() + bytes

    private val transcript = with(exchange) {
        string(clientVersion.encodeToByteArray()) + string(serverVersion.encodeToByteArray()) +
            string(clientInit) + string(serverInit) + string(hostKey) + string(clientShare) +
            string(serverShare) + encodedSecret
    }
    val hash = digest(transcript)
    val sessionId: ByteArray = previous?.sessionId ?: hash
    private val material = ('A'..'F').associateWith { label ->
        val prefix = exchange.encodedSecret + hash
        val first = digest(prefix + label.code.toByte() + sessionId)
        first + digest(prefix + first)
    }

    private fun key(label: Char) = material.getValue(label).copyOf(profile.keySize)
    private fun iv(label: Char) = material.getValue(label).copyOf(profile.ivSize)

    val fromClient = ReferenceProtection(key('C'), iv('A'))
    val toClient = ReferenceProtection(key('D'), iv('B'))

    fun checkObservedBytes(inputs: Map<String, ByteArray>, installed: Map<String, ByteArray>, combined: ByteArray) = with(observations) {
        check(inputs.keys == setOf("combine", "hash") && installed.keys == setOf("C", "D", "A", "B"))
        expect("combinerBytes", combined.contentEquals(inputs.getValue("combine")))
        expect("transcriptBytes", transcript.contentEquals(inputs.getValue("hash")))
        for (label in "ABCD") {
            val expected = if (label == 'A' || label == 'B') iv(label) else key(label)
            expect("installed$label", expected.contentEquals(installed.getValue(label.toString())))
        }
        (inputs.values + installed.values).forEach { it.fill(0) }
        combined.fill(0)
    }

    fun checkTranscript() {
        // Exercise the production encoder even if a mismatch will prevent the
        // trust callback from running. Use the peer's independent secret.
        val implementation = checkNotNull(KexEntry.fromSshName(profile.kex)).create()
        val actual = with(exchange) {
            implementation.computeExchangeHash(
                clientVersion.encodeToByteArray(),
                serverVersion.encodeToByteArray(),
                clientInit,
                serverInit,
                hostKey,
                clientShare,
                serverShare,
                encodedSecret,
            )
        }
        observations.expect("transcript", actual.contentEquals(hash))
    }

    fun signatureValid(otherHash: Boolean = false): Boolean = Signature.getInstance("Ed25519").run {
        initVerify(exchange.signingKey)
        update(if (otherHash) ByteArray(hash.size) else hash)
        verify(exchange.signature)
    }

    fun verifyInputs(connection: SshConnection, pin: ByteArray, offered: PublicKey) = with(observations) {
        fun bytes(name: String, expected: ByteArray) = (connection.field(name) as? ByteArray)?.contentEquals(expected) == true
        expect(
            "proposals",
            connection.field("negotiatedKex") == profile.kex &&
                connection.field("negotiatedHostKeyAlgorithm") == "ssh-ed25519" &&
                connection.field("negotiatedEncryptionC2S") == profile.cipher &&
                connection.field("negotiatedEncryptionS2C") == profile.cipher,
        )
        expect(
            "versions",
            connection.field("clientVersion") == exchange.clientVersion &&
                connection.field("serverVersion") == exchange.serverVersion,
        )
        expect(
            "kexinit",
            bytes("clientKexInit", exchange.clientInit) && bytes("serverKexInit", exchange.serverInit) &&
                exchange.clientInit.first() == 20.toByte() && exchange.serverInit.first() == 20.toByte(),
        )
        expect("pin", offered.type == "ssh-ed25519" && pin.contentEquals(offered.encoded) && pin.contentEquals(exchange.hostKey))
        expect(
            "shares",
            bytes("clientPublicKey", exchange.clientShare) && exchange.clientShare.size == profile.clientSize &&
                exchange.serverShare.size == profile.serverSize,
        )
        expect(
            "K",
            bytes("sharedSecret", exchange.encodedSecret) && exchange.encodedSecret.size == hash.size + 4 &&
                exchange.encodedSecret.copyOf(4).contentEquals(ByteBuffer.allocate(4).putInt(hash.size).array()),
        )
        expect("H", bytes("exchangeHash", hash) && exchange.hash.contentEquals(hash))
        expect("signature", signatureValid())
    }

    fun verifyDerivation() = with(observations) {
        // Exercise every block, even the MAC and IV outputs unused by a particular AEAD.
        val derivation = KeyDerivation(exchange.encodedSecret, hash, sessionId, profile.hash)
        val keys = derivation.deriveKeys(hash.size, hash.size * 2, hash.size)
        val actual = listOf(
            keys.initialIvClientToServer,
            keys.initialIvServerToClient,
            keys.encryptionKeyClientToServer,
            keys.encryptionKeyServerToClient,
            keys.integrityKeyClientToServer,
            keys.integrityKeyServerToClient,
        )
        try {
            for ((label, bytes) in ('A'..'F').zip(actual)) {
                val expected = material.getValue(label)
                expect(label.toString(), bytes.copyOf(hash.size).contentEquals(expected.copyOf(hash.size)))
                if (label == 'C' || label == 'D') {
                    expect(label + "2", bytes.contentEquals(expected))
                }
            }
        } finally {
            keys.zeroize()
        }
        val suite = checkNotNull(CipherEntry.fromSshName(profile.cipher))
        expect("widths", suite.isAead && suite.keyLength == profile.keySize && suite.ivLength == profile.ivSize)
    }

    private class Frame(val header: ByteArray, val body: ByteArray) {
        fun matches(other: Frame) = header.contentEquals(other.header) && body.contentEquals(other.body)
    }

    private fun seal(cipher: PacketAead, seq: Long, data: ByteArray): Frame {
        val length = ByteBuffer.allocate(4).putInt(data.size).array()
        val header = if (cipher.encryptsLength) cipher.encryptLength(seq, length) else length
        return Frame(header, cipher.encryptPacket(header, data))
    }

    private fun open(cipher: PacketAead, seq: Long, frame: Frame): ByteArray {
        if (cipher.encryptsLength) cipher.decryptLength(seq, frame.header)
        return cipher.decryptPacket(frame.header, frame.body)
    }

    private fun incoming() = ReferenceProtection(key('D'), iv('B'))
    private fun outgoing() = ReferenceProtection(key('C'), iv('A'))

    fun verifyRecords(history: List<CryptoVerifEpoch>) = with(observations) {
        val suite = checkNotNull(CipherEntry.fromSshName(profile.cipher))
        fun receive() = (suite.create(key('D'), iv('B'), false) as EncryptionInstance.Aead).aead
        val send = (suite.create(key('C'), iv('A'), true) as EncryptionInstance.Aead).aead
        val plain = ByteArray(32) { it.toByte() }
        val peer = incoming()
        val first = seal(peer, 0, plain)
        val second = seal(peer, 1, plain)
        val sender = outgoing()
        val receiver = receive()
        expect("encrypt", (0L..1L).all { seal(send, it, plain).matches(seal(sender, it, plain)) })
        val opened = try {
            plain.contentEquals(open(receiver, 0, first)) && plain.contentEquals(open(receiver, 1, second))
        } catch (failure: TransportException) {
            if (failure.message !in setOf("AEAD authentication failed", "ChaCha20-Poly1305 authentication failed")) throw failure
            false
        }
        expect("decrypt", opened)
        fun reject(name: String, frame: Frame, target: PacketAead = receive(), seq: Long = 0) {
            val failure = runCatching { open(target, seq, frame) }.exceptionOrNull()
            expect(name, failure is TransportException)
        }
        fun ByteArray.changed(at: Int) = copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
        reject("header", Frame(first.header.changed(3), first.body))
        reject("ciphertext", Frame(first.header, first.body.changed(0)))
        reject("tag", Frame(first.header, first.body.changed(first.body.lastIndex)))
        reject("direction", seal(outgoing(), 0, plain))
        reject("order", second)
        val afterFirst = receive()
        open(afterFirst, 0, first)
        reject("replay", first, afterFirst, 1)
        if (history.isNotEmpty()) reject("stale", seal(history.last().incoming(), 0, plain))
        if (history.size > 1) reject("staleInitial", seal(history.first().incoming(), 0, plain))
    }
}
