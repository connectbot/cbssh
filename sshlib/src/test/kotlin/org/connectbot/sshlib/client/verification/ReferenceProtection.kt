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

import org.bouncycastle.crypto.engines.ChaChaEngine
import org.bouncycastle.crypto.macs.Poly1305
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.connectbot.sshlib.crypto.AeadResult
import org.connectbot.sshlib.crypto.PacketAead
import java.nio.ByteBuffer
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Test server for the record proofs. Use BC's independent primitives with the
 * expected keys. Each direction starts a new instance at strict NEWKEYS.
 */
internal class ReferenceProtection(private val key: ByteArray, private val iv: ByteArray) : PacketAead {
    override val tagLength = 16
    override val encryptsLength = iv.isEmpty()
    var count = 0L
        private set

    private companion object {
        val provider = BouncyCastleProvider()
    }

    private fun gcm(mode: Int, header: ByteArray, bytes: ByteArray): ByteArray {
        val nonce = ByteBuffer.wrap(iv.copyOf())
        nonce.putLong(4, nonce.getLong(4) + count)
        return Cipher.getInstance("AES/GCM/NoPadding", provider).run {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce.array()))
            updateAAD(header)
            doFinal(bytes)
        }
    }

    // OpenSSH uses two 256-bit keys and the original 64-bit nonce construction.
    private fun stream(offset: Int) = ChaChaEngine().apply {
        val nonce = ByteBuffer.allocate(8).putLong(count).array()
        init(true, ParametersWithIV(KeyParameter(key, offset, 32), nonce))
    }

    private fun ChaChaEngine.transform(input: ByteArray) = ByteArray(input.size).also {
        processBytes(input, 0, input.size, it, 0)
    }

    override fun encryptLength(sequenceNumber: Long, plainLength: ByteArray): ByteArray {
        check(encryptsLength && count == sequenceNumber)
        return stream(32).transform(plainLength)
    }

    override fun decryptLength(sequenceNumber: Long, encryptedLength: ByteArray) = encryptLength(sequenceNumber, encryptedLength)

    private fun authenticate(firstBlock: ByteArray, header: ByteArray, ciphertext: ByteArray): ByteArray {
        val mac = Poly1305()
        mac.init(KeyParameter(firstBlock, 0, 32))
        mac.update(header, 0, header.size)
        mac.update(ciphertext, 0, ciphertext.size)
        return ByteArray(tagLength).also { mac.doFinal(it, 0) }
    }

    override fun encrypt(packetLength: ByteArray, plaintext: ByteArray): AeadResult {
        val result = if (encryptsLength) {
            val cipher = stream(0)
            val firstBlock = cipher.transform(ByteArray(64))
            val ciphertext = cipher.transform(plaintext)
            AeadResult(ciphertext, authenticate(firstBlock, packetLength, ciphertext))
        } else {
            val sealed = gcm(Cipher.ENCRYPT_MODE, packetLength, plaintext)
            AeadResult(sealed.copyOf(plaintext.size), sealed.copyOfRange(plaintext.size, sealed.size))
        }
        count++
        return result
    }

    override fun decrypt(packetLength: ByteArray, ciphertext: ByteArray, tag: ByteArray): ByteArray {
        val result = if (encryptsLength) {
            val cipher = stream(0)
            val firstBlock = cipher.transform(ByteArray(64))
            check(MessageDigest.isEqual(tag, authenticate(firstBlock, packetLength, ciphertext)))
            cipher.transform(ciphertext)
        } else {
            gcm(Cipher.DECRYPT_MODE, packetLength, ciphertext + tag)
        }
        count++
        return result
    }
}
