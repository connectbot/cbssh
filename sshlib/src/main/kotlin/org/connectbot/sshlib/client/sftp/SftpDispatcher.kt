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

package org.connectbot.sshlib.client.sftp

import io.kaitai.struct.ByteBufferKaitaiStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.Timeouts
import org.connectbot.sshlib.protocol.SftpFrameHeader
import org.connectbot.sshlib.protocol.SftpRequest
import org.connectbot.sshlib.protocol.SftpStateMachine
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeoutException

/**
 * Dispatches SFTP requests and routes responses back to waiting coroutines.
 *
 * Each outbound request gets a unique request ID. A background read loop
 * parses incoming SFTP packets and completes the matching deferred.
 */
internal class SftpDispatcher(
    private val packetIO: SftpPacketTransport,
    private val stateMachine: SftpStateMachine,
) {
    private class Pending : SftpRequest() {
        val response = CompletableDeferred<SftpRawPacket>()

        // A positive serial identifies an admission. Its low 32 bits are the
        // wire ID. Serial 2^32 is valid and transmits ID zero.
        var serial = 0L
        val id: Int get() = serial.toInt()
    }

    private class UnexpectedResponse(val type: Int) : Exception()

    // Guarded by writeMutex. The wire has no generation number, so even a
    // retired ID cannot be reused safely in the same SFTP session.
    private var allocatedRequests = 0L
    private val pending = ConcurrentHashMap<Int, Pending>()
    private val writeMutex = Mutex()
    private var readJob: Job? = null

    suspend fun request(type: Int, payload: ByteArray, timeoutMs: Long = Timeouts.DEFAULT_SFTP_REQUEST_TIMEOUT_MS): SftpResult<SftpRawPacket> = request(type, listOf(payload), timeoutMs)

    private fun exhausted(): Boolean = allocatedRequests >= 0x1_0000_0000L

    private fun allocate(): Long {
        allocatedRequests++
        return allocatedRequests
    }

    /** Register the ID inside the accepted transition, before a write can suspend. */
    private suspend fun admit(type: Int, slot: Pending, register: () -> Unit): Boolean = when (type) {
        SSH_FXP_OPEN -> stateMachine.openFile(slot, register)

        SSH_FXP_OPENDIR -> stateMachine.openDir(slot, register)

        SSH_FXP_READ -> stateMachine.readFile(slot, register)

        SSH_FXP_WRITE -> stateMachine.writeFile(slot, register)

        SSH_FXP_READDIR -> stateMachine.readDir(slot, register)

        SSH_FXP_CLOSE -> stateMachine.closeHandle(slot, register)

        SSH_FXP_REALPATH, SSH_FXP_READLINK -> stateMachine.requestName(slot, register)

        SSH_FXP_STAT, SSH_FXP_FSTAT, SSH_FXP_LSTAT -> stateMachine.request(slot, register)

        SSH_FXP_SETSTAT, SSH_FXP_FSETSTAT, SSH_FXP_REMOVE, SSH_FXP_MKDIR, SSH_FXP_RMDIR,
        SSH_FXP_RENAME, SSH_FXP_SYMLINK, SSH_FXP_EXTENDED,
        -> stateMachine.requestStatus(slot, register)

        else -> false
    }

    suspend fun request(
        type: Int,
        payload: List<ByteArray>,
        timeoutMs: Long = Timeouts.DEFAULT_SFTP_REQUEST_TIMEOUT_MS,
    ): SftpResult<SftpRawPacket> {
        val slot = Pending()
        try {
            // Release the lifecycle lock before queueing. Serialize the frames
            // but let other requests proceed while waiting for this receipt.
            val receipt = writeMutex.withLock {
                if (exhausted()) return SftpResult.ProtocolError("SFTP request IDs exhausted for this session")
                val accepted = admit(type, slot) {
                    slot.serial = allocate()
                    check(pending.putIfAbsent(slot.id, slot) == null)
                }
                if (!accepted) return SftpResult.ProtocolError("SFTP request not admitted")
                packetIO.queueRequest(type, slot.id, payload)
            }
            when (val result = receipt.await()) {
                is SftpResult.IoError -> return result
                is SftpResult.ProtocolError -> return result
                is SftpResult.ServerError -> return result
                is SftpResult.Success -> Unit
            }
            return awaitResponse(slot, type, timeoutMs)
        } finally {
            // Failure, timeout and prompt cancellation retire the same slot.
            if (slot.serial > 0) pending.remove(slot.id, slot)
        }
    }

    private suspend fun awaitResponse(slot: Pending, type: Int, timeoutMs: Long): SftpResult<SftpRawPacket> {
        return try {
            val packet = if (timeoutMs == 0L) {
                slot.response.await()
            } else {
                withTimeoutOrNull(timeoutMs) { slot.response.await() }
                    ?: return SftpResult.IoError(TimeoutException("SFTP request timed out"))
            }
            SftpResult.Success(packet)
        } catch (e: UnexpectedResponse) {
            SftpResult.ProtocolError("Unexpected SFTP response type ${e.type} for request type $type")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SftpResult.IoError(e)
        }
    }

    /**
     * Send an SFTP packet without a request ID (used for INIT). Just
     * forwards the framing-layer result.
     */
    suspend fun writeRaw(type: Int, payload: ByteArray): SftpResult<Unit> = writeMutex.withLock {
        packetIO.queuePacket(type, payload).await()
    }

    /**
     * Read a single raw packet (used for VERSION response during init).
     */
    suspend fun readRaw(): SftpResult<SftpRawPacket> {
        val result = packetIO.readPacket()
        if (result is SftpResult.Success && result.value.type == SSH_FXP_VERSION) {
            stateMachine.receiveVersion()
        }
        return result
    }

    /**
     * Start the background read loop that routes responses to waiting callers.
     */
    fun startReadLoop(scope: CoroutineScope): Job {
        packetIO.startWriter(scope)
        val job = scope.launch {
            try {
                loop@ while (true) {
                    val packet = when (val result = packetIO.readPacket()) {
                        is SftpResult.Success -> result.value

                        is SftpResult.IoError -> {
                            logger.debug("SFTP read loop ended: {}", result.cause.message)
                            stateMachine.disconnect { failPending(result.cause) }
                            break@loop
                        }

                        is SftpResult.ProtocolError -> {
                            logger.debug("SFTP channel closed: {}", result.message)
                            val err = SftpProtocolException(result.message)
                            stateMachine.disconnect { failPending(err) }
                            break@loop
                        }

                        is SftpResult.ServerError -> {
                            logger.warn("Unexpected ServerError from packet framing: code={}", result.statusCode)
                            stateMachine.disconnect {
                                failPending(SftpProtocolException("Unexpected SFTP framing server error"))
                            }
                            break@loop
                        }
                    }

                    // Extract request ID from first 4 bytes of payload
                    val responsePayload = packet.payloadBuffer
                    if (responsePayload.remaining() < 4) {
                        logger.warn("SFTP packet type {} with payload too short for request ID", packet.type)
                        continue
                    }

                    val header = SftpFrameHeader.ResponseHeader(ByteBufferKaitaiStream(responsePayload))
                    header._read()
                    val requestId = header.requestId().toInt()
                    val slot = pending[requestId]
                    if (slot == null) {
                        logger.warn("SFTP response for unknown request ID {}", requestId)
                        continue
                    }

                    // A stale ID cannot consume a different request's transition.
                    val accepted = when (packet.type) {
                        SSH_FXP_STATUS -> stateMachine.receiveStatus(slot)
                        SSH_FXP_HANDLE -> stateMachine.receiveHandle(slot)
                        SSH_FXP_DATA -> stateMachine.receiveData(slot)
                        SSH_FXP_NAME -> stateMachine.receiveName(slot)
                        SSH_FXP_ATTRS -> stateMachine.receiveAttrs(slot)
                        else -> false
                    }
                    if (pending.remove(requestId, slot)) {
                        if (accepted) {
                            val body = responsePayload.apply { position(header._io().pos()) }.slice()
                            slot.response.complete(SftpRawPacket(packet.type, body))
                        } else {
                            slot.response.completeExceptionally(UnexpectedResponse(packet.type))
                        }
                    }
                }
            } catch (e: Exception) {
                logger.debug("SFTP read loop ended unexpectedly: {}", e.message)
                stateMachine.disconnect { failPending(e) }
            } finally {
                packetIO.stopWriter()
            }
        }
        readJob = job
        return job
    }

    fun stop() {
        packetIO.stopWriter()
        readJob?.cancel()
        failPending(SftpProtocolException("SFTP session closed"))
    }

    private fun failPending(cause: Throwable) {
        pending.values.forEach { it.response.completeExceptionally(cause) }
        pending.clear()
    }

    companion object {
        private val logger = LoggerFactory.getLogger(SftpDispatcher::class.java)
    }
}
