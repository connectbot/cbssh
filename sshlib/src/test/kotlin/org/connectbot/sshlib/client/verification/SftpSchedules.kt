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

import io.kaitai.struct.ByteBufferKaitaiStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.client.sftp.SftpDispatcher
import org.connectbot.sshlib.client.sftp.SftpPacketIO
import org.connectbot.sshlib.client.sftp.SftpPacketIOTest
import org.connectbot.sshlib.client.sftp.SftpPacketTransport
import org.connectbot.sshlib.client.sftp.SftpRawPacket
import org.connectbot.sshlib.client.sftp.readyDispatcher
import org.connectbot.sshlib.protocol.SftpFrameHeader
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

internal val pending = SftpDispatcher::class.java.getDeclaredField("pending").apply { isAccessible = true }

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.dispatcher(ops: List<String>) = runTest {
    val incoming = Channel<SftpRawPacket>(Channel.UNLIMITED)
    val count = if (ops.first() == "IssueThree") 3 else 2
    val receipts = List(count) { CompletableDeferred<SftpResult<Unit>>() }
    val io = object : SftpPacketTransport {
        override suspend fun readPacket() = SftpResult.Success(incoming.receive())
        override suspend fun writePacket(type: Int, payload: ByteArray) = error("Unexpected packet")
        override suspend fun queueRequest(type: Int, requestId: Int, payload: List<ByteArray>): Deferred<SftpResult<Unit>> {
            check(type == 5 && payload.single().single().toInt() == requestId)
            effect("queue$requestId")
            return receipts[requestId - 1]
        }

        override fun stopWriter() {
            receipts.forEach { it.complete(SftpResult.IoError(IllegalStateException("Stopped"))) }
        }
    }
    val dispatcher = readyDispatcher(io)
    dispatcher.startReadLoop(backgroundScope)
    lateinit var jobs: List<Deferred<SftpResult<SftpRawPacket>>>
    fun outcome(i: Int): String {
        val job = jobs[i]
        if (!job.isCompleted) return "Waiting"
        if (job.isCancelled) return "Cancelled"
        return when (val result = job.getCompleted()) {
            is SftpResult.Success -> {
                check(result.value.type == 103)
                "Data" + result.value.payload.single()
            }

            is SftpResult.IoError -> if (result.cause is TimeoutException) "Timeout" else "IoError"

            else -> error("Unexpected result $result")
        }
    }
    for (op in ops) {
        when (op) {
            "Issue", "IssueThree" -> jobs = (1..count).map { id ->
                backgroundScope.async {
                    dispatcher.request(5, byteArrayOf(id.toByte()), if (id == 1) 10L else 0L)
                }
            }

            "Receipt1", "Receipt2", "Receipt3" -> receipts[op.last().digitToInt() - 1].complete(SftpResult.Success(Unit))

            "Failure1", "Failure3" -> receipts[op.last().digitToInt() - 1].complete(SftpResult.IoError(IllegalStateException("Write failed")))

            "Packet1", "Packet2", "Packet3" -> {
                val id = op.last().digitToInt()
                val message = ByteBuffer.allocate(5).putInt(id).put(id.toByte()).array()
                incoming.send(SftpRawPacket(103, message))
            }

            "Cancel1" -> jobs.first().cancel()

            "Timeout1" -> advanceTimeBy(10)

            "Stop" -> dispatcher.stop()

            else -> error(op)
        }
        runCurrent()
        val ids = (pending.get(dispatcher) as Map<*, *>).keys
        observe(true, *jobs.indices.map(::outcome).toTypedArray(), *(1..count).map { it in ids }.toTypedArray())
    }
    dispatcher.stop()
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.frameQueue(ops: List<String>) = runTest {
    val gate = CompletableDeferred<Unit>()
    val session = SftpPacketIOTest.FakeSshSession().apply { writeGate = gate }
    val io = SftpPacketIO(session)
    io.startWriter(backgroundScope)
    val admitted = mutableListOf<Deferred<SftpResult<Unit>>>()
    lateinit var blocked: Deferred<SftpResult<Unit>>
    var frames = 0
    var writes = 0
    fun status(d: Deferred<SftpResult<Unit>>) = when {
        !d.isCompleted -> "Waiting"
        d.isCancelled -> "Cancelled"
        d.getCompleted() is SftpResult.Success -> "Done"
        else -> "Failed"
    }
    for (op in ops) {
        when (op) {
            "Fill" -> {
                admitted += io.queueRequest(6, 1, emptyList())
                runCurrent()
                for (i in 2..17) admitted += io.queueRequest(6, i, emptyList())
                blocked = backgroundScope.async { io.queueRequest(6, 18, emptyList()).await() }
            }

            "Cancel" -> blocked.cancel()

            "Release" -> gate.complete(Unit)

            "Stop" -> io.stopWriter()

            else -> error(op)
        }
        runCurrent()
        while (writes < session.writes.size) {
            val batch = ByteBufferKaitaiStream(session.writes[writes++])
            while (!batch.isEof) {
                val header = SftpFrameHeader(batch).apply { _read() }
                val body = ByteBufferKaitaiStream(batch.readBytes(header.length()))
                check(SftpFrameHeader.BodyHeader(body).apply { _read() }.packetType() == 6)
                val id = SftpFrameHeader.ResponseHeader(body).apply { _read() }.requestId()
                effect("write$id")
                frames++
            }
        }
        val all = admitted.map(::status).distinct().single()
        observe(true, all, status(blocked), frames, session.closed)
    }
}
