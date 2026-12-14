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

import org.connectbot.sshlib.SshException
import org.connectbot.sshlib.protocol.OpensshMldsaP384PrivateKey
import org.connectbot.sshlib.protocol.P384Scalar
import org.connectbot.sshlib.protocol.SshMldsaP384PublicKeyBlob
import org.connectbot.sshlib.protocol.SshMldsaP384SignatureBlob
import org.connectbot.sshlib.protocol.SshPublicKey
import org.connectbot.sshlib.protocol.SshSignature
import org.connectbot.sshlib.protocol.toByteArray
import java.math.BigInteger
import java.security.GeneralSecurityException

/** SSH wraps Q in a string and r/s in mpints; JCA uses raw Q and DER ECDSA. */
internal object MldsaP384Codec {
    private val parameter = MldsaAlgorithm.MLDSA87_P384
    private val order = BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFC7634D81F4372DDF581A0DB248B0A77AECEC196ACCC52973", 16)

    private fun P384Scalar.valueInRange(): BigInteger? = BigInteger(body()).takeIf { it < order }

    private fun encodeScalar(value: BigInteger): P384Scalar {
        if (value.signum() <= 0 || value >= order) throw SshException("Invalid P-384 scalar")
        val bytes = value.toByteArray()
        return P384Scalar().apply {
            setLenBody(bytes.size.toLong())
            setBody(bytes)
            _check()
        }
    }

    fun verify(key: SshPublicKey, signature: SshSignature, data: ByteArray): Boolean {
        val pub = key.keyBlob() as? SshMldsaP384PublicKeyBlob ?: return false
        val body = (signature.signatureBlob() as? SshMldsaP384SignatureBlob)?.signature() ?: return false
        val r = body.r().valueInRange() ?: return false
        val s = body.s().valueInRange() ?: return false
        val raw = body.mldsaSignature() + EcdsaSignatureAlgorithm.encodeDerEcdsaSignature(r, s)
        val verifier = parameter.verifier(pub.mldsaKey() + pub.q())
        return try {
            verifier.update(data)
            verifier.verify(raw)
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    // COMPSIG PKCS#8 contains the ML-DSA seed followed by an RFC 5915 ECPrivateKey.
    // OpenSSH instead stores the P-384 scalar as a positive, minimal mpint.
    fun decodePrivateKey(fields: OpensshMldsaP384PrivateKey): Pair<ByteArray, ByteArray> {
        val pub = fields.publicKey()
        val secret = fields.privateKey()
        val d = secret.d().valueInRange() ?: throw SshException("Invalid P-384 private scalar")
        val magnitude = d.toByteArray().takeLast(48).toByteArray()
        val ec = encodeDer {
            sequence {
                integer(BigInteger.ONE)
                octetString(ByteArray(48 - magnitude.size) + magnitude)
                contextTag(0) { objectIdentifier(PemKeyReader.SECP384R1_OID) }
            }
        }
        return (pub.mldsaKey() + pub.q()) to (secret.seed() + ec)
    }

    fun encodePrivateKey(rawPublic: ByteArray, secretBytes: ByteArray): ByteArray {
        if (secretBytes.size <= 32) throw SshException("Missing P-384 private key")
        val reader = DerReader(secretBytes.copyOfRange(32, secretBytes.size))
        val d = reader.readSequence { ec ->
            if (ec.readInteger() != BigInteger.ONE) throw SshException("Invalid ECPrivateKey version")
            val magnitude = ec.readOctetString()
            val curve = ec.readContextTag(0) { it.readObjectIdentifier() }
            if (magnitude.size != 48 || !curve.contentEquals(PemKeyReader.SECP384R1_OID)) throw SshException("Expected P-384 private key")
            if (ec.hasRemaining() && !ec.readContextTag(1) { it.readBitString() }.contentEquals(rawPublic.copyOfRange(2592, rawPublic.size))) {
                throw SshException("Mismatched P-384 public key")
            }
            BigInteger(1, magnitude)
        }
        reader.ensureFullyConsumed()
        val fields = OpensshMldsaP384PrivateKey()
        val secret = OpensshMldsaP384PrivateKey.CompositePrivateKey(null, fields, fields).apply {
            setSeed(secretBytes.copyOfRange(0, 32))
            setD(encodeScalar(d))
        }
        fields.apply {
            setPublicKey(publicKeyBody(rawPublic))
            setLenPrivateKey(secret.toByteArray().size.toLong())
            setPrivateKey(secret)
            _check()
        }
        return fields.toByteArray()
    }

    private fun publicKeyBody(raw: ByteArray): SshMldsaP384PublicKeyBlob {
        if (raw.size != 2689) throw SshException("Invalid ML-DSA-87/P-384 public key")
        return SshMldsaP384PublicKeyBlob().apply {
            setLenKey(2693)
            setMldsaKey(raw.copyOfRange(0, 2592))
            setLenQ(97)
            setQ(raw.copyOfRange(2592, raw.size))
            _check()
        }
    }

    fun encodePublicKey(raw: ByteArray): ByteArray = SshPublicKey().apply {
        setLenAlgorithmName(parameter.sshName.length.toLong())
        setAlgorithmName(parameter.sshName)
        setKeyBlob(publicKeyBody(raw))
    }.toByteArray()

    fun encodeSignature(raw: ByteArray): ByteArray {
        if (raw.size !in 4635..4731) throw SshException("Invalid ML-DSA-87/P-384 signature size")
        val reader = DerReader(raw.copyOfRange(4627, raw.size))
        val (r, s) = reader.readSequence { it.readInteger() to it.readInteger() }
        reader.ensureFullyConsumed()
        val body = SshMldsaP384SignatureBlob()
        val composite = SshMldsaP384SignatureBlob.CompositeSignature(null, body, body).apply {
            setMldsaSignature(raw.copyOfRange(0, 4627))
            setR(encodeScalar(r))
            setS(encodeScalar(s))
        }
        body.apply {
            setLenSignature(composite.toByteArray().size.toLong())
            setSignature(composite)
            _check()
        }
        return SshSignature().apply {
            setLenAlgorithmName(parameter.sshName.length.toLong())
            setAlgorithmName(parameter.sshName)
            setSignatureBlob(body)
        }.toByteArray()
    }
}
