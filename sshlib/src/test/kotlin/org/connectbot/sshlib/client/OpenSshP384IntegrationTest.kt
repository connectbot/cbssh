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

package org.connectbot.sshlib.client

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.connectbot.sshlib.AuthHandler
import org.connectbot.sshlib.AuthPublicKey
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.CertificateAuthorityVerifier
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.KeyboardInteractiveCallback
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.SshCertificate
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshClientConfig
import org.connectbot.sshlib.SshKeys
import org.connectbot.sshlib.SshSigning
import org.connectbot.sshlib.crypto.MldsaAlgorithm
import org.connectbot.sshlib.crypto.P384_POINT_SIZE
import org.connectbot.sshlib.crypto.SignatureVerifier
import org.connectbot.sshlib.crypto.withMldsaTestProvider
import org.connectbot.sshlib.sk.SkAlgorithm
import org.connectbot.sshlib.sk.SkAuthHelpers
import org.connectbot.sshlib.sk.SkPublicKeyDecoder
import org.connectbot.sshlib.sk.SkSignatureBlob
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.ImageFromDockerfile
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Testcontainers
@ResourceLock("JCA_PROVIDERS")
internal class OpenSshP384IntegrationTest {
    companion object {
        private const val REVISION = "10.7p1"
        private const val ALGORITHM = "ssh-mldsa87-p384"

        @Container
        @JvmStatic
        val server: GenericContainer<*> = GenericContainer(
            ImageFromDockerfile("cbssh-openssh-p384:$REVISION", false)
                .withFileFromClasspath(".", "openssh-p384")
                .withBuildArg("OPENSSH_REVISION", REVISION),
        ).withExposedPorts(22).waitingFor(Wait.forLogMessage(".*Server listening.*", 1))
    }

    private fun shell(command: String): String {
        val result = server.execInContainer("sh", "-ec", command)
        assertEquals(0, result.exitCode, result.stderr)
        return result.stdout.trim()
    }

