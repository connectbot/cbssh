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

package org.connectbot.sshlib.crypto

import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Ed25519Verify
import org.connectbot.sshlib.crypto.ed25519.Ed25519PrivateKey
import org.connectbot.sshlib.protocol.SshEd25519PublicKeyBlob
import org.connectbot.sshlib.protocol.SshEd25519SignatureBlob
import org.connectbot.sshlib.protocol.SshPublicKey
import org.connectbot.sshlib.protocol.SshSignature
import java.security.GeneralSecurityException
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

internal object Ed25519SignatureAlgorithm : SshSignatureAlgorithm {
    private val ED25519_OID = byteArrayOf(0x2b, 0x65, 0x70) // 1.3.101.112

    override fun verify(pubKey: SshPublicKey, sig: SshSignature, data: ByteArray): Boolean {
        val keyBlob = pubKey.keyBlob() as SshEd25519PublicKeyBlob
        val rawKey = keyBlob.key().data()

        val signature = (sig.signatureBlob() as SshEd25519SignatureBlob).signature().data()
        if (rawKey.size != 32 || signature.size != 64) return false

        val x509Key = encodeDer {
            sequence {
                sequence {
                    objectIdentifier(ED25519_OID)
                }
                bitString(rawKey)
            }
        }
        val keySpec = X509EncodedKeySpec(x509Key)
        // Only fall back during initialization. A verification failure is final.
        val verifier = try {
            Signature.getInstance("Ed25519").apply {
                initVerify(RawKeyFactory.generatePublic("Ed25519", keySpec))
            }
        } catch (_: GeneralSecurityException) {
            return try {
                Ed25519Verify(rawKey).verify(signature, data)
                true
            } catch (_: GeneralSecurityException) {
                false
            }
        }
        verifier.update(data)
        return verifier.verify(signature)
    }

    override fun sign(algorithmName: String, privateKey: PrivateKey, data: ByteArray): ByteArray {
        val sigBytes = signRaw(privateKey, data)
        return encodeSshString("ssh-ed25519".toByteArray(Charsets.US_ASCII)) +
            encodeSshString(sigBytes)
    }

    private fun signRaw(privateKey: PrivateKey, data: ByteArray): ByteArray {
        val signer = try {
            Signature.getInstance("Ed25519").apply { initSign(privateKey) }
        } catch (e: GeneralSecurityException) {
            if (privateKey.format != "PKCS#8" || privateKey.isDestroyed) throw e
            val encoded = privateKey.encoded ?: throw e
            val key = Ed25519PrivateKey(PKCS8EncodedKeySpec(encoded))
            return try {
                Ed25519Sign(key.getSeed()).sign(data)
            } finally {
                key.destroy()
            }
        }
        signer.update(data)
        return signer.sign()
    }
}
