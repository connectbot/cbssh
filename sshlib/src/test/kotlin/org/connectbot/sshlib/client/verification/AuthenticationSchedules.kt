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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.AlgorithmCategory
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.KeyboardInteractiveCallback
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.SshCryptoPolicy
import org.connectbot.sshlib.client.ConnectionBackpressureTest.PausedTransport
import org.connectbot.sshlib.client.FakeSshServer
import org.connectbot.sshlib.client.SshConnection
import org.connectbot.sshlib.client.SshConnectionFlowTest.EmptyAuthHandler
import org.connectbot.sshlib.protocol.SshClientStateMachine
import org.connectbot.sshlib.transport.PipedTransport
import ru.nsk.kstatemachine.statemachine.StateMachine

internal fun SshConnection.field(name: String): Any? = SshConnection::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this)

internal val SshConnection.machine get() = field("stateMachine") as SshClientStateMachine

internal fun Any.activeState(field: String): String {
    val machine = javaClass.getDeclaredField(field).apply { isAccessible = true }.get(this) as StateMachine
    var state = machine.states.single { it.isActive }
    while (state.states.any { it.isActive }) state = state.states.single { it.isActive }
    return checkNotNull(state.name)
}

internal suspend fun TestScope.peer(
    verifier: HostKeyVerifier = object : HostKeyVerifier {
        override suspend fun verify(key: PublicKey) = true
    },
    policy: SshCryptoPolicy? = null,
    rekeyIntervalMs: Long = Long.MAX_VALUE,
    rekeyBytesLimit: Long = Long.MAX_VALUE,
    configure: FakeSshServer.() -> Unit = {},
    block: suspend (SshConnection, FakeSshServer, PausedTransport) -> Unit,
) {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val (client, peer) = PipedTransport.create()
    val transport = PausedTransport(client)
    val server = FakeSshServer(peer, backgroundScope, dispatcher).apply(configure)
    server.start(ignoreTransportErrors = true)
    val connection = if (policy != null) {
        fun offer(kind: AlgorithmCategory) = policy.algorithms.getValue(kind).joinToString(",")
        SshConnection(
            transport = transport,
            hostKeyVerifier = verifier,
            kexAlgorithms = offer(AlgorithmCategory.KEX),
            hostKeyAlgorithms = offer(AlgorithmCategory.HOST_KEY),
            encryptionAlgorithms = offer(AlgorithmCategory.CIPHER),
            macAlgorithms = offer(AlgorithmCategory.MAC),
            cryptoPolicy = policy,
            coroutineDispatcher = dispatcher,
        )
    } else {
        SshConnection(
            transport = transport,
            hostKeyVerifier = verifier,
            coroutineDispatcher = dispatcher,
            rekeyIntervalMs = rekeyIntervalMs,
            rekeyBytesLimit = rekeyBytesLimit,
        )
    }
    try {
        block(connection, server, transport)
    } finally {
        transport.releaseAll()
        connection.close()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun Deferred<AuthResult>?.authResult(): String {
    if (this == null) return "Idle"
    if (!isCompleted) return "Waiting"
    if (isCancelled) {
        val cause = getCompletionExceptionOrNull()
        return if (cause is kotlinx.coroutines.CancellationException) "Cancelled" else "Threw" + cause?.javaClass?.simpleName
    }
    return when (val result = getCompleted()) {
        AuthResult.Success -> "Success"
        is AuthResult.Failure -> "Methods" + result.allowedMethods.sorted().joinToString("+")
        is AuthResult.Error -> "Error"
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.authentication(ops: List<String>) = runTest {
    peer(
        rekeyIntervalMs = if ("LoginDelay" in ops) 1_000L else Long.MAX_VALUE,
        rekeyBytesLimit = if ("ByteLimit" in ops) 16_384L else Long.MAX_VALUE,
    ) { connection, server, transport ->
        check(connection.connect() == ConnectResult.Success)
        server.observeAuth = ::effect
        val gate = CompletableDeferred<Unit>()
        var prompt = false
        lateinit var retained: suspend (List<String>) -> Unit
        val direct = object : KeyboardInteractiveCallback {
            override suspend fun onInfoRequest(
                name: String,
                instruction: String,
                prompts: List<KeyboardInteractiveCallback.Prompt>,
                respond: suspend (List<String>) -> Unit,
            ) {
                effect("enter" + name + prompts.single().text + prompts.single().echo)
                retained = respond
                prompt = true
                try {
                    gate.await()
                    respond(listOf("fixture"))
                } finally {
                    prompt = false
                    effect("leave")
                }
            }
        }
        val strategy = object : EmptyAuthHandler() {
            override suspend fun onAuthMethodsAvailable(methods: Set<String>) {
                effect("offer" + methods.sorted().joinToString("+"))
            }

            override suspend fun onKeyboardInteractivePrompt(
                name: String,
                instruction: String,
                prompts: List<KeyboardInteractiveCallback.Prompt>,
            ): List<String> {
                effect("prompt" + name + prompts.single().text + prompts.single().echo)
                return listOf("fixture")
            }

            override suspend fun onPasswordNeeded(): String {
                effect("password")
                return "fixture"
            }
        }

        // SshClient maps strategy exceptions to AuthResult.Error at its API boundary.
        fun strategyAttempt() = backgroundScope.async {
            try {
                connection.authenticate("user", strategy)
            } catch (failure: Exception) {
                AuthResult.Error("strategy failed", failure)
            }
        }
        var attempt: Deferred<AuthResult>? = null
        var overlap: Deferred<AuthResult>? = null
        for (op in ops) {
            when (op) {
                "Discover" -> attempt = strategyAttempt()

                "Keyboard" -> attempt = backgroundScope.async { connection.authenticateKeyboardInteractive("user", direct) }

                "Password" -> attempt = backgroundScope.async { connection.authenticatePassword("user", "fixture") }

                "Compete" -> overlap = strategyAttempt()

                "Overlap", "Retry" -> overlap = backgroundScope.async { connection.authenticatePassword("user", "fixture") }

                "Challenge" -> server.sendUserauthInfoRequest("login", "", listOf("OTP" to false))

                "Answer" -> gate.complete(Unit)

                "Again" -> retained(listOf("second"))

                "Cancel" -> checkNotNull(attempt).cancel()

                "Rekey" -> server.initiateRekey()

                "ByteLimit" -> server.sendUserauthBanner("x".repeat(18_000))

                "LoginDelay" -> advanceTimeBy(1_500)

                "BeforeDeadline" -> advanceTimeBy(999)

                "Deadline" -> advanceTimeBy(1)

                "Offer" -> server.sendUserauthFailure(setOf("keyboard-interactive", "password"), false)

                "Withdraw" -> server.sendUserauthFailure(setOf("keyboard-interactive"), false)

                "Partial" -> server.sendUserauthFailure(setOf("password"), true)

                "Reject", "Fallback" -> server.sendUserauthFailure(setOf("password"), false)

                "Success" -> server.sendUserauthSuccess()

                "WrongRole" -> server.sendUnexpectedServiceRequest()

                "Duplicate" -> {
                    server.sendDuplicateKexInitDuringRekey = true
                    server.initiateRekey()
                }

                "Stop" -> connection.close()

                else -> error(op)
            }
            runCurrent()
            observe(
                true,
                attempt.authResult(),
                overlap.authResult(),
                prompt,
                connection.field("authRequestPending") as Boolean,
                connection.machine.activeState("stateMachine"),
                server.rekeyCount.value,
                transport.closed.isCompleted,
            )
        }
    }
}
