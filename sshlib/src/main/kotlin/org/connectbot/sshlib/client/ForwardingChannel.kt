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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.connectbot.sshlib.SshException
import org.connectbot.sshlib.protocol.SshChannelAcceptedTransition
import org.connectbot.sshlib.protocol.SshChannelEffect
import org.connectbot.sshlib.protocol.SshChannelState
import org.connectbot.sshlib.protocol.SshChannelStateMachine
import org.slf4j.LoggerFactory

internal class ForwardingChannel(
    private val connection: SshConnection,
    private val connectionScope: CoroutineScope,
    val localChannelNumber: Int,
    var remoteChannelNumber: Int,
    private val maxPacketSize: Int,
    remoteWindowSizeInitial: Long,
    private val initialWindowSize: Int = 256 * 1024,
    private val lifecycle: SshChannelStateMachine = SshChannelStateMachine(SshChannelState.OPEN),
) {
    companion object {
        private val logger = LoggerFactory.getLogger(ForwardingChannel::class.java)
    }

    private val window = LocalChannelWindow(
        initialWindowSize,
        remoteInitial = remoteWindowSizeInitial,
    )
    private val windowAvailable = Channel<Unit>(Channel.CONFLATED)

    // A window adjustment wakes one receiver. Keep competing writers on the mutex.
    private val writeMutex = Mutex()

    private val incomingIngress = Channel<ByteArray>(Channel.UNLIMITED)
    private val _incomingData = Channel<ByteArray>(Channel.RENDEZVOUS)

    @Volatile private var inboundDeliveryOpen = true
    val incomingData: ReceiveChannel<ByteArray> get() = _incomingData
    internal val delivery = ChannelDelivery(connectionScope.coroutineContext)
    init {
        delivery.launch {
            try {
                for (data in incomingIngress) {
                    _incomingData.send(data)
                    val adjust = window.releaseLocal(data.size)
                    if (inboundDeliveryOpen) {
                        try {
                            lifecycle.sendWindowAdjust { connection.sendWindowAdjust(remoteChannelNumber, adjust) }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            if (lifecycle.state != SshChannelState.CLOSED || delivery.isAborted) throw failure
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Writes admitted before cancellation may fail with a transport error instead of
                // CancellationException. Surface it to readers and the connection, never globally.
                _incomingData.close(failure)
                connection.transportFailed(failure)
            } finally {
                _incomingData.close()
            }
        }
        delivery.initialize(
            abortStreams = {
                inboundDeliveryOpen = false
                incomingIngress.cancel()
                _incomingData.close()
            },
            resources = connection.deliveryResources,
        )
    }

    val isOpen: Boolean get() = lifecycle.isOpen

    internal suspend fun onData(data: ByteArray) {
        if (!lifecycle.receiveData { transition ->
                // After a local CLOSE the peer may still send data until its own CLOSE arrives
                // (RFC 4254 5.3). The lifecycle accepts it without DELIVER_DATA: nobody reads it.
                if (SshChannelEffect.DELIVER_DATA !in transition.effects) return@receiveData
                window.consumeLocal(data.size)
                if (incomingIngress.trySend(data).isFailure) {
                    throw SshException("Received data for a closed forwarding stream")
                }
            }
        ) {
            throw SshException("Received data after EOF or CLOSE on forwarding channel $localChannelNumber")
        }
    }

    internal suspend fun onWindowAdjust(bytesToAdd: Long) {
        if (!lifecycle.receiveWindowAdjust {
                window.adjustRemote(bytesToAdd)
                logger.debug("Forwarding channel window adjust +$bytesToAdd, remote window now ${window.remoteRemaining}")
                if (window.remoteRemaining > 0) windowAvailable.trySend(Unit)
            }
        ) {
            throw SshException("Received window adjustment after CLOSE on forwarding channel $localChannelNumber")
        }
    }

    internal suspend fun onEof() {
        if (!lifecycle.receiveEof {
                logger.debug("Forwarding channel $localChannelNumber received EOF")
                finishInboundDelivery()
            }
        ) {
            throw SshException("Received duplicate EOF or EOF after CLOSE on forwarding channel $localChannelNumber")
        }
    }

    internal suspend fun onClose() {
        if (!lifecycle.receiveClose { transition ->
                logger.debug("Forwarding channel $localChannelNumber closed")
                finishInboundDelivery()
                if (SshChannelEffect.SEND_CLOSE in transition.effects) {
                    try {
                        connection.sendChannelClose(remoteChannelNumber)
                    } catch (e: Exception) {
                        logger.debug("Failed to send CHANNEL_CLOSE reply", e)
                    }
                }
                windowAvailable.close()
                if (SshChannelEffect.CLOSE_CHANNEL in transition.effects) {
                    connection.notifyChannelClosed(localChannelNumber, this@ForwardingChannel)
                }
            }
        ) {
            logger.debug("Received duplicate CLOSE on forwarding channel $localChannelNumber")
        }
    }

    internal suspend fun onDisconnected() {
        lifecycle.disconnect { transition ->
            abortInboundDelivery()
            windowAvailable.close()
            if (SshChannelEffect.CLOSE_CHANNEL in transition.effects) {
                connection.notifyChannelClosed(localChannelNumber, this@ForwardingChannel)
            }
        }
    }

    internal suspend fun receiveRequest(wantReply: Boolean, action: suspend (SshChannelAcceptedTransition) -> Unit): Boolean = lifecycle.receiveRequest(wantReply, action)

    private fun finishInboundDelivery() {
        inboundDeliveryOpen = false
        incomingIngress.close()
        delivery.finish()
    }

    private fun abortInboundDelivery() {
        delivery.abort()
    }

    suspend fun sendData(data: ByteArray) = writeMutex.withLock {
        var offset = 0
        while (offset < data.size) {
            while (window.remoteRemaining <= 0) {
                if (windowAvailable.receiveCatching().isClosed) {
                    throw SshException("Cannot send data after EOF or CLOSE on forwarding channel $localChannelNumber")
                }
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
                throw SshException("Cannot send data after EOF or CLOSE on forwarding channel $localChannelNumber")
            }
            offset += chunkSize
        }
    }

    suspend fun sendEof() {
        lifecycle.sendEof {
            windowAvailable.close()
            connection.sendChannelEof(remoteChannelNumber)
        }
    }

    suspend fun close() {
        try {
            if (lifecycle.state == SshChannelState.CLOSED) return
            lifecycle.sendClose { transition ->
                abortInboundDelivery()
                windowAvailable.close()
                connection.sendChannelClose(remoteChannelNumber)
                if (SshChannelEffect.CLOSE_CHANNEL in transition.effects) {
                    connection.notifyChannelClosed(localChannelNumber, this@ForwardingChannel)
                }
            }
        } finally {
            // Also release unread delivery after remote CLOSE or protocol-owner shutdown.
            abortInboundDelivery()
            windowAvailable.close()
        }
    }
}
