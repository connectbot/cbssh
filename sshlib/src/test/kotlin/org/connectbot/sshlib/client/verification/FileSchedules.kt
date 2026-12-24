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
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.SftpAttributes
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpDirectoryEntry
import org.connectbot.sshlib.SftpFileHandle
import org.connectbot.sshlib.SftpOpenFlag
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.SftpStatusCode
import org.connectbot.sshlib.client.sftp.SftpClientImpl
import org.connectbot.sshlib.client.sftp.SftpClientImplTest
import org.connectbot.sshlib.client.sftp.SftpFileAttributes
import org.connectbot.sshlib.client.sftp.SftpPacketIO
import org.connectbot.sshlib.client.sftp.SftpPacketIOTest
import org.connectbot.sshlib.protocol.SftpFrameHeader
import org.connectbot.sshlib.protocol.SftpRequest
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

private fun SftpClientImplTest.response(id: Int, kind: String): ByteArray {
    val attributes = SftpAttributes(size = 7)
    val malformed = ByteBuffer.allocate(4).putInt(Int.MAX_VALUE).array()
    val (type, payload) = when (kind) {
        "Handle" -> 102 to stringPayload(byteArrayOf(id.toByte()))
        "Data" -> 103 to stringPayload(byteArrayOf(8))
        "Name" -> 104 to namePayload(listOf(SftpDirectoryEntry("file", "long", attributes)))
        "Attrs" -> 105 to SftpFileAttributes.encode(attributes)
        "Ok" -> 101 to statusPayload(SftpStatusCode.OK)
        "Eof" -> 101 to statusPayload(SftpStatusCode.EOF)
        "Failure" -> 101 to statusPayload(SftpStatusCode.FAILURE)
        "BadData" -> 103 to malformed
        "BadHandle" -> 102 to malformed
        "BadName" -> 104 to malformed
        "BadAttrs" -> 105 to byteArrayOf(0, 0, 0, 1)
        "BadStatus" -> 101 to (byteArrayOf(0, 0, 0, 4) + malformed)
        "Unknown" -> 201 to byteArrayOf()
        else -> error(kind)
    }
    return responsePacket(type, id, payload)
}

private suspend fun SftpClient.operation(kind: String, file: SftpFileHandle, directory: SftpFileHandle): SftpResult<*> = when (kind) {
    "Open" -> open("f", setOf(SftpOpenFlag.READ))
    "Close" -> close(file)
    "Read" -> read(file, 0, 1)
    "Write" -> write(file, 0, byteArrayOf(8))
    "Lstat" -> lstat("f")
    "Fstat" -> fstat(file)
    "Setstat" -> setstat("f", SftpAttributes.EMPTY)
    "Fsetstat" -> fsetstat(file, SftpAttributes.EMPTY)
    "Opendir" -> opendir("d")
    "Readdir" -> readdir(directory)
    "Remove" -> remove("f")
    "Mkdir" -> mkdir("d")
    "Rmdir" -> rmdir("d")
    "Realpath" -> realpath("f")
    "Stat" -> stat("f")
    "Rename" -> rename("f", "g")
    "Readlink" -> readlink("f")
    "Symlink" -> symlink("f", "g")
    "Copy" -> copyData(file, 0, 1, SftpFileHandle(byteArrayOf(3)), 0)
    else -> error(kind)
}

internal fun SftpResult<*>.outcome(): String = when (this) {
    is SftpResult.ProtocolError -> "Invalid"

    is SftpResult.IoError -> "IoError"

    is SftpResult.ServerError -> "Error" + statusCode.name

    is SftpResult.Success -> when (val result = value) {
        is SftpFileHandle -> "Handle" + result.handle.toHexString()
        is SftpAttributes -> "Size" + result.size
        is ByteArray -> "Data" + result.toHexString()
        is String -> "Path$result"
        is List<*> -> (result.single() as SftpDirectoryEntry).let { "Name" + it.filename + it.longname + it.attrs.size }
        null -> "End"
        Unit -> "Ok"
        else -> error("Unknown response $result")
    }
}

