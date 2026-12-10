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

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.minutes

/**
 * Bidirectional data forwarder between a TCP connection (Ktor channels) and an SSH
 * forwarding channel.
 *
 * After TCP input EOF, SSH replies continue until the peer ends its stream or a reply read times out.
 */
internal class DataForwarder(
    private val scope: CoroutineScope,
    private val sshChannel: ForwardingChannel,
    private val tcpRead: ByteReadChannel,
    private val tcpWrite: ByteWriteChannel,
    private val closeTransport: () -> Unit = {},
) {
    companion object {
        private val logger = LoggerFactory.getLogger(DataForwarder::class.java)
        private const val BUFFER_SIZE = 32 * 1024
        private val replyReadTimeout = 3.minutes
    }

    private var job: Job? = null

    fun start() {
        job = scope.launch {
            try {
                coroutineScope {
                    val tcpToSsh = async { forwardTcpToSsh() }
                    val sshToTcp = launch { forwardSshToTcp(tcpToSsh) }

                    select<Unit> {
                        sshToTcp.onJoin { tcpToSsh.cancel() }
                        // Successful completion means SSH EOF was sent. Keep relaying the reply.
                        tcpToSsh.onAwait { sshToTcp.join() }
                    }
                }
            } catch (_: CancellationException) {
                // Normal shutdown
            } catch (e: Exception) {
                logger.debug("DataForwarder ended: ${e.message}")
            } finally {
                try {
                    cleanup()
                } finally {
                    closeTransport()
                }
            }
        }
    }

    private suspend fun forwardTcpToSsh() {
        val buffer = ByteArray(BUFFER_SIZE)
        while (!tcpRead.isClosedForRead) {
            val bytesRead = tcpRead.readAvailable(buffer)
            if (bytesRead == -1) break
            if (bytesRead > 0) {
                sshChannel.sendData(buffer.copyOf(bytesRead))
            }
        }
        tcpRead.closedCause?.let { throw it }
        sshChannel.sendEof()
    }

    private suspend fun forwardSshToTcp(tcpToSsh: Deferred<Unit>) {
        try {
            while (true) {
                val result = receiveSshData(tcpToSsh)
                if (result == null) {
                    logger.debug("Timed out waiting for SSH forwarding data after TCP EOF")
                    break
                }
                result.exceptionOrNull()?.let { throw it }
                val data = result.getOrNull() ?: break
                tcpWrite.writeFully(data, 0, data.size)
                tcpWrite.flush()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.debug("SSH→TCP ended: ${e.message}")
        }
    }

    private suspend fun receiveSshData(tcpToSsh: Deferred<Unit>): ChannelResult<ByteArray>? {
        val incoming = sshChannel.incomingData
        if (!tcpToSsh.isCompleted) {
            // An already pending read must start its timeout when TCP input ends.
            select<ChannelResult<ByteArray>?> {
                tcpToSsh.onAwait { null }
                incoming.onReceiveCatching { it }
            }?.let { return it }
        }
        tcpToSsh.await()
        return withTimeoutOrNull(replyReadTimeout) { incoming.receiveCatching() }
    }

    private suspend fun cleanup() {
        try {
            tcpWrite.flushAndClose()
        } catch (_: Exception) {}
        try {
            tcpRead.cancel()
        } catch (_: Exception) {}
        try {
            sshChannel.close()
        } catch (_: Exception) {}
    }

    suspend fun stop() {
        job?.cancelAndJoin()
    }
}
