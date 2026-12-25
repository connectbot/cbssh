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

import io.kaitai.struct.ByteBufferKaitaiStream
import io.kaitai.struct.KaitaiStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.connectbot.sshlib.SshException
import org.connectbot.sshlib.protocol.SshAgentFrameHeader
import org.connectbot.sshlib.protocol.SshChannelAcceptedTransition
import org.connectbot.sshlib.protocol.SshChannelEffect
import org.connectbot.sshlib.protocol.SshChannelState
import org.connectbot.sshlib.protocol.SshChannelStateMachine
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer

internal class AgentChannel(
    private val handler: AgentProtocolHandler,
    private val connection: SshConnection,
    scope: CoroutineScope,
    internal val localChannelNumber: Int,
    internal val remoteChannelNumber: Int,
    private val maxPacketSize: Int,
    remoteWindowSizeInitial: Long,
    initialWindowSize: Int = 64 * 1024,
    private val lifecycle: SshChannelStateMachine = SshChannelStateMachine(SshChannelState.OPEN),
) {
    companion object {
        private val logger = LoggerFactory.getLogger(AgentChannel::class.java)
        private const val LENGTH_SIZE = 4
    }

    private val window = LocalChannelWindow(initialWindowSize, remoteInitial = remoteWindowSizeInitial)
    private val windowAvailable = Channel<Unit>(Channel.CONFLATED)
    private val requests = Channel<ByteArray>(Channel.UNLIMITED)
    private val requestWorker: Job = scope.launch {
        try {
            // Received bytes that still count against the local window.
            var uncredited = 0
            val reader = ChunkedByteReader {
                // The rest of an incomplete message needs this credit, it can be larger than the window.
                if (uncredited > 0) returnCredit(uncredited)
                val data = requests.receiveCatching().getOrNull()
                uncredited = data?.size ?: 0
                data?.let(ByteBuffer::wrap)
            }
            while (true) {
                val request = readRequest(reader) ?: break
                val response = handler.handleRequest(request)
                if (uncredited > 0) returnCredit(uncredited)
                uncredited = 0

                logger.debug("Sending agent response (${response.size} bytes)")
                sendData(response)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            connection.transportFailed(failure)
        }
    }

    val isOpen: Boolean get() = lifecycle.isOpen

    suspend fun handleData(data: ByteArray) {
        if (!lifecycle.receiveData {
                window.consumeLocal(data.size)
                logger.debug("Queueing ${data.size} bytes received on agent channel")
                if (requests.trySend(data).isFailure) {
                    window.releaseLocal(data.size)
                    logger.warn("Discarding data received while agent channel is closing")
                }
            }
        ) {
            logger.warn("Received data on closed agent channel")
            return
        }
    }

    suspend fun onWindowAdjust(bytesToAdd: Long) {
        if (!lifecycle.receiveWindowAdjust {
                window.adjustRemote(bytesToAdd)
                logger.debug("Agent channel window adjust +$bytesToAdd, remote window now ${window.remoteRemaining}")
                if (window.remoteRemaining > 0) windowAvailable.trySend(Unit)
            }
        ) {
            throw SshException("Received window adjustment after CLOSE on agent channel $localChannelNumber")
        }
    }

    suspend fun onEof() {
        if (!lifecycle.receiveEof { logger.debug("Agent channel received EOF") }) {
            throw SshException("Received duplicate EOF or EOF after CLOSE on agent channel $localChannelNumber")
        }
    }

    suspend fun onClose() {
        lifecycle.receiveClose { transition ->
            logger.debug("Agent channel closed")
            if (SshChannelEffect.SEND_CLOSE in transition.effects) {
                try {
                    connection.sendChannelClose(remoteChannelNumber)
                } catch (e: Exception) {
                    logger.debug("Failed to send CHANNEL_CLOSE reply", e)
                }
            }
            requests.close()
            requestWorker.cancel()
            windowAvailable.close()
            if (SshChannelEffect.CLOSE_CHANNEL in transition.effects) {
                connection.notifyChannelClosed(localChannelNumber, this@AgentChannel)
            }
        }
    }

    suspend fun onDisconnected() {
        lifecycle.disconnect { transition ->
            requests.close()
            requestWorker.cancel()
            windowAvailable.close()
            if (SshChannelEffect.CLOSE_CHANNEL in transition.effects) {
                connection.notifyChannelClosed(localChannelNumber, this@AgentChannel)
            }
        }
    }

    suspend fun receiveRequest(wantReply: Boolean, action: suspend (SshChannelAcceptedTransition) -> Unit): Boolean = lifecycle.receiveRequest(wantReply, action)

    /**
     * Read the next request including its length prefix, or return null at the end of the channel.
     *
     * The agent protocol is a byte stream, and CHANNEL_DATA boundaries mean nothing in it. OpenSSH
     * clients write the length and the body of a request separately, so the server may forward one
     * request in several packets.
     *
     * Behind an invalid length there is no way to find the next request. Everything received so far
     * is returned then, so the handler can reject it.
     */
    private suspend fun readRequest(reader: ChunkedByteReader): ByteArray? {
        val prefix = reader.readExact(LENGTH_SIZE) ?: return null
        val header = SshAgentFrameHeader(ByteBufferKaitaiStream(prefix.duplicate()))
        val body = try {
            header._read()
            reader.readExact(header.length().toInt()) ?: return null
        } catch (_: KaitaiStream.ValidationFailedError) {
            reader.readBuffered()
        }
        return ByteBuffer.allocate(prefix.remaining() + body.remaining()).put(prefix).put(body).array()
    }

    private suspend fun returnCredit(size: Int) {
        connection.sendWindowAdjust(remoteChannelNumber, window.releaseLocal(size))
    }

    private suspend fun sendData(data: ByteArray) {
        var offset = 0
        while (offset < data.size) {
            while (window.remoteRemaining <= 0) {
                windowAvailable.receive()
            }
            var chunkSize = 0
            if (!lifecycle.sendData {
                    chunkSize = window.sendChunkSize(data.size - offset, maxPacketSize)
                    if (chunkSize == 0) return@sendData
                    val chunk = data.copyOfRange(offset, offset + chunkSize)
                    connection.sendChannelData(remoteChannelNumber, chunk)
                    window.consumeRemote(chunkSize)
                }
            ) {
                throw SshException("Cannot send data after EOF or CLOSE on agent channel $localChannelNumber")
            }
            offset += chunkSize
        }
    }
}
