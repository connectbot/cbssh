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
import io.kaitai.struct.KaitaiStream
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.connectbot.sshlib.SshException
import org.connectbot.sshlib.SshKeys
import org.connectbot.sshlib.SshSigning
import org.connectbot.sshlib.protocol.OpensshMldsaEd25519PrivateKey
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@ResourceLock("JCA_PROVIDERS")
internal class MldsaKeyEncodingTest {
    private val message = "ML-DSA imported key test".toByteArray()

    private fun assertUsable(original: KeyPair, imported: KeyPair) {
        val expected = SshSigning.encodePublicKey(original)
        val actual = SshSigning.encodePublicKey(imported)
        assertEquals(expected.algorithmName, actual.algorithmName)
        assertContentEquals(expected.publicKeyBlob, actual.publicKeyBlob)
        val signature = SshSigning.signWithKeyPair(actual.algorithmName, imported, message)
        assertTrue(SignatureVerifier.verify(expected.publicKeyBlob, signature, message, expected.algorithmName))
    }

    @ParameterizedTest
    @EnumSource(MldsaAlgorithm::class)
    fun `PKCS8 PEM preserves public and private keys with optional encryption`(parameter: MldsaAlgorithm) = withMldsaTestProvider { provider ->
        val pair = KeyPairGenerator.getInstance(parameter.jcaName, provider).generateKeyPair()
        for (password in listOf(null, "test passphrase")) {
            val pem = SshKeys.encodePemPrivateKey(pair, password)
            assertEquals(password != null, PrivateKeyReader.isEncrypted(pem))
            assertUsable(pair, SshKeys.decodePemPrivateKey(pem, password))
            if (password == null) {
                val der = Base64Compat.decode(pem.lines().filterNot { it.startsWith("-----") }.joinToString(""))
                assertFailsWith<SshException> { MldsaPrivateKeys.readPem(der + 0, null) }
                if (parameter != MldsaAlgorithm.MLDSA44_ED25519) {
                    val reference = BouncyCastleProvider()
                    val privateKey = KeyFactory.getInstance(parameter.jcaName, reference).generatePrivate(PKCS8EncodedKeySpec(der))
                    val signer = Signature.getInstance(parameter.jcaName, reference)
                    signer.initSign(privateKey)
                    signer.update(message)
                    val verifier = parameter.verifier(MldsaAlgorithm.decodePublicKey(pair.public).second)
                    verifier.update(message)
                    assertTrue(verifier.verify(signer.sign()))
                }
            }
            if (password != null) {
                assertFailsWith<SshException> { SshKeys.decodePemPrivateKey(pem, "wrong passphrase") }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(MldsaAlgorithm::class)
    fun `provider PKCS8 imports with a companion SPKI public key`(parameter: MldsaAlgorithm) = withMldsaTestProvider { provider ->
        val pair = KeyPairGenerator.getInstance(parameter.jcaName, provider).generateKeyPair()
        val privatePem = pem("PRIVATE KEY", pair.private.encoded)
        val publicPem = pem("PUBLIC KEY", pair.public.encoded)
        assertUsable(pair, SshKeys.decodePemPrivateKey(privatePem + publicPem))
        assertFailsWith<SshException> { SshKeys.decodePemPrivateKey(privatePem) }
        val other = KeyPairGenerator.getInstance(parameter.jcaName, provider).generateKeyPair()
        assertFailsWith<SshException> { SshKeys.decodePemPrivateKey(privatePem + pem("PUBLIC KEY", other.public.encoded)) }
        val inconsistent = KeyPair(other.public, pair.private)
        assertFailsWith<SshException> { SshKeys.encodePemPrivateKey(inconsistent) }
        Unit
    }

    @ParameterizedTest
    @EnumSource(MldsaAlgorithm::class, names = ["MLDSA44_ED25519", "MLDSA87_P384"])
    fun `composite OpenSSH keys preserve components with optional bcrypt encryption`(parameter: MldsaAlgorithm) = withMldsaTestProvider { provider ->
        val pair = KeyPairGenerator.getInstance(parameter.jcaName, provider).generateKeyPair()
        for (password in listOf(null, "test passphrase")) {
            val encoded = SshKeys.encodeOpenSshPrivateKey(pair, password)
            assertEquals(password != null, PrivateKeyReader.isEncrypted(encoded))
            assertUsable(pair, SshKeys.decodePemPrivateKey(encoded, password))
            if (password != null) assertFailsWith<SshException> { SshKeys.decodePemPrivateKey(encoded, "wrong passphrase") }
        }
        val other = KeyPairGenerator.getInstance(parameter.jcaName, provider).generateKeyPair()
        assertFailsWith<SshException> { SshKeys.encodeOpenSshPrivateKey(KeyPair(other.public, pair.private)) }
        // The SSH ML-DSA draft does not define an OpenSSH private-key container for pure ML-DSA.
        val pure = KeyPairGenerator.getInstance("ML-DSA-44", provider).generateKeyPair()
        assertFailsWith<SshException> { SshKeys.encodeOpenSshPrivateKey(pure) }
        Unit
    }

    @ParameterizedTest
    @EnumSource(MldsaAlgorithm::class, names = ["MLDSA44_ED25519", "MLDSA87_P384"])
    fun `OpenSSH composite import consumes only the key fields`(parameter: MldsaAlgorithm) = withMldsaTestProvider { provider ->
        val pair = KeyPairGenerator.getInstance(parameter.jcaName, provider).generateKeyPair()
        val name = encodeSshString(parameter.sshName.toByteArray())
        val fields = MldsaPrivateKeys.exportOpenSsh(parameter, pair)
        val comment = encodeSshString("user@host".toByteArray())
        val input = ByteBuffer.wrap(name + fields + comment)
        input.position(name.size)
        assertUsable(pair, MldsaPrivateKeys.importOpenSsh(parameter, input))
        assertEquals(comment.size, input.remaining())
    }

    @Test
    fun `draft composite signatures 01 P384 public and private examples round trip`() = withMldsaTestProvider {
        // Section 4.1.4 key fields from the draft example, including the sign padding on d.
        val resource = "/keys/draft-ietf-sshm-composite-sigs-01-p384.b64"
        val vector = Base64.getMimeDecoder().decode(checkNotNull(javaClass.getResourceAsStream(resource)).use { it.readBytes() })
        val name = encodeSshString("ssh-mldsa87-p384".toByteArray())
        val pair = decodeP384(vector.copyOfRange(name.size, vector.size))
        val publicKey = SshSigning.encodePublicKey(pair)
        assertContentEquals(vector.copyOfRange(0, 2717), publicKey.publicKeyBlob)
        assertContentEquals(vector, name + MldsaPrivateKeys.exportOpenSsh(MldsaAlgorithm.MLDSA87_P384, pair))
    }

    @Test
    fun `OpenSSH P384 rejects invalid scalar encodings and trailing component bytes`() = withMldsaTestProvider { provider ->
        val pair = KeyPairGenerator.getInstance(MldsaAlgorithm.MLDSA87_P384.jcaName, provider).generateKeyPair()
        val fields = MldsaPrivateKeys.exportOpenSsh(MldsaAlgorithm.MLDSA87_P384, pair)
        val publicPart = fields.copyOfRange(0, 4 + 2693)
        val seed = fields.copyOfRange(publicPart.size + 4, publicPart.size + 4 + 32)
        assertFailsWith<RuntimeException> { decodeP384(publicPart + encodeSshString(seed + encodeSshString(byteArrayOf()))) }
        for (scalar in listOf(byteArrayOf(0), byteArrayOf(-1), byteArrayOf(0, 1), ByteArray(49) { 1 })) {
            val malformed = publicPart + encodeSshString(seed + encodeSshString(scalar))
            assertFailsWith<KaitaiStream.ValidationExprError> { decodeP384(malformed) }
        }
        val secret = fields.copyOfRange(publicPart.size + 4, fields.size)
        assertFailsWith<KaitaiStream.ValidationExprError> { decodeP384(publicPart + encodeSshString(seed + encodeSshString(byteArrayOf(1)) + 0)) }
        val outOfRange = byteArrayOf(0) + ByteArray(48) { -1 }
        assertFailsWith<SshException> { decodeP384(publicPart + encodeSshString(seed + encodeSshString(outOfRange))) }
        assertFailsWith<SshException> { decodeP384(publicPart + encodeSshString(secret.apply { this[0]++ })) }
        Unit
    }

    private fun decodeP384(bytes: ByteArray): KeyPair = MldsaPrivateKeys.importOpenSsh(MldsaAlgorithm.MLDSA87_P384, ByteBuffer.wrap(bytes))

    @Test
    fun `OpenSSH schema rejects malformed public and seed lengths`() {
        // The generated schema rejects lengths before reading or allocating the payload.
        for (length in listOf(0, 1343, 1345, Int.MAX_VALUE)) {
            assertFailsWith<RuntimeException> {
                val fields = OpensshMldsaEd25519PrivateKey(ByteBufferKaitaiStream(encodeUint32(length)))
                fields._read()
            }
        }
        for (length in listOf(0, 63, 65, Int.MAX_VALUE)) {
            assertFailsWith<RuntimeException> {
                val fields = OpensshMldsaEd25519PrivateKey(
                    ByteBufferKaitaiStream(encodeSshString(ByteArray(1344)) + encodeUint32(length)),
                )
                fields._read()
            }
        }
    }

    private fun pem(label: String, data: ByteArray): String = "-----BEGIN $label-----\n" + Base64.getEncoder().encodeToString(data).chunked(64).joinToString("\n") +
        "\n-----END $label-----\n"

    private fun encodeUint32(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()
}
