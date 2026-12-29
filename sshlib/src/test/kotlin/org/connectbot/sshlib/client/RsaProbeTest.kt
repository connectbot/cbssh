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

import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.connectbot.sshlib.AuthPublicKey
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.SshSigning
import org.connectbot.sshlib.crypto.PrivateKeyReader
import org.connectbot.sshlib.protocol.UserauthRequestPublickey
import org.connectbot.sshlib.transport.PipedTransport
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RsaProbeTest {
    @ParameterizedTest
    @CsvSource(
        "OpenSSH_9.5p1 Debian-1, 256, 512, accept",
        "OpenSSH_8.9, 512, 256, accept",
        "OpenSSH_9.5, 256, 512, reject",
        "OpenSSH_9.6p1, 256, 512, stop",
        "OpenSSH_10.1, 512, 256, stop",
        "Other_1.0 OpenSSH_8.9, 256, 512, stop",
        "OpenSSH_9.5, 256, 512, restricted",
        "OpenSSH_9.5, 512, 256, unadvertised",
        "OpenSSH_9.5, 256, 512, signed",
        "OpenSSH_9.5, 256, 512, partial",
        "OpenSSH_9.5, 256, 512, withdrawn",
    )
    fun `retry only a rejected unsigned RSA probe on affected servers`(software: String, first: String, second: String, scenario: String) = runTest {
        val preferred = "rsa-sha2-$first"
        val alternate = "rsa-sha2-$second"
        val both = "$preferred,$alternate"
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (client, remote) = PipedTransport.create()
        val server = FakeSshServer(remote, backgroundScope, dispatcher).apply {
            serverVersionStr = "SSH-2.0-$software"
            val advertised = if (scenario == "unadvertised") preferred else both
            initialExtensions = mapOf("server-sig-algs" to advertised.toByteArray())
        }
        server.start()
        val connection = SshConnection(
            client,
            hostKeyVerifier = object : HostKeyVerifier {
                override suspend fun verify(key: PublicKey) = true
            },
            pubkeyAlgorithms = if (scenario == "restricted") preferred else both,
            coroutineDispatcher = dispatcher,
        )
        val pair = PrivateKeyReader.read(javaClass.getResource("/keys/rsa_unencrypted")!!.readText()).jcaKeyPair
        val offered = SshSigning.encodePublicKey(pair)
        val signatures = mutableListOf<String>()
        val handler = object : SshConnectionFlowTest.EmptyAuthHandler() {
            override suspend fun onPublicKeysNeeded() = if (scenario == "reject") {
                listOf(offered.copy(algorithmName = preferred), offered.copy(algorithmName = alternate))
            } else {
                listOf(offered)
            }
            override suspend fun onSignatureRequest(key: AuthPublicKey, dataToSign: ByteArray): ByteArray {
                signatures.add(key.algorithmName)
                return SshSigning.signWithKeyPair(key.algorithmName, pair, dataToSign)
            }
        }
        suspend fun expectRequest(algorithm: String, signed: Boolean) {
            val request = assertIs<UserauthRequestPublickey>(server.awaitUserauthRequest().methodSpecificFields())
            assertEquals(algorithm, request.publicKeyAlgorithmName().value())
            assertContentEquals(offered.publicKeyBlob, request.publicKeyBlob().data())
            assertEquals(if (signed) 1 else 0, request.hasSignature())
        }
        try {
            assertIs<ConnectResult.Success>(connection.connect())
            val auth = backgroundScope.async(dispatcher) { connection.authenticate("user", handler) }
            withTimeout(5000) {
                assertEquals("none", server.awaitUserauthRequest().methodName().value())
                server.sendUserauthFailure(setOf("publickey"), false)
                expectRequest(preferred, false)
                if (scenario == "signed") {
                    server.sendUserauthPkOk(preferred, offered.publicKeyBlob)
                    expectRequest(preferred, true)
                }
                val methods = if (scenario == "withdrawn") setOf("password") else setOf("publickey")
                server.sendUserauthFailure(methods, scenario == "partial")
                if (scenario == "accept" || scenario == "reject") {
                    expectRequest(alternate, false)
                    if (scenario == "accept") {
                        server.sendUserauthPkOk(alternate, offered.publicKeyBlob)
                        expectRequest(alternate, true)
                        server.sendUserauthSuccess()
                        assertIs<AuthResult.Success>(auth.await())
                        assertEquals(listOf(alternate), signatures)
                        return@withTimeout
                    }
                    server.sendUserauthFailure(setOf("publickey"), false)
                }
                assertIs<AuthResult.Failure>(auth.await())
                assertEquals(if (scenario == "signed") listOf(preferred) else emptyList(), signatures)
            }
        } finally {
            connection.close()
        }
    }
}