    private fun publicLine(pair: KeyPair): String {
        val key = SshSigning.encodePublicKey(pair)
        assertEquals(ALGORITHM, key.algorithmName)
        return "$ALGORITHM ${Base64.getEncoder().encodeToString(key.publicKeyBlob)}"
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "test-passphrase"])
    fun `ssh-keygen reads cbssh keys and cbssh authenticates with ssh-keygen keys`(password: String) = withMldsaTestProvider { provider ->
        val pair = KeyPairGenerator.getInstance(MldsaAlgorithm.MLDSA87_P384.jcaName, provider).generateKeyPair()
        val passphrase = password.ifEmpty { null }
        val encoded = SshKeys.encodeOpenSshPrivateKey(pair, passphrase)
        val base64 = Base64.getEncoder().encodeToString(encoded.toByteArray())
        val exported = shell("umask 077; echo '$base64' | base64 -d > /tmp/export; ssh-keygen -y -P '$password' -f /tmp/export")
        assertEquals(publicLine(pair), exported)
        val file = "/tmp/import-${password.length}"
        val privateKey = shell("ssh-keygen -q -t mldsa87-p384 -N '$password' -f $file; cat $file")
        val imported = SshKeys.decodePemPrivateKey(privateKey, passphrase)
        assertEquals(publicLine(imported), shell("cut -d' ' -f1,2 $file.pub"))
        authenticate(imported, SignatureChange.NONE)
    }

    @ParameterizedTest
    @EnumSource(MldsaAlgorithm::class, names = ["MLDSA44_ED25519", "MLDSA87_P384"])
    fun `composite host and user certificates interoperate with OpenSSH`(algorithm: MldsaAlgorithm) = withMldsaTestProvider { provider ->
        val pair = KeyPairGenerator.getInstance(algorithm.jcaName, provider).generateKeyPair()
        val key = SshSigning.encodePublicKey(pair)
        val name = algorithm.sshName
        val path = "/tmp/$name"
        val line = "$name ${Base64.getEncoder().encodeToString(key.publicKeyBlob)}"
        val host = SshCertificate.decode(
            shell(
                "echo '$line' > $path.pub && ssh-keygen -q -t ${name.removePrefix("ssh-")} -N '' -f $path-ca && " +
                    "ssh-keygen -q -s $path-ca -I host -h -n example.com $path.pub && cat $path-cert.pub",
            ),
        )
        assertEquals("$name-cert", host.algorithmName)
        assertEquals(name, host.signatureKey.type)
        val verifier = CertificateAuthorityVerifier("example.com", listOf(host.signatureKey))
        val certified = PublicKey(host.algorithmName, host.encoded)
        runBlocking {
            assertTrue(verifier.verify(certified))
            assertFalse(verifier.verify(certified.copy(encoded = host.encoded.apply { this[lastIndex]++ })))
        }
        val data = "exchange hash".toByteArray()
        val signature = SshSigning.signWithKeyPair(host.algorithmName, pair, data)
        assertTrue(SignatureVerifier.verify(host.encoded, signature, data, host.algorithmName))
        assertFalse(SignatureVerifier.verify(host.encoded, signature, data, name))
        val user = SshCertificate.decode(
            shell(
                "sed 's/^/cert-authority /' $path-ca.pub >> /home/testuser/.ssh/authorized_keys && " +
                    "ssh-keygen -q -s $path-ca -I user -n testuser $path.pub && cat $path-cert.pub",
            ),
        )
        authenticate(user.toAuthPublicKey(), SignatureChange.NONE) { SshSigning.signWithKeyPair(user.algorithmName, pair, it) }
    }

    enum class SignatureChange { NONE, MLDSA, ECDSA }

    @ParameterizedTest
    @EnumSource(SignatureChange::class)
    fun `OpenSSH requires both signature components and verifies the host again on rekey`(change: SignatureChange) = withMldsaTestProvider { provider ->
        val pair = KeyPairGenerator.getInstance(MldsaAlgorithm.MLDSA87_P384.jcaName, provider).generateKeyPair()
        authenticate(pair, change)
    }

    @Test
    fun `OpenSSH accepts an ES384 security key assertion`() = withMldsaTestProvider {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp384r1")) }.generateKeyPair()
        val point = pair.public.encoded.takeLast(P384_POINT_SIZE).toByteArray()
        val algorithm = SkAlgorithm.ECDSA_P384
        val identity = SkAuthHelpers.buildAuthPublicKey(algorithm, point, "ssh:test")
        assertEquals(algorithm, SkPublicKeyDecoder.decode(identity.publicKeyBlob).algorithm)
        val line = "${algorithm.sshName} ${Base64.getEncoder().encodeToString(identity.publicKeyBlob)}"
        val certificate = shell(
            "echo '$line' > /tmp/sk.pub && ssh-keygen -q -t ed25519 -N '' -f /tmp/sk-ca && " +
                "ssh-keygen -q -s /tmp/sk-ca -I test /tmp/sk.pub && cat /tmp/sk-cert.pub",
        )
        assertTrue(SshCertificate.decode(certificate).publicKey.encoded.contentEquals(identity.publicKeyBlob))
        authenticate(identity, SignatureChange.NONE) { data ->
            val sha = MessageDigest.getInstance("SHA-256")
            val signed = sha.digest("ssh:test".toByteArray()) + byteArrayOf(5, 0, 0, 0, 1) + sha.digest(data)
            val der = Signature.getInstance("SHA384withECDSA").apply {
                initSign(pair.private)
                update(signed)
            }.sign()
            val blob = SkSignatureBlob.pack(algorithm, der, 5, 1u)
            assertTrue(SignatureVerifier.verify(identity.publicKeyBlob, blob, data, algorithm.sshName))
            blob
        }
        authenticate(identity, SignatureChange.NONE) { data ->
            val origin = "https://example.com"
            val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(data)
            val client = "{\"type\":\"webauthn.get\",\"challenge\":\"$challenge\",\"origin\":\"$origin\"}".toByteArray()
            val sha = MessageDigest.getInstance("SHA-256")
            val auth = sha.digest("ssh:test".toByteArray()) + byteArrayOf(5, 0, 0, 0, 2)
            val der = Signature.getInstance("SHA384withECDSA").apply {
                initSign(pair.private)
                update(auth + sha.digest(client))
            }.sign()
            SkSignatureBlob.packWebAuthn(algorithm, der, auth, client, origin)
        }
    }

    private fun authenticate(pair: KeyPair, change: SignatureChange) = authenticate(SshSigning.encodePublicKey(pair), change) {
        SshSigning.signWithKeyPair(ALGORITHM, pair, it)
    }

    private fun authenticate(identity: AuthPublicKey, change: SignatureChange, sign: (ByteArray) -> ByteArray) = runBlocking {
        val line = "${identity.algorithmName} ${Base64.getEncoder().encodeToString(identity.publicKeyBlob)}"
        if (!identity.algorithmName.endsWith("-cert")) shell("echo '$line' >> /home/testuser/.ssh/authorized_keys")
        val pinned = Base64.getDecoder().decode(shell("cut -d' ' -f2 /etc/ssh/host.pub"))
        var verified = 0
        val client = SshClient(
            SshClientConfig {
                host = server.host
                port = server.getMappedPort(22)
                hostKeyAlgorithms = ALGORITHM
                kexAlgorithms = "mlkem768x25519-sha256"
                rekeyBytesLimit = 16_384L
                hostKeyVerifier = object : HostKeyVerifier {
                    override suspend fun verify(key: PublicKey): Boolean {
                        verified++
                        return key.type == ALGORITHM && key.encoded.contentEquals(pinned)
                    }
                }
            },
        )
        try {
            val connection = client.connect()
            assertIs<ConnectResult.Success>(connection, connection.toString())
            val info = assertNotNull(client.connectionInfo)
            assertEquals(ALGORITHM, info.serverHostKeyAlgorithm)
            assertTrue(info.isPostQuantumSecure)
            assertTrue(info.isServerHostKeyPostQuantum)
            var signed = false
            val handler = object : AuthHandler {
                override suspend fun onPublicKeysNeeded() = listOf(identity)
                override suspend fun onPasswordNeeded() = null
                override suspend fun onKeyboardInteractivePrompt(
                    name: String,
                    instruction: String,
                    prompts: List<KeyboardInteractiveCallback.Prompt>,
                ) = null

                override suspend fun onSignatureRequest(key: AuthPublicKey, dataToSign: ByteArray): ByteArray {
                    assertEquals(identity.algorithmName, key.algorithmName)
                    signed = true
                    val signature = sign(dataToSign)
                    // Change a byte in the ML-DSA payload or the low byte of ECDSA s, preserving framing.
                    when (change) {
                        SignatureChange.NONE -> Unit
                        SignatureChange.MLDSA -> signature[8 + ALGORITHM.length]++
                        SignatureChange.ECDSA -> signature[signature.lastIndex]++
                    }
                    return signature
                }
            }
            val result = withTimeout(30_000) { client.authenticate("testuser", handler) }
            assertTrue(signed)
            if (change == SignatureChange.NONE) {
                assertIs<AuthResult.Success>(result)
                val session = assertNotNull(client.openSession())
                assertTrue(session.requestExec("dd if=/dev/zero bs=1024 count=64 2>/dev/null"))
                var received = 0
                withTimeout(30_000) { while (true) received += (session.read() ?: break).size }
                assertEquals(65_536, received)
                assertTrue(verified > 1)
                session.close()
            } else {
                assertIs<AuthResult.Failure>(result)
            }
            Unit
        } finally {
            client.disconnect()
        }
    }
}
