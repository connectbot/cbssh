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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.client.ConnectionBackpressureTest
import org.connectbot.sshlib.client.ForwardingChannel
import org.connectbot.sshlib.client.SshChannelRegistry
import org.connectbot.sshlib.protocol.SshChannelState
import org.connectbot.sshlib.protocol.SshChannelStateMachine

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.ownership(ops: List<String>) = runTest {
    with(ConnectionBackpressureTest()) {
        fixture { connection, server, _ ->
            server.observeChannel = ::effect
            val registry = connection.registry
            val channels = mutableListOf<ForwardingChannel>()
            fun channel(local: Int, remote: Int) = ForwardingChannel(connection, backgroundScope, local, remote, 8, 8).also { channels += it }
            fun pending(): SshChannelRegistry.Entry.Pending.Forwarding {
                registry.registerPendingForwarding(1, CompletableDeferred(), 8, 8, SshChannelStateMachine(SshChannelState.OPENING))
                return checkNotNull(registry.findPendingForwarding(1))
            }
            lateinit var stale: SshChannelRegistry.Entry.Pending.Forwarding
            lateinit var current: SshChannelRegistry.Entry.Pending.Forwarding
            for (op in ops) {
                val accepted = try {
                    when (op) {
                        "Old" -> connection.registerForwardingChannel(channel(1, 7))

                        "Reuse" -> {
                            connection.unregisterForwardingChannel(channels.first())
                            connection.registerForwardingChannel(channel(1, 7))
                            channels.first().onDisconnected()
                        }

                        "RetireOld" -> connection.unregisterForwardingChannel(channels.first())

                        "DuplicateLocal" -> connection.registerForwardingChannel(channel(1, 8))

                        "DuplicateRemote" -> connection.registerForwardingChannel(channel(2, 7))

                        "Replace", "Bound" -> {
                            stale = pending()
                            if (op == "Bound") registry.bindRemoteRecipient(stale, 7)
                            checkNotNull(registry.removePendingForwardingIf(1, stale.deferred))
                            current = pending()
                            registry.bindRemoteRecipient(current, 7)
                            channel(1, 7)
                        }

                        "BindOld" -> registry.bindRemoteRecipient(stale, 8)

                        "PromoteOld" -> registry.promote(stale, channels.first())

                        "RemoveOld" -> checkNotNull(registry.removePendingForwardingIf(1, stale.deferred))

                        "Promote" -> registry.promote(current, channels.first())

                        "Stop" -> connection.close()

                        else -> error(op)
                    }
                    true
                } catch (_: IllegalStateException) {
                    false
                }
                runCurrent()
                val workers = channels.map {
                    when {
                        it.delivery.isAborted && it.delivery.job.isCompleted -> "aborted"
                        it.delivery.job.isActive -> "running"
                        else -> "finished"
                    }
                }
                observe(accepted, registry.owners(), connection.deliveryResources.size, *workers.toTypedArray())
            }
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.remoteForward(ops: List<String>) = runTest {
    with(ConnectionBackpressureTest()) {
        fixture(ignoreTransportErrors = true) { connection, server, transport ->
            server.observeChannel = ::effect
            val gate = CompletableDeferred<Unit>()
            var running = 0
            val target = "127.0.0.1:8080"
            for (op in ops) {
                when (op) {
                    "Register" -> connection.registerRemoteForwarder(target) { _, _, _, _, sender, _, _ ->
                        running++
                        effect("start$sender")
                        try {
                            gate.await()
                            connection.sendChannelOpenFailurePublic(sender, 2, "local connect failed", "")
                        } finally {
                            effect("finish$sender")
                            running--
                        }
                    }

                    "First", "Second" -> server.sendForwardedTcpipChannelOpen(if (op == "First") 7 else 8, "127.0.0.1", 8080, "127.0.0.1", 12345)

                    "Release" -> gate.complete(Unit)

                    "Remove", "Again" -> connection.unregisterRemoteForwarder(target)

                    "Stop" -> connection.close()

                    else -> error(op)
                }
                runCurrent()
                observe(true, running, connection.deliveryResources.size, transport.closed.isCompleted)
            }
        }
    }
}
