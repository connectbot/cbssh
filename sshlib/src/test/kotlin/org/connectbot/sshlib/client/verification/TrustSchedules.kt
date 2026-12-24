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

import io.kaitai.struct.ByteBufferKaitaiStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.KnownHostsVerifier
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.certificateAuthority
import org.connectbot.sshlib.certificateFixture
import org.connectbot.sshlib.certificatePublicKey
import org.connectbot.sshlib.certificateResource
import org.connectbot.sshlib.client.HostKeyUpdateTest
import org.connectbot.sshlib.protocol.GlobalRequestHostkeysProve00Openssh
import org.connectbot.sshlib.protocol.createByteString
import org.connectbot.sshlib.protocol.toByteArray
import org.connectbot.sshlib.verifyHostCertificate
import java.io.File
import java.security.KeyPairGenerator
import org.connectbot.sshlib.protocol.SshCertificate as WireCertificate

internal fun History.certificate(ops: List<String>) = runTest {
    val cert = certificateFixture()
    val trusted = certificateAuthority()
    val key = certificatePublicKey()
    for (op in ops) {
        val result = when (op) {
            "Known", "RevokedCa", "RevokedCert", "RevokedKey" -> {
                val ca = certificateResource("ca-ed25519.pub").decodeToString().trim()
                val line = when (op) {
                    "RevokedCa" -> ca
                    "RevokedCert" -> certificateResource("host-ed25519-cert.pub").decodeToString().trim()
                    "RevokedKey" -> checkNotNull(HostKeyUpdateTest::class.java.getResource("/openssh-server/test_ed25519.pub")).readText().trim()
                    else -> null
                }
                val file = File.createTempFile("tla-hosts", ".txt")
                try {
                    val contents = "@cert-authority localhost $ca\n" + (line?.let { "@revoked localhost $it\n" } ?: "")
                    file.writeText(contents)
                    KnownHostsVerifier(file, "localhost").verify(key).also {
                        check(file.readText() == contents)
                    }
                } finally {
                    file.delete()
                }
            }

            else -> {
                val candidate = when (op) {
                    "Tampered" -> {
                        val wire = WireCertificate(ByteBufferKaitaiStream(cert.encoded)).apply {
                            _read()
                            setKeyId(createByteString("test".encodeToByteArray()))
                            _check()
                        }
                        PublicKey(key.type, wire.toByteArray())
                    }

                    "Critical" -> certificatePublicKey("host-critical")

                    "User" -> certificatePublicKey("user-ed25519")

                    else -> key
                }
                val name = when (op) {
                    "User" -> "certificate-access"
                    "WrongName" -> "wrong.invalid"
                    else -> "localhost"
                }
                val now = when (op) {
                    "Early" -> cert.validAfter.toLong() - 1
                    "Expired" -> cert.validBefore.toLong()
                    "Last" -> cert.validBefore.toLong() - 1
                    else -> cert.validAfter.toLong()
                }
                val authority = if (op == "OtherCa") certificateAuthority("rsa") else trusted
                verifyHostCertificate(candidate, name, listOf(authority), now = now)
            }
        }
        observe(result, result)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.trust(ops: List<String>) = runTest {
    val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val fixture = HostKeyUpdateTest()
    val fresh = fixture.key(pair)
    val gate = CompletableDeferred<Unit>()
    var added = false
    var removed = false
    lateinit var initial: PublicKey
    val verifier = object : HostKeyVerifier {
        override suspend fun verify(key: PublicKey): Boolean {
            initial = key
            return true
        }

        override suspend fun addKeys(keys: List<PublicKey>) {
            check(keys == listOf(fresh))
            effect("add")
            gate.await()
            added = true
            effect("persist")
        }

        override suspend fun removeKeys(keys: List<PublicKey>) {
            check(keys == listOf(initial))
            removed = true
            effect("retire")
        }
    }
    peer(verifier) { connection, server, transport ->
        connection.hostKeyUpdateTimeoutMs = 10
        check(connection.connect() == ConnectResult.Success)
        val login = backgroundScope.async { connection.authenticatePassword("user", "fixture") }
        server.awaitUserauthRequest()
        server.sendUserauthSuccess()
        check(login.await() == AuthResult.Success)
        var forward: Deferred<Result<Int?>>? = null
        val offered = fixture.strings(listOf(fresh.encoded))
        for (op in ops) {
            when (op) {
                "Offer", "Duplicate" -> server.sendGlobalRequest("hostkeys-00@openssh.com", false, offered)
                "Forward" -> forward = backgroundScope.async { runCatching { connection.sendTcpipForwardRequest("localhost", 2345) } }
                "Granted" -> server.sendRequestSuccess()
                "Proof" -> server.sendRequestSuccess(fixture.strings(listOf(fixture.proof(pair, server.sessionIdentifier, fresh.encoded))))
                "Empty" -> server.sendRequestSuccess()
                "Refuse" -> server.sendRequestFailure()
                "Release" -> gate.complete(Unit)
                "Timeout" -> advanceTimeBy(10)
                "Stop" -> connection.close()
                else -> error(op)
            }
            runCurrent()
            while (true) {
                val request = server.pollGlobalRequest() ?: break
                val body = request.requestSpecificFields()
                if (body is GlobalRequestHostkeysProve00Openssh) check(body.hostkeys().single().data().contentEquals(fresh.encoded))
                effect(request.requestName().value() + request.wantReply())
            }
            val state = forward?.let {
                if (it.isCompleted) "Port" + it.getCompleted().getOrThrow() else "Waiting"
            } ?: "Idle"
            observe(true, added, removed, state, transport.closed.isCompleted)
        }
    }
}
