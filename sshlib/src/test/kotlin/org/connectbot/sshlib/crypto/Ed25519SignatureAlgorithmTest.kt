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

import io.kaitai.struct.ByteBufferKaitaiStream
import org.connectbot.sshlib.AlgorithmCategory
import org.connectbot.sshlib.SshCryptoPolicy
import org.connectbot.sshlib.SshKeys
import org.connectbot.sshlib.crypto.ed25519.Ed25519Provider
import org.connectbot.sshlib.protocol.SshPublicKey
import org.connectbot.sshlib.protocol.SshSignature
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyPairGeneratorSpi
import java.security.SecureRandom
import java.security.Security
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Ed25519SignatureAlgorithmTest {

    private fun encodeString(out: DataOutputStream, value: ByteArray) {
        out.writeInt(value.size)
        out.write(value)
    }

    private fun encodeString(out: DataOutputStream, value: String) {
        encodeString(out, value.toByteArray(Charsets.US_ASCII))
    }

    private fun buildEd25519HostKey(rawKey: ByteArray): ByteArray {
        val buf = ByteArrayOutputStream()
        val out = DataOutputStream(buf)
        encodeString(out, "ssh-ed25519")
        encodeString(out, rawKey)
        return buf.toByteArray()
    }

    private fun buildEd25519Signature(sigBytes: ByteArray): ByteArray {
        val buf = ByteArrayOutputStream()
        val out = DataOutputStream(buf)
        encodeString(out, "ssh-ed25519")
        encodeString(out, sigBytes)
        return buf.toByteArray()
    }

    private fun parse(hostKey: ByteArray, sshSig: ByteArray): Pair<SshPublicKey, SshSignature> {
        val pubKey = SshPublicKey(ByteBufferKaitaiStream(hostKey))
        pubKey._read()
        val sig = SshSignature(ByteBufferKaitaiStream(sshSig))
        sig._read()
        return pubKey to sig
    }

    @Test
    fun `verifies valid ed25519 signature`() {
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val data = "test exchange hash".toByteArray()

        val sig = Signature.getInstance("Ed25519")
        sig.initSign(kp.private)
        sig.update(data)
        val sigBytes = sig.sign()

        val rawKey = kp.public.encoded.let { it.copyOfRange(it.size - 32, it.size) }
        val hostKey = buildEd25519HostKey(rawKey)
        val sshSig = buildEd25519Signature(sigBytes)
        val (pubKey, sshSigParsed) = parse(hostKey, sshSig)

        assertTrue(Ed25519SignatureAlgorithm.verify(pubKey, sshSigParsed, data))
    }

    @Test
    fun `rejects invalid ed25519 signature`() {
        val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val data = "test exchange hash".toByteArray()

        val sig = Signature.getInstance("Ed25519")
        sig.initSign(kp.private)
        sig.update("wrong data".toByteArray())
        val sigBytes = sig.sign()

        val rawKey = kp.public.encoded.let { it.copyOfRange(it.size - 32, it.size) }
        val hostKey = buildEd25519HostKey(rawKey)
        val sshSig = buildEd25519Signature(sigBytes)
        val (pubKey, sshSigParsed) = parse(hostKey, sshSig)

        assertFalse(Ed25519SignatureAlgorithm.verify(pubKey, sshSigParsed, data))
    }

    class KeystoreOnlyGenerator : KeyPairGeneratorSpi() {
        override fun initialize(keysize: Int, random: SecureRandom): Unit = throw IllegalArgumentException("KeyGenParameterSpec required")

        override fun generateKeyPair(): Nothing = error("Keystore initialization required")
    }

    @Test
    @ResourceLock("JCA_PROVIDERS")
    fun `software keys work when Ed25519 services require keystore keys`() {
        val original = Security.getProviders()
        val rejecting = RejectingRawKeyProvider().apply {
            put("KeyPairGenerator.Ed25519", KeystoreOnlyGenerator::class.java.name)
        }
        val platform = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val data = "test".toByteArray()
        try {
            original.filter { it.getService("Signature", "Ed25519") != null || it.getService("KeyFactory", "Ed25519") != null }
                .forEach { Security.removeProvider(it.name) }
            Security.addProvider(rejecting)
            val platformGenerator = KeyPairGenerator.getInstance("Ed25519")
            assertEquals(rejecting.name, platformGenerator.provider.name)
            SshKeys.ensureEd25519Support()
            SshKeys.ensureEd25519Support()
            assertEquals(1, Security.getProviders().count { it.name == Ed25519Provider.NAME })
            val factory = KeyFactory.getInstance("Ed25519")
            assertEquals(Ed25519Provider.NAME, factory.provider.name)
            val generated = KeyPairGenerator.getInstance("Ed25519").apply { initialize(255) }.generateKeyPair()
            for (pair in listOf(platform, generated)) {
                val publicKey = factory.generatePublic(X509EncodedKeySpec(pair.public.encoded))
                val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(pair.private.encoded))
                val blob = buildEd25519HostKey(publicKey.encoded.takeLast(32).toByteArray())
                val signature = Ed25519SignatureAlgorithm.sign("ssh-ed25519", privateKey, data)
                val (key, parsed) = parse(blob, signature)
                assertTrue(Ed25519SignatureAlgorithm.verify(key, parsed, data))
                assertFalse(Ed25519SignatureAlgorithm.verify(key, parsed, byteArrayOf()))
            }
            val catalog = SshCryptoPolicy.catalog()
            for (category in listOf(AlgorithmCategory.HOST_KEY, AlgorithmCategory.PUBKEY)) {
                assertTrue(catalog.getValue(category).single { it.name == "ssh-ed25519" }.available)
            }
        } finally {
            Security.removeProvider(Ed25519Provider.NAME)
            Security.removeProvider(rejecting.name)
            original.forEachIndexed { i, provider ->
                if (Security.getProvider(provider.name) == null) Security.insertProviderAt(provider, i + 1)
            }
        }
    }
}
