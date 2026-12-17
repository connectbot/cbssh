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

package org.connectbot.sshlib.client

import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.network.sockets.toJavaAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withTimeout
import org.connectbot.sshlib.Socks5Authenticator
import org.connectbot.sshlib.Timeouts
import java.net.InetSocketAddress

internal object DynamicPortForwarder {
    suspend fun create(
        scope: CoroutineScope,
        connection: SshConnection,
        bindAddress: InetSocketAddress,
        authenticator: Socks5Authenticator? = null,
    ): ForwardingListener = ForwardingListener.bind(scope, bindAddress) { socket ->
        val readChannel = socket.openReadChannel()
        val writeChannel = socket.openWriteChannel(autoFlush = false)
        val handler = Socks5Handler(authenticator)
        val request = withTimeout(Timeouts.FORWARD_SETUP_TIMEOUT_MS) {
            handler.handleHandshake(readChannel, writeChannel)
        } ?: return@bind null
        val origin = socket.remoteAddress.toJavaAddress() as? InetSocketAddress
        val channel = try {
            connection.openDirectTcpipChannel(
                request.host,
                request.port,
                origin?.hostString ?: "127.0.0.1",
                origin?.port ?: 0,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            handler.sendReply(writeChannel, Socks5Handler.REPLY_GENERAL_FAILURE)
            throw failure
        }
        if (channel == null) {
            handler.sendReply(writeChannel, Socks5Handler.REPLY_GENERAL_FAILURE)
            return@bind null
        }
        try {
            handler.sendReply(writeChannel, Socks5Handler.REPLY_SUCCESS)
        } catch (failure: Exception) {
            channel.close()
            throw failure
        }
        DataForwarder(channel, readChannel, writeChannel)
    }
}
