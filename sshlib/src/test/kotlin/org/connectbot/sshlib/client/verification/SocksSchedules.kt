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

import io.ktor.network.sockets.Socket
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.availableForRead
import io.ktor.utils.io.readFully
import io.ktor.utils.io.writeFully
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.client.ConnectionBackpressureTest
import org.connectbot.sshlib.client.DataForwarder
import org.connectbot.sshlib.client.DynamicPortForwarder
import org.connectbot.sshlib.client.ForwardingListener
import org.connectbot.sshlib.client.Socks5HandlerTest
import org.connectbot.sshlib.protocol.ChannelOpenDirectTcpip
import java.net.InetSocketAddress

/** Replace the listener and socket only. Run the production accept callback and SSH setup. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.socks(ops: List<String>) = runTest {
    with(ConnectionBackpressureTest()) {
        fixture(ignoreTransportErrors = true) { connection, server, _ ->
            server.observeChannel = ::effect
            lateinit var open: suspend (Socket) -> DataForwarder?
            mockkObject(ForwardingListener.Companion)
            try {
                coEvery { ForwardingListener.bind(any(), any(), any()) } coAnswers {
                    open = thirdArg()
                    mockk()
                }
                DynamicPortForwarder.create(backgroundScope, connection, InetSocketAddress("127.0.0.1", 0))
            } finally {
                unmockkObject(ForwardingListener.Companion)
            }
            lateinit var input: ByteChannel
            lateinit var output: ByteChannel
            val socket = mockk<Socket>()
            every { socket.attachForReading(any()) } answers {
                input = firstArg()
                mockk()
            }
            every { socket.attachForWriting(any()) } answers {
                output = firstArg()
                mockk()
            }
            every { socket.remoteAddress } returns io.ktor.network.sockets.InetSocketAddress("127.0.0.1", 12345)
            lateinit var relay: Deferred<DataForwarder?>
            for (op in ops) {
                when (op) {
                    "Connect", "Unsupported" -> {
                        relay = backgroundScope.async { open(socket) }
                        runCurrent()
                        val methods = if (op == "Connect") byteArrayOf(0) else byteArrayOf(2)
                        input.writeFully(Socks5HandlerTest().buildSocks5Connect("example.com", 80, methods))
                        input.flush()
                    }

                    "Cancel" -> relay.cancel()

                    "Confirm" -> server.sendChannelOpenConfirmation(0, 7)

                    "Refuse" -> server.sendChannelOpenFailure(0)

                    "Stop" -> connection.close()

                    else -> error(op)
                }
                runCurrent()
                if (op == "Connect") {
                    val request = server.awaitChannelOpen().channelSpecificData() as ChannelOpenDirectTcpip
                    effect(request.hostToConnect().data().decodeToString() + "." + request.portToConnect())
                }
                if (output.availableForRead > 0) {
                    val written = ByteArray(output.availableForRead)
                    output.readFully(written, 0, written.size)
                    effect("socks" + written.toHexString())
                }
                val state = when {
                    !relay.isCompleted -> "Waiting"
                    relay.isCancelled -> "Cancelled"
                    relay.getCompleted() == null -> "Rejected"
                    else -> "Forwarding"
                }
                observe(true, state, connection.registry.owners())
            }
        }
    }
}
