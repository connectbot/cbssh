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

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.toJavaAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import org.connectbot.sshlib.PortForwarder
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress

/** Each accepted socket and its relay live in one child of the listener job. */
internal class ForwardingListener private constructor(
    private val acceptJob: Job,
    address: InetSocketAddress,
) : PortForwarder {
    override val boundHost = address.hostString
    override val boundPort = address.port
    override val isActive get() = acceptJob.isActive
    internal val activeConnections get() = acceptJob.children.count()

    override suspend fun stop() = acceptJob.cancelAndJoin()

    companion object {
        private val logger = LoggerFactory.getLogger(ForwardingListener::class.java)

        suspend fun bind(
            scope: CoroutineScope,
            address: InetSocketAddress,
            open: suspend (Socket) -> DataForwarder?,
        ): ForwardingListener {
            val selector = SelectorManager(Dispatchers.IO)
            val server = try {
                aSocket(selector).tcp().bind(address.hostString, address.port)
            } catch (failure: Throwable) {
                selector.close()
                throw failure
            }
            val actual = server.localAddress.toJavaAddress() as InetSocketAddress
            val job = scope.acceptForwardedConnections(server, logger, open = open)
            job.invokeOnCompletion {
                closeResource { server.close() }
                closeResource { selector.close() }
            }
            return ForwardingListener(job, actual)
        }

        internal fun CoroutineScope.acceptForwardedConnections(
            server: ServerSocket,
            logger: Logger,
            maxPending: Int = 64,
            open: suspend (Socket) -> DataForwarder?,
        ): Job = launch {
            // Backpressure only the handshake. Established tunnels do not consume permits.
            val pending = Semaphore(maxPending)
            while (isActive) {
                pending.acquire()
                val socket = try {
                    server.accept()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    logger.debug("Accept loop ended", failure)
                    break
                }

                // Install cleanup even if stop races with dispatch of this child.
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        val relay = try {
                            open(socket)
                        } finally {
                            pending.release()
                        }
                        relay?.run()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        logger.debug("Failed to set up forwarded connection", failure)
                    } finally {
                        closeResource { socket.close() }
                    }
                }
            }
        }

        private inline fun closeResource(close: () -> Unit) {
            try {
                close()
            } catch (failure: Exception) {
                logger.debug("Failed to close forwarding resource", failure)
            }
        }
    }
}
