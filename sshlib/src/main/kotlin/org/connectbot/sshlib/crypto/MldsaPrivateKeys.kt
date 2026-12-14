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

package org.connectbot.sshlib.crypto

import io.kaitai.struct.ByteBufferKaitaiStream
import org.connectbot.sshlib.SshException
import org.connectbot.sshlib.protocol.OpensshMldsaEd25519PrivateKey
import org.connectbot.sshlib.protocol.OpensshMldsaP384PrivateKey
import org.connectbot.sshlib.protocol.toByteArray
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.KeyPair

/** Standard PKCS#8 / RFC 5958 encodings and OpenSSH composite private keys. */
internal object MldsaPrivateKeys {
    private data class Parts(val parameter: MldsaAlgorithm, val privateKey: ByteArray, val publicKey: ByteArray?)

    private fun parse(data: ByteArray): Parts? {
        val reader = DerReader(data)
        val result = reader.readSequence { seq ->
            val version = seq.readInteger()
            val parameter = seq.readSequence { identifier ->
                val algorithm = MldsaAlgorithm.fromOid(identifier.readObjectIdentifier())
                if (algorithm == null) while (identifier.hasRemaining()) identifier.skipTag()
                algorithm
            }
            if (parameter == null) {
                while (seq.hasRemaining()) seq.skipTag()
                null
            } else {
                if (version != BigInteger.ZERO && version != BigInteger.ONE) throw SshException("Invalid ML-DSA PKCS#8 version")
                val privateKey = seq.readOctetString()
                if (seq.peekTag() == 0xa0) seq.skipTag() // Optional attributes.
                val publicKey = if (seq.peekTag() == 0x81) {
                    val bits = seq.readPrimitiveContextTag(1)
                    if (bits.isEmpty() || bits[0] != 0.toByte()) throw SshException("Invalid ML-DSA public-key BIT STRING")
                    bits.copyOfRange(1, bits.size)
                } else {
                    null
                }
                if ((publicKey != null) != (version == BigInteger.ONE)) throw SshException("ML-DSA PKCS#8 version does not match public-key field")
                Parts(parameter, privateKey, publicKey)
            }
        }
        reader.ensureFullyConsumed()
        return result
    }

    private fun encode(parameter: MldsaAlgorithm, privateKey: ByteArray, publicKey: ByteArray? = null): ByteArray = encodeDer {
        sequence {
            integer(if (publicKey == null) BigInteger.ZERO else BigInteger.ONE)
            sequence { objectIdentifier(parameter.oid) }
            octetString(privateKey)
            if (publicKey != null) primitiveContextTag(1, byteArrayOf(0) + publicKey)
        }
    }

    fun readPem(data: ByteArray, companionPublicKey: ByteArray?): SshPrivateKey? {
        val parts = parse(data) ?: return null
        val companion = companionPublicKey?.let { encoding ->
            val reader = DerReader(encoding)
            val raw = reader.readSequence { seq ->
                seq.readSequence { identifier ->
                    if (MldsaAlgorithm.fromOid(identifier.readObjectIdentifier()) != parts.parameter) {
                        throw SshException("ML-DSA public and private key algorithms do not match")
                    }
                }
                seq.readBitString()
            }
            reader.ensureFullyConsumed()
            raw
        }
        if (parts.publicKey != null && companion != null && !parts.publicKey.contentEquals(companion)) {
            throw SshException("Conflicting ML-DSA public keys in PEM")
        }
        val rawPublic = parts.publicKey ?: companion
            ?: throw SshException("ML-DSA PKCS#8 requires an embedded public key or an accompanying PUBLIC KEY PEM block")
        val pair = parts.parameter.importKeyPair(rawPublic, encode(parts.parameter, parts.privateKey))
        return SshPrivateKey(parts.parameter.sshName, pair, parts.parameter.sshName)
    }

    fun writePem(keyPair: KeyPair): ByteArray {
        val (parameter, rawPublic) = MldsaAlgorithm.decodePublicKey(keyPair.public)
        val parts = parse(exportableEncoding(keyPair)) ?: throw SshException("Not an ML-DSA private key")
        if (parts.parameter != parameter) throw SshException("ML-DSA public and private key algorithms do not match")
        parameter.importKeyPair(rawPublic, encode(parameter, parts.privateKey))
        return encode(parameter, parts.privateKey, rawPublic)
    }

    /** Read the fields after the key type, leaving the comment and padding to the container reader. */
    fun importOpenSsh(parameter: MldsaAlgorithm, input: ByteBuffer): KeyPair {
        val stream = ByteBufferKaitaiStream(input.slice())
        val (rawPublic, secret) = when (parameter) {
            MldsaAlgorithm.MLDSA44_ED25519 -> {
                val fields = OpensshMldsaEd25519PrivateKey(stream).apply { _read() }
                fields.publicKey() to fields.privateKey()
            }

            MldsaAlgorithm.MLDSA87_P384 -> MldsaP384Codec.decodePrivateKey(OpensshMldsaP384PrivateKey(stream).apply { _read() })

            else -> throw SshException("Unsupported OpenSSH private key type: ${parameter.sshName}")
        }
        val pair = parameter.importKeyPair(rawPublic, encode(parameter, secret))
        input.position(input.position() + stream.pos())
        return pair
    }

    /** Encode the fields between the OpenSSH key type and comment. */
    fun exportOpenSsh(parameter: MldsaAlgorithm, keyPair: KeyPair): ByteArray {
        val parts = parse(exportableEncoding(keyPair)) ?: throw SshException("Not an ML-DSA private key")
        val (publicParameter, rawPublic) = MldsaAlgorithm.decodePublicKey(keyPair.public)
        if (parts.parameter != parameter || publicParameter != parameter) throw SshException("Expected ${parameter.sshName} key pair")
        parameter.importKeyPair(rawPublic, encode(parameter, parts.privateKey))
        return when (parameter) {
            MldsaAlgorithm.MLDSA44_ED25519 -> {
                val seeds = parts.privateKey
                if (seeds.size != 64) throw SshException("Expected two 32-byte seeds")
                OpensshMldsaEd25519PrivateKey().apply {
                    setLenPublicKey(rawPublic.size.toLong())
                    setPublicKey(rawPublic)
                    setLenPrivateKey(seeds.size.toLong())
                    setPrivateKey(seeds)
                    _check()
                }.toByteArray()
            }

            MldsaAlgorithm.MLDSA87_P384 -> MldsaP384Codec.encodePrivateKey(rawPublic, parts.privateKey)

            else -> throw SshException("Unsupported OpenSSH private key type: ${parameter.sshName}")
        }
    }

    private fun exportableEncoding(keyPair: KeyPair): ByteArray = try {
        if (keyPair.private.format != "PKCS#8") throw SshException("ML-DSA private key is not exportable as PKCS#8")
        keyPair.private.encoded ?: throw SshException("ML-DSA private key is not exportable")
    } catch (e: RuntimeException) {
        throw SshException("ML-DSA private key is not exportable", e)
    }
}
