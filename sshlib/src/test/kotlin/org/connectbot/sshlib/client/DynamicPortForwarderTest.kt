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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshClientConfig
import org.connectbot.sshlib.protocol.SshEnums
import org.connectbot.sshlib.transport.PipedTransport
import org.connectbot.sshlib.transport.TransportFactory
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class DynamicPortForwarderTest {
    @ParameterizedTest(name = "peer sends EOF before CLOSE: {0}")
    @ValueSource(booleans = [false, true])
    fun `SOCKS5 client receives a reply after shutting down its output`(peerSendsEof: Boolean) = runTest {
        withContext(Dispatchers.IO) {
            withTimeout(15_000) {
                val (clientTransport, serverTransport) = PipedTransport.create()
                val server = FakeSshServer(serverTransport, backgroundScope, Dispatchers.IO)
                server.start()
                val client = SshClient(
                    SshClientConfig {
                        transportFactory = TransportFactory { clientTransport }
                        hostKeyVerifier = object : HostKeyVerifier {
                            override suspend fun verify(key: PublicKey): Boolean = true
                        }
                    },
                )
                try {
                    assertIs<ConnectResult.Success>(client.connect())
                    val auth = async { client.authenticatePassword("user", "pass") }
                    assertEquals("password", server.awaitUserauthRequest().methodName().value())
                    server.sendUserauthSuccess()
                    assertIs<AuthResult.Success>(auth.await())

                    val forwarder = assertNotNull(client.dynamicPortForward(InetSocketAddress("127.0.0.1", 0)))
                    try {
                        Socket().use { socket ->
                            socket.connect(InetSocketAddress(forwarder.boundHost, forwarder.boundPort), 5_000)
                            socket.soTimeout = 5_000
                            val output = socket.getOutputStream()
                            val input = socket.getInputStream()

                            output.write(byteArrayOf(5, 1, 0))
                            assertContentEquals(byteArrayOf(5, 0), input.readNBytes(2))
                            output.write(byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, 0, 53))
                            assertContentEquals(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10))

                            val open = server.awaitChannelOpen()
                            assertEquals("direct-tcpip", open.channelType().value())
                            val localChannel = open.senderChannel().toInt()
                            val peerChannel = 200
                            server.sendChannelOpenConfirmation(localChannel, senderChannel = peerChannel)

                            output.write(42)
                            socket.shutdownOutput()
                            assertContentEquals(byteArrayOf(42), server.awaitChannelData().data().data())
                            assertEquals(peerChannel.toLong(), server.awaitChannelEof().recipientChannel())

                            // Withhold the reply so an early TCP EOF cannot race with its delivery.
                            socket.soTimeout = 500
                            assertFailsWith<SocketTimeoutException>("The reply stream should stay open after client EOF") {
                                input.read()
                            }
                            socket.soTimeout = 5_000

                            val reply = "reply after EOF".encodeToByteArray()
                            server.sendChannelData(localChannel, reply)
                            if (peerSendsEof) {
                                server.sendChannelEof(localChannel)
                            } else {
                                server.sendChannelClose(localChannel)
                            }

                            assertContentEquals(reply, input.readNBytes(reply.size))
                            assertEquals(-1, input.read())
                            assertEquals(SshEnums.MessageType.SSH_MSG_CHANNEL_CLOSE, server.awaitClosingPacket())
                            if (peerSendsEof) server.sendChannelClose(localChannel)
                        }
                    } finally {
                        forwarder.stop()
                    }
                } finally {
                    client.disconnect()
                }
            }
        }
    }
}