private fun History.frames(bytes: ByteArray) {
    val batch = ByteBufferKaitaiStream(bytes)
    while (!batch.isEof) {
        val header = SftpFrameHeader(batch).apply { _read() }
        val frame = ByteBufferKaitaiStream(batch.readBytes(header.length()))
        val type = SftpFrameHeader.BodyHeader(frame).apply { _read() }.packetType()
        val id = SftpFrameHeader.ResponseHeader(frame).apply { _read() }.requestId()
        effect("send$type.$id." + frame.readBytesFull().toHexString())
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.files(ops: List<String>) = runTest {
    val session = SftpPacketIOTest.FakeSshSession()
    val factory = SftpClientImplTest()
    val io = SftpPacketIO(session)
    session.enqueue(factory.packet(2, factory.versionPayloadWithExtensions(3)))
    val created = SftpClientImpl.create(session, io, backgroundScope, requestTimeoutMs = 10)
    val client = (created as SftpResult.Success).value
    val dispatcher = SftpClientImpl::class.java.getDeclaredField("dispatcher").apply { isAccessible = true }.get(client)
    var writes = 0
    val jobs = mutableListOf<Deferred<SftpResult<*>>>()
    fun handle(index: Int) = (jobs[index].getCompleted() as SftpResult.Success).value as SftpFileHandle
    fun issue(kind: String, file: SftpFileHandle = SftpFileHandle(byteArrayOf(1)), directory: SftpFileHandle = SftpFileHandle(byteArrayOf(2))) {
        jobs += backgroundScope.async { client.operation(kind, file, directory) }
    }
    for ((index, op) in ops.withIndex()) {
        when (op) {
            "Ready" -> Unit

            "Both" -> {
                issue("Read")
                issue("Readdir")
            }

            "OriginalRead" -> issue("Read")

            "Wrap" -> {
                val counter = dispatcher.javaClass.getDeclaredField("nextRequestId").apply { isAccessible = true }
                (counter.get(dispatcher) as AtomicInteger).set(-1)
                repeat(3) { issue("Read") }
            }

            "Original", "High", "Zero", "After" -> {
                val (id, value) = when (op) {
                    "Original" -> 1 to 1
                    "High" -> -1 to 2
                    "Zero" -> 0 to 3
                    else -> 2 to 4
                }
                session.enqueue(factory.responsePacket(103, id, factory.stringPayload(byteArrayOf(value.toByte()))))
            }

            "Cancel" -> jobs.first().cancel()

            "Timeout" -> advanceTimeBy(10)

            "First" -> if (!session.closed) session.enqueue(factory.response(1, "Data"))

            "Status" -> session.enqueue(factory.response(2, "Failure"))

            "Malformed" -> session.enqueue(factory.response(2, "Data"))

            "Close" -> if (index == 1) issue(op) else client.close()

            "Pair" -> {
                issue("Open")
                issue("Opendir")
            }

            "File" -> session.enqueue(factory.response(1, "Handle"))

            "Directory" -> session.enqueue(factory.response(2, "Handle"))

            "Use" -> {
                issue("Read", file = handle(0))
                issue("Readdir", directory = handle(1))
            }

            "Contents" -> session.enqueue(factory.response(3, "Data"))

            "Entries" -> session.enqueue(factory.response(4, "Name"))

            "Stale" -> session.enqueue(factory.response(if (ops[1] == "Both") 7 else 1, "Failure"))

            "Truncated" -> {
                session.enqueue(factory.response(1, "Data").dropLast(1).toByteArray())
                session.closeReads()
            }

            "Overflow" -> session.enqueue(ByteBuffer.allocate(4).putInt(262145).array())

            "Empty" -> session.enqueue(ByteBuffer.allocate(4).array())

            "ShortId" -> session.enqueue(factory.packet(103, byteArrayOf(0, 0, 0)))

            "Stop" -> client.close()

            else -> if (index == 1) issue(op) else session.enqueue(factory.response(1, op))
        }
        runCurrent()
        while (writes < session.writes.size) frames(session.writes[writes++])
        val states = jobs.map {
            when {
                it.isCancelled -> "Cancelled"
                it.isCompleted -> it.getCompleted().outcome()
                else -> "Waiting"
            }
        }.toMutableList()
        if (ops[1] == "Both" || ops[1] == "OriginalRead") {
            val requests = pending.get(dispatcher) as Map<*, *>
            for ((id, slot) in requests.entries.sortedBy { it.key as Int }) {
                states += "$id." + (slot as SftpRequest).kind
            }
        }
        observe(true, client.protocolVersion, client.isOpen, session.closed, *states.toTypedArray())
    }
}
