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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.connectbot.sshlib.SessionExit
import org.connectbot.sshlib.SftpAttributes
import org.connectbot.sshlib.SftpClient
import org.connectbot.sshlib.SftpDirectoryEntry
import org.connectbot.sshlib.SftpFileHandle
import org.connectbot.sshlib.SftpOpenFlag
import org.connectbot.sshlib.SftpResult
import org.connectbot.sshlib.SftpStatusCode
import org.connectbot.sshlib.SshSession
import org.connectbot.sshlib.protocol.SftpCopyData
import org.connectbot.sshlib.protocol.SftpFrameHeader
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.nio.ByteBuffer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SftpClientImplTest {

    @Test
    fun `create negotiates version and close is idempotent`() = runBlocking {
        val session = FakeSshSession()
        session.enqueueRead(packet(SSH_FXP_VERSION, ByteBuffer.allocate(4).putInt(5).array()))
        val client = createClient(session)

        assertEquals(3, client.protocolVersion)
        assertTrue(client.isOpen)
        client.close()
        client.close()
        assertFalse(client.isOpen)
        assertEquals(1, session.closeCalls)
    }

    @Test
    fun `close cleans up session after read loop already disconnected state machine`() = runBlocking {
        val session = FakeSshSession()
        val client = createClient(session)

        session.closeReads()
        withTimeout(1_000) {
            while (client.isOpen) {
                delay(1)
            }
        }

        client.close()

        assertEquals(1, session.closeCalls)
    }

    @Test
    fun `create returns protocol errors for malformed version response`() {
        runBlocking {
            val wrongTypeSession = FakeSshSession()
            wrongTypeSession.enqueueRead(packet(SSH_FXP_STATUS, statusPayload(SftpStatusCode.OK)))
            assertIs<SftpResult.ProtocolError>(SftpClientImpl.create(wrongTypeSession))

            val shortPayloadSession = FakeSshSession()
            shortPayloadSession.enqueueRead(packet(SSH_FXP_VERSION, byteArrayOf(0, 0, 0)))
            assertIs<SftpResult.ProtocolError>(SftpClientImpl.create(shortPayloadSession))
        }
    }

    @Test
    fun `create propagates write and read errors`() {
        runBlocking {
            val writeFailureSession = FakeSshSession(writeFailure = IllegalStateException("cannot write"))
            assertIs<SftpResult.IoError>(SftpClientImpl.create(writeFailureSession))

            val readFailureSession = FakeSshSession()
            readFailureSession.closeReads()
            assertIs<SftpResult.IoError>(SftpClientImpl.create(readFailureSession))
        }
    }

    @Test
    fun `create propagates protocol and server handshake results`() {
        runBlocking {
            assertIs<SftpResult.ProtocolError>(
                SftpClientImpl.create(
                    FakeSshSession(),
                    FakeHandshakeTransport(writeResult = SftpResult.ProtocolError("init rejected")),
                ),
            )
            assertIs<SftpResult.ServerError>(
                SftpClientImpl.create(
                    FakeSshSession(),
                    FakeHandshakeTransport(writeResult = SftpResult.ServerError(SftpStatusCode.FAILURE, "init failed")),
                ),
            )
            assertIs<SftpResult.ProtocolError>(
                SftpClientImpl.create(
                    FakeSshSession(),
                    FakeHandshakeTransport(readResult = SftpResult.ProtocolError("bad version")),
                ),
            )
            assertIs<SftpResult.ServerError>(
                SftpClientImpl.create(
                    FakeSshSession(),
                    FakeHandshakeTransport(readResult = SftpResult.ServerError(SftpStatusCode.FAILURE, "version failed")),
                ),
            )
        }
    }

    @Test
    fun `buffer DATA decoding is bounded and preserves EOF and malformed errors`() = runBlocking {
        for (data in listOf(byteArrayOf(), byteArrayOf(1, 2, 3))) {
            val client = createClient(FakeSshSession(responseFor = { _, _ -> response(SSH_FXP_DATA, stringPayload(data)) })) as SftpClientImpl
            val view = checkNotNull(assertSuccess(client.readBuffer(SftpFileHandle(byteArrayOf(1)), 0, 3)))
            assertTrue(view.isReadOnly)
            view.clear()
            assertEquals(data.size, view.capacity())
            assertContentEquals(data, ByteArray(view.remaining()).also(view::get))
            client.close()
        }
        for (length in listOf(-1, Int.MAX_VALUE, 4)) {
            val client = createClient(
                FakeSshSession(responseFor = { _, _ ->
                    response(SSH_FXP_DATA, ByteBuffer.allocate(7).putInt(length).put(byteArrayOf(1, 2, 3)).array())
                }),
            ) as SftpClientImpl
            assertIs<SftpResult.ProtocolError>(client.readBuffer(SftpFileHandle(byteArrayOf(1)), 0, 3))
            client.close()
        }
        val client = createClient(FakeSshSession(responseFor = { _, _ -> response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.EOF)) })) as SftpClientImpl
        assertEquals(null, assertSuccess(client.readBuffer(SftpFileHandle(byteArrayOf(1)), 0, 3)))
        client.close()
    }

    @Test
    fun `file operations map successful responses`() = runBlocking {
        val session = FakeSshSession(
            responseFor = { type, _ ->
                when (type) {
                    SSH_FXP_OPEN -> response(SSH_FXP_HANDLE, stringPayload(byteArrayOf(1, 2, 3)))
                    SSH_FXP_READ -> response(SSH_FXP_DATA, stringPayload(byteArrayOf(4, 5, 6)))
                    SSH_FXP_WRITE, SSH_FXP_CLOSE -> response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.OK))
                    else -> error("unexpected request $type")
                }
            },
        )
        val client = createClient(session)

        val handle = assertSuccess(client.open("/tmp/file", setOf(SftpOpenFlag.READ, SftpOpenFlag.WRITE)))
        assertContentEquals(byteArrayOf(1, 2, 3), handle.handle)
        assertContentEquals(byteArrayOf(4, 5, 6), assertSuccess(client.read(handle, 7, 3))!!)
        assertEquals(SftpResult.Success(Unit), client.write(handle, 8, byteArrayOf(9)))
        assertEquals(SftpResult.Success(Unit), client.close(handle))

        assertEquals(listOf(SSH_FXP_OPEN, SSH_FXP_READ, SSH_FXP_WRITE, SSH_FXP_CLOSE), session.requestTypes)
    }

    @Test
    fun `file operations map eof status errors and unexpected packets`(): Unit = runBlocking {
        val handle = SftpFileHandle(byteArrayOf(1))
        val eofClient = createClient(
            FakeSshSession(responseFor = { type, _ ->
                when (type) {
                    SSH_FXP_READ -> response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.EOF))
                    SSH_FXP_CLOSE -> response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.PERMISSION_DENIED, "denied"))
                    else -> response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.NO_SUCH_FILE, "missing"))
                }
            }),
        )

        val readErrorClient = createClient(
            FakeSshSession(responseFor = { _, _ -> response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.FAILURE, "failed")) }),
        )
        assertIs<SftpResult.ServerError>(readErrorClient.read(handle, 0, 1))

        assertEquals(SftpResult.Success(null), eofClient.read(handle, 0, 1))
        val closeError = assertIs<SftpResult.ServerError>(eofClient.close(handle))
        assertEquals(SftpStatusCode.PERMISSION_DENIED, closeError.statusCode)
        assertEquals("denied", closeError.message)
        assertIs<SftpResult.ServerError>(eofClient.open("/missing", setOf(SftpOpenFlag.READ)))

        val protocolClient = createClient(
            FakeSshSession(responseFor = { _, _ -> response(SSH_FXP_VERSION, byteArrayOf()) }),
        )
        assertIs<SftpResult.ProtocolError>(protocolClient.open("/bad", setOf(SftpOpenFlag.READ)))
        assertIs<SftpResult.ProtocolError>(protocolClient.read(handle, 0, 1))
        assertIs<SftpResult.ProtocolError>(protocolClient.close(handle))
    }

    @Test
    fun `stat and mutation operations map responses`() = runBlocking {
        val attrs = SftpAttributes(size = 42, permissions = 0b110_100_100)
        val session = FakeSshSession(
            responseFor = { type, _ ->
                when (type) {
                    SSH_FXP_STAT, SSH_FXP_LSTAT, SSH_FXP_FSTAT -> response(SSH_FXP_ATTRS, SftpFileAttributes.encode(attrs))

                    SSH_FXP_SETSTAT, SSH_FXP_FSETSTAT, SSH_FXP_MKDIR, SSH_FXP_RMDIR,
                    SSH_FXP_REMOVE, SSH_FXP_RENAME, SSH_FXP_SYMLINK,
                    -> response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.OK))

                    else -> error("unexpected request $type")
                }
            },
        )
        val client = createClient(session)
        val handle = SftpFileHandle(byteArrayOf(1))

        assertEquals(attrs, assertSuccess(client.stat("/path")))
        assertEquals(attrs, assertSuccess(client.lstat("/path")))
        assertEquals(attrs, assertSuccess(client.fstat(handle)))
        assertEquals(SftpResult.Success(Unit), client.setstat("/path", attrs))
        assertEquals(SftpResult.Success(Unit), client.fsetstat(handle, attrs))
        assertEquals(SftpResult.Success(Unit), client.mkdir("/dir", attrs))
        assertEquals(SftpResult.Success(Unit), client.rmdir("/dir"))
        assertEquals(SftpResult.Success(Unit), client.remove("/file"))
        assertEquals(SftpResult.Success(Unit), client.rename("/old", "/new"))
        assertEquals(SftpResult.Success(Unit), client.symlink("/target", "/link"))
    }

    @Test
    fun `stat and status operations map errors and unexpected success packets`(): Unit = runBlocking {
        val errorClient = createClient(
            FakeSshSession(responseFor = { _, _ -> response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.FAILURE)) }),
        )
        val handle = SftpFileHandle(byteArrayOf(1))

        assertIs<SftpResult.ServerError>(errorClient.stat("/path"))
        assertIs<SftpResult.ServerError>(errorClient.fstat(handle))
        assertIs<SftpResult.ServerError>(errorClient.remove("/path"))

        val protocolClient = createClient(FakeSshSession(responseFor = { _, _ -> response(SSH_FXP_VERSION, byteArrayOf()) }))
        assertIs<SftpResult.ProtocolError>(protocolClient.stat("/path"))
        assertIs<SftpResult.ProtocolError>(protocolClient.fstat(handle))
        assertIs<SftpResult.ProtocolError>(protocolClient.remove("/path"))
    }

    @Test
    fun `directory and path operations map name responses`() = runBlocking {
        val entries = listOf(
            SftpDirectoryEntry("alpha", "long alpha", SftpAttributes(size = 1)),
            SftpDirectoryEntry("beta", "long beta", SftpAttributes(size = 2)),
        )
        val session = FakeSshSession(
            responseFor = { type, _ ->
                when (type) {
                    SSH_FXP_OPENDIR -> response(SSH_FXP_HANDLE, stringPayload(byteArrayOf(9)))
                    SSH_FXP_READDIR -> response(SSH_FXP_NAME, namePayload(entries))
                    SSH_FXP_REALPATH -> response(SSH_FXP_NAME, namePayload(listOf(entries[0])))
                    SSH_FXP_READLINK -> response(SSH_FXP_NAME, namePayload(listOf(entries[1])))
                    else -> error("unexpected request $type")
                }
            },
        )
        val client = createClient(session)
        val handle = assertSuccess(client.opendir("/dir"))

        assertContentEquals(byteArrayOf(9), handle.handle)
        assertEquals(entries, assertSuccess(client.readdir(handle)))
        assertEquals("alpha", assertSuccess(client.realpath(".")))
        assertEquals("beta", assertSuccess(client.readlink("/link")))
    }

    @Test
    fun `directory and path operations map eof empty names and protocol errors`() {
        runBlocking {
            val handle = SftpFileHandle(byteArrayOf(1))
            val eofClient = createClient(
                FakeSshSession(responseFor = { _, _ -> response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.EOF)) }),
            )
            assertEquals(SftpResult.Success(null), eofClient.readdir(handle))

            val errorClient = createClient(
                FakeSshSession(
                    responseFor = { _, _ -> response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.FAILURE, "failed")) },
                ),
            )
            assertIs<SftpResult.ServerError>(errorClient.opendir("/dir"))
            assertIs<SftpResult.ServerError>(errorClient.readdir(handle))
            assertIs<SftpResult.ServerError>(errorClient.realpath("."))
            assertIs<SftpResult.ServerError>(errorClient.readlink("/link"))

            val emptyNameClient = createClient(
                FakeSshSession(responseFor = { _, _ -> response(SSH_FXP_NAME, namePayload(emptyList())) }),
            )
            assertIs<SftpResult.ProtocolError>(emptyNameClient.realpath("."))
            assertIs<SftpResult.ProtocolError>(emptyNameClient.readlink("/link"))

            val protocolClient =
                createClient(FakeSshSession(responseFor = { _, _ -> response(SSH_FXP_VERSION, byteArrayOf()) }))
            assertIs<SftpResult.ProtocolError>(protocolClient.opendir("/dir"))
            assertIs<SftpResult.ProtocolError>(protocolClient.readdir(handle))
            assertIs<SftpResult.ProtocolError>(protocolClient.realpath("."))
            assertIs<SftpResult.ProtocolError>(protocolClient.readlink("/link"))
        }
    }

    @Test
    fun `create parses extension pairs from the VERSION reply`() = runBlocking {
        val session = FakeSshSession()
        session.enqueueRead(
            packet(
                SSH_FXP_VERSION,
                versionPayloadWithExtensions(
                    3,
                    "copy-data" to "1",
                    "posix-rename@openssh.com" to "1",
                ),
            ),
        )
        val client = assertSuccess(SftpClientImpl.create(session))

        assertEquals(setOf("copy-data", "posix-rename@openssh.com"), client.extensions)
    }

    @Test
    fun `create tolerates a VERSION reply with no extensions`() = runBlocking {
        // Same payload shape createClient() already uses elsewhere in this file:
        // just the 4-byte version int, nothing trailing.
        val session = FakeSshSession()
        val client = createClient(session)

        assertEquals(emptySet(), client.extensions)
    }

    @Test
    fun `copyData sends the copy-data extension request and maps responses`() = runBlocking {
        val srcHandle = SftpFileHandle(byteArrayOf(1, 2))
        val dstHandle = SftpFileHandle(byteArrayOf(3, 4))
        var capturedPayload: ByteArray? = null

        val okSession = FakeSshSession(
            responseFor = { type, payload ->
                if (type == SSH_FXP_EXTENDED) capturedPayload = payload
                response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.OK))
            },
        )
        val client = createClient(okSession)

        val result = client.copyData(srcHandle, 10L, 20L, dstHandle, 30L)

        assertEquals(SftpResult.Success(Unit), result)
        assertEquals(listOf(SSH_FXP_EXTENDED), okSession.requestTypes)

        // Verify the wire payload: string "copy-data", then src handle/offset/length,
        // then dst handle/offset — matches the OpenSSH PROTOCOL definition.
        val payload = SftpCopyData(ByteBufferKaitaiStream(capturedPayload!!)).apply { _read() }
        assertEquals("copy-data", String(payload.extensionName().data(), Charsets.US_ASCII))
        assertContentEquals(srcHandle.handle, payload.srcHandle().data())
        assertEquals(10L, payload.srcOffset())
        assertEquals(20L, payload.length())
        assertContentEquals(dstHandle.handle, payload.dstHandle().data())
        assertEquals(30L, payload.dstOffset())

        val errorSession = FakeSshSession(
            responseFor = { _, _ -> response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.OP_UNSUPPORTED, "no copy-data")) },
        )
        val errorClient = createClient(errorSession)
        val errorResult = errorClient.copyData(srcHandle, 0L, 0L, dstHandle, 0L)
        val serverError = assertIs<SftpResult.ServerError>(errorResult)
        assertEquals(SftpStatusCode.OP_UNSUPPORTED, serverError.statusCode)
    }

    @Test
    fun `create rejects truncated or oversized VERSION extension pairs`() = runBlocking {
        val tails = listOf(
            byteArrayOf(0),
            ByteBuffer.allocate(4).putInt(Int.MAX_VALUE).array(),
            stringPayload("copy-data".toByteArray()),
            stringPayload("copy-data".toByteArray()) + ByteBuffer.allocate(4).putInt(10).array() + byteArrayOf(1),
        )
        for (tail in tails) {
            val session = FakeSshSession()
            session.enqueueRead(packet(SSH_FXP_VERSION, ByteBuffer.allocate(4).putInt(3).array() + tail))
            assertIs<SftpResult.ProtocolError>(SftpClientImpl.create(session))
            session.close()
        }
    }

    @ParameterizedTest
    @ValueSource(longs = [100, 30_000, 60_000])
    fun `ordinary requests use configured response deadline`(timeoutMs: Long) = runTest {
        val session = FakeSshSession(respondAutomatically = false)
        session.enqueueRead(packet(SSH_FXP_VERSION, ByteBuffer.allocate(4).putInt(3).array()))
        val client = assertSuccess(SftpClientImpl.create(session, SftpPacketIO(session), backgroundScope, requestTimeoutMs = timeoutMs))
        try {
            val request = async { client.remove("/tmp/file") }
            runCurrent()
            advanceTimeBy(timeoutMs - 1)
            runCurrent()
            assertFalse(request.isCompleted)
            advanceTimeBy(1)
            runCurrent()
            assertIs<SftpResult.IoError>(request.await())
        } finally {
            client.close()
        }
    }

    @Test
    fun `ordinary requests support unlimited response waits`() = runTest {
        val session = FakeSshSession(respondAutomatically = false)
        session.enqueueRead(packet(SSH_FXP_VERSION, ByteBuffer.allocate(4).putInt(3).array()))
        val client = assertSuccess(SftpClientImpl.create(session, SftpPacketIO(session), backgroundScope, requestTimeoutMs = 0))
        try {
            val request = async { client.remove("/tmp/file") }
            runCurrent()
            advanceTimeBy(31_000)
            runCurrent()
            assertFalse(request.isCompleted)
            session.enqueueRead(responsePacket(SSH_FXP_STATUS, session.requestIds.single(), statusPayload(SftpStatusCode.OK)))
            assertEquals(SftpResult.Success(Unit), request.await())
        } finally {
            client.close()
        }
    }

    @Test
    fun `copyData waits beyond thirty seconds by default`() = runTest {
        val session = FakeSshSession(respondAutomatically = false)
        session.enqueueRead(packet(SSH_FXP_VERSION, ByteBuffer.allocate(4).putInt(3).array()))
        val client = assertSuccess(SftpClientImpl.create(session, SftpPacketIO(session), backgroundScope, requestTimeoutMs = 100))
        try {
            val copy = async { client.copyData(SftpFileHandle(byteArrayOf(1)), 0, 0, SftpFileHandle(byteArrayOf(2)), 0) }
            runCurrent()
            advanceTimeBy(31_000)
            runCurrent()
            assertFalse(copy.isCompleted)
            session.enqueueRead(responsePacket(SSH_FXP_STATUS, session.requestIds.single(), statusPayload(SftpStatusCode.OK)))
            assertEquals(SftpResult.Success(Unit), copy.await())
        } finally {
            client.close()
        }
    }

    @Test
    fun `copyData supports a timeout and ignores its late response`() = runTest {
        val session = FakeSshSession(respondAutomatically = false)
        session.enqueueRead(packet(SSH_FXP_VERSION, ByteBuffer.allocate(4).putInt(3).array()))
        val client = assertSuccess(SftpClientImpl.create(session, SftpPacketIO(session), backgroundScope))
        try {
            val copy = async {
                client.copyData(SftpFileHandle(byteArrayOf(1)), 0, 0, SftpFileHandle(byteArrayOf(2)), 0, timeoutMs = 100)
            }
            assertIs<SftpResult.IoError>(copy.await())
            session.enqueueRead(responsePacket(SSH_FXP_STATUS, session.requestIds.single(), statusPayload(SftpStatusCode.OK)))
            val next = async { client.remove("/tmp/next") }
            runCurrent()
            session.enqueueRead(responsePacket(SSH_FXP_STATUS, session.requestIds.last(), statusPayload(SftpStatusCode.OK)))
            assertEquals(SftpResult.Success(Unit), next.await())
        } finally {
            client.close()
        }
    }

    @Test
    fun `copyData propagates caller cancellation and unblocks on disconnect`() = runTest {
        val session = FakeSshSession(respondAutomatically = false)
        session.enqueueRead(packet(SSH_FXP_VERSION, ByteBuffer.allocate(4).putInt(3).array()))
        val client = assertSuccess(SftpClientImpl.create(session, SftpPacketIO(session), backgroundScope))
        val copy = async { client.copyData(SftpFileHandle(byteArrayOf(1)), 0, 0, SftpFileHandle(byteArrayOf(2)), 0) }
        runCurrent()
        copy.cancelAndJoin()
        assertTrue(copy.isCancelled)
        val next = async { client.copyData(SftpFileHandle(byteArrayOf(1)), 0, 0, SftpFileHandle(byteArrayOf(2)), 0) }
        runCurrent()
        client.close()
        assertIs<SftpResult.IoError>(next.await())
    }

    @Test
    fun `copyData rejects negative offsets lengths and timeouts before writing`() = runBlocking {
        val session = FakeSshSession()
        val client = createClient(session)
        try {
            val handle = SftpFileHandle(byteArrayOf(1))
            assertIs<SftpResult.ProtocolError>(client.copyData(handle, -1, 0, handle, 0))
            assertIs<SftpResult.ProtocolError>(client.copyData(handle, 0, -1, handle, 0))
            assertIs<SftpResult.ProtocolError>(client.copyData(handle, 0, 0, handle, -1))
            assertIs<SftpResult.ProtocolError>(client.copyData(handle, 0, 0, handle, 0, -1))
            assertTrue(session.requestTypes.isEmpty())
        } finally {
            client.close()
        }
    }

    @Test
    fun `dispatcher propagates request write failures`() {
        runBlocking {
            val client = createClient(FakeSshSession(failAfterHandshake = IllegalStateException("write failed")))

            val result = client.remove("/file")

            assertIs<SftpResult.IoError>(result)
        }
    }

    @Test
    fun `oversized HANDLE and DATA strings return protocol errors`() = runBlocking {
        val maliciousLength = ByteBuffer.allocate(4).putInt(Int.MAX_VALUE).array()
        val client = createClient(
            FakeSshSession(responseFor = { type, _ ->
                when (type) {
                    SSH_FXP_OPEN -> response(SSH_FXP_HANDLE, maliciousLength)
                    SSH_FXP_READ -> response(SSH_FXP_DATA, maliciousLength)
                    else -> response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.OK))
                }
            }),
        )

        assertIs<SftpResult.ProtocolError>(client.open("/file", setOf(SftpOpenFlag.READ)))
        assertIs<SftpResult.ProtocolError>(client.read(SftpFileHandle(byteArrayOf(1)), 0, 1))
        Unit
    }

    @Test
    fun `oversized STATUS message returns protocol error`() = runBlocking {
        val payload = ByteBuffer.allocate(8)
            .putInt(SftpStatusCode.FAILURE.code)
            .putInt(Int.MAX_VALUE)
            .array()
        val client = createClient(
            FakeSshSession(responseFor = { _, _ -> response(SSH_FXP_STATUS, payload) }),
        )

        assertIs<SftpResult.ProtocolError>(client.remove("/file"))
        Unit
    }

    @Test
    fun `excessive NAME count returns protocol error`() = runBlocking {
        val payload = ByteBuffer.allocate(4).putInt(Int.MAX_VALUE).array()
        val client = createClient(
            FakeSshSession(responseFor = { _, _ -> response(SSH_FXP_NAME, payload) }),
        )

        assertIs<SftpResult.ProtocolError>(client.readdir(SftpFileHandle(byteArrayOf(1))))
        Unit
    }

    @Test
    fun `malformed extended attributes return protocol error`() = runBlocking {
        val payload = ByteBuffer.allocate(8)
            .putInt(0x80000000.toInt())
            .putInt(Int.MAX_VALUE)
            .array()
        val client = createClient(
            FakeSshSession(responseFor = { _, _ -> response(SSH_FXP_ATTRS, payload) }),
        )

        assertIs<SftpResult.ProtocolError>(client.stat("/file"))
        Unit
    }

    @Test
    fun `reversed handle replies preserve sibling ownership after a failed read`() = runTest {
        val session = FakeSshSession(respondAutomatically = false)
        session.enqueueRead(packet(SSH_FXP_VERSION, ByteBuffer.allocate(4).putInt(3).array()))
        val client = assertSuccess(SftpClientImpl.create(session, SftpPacketIO(session), backgroundScope))
        try {
            val first = async { client.open("/a", setOf(SftpOpenFlag.READ)) }
            val second = async { client.open("/b", setOf(SftpOpenFlag.READ)) }
            runCurrent()
            assertEquals(listOf(SSH_FXP_OPEN, SSH_FXP_OPEN), session.requestTypes)
            val (a, b) = session.requestIds
            assertTrue(a != b)
            session.enqueueRead(responsePacket(SSH_FXP_HANDLE, b, stringPayload(byteArrayOf(2))))
            runCurrent()
            assertFalse(first.isCompleted)
            val secondHandle = assertSuccess(second.await())
            assertContentEquals(byteArrayOf(2), secondHandle.handle)
            session.enqueueRead(responsePacket(SSH_FXP_HANDLE, a, stringPayload(byteArrayOf(1))))
            val firstHandle = assertSuccess(first.await())
            assertContentEquals(byteArrayOf(1), firstHandle.handle)
            val bad = async { client.read(firstHandle, 0, 1) }
            val good = async { client.read(secondHandle, 0, 1) }
            runCurrent()
            assertEquals(4, session.requestIds.distinct().size)
            session.enqueueRead(responsePacket(SSH_FXP_HANDLE, session.requestIds[2], stringPayload(byteArrayOf(3))))
            assertIs<SftpResult.ProtocolError>(bad.await())
            assertFalse(good.isCompleted)
            session.enqueueRead(responsePacket(SSH_FXP_DATA, session.requestIds[3], stringPayload(byteArrayOf(4))))
            assertContentEquals(byteArrayOf(4), assertSuccess(good.await()))
        } finally {
            client.close()
        }
    }

    internal suspend fun replayFile(rows: List<List<String>>) {
        val token = byteArrayOf(17)
        val data = byteArrayOf(42)
        val steps = rows.iterator()
        check(steps.next().first() == "Start")
        check(steps.next().first() == "SendInit")
        check(steps.next().first() == "ReceiveVersion")
        lateinit var session: FakeSshSession
        var request = emptyList<String>()
        var reply = emptyList<String>()
        session = FakeSshSession(responseFor = { type, payload ->
            if (type != SSH_FXP_OPEN) {
                assertContentEquals(stringPayload(token), payload.copyOfRange(0, 5))
            }
            // An unrelated response must not complete this caller.
            session.enqueueRead(responsePacket(SSH_FXP_STATUS, -1, statusPayload(SftpStatusCode.FAILURE)))
            assertEquals(request[1], reply[1])
            when (reply[0]) {
                "ReceiveHandle" -> response(SSH_FXP_HANDLE, stringPayload(token))
                "ReceiveData" -> response(SSH_FXP_DATA, stringPayload(data))
                "ReceiveStatus" -> response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.OK))
                else -> error(reply.toString())
            }
        })
        val client = createClient(session)
        var handle: SftpFileHandle? = null
        try {
            while (steps.hasNext()) {
                request = steps.next()
                reply = steps.next()
                when (request[3]) {
                    "SEND_OPEN_FILE" -> {
                        handle = assertSuccess(client.open("/file", setOf(SftpOpenFlag.READ)))
                        assertContentEquals(token, handle.handle)
                        assertEquals(SSH_FXP_OPEN, session.requestTypes.last())
                    }

                    "SEND_READ" -> {
                        val result = client.read(checkNotNull(handle), 0, 1)
                        if (reply[3] == "Reject") {
                            assertIs<SftpResult.ProtocolError>(result)
                        } else {
                            assertContentEquals(data, assertSuccess(result))
                        }
                        assertEquals(SSH_FXP_READ, session.requestTypes.last())
                    }

                    "SEND_CLOSE_HANDLE" -> {
                        assertSuccess(client.close(checkNotNull(handle)))
                        handle = null
                        assertEquals(SSH_FXP_CLOSE, session.requestTypes.last())
                    }

                    else -> error(request.toString())
                }
            }
            assertEquals(session.requestIds.size, session.requestIds.distinct().size)
        } finally {
            client.close()
        }
    }

    private suspend fun createClient(session: FakeSshSession): SftpClient {
        session.enqueueRead(packet(SSH_FXP_VERSION, ByteBuffer.allocate(4).putInt(3).array()))
        return assertSuccess(SftpClientImpl.create(session))
    }

    private fun response(type: Int, payload: ByteArray): SftpRawPacket = SftpRawPacket(type, payload)

    internal fun packet(type: Int, payload: ByteArray): ByteArray {
        val packet = ByteBuffer.allocate(4 + 1 + payload.size)
        packet.putInt(1 + payload.size)
        packet.put(type.toByte())
        packet.put(payload)
        return packet.array()
    }

    internal fun responsePacket(type: Int, requestId: Int, payload: ByteArray): ByteArray {
        val responsePayload = ByteBuffer.allocate(4 + payload.size)
        responsePayload.putInt(requestId)
        responsePayload.put(payload)
        return packet(type, responsePayload.array())
    }

    /** Builds a VERSION reply payload: 4-byte version int + name/data string pairs. */
    internal fun versionPayloadWithExtensions(version: Int, vararg extensions: Pair<String, String>): ByteArray {
        val encodedPairs = extensions.map { (name, data) ->
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val dataBytes = data.toByteArray(Charsets.UTF_8)
            ByteBuffer.allocate(4 + nameBytes.size + 4 + dataBytes.size).apply {
                putInt(nameBytes.size)
                put(nameBytes)
                putInt(dataBytes.size)
                put(dataBytes)
            }.array()
        }
        val payload = ByteBuffer.allocate(4 + encodedPairs.sumOf { it.size })
        payload.putInt(version)
        encodedPairs.forEach(payload::put)
        return payload.array()
    }

    internal fun stringPayload(data: ByteArray): ByteArray {
        val payload = ByteBuffer.allocate(4 + data.size)
        payload.putInt(data.size)
        payload.put(data)
        return payload.array()
    }

    internal fun statusPayload(code: SftpStatusCode, message: String = code.name): ByteArray {
        val msg = message.toByteArray(Charsets.UTF_8)
        val lang = ByteArray(0)
        val payload = ByteBuffer.allocate(4 + 4 + msg.size + 4 + lang.size)
        payload.putInt(code.code)
        payload.putInt(msg.size)
        payload.put(msg)
        payload.putInt(lang.size)
        payload.put(lang)
        return payload.array()
    }

    internal fun namePayload(entries: List<SftpDirectoryEntry>): ByteArray {
        val encodedEntries = entries.map { entry ->
            val filename = entry.filename.toByteArray(Charsets.UTF_8)
            val longname = entry.longname.toByteArray(Charsets.UTF_8)
            val attrs = SftpFileAttributes.encode(entry.attrs)
            ByteBuffer.allocate(4 + filename.size + 4 + longname.size + attrs.size).apply {
                putInt(filename.size)
                put(filename)
                putInt(longname.size)
                put(longname)
                put(attrs)
            }.array()
        }
        val payload = ByteBuffer.allocate(4 + encodedEntries.sumOf { it.size })
        payload.putInt(entries.size)
        encodedEntries.forEach(payload::put)
        return payload.array()
    }

    private fun <T> assertSuccess(result: SftpResult<T>): T {
        assertIs<SftpResult.Success<T>>(result)
        return result.value
    }

    private inner class FakeSshSession(
        private val responseFor: (type: Int, payload: ByteArray) -> SftpRawPacket = { _, _ ->
            response(SSH_FXP_STATUS, statusPayload(SftpStatusCode.OK))
        },
        private val writeFailure: Throwable? = null,
        private val failAfterHandshake: Throwable? = null,
        private val respondAutomatically: Boolean = true,
    ) : SshSession {
        private val reads = Channel<ByteArray>(Channel.UNLIMITED)
        private var writes = 0
        private var open = true
        val requestTypes = mutableListOf<Int>()
        val requestIds = mutableListOf<Int>()
        var closeCalls = 0

        override val localChannelNumber: Int = 1
        override val remoteChannelNumber: Int = 2
        override val isOpen: Boolean get() = open
        override val stdout: ReceiveChannel<ByteArray> = Channel()
        override val stderr: ReceiveChannel<ByteArray> = Channel()
        override val exitInfo: Deferred<SessionExit?> =
            CompletableDeferred(null)

        fun enqueueRead(data: ByteArray) {
            reads.trySend(data).getOrThrow()
        }

        fun closeReads() {
            reads.close()
        }

        override suspend fun requestPty(
            terminalType: String,
            widthChars: Int,
            heightRows: Int,
            widthPixels: Int,
            heightPixels: Int,
            terminalModes: ByteArray,
        ): Boolean = true

        override suspend fun resizeTerminal(
            widthChars: Int,
            heightRows: Int,
            widthPixels: Int,
            heightPixels: Int,
        ): Boolean = true

        override suspend fun requestEnv(name: String, value: String): Boolean = false

        override suspend fun requestShell(): Boolean = true

        override suspend fun requestExec(command: String): Boolean = true

        override suspend fun requestSubsystem(name: String): Boolean = true

        override suspend fun write(data: ByteArray) {
            writeFailure?.let { throw it }
            writes++
            if (writes == 1) return
            failAfterHandshake?.let { throw it }

            // The writer can batch several complete requests in a single write.
            val frames = ByteBufferKaitaiStream(data)
            while (!frames.isEof) {
                val frame = SftpFrameHeader(frames).apply { _read() }
                val body = ByteBufferKaitaiStream(frames.readBytes(frame.length()))
                val type = SftpFrameHeader.BodyHeader(body).apply { _read() }.packetType()
                val requestId = SftpFrameHeader.ResponseHeader(body).apply { _read() }.requestId().toInt()
                requestTypes += type
                requestIds += requestId
                if (respondAutomatically) {
                    val response = responseFor(type, body.readBytesFull())
                    enqueueRead(responsePacket(response.type, requestId, response.payload))
                }
            }
        }

        override suspend fun read(): ByteArray? = reads.receiveCatching().getOrNull()

        override suspend fun readExtended(): Pair<Int, ByteArray>? = null

        override suspend fun sendEof() = Unit

        override fun close() {
            closeCalls++
            open = false
            reads.close()
        }
    }

    private class FakeHandshakeTransport(
        private val writeResult: SftpResult<Unit> = SftpResult.Success(Unit),
        private val readResult: SftpResult<SftpRawPacket> = SftpResult.Success(
            SftpRawPacket(SSH_FXP_VERSION, ByteBuffer.allocate(4).putInt(3).array()),
        ),
    ) : SftpPacketTransport {
        override suspend fun readPacket(): SftpResult<SftpRawPacket> = readResult

        override suspend fun writePacket(type: Int, payload: ByteArray): SftpResult<Unit> = writeResult
    }

    private companion object {
        const val SSH_FXP_VERSION = 2
        const val SSH_FXP_OPEN = 3
        const val SSH_FXP_CLOSE = 4
        const val SSH_FXP_READ = 5
        const val SSH_FXP_WRITE = 6
        const val SSH_FXP_LSTAT = 7
        const val SSH_FXP_FSTAT = 8
        const val SSH_FXP_SETSTAT = 9
        const val SSH_FXP_FSETSTAT = 10
        const val SSH_FXP_OPENDIR = 11
        const val SSH_FXP_READDIR = 12
        const val SSH_FXP_REMOVE = 13
        const val SSH_FXP_MKDIR = 14
        const val SSH_FXP_RMDIR = 15
        const val SSH_FXP_REALPATH = 16
        const val SSH_FXP_STAT = 17
        const val SSH_FXP_RENAME = 18
        const val SSH_FXP_READLINK = 19
        const val SSH_FXP_SYMLINK = 20
        const val SSH_FXP_STATUS = 101
        const val SSH_FXP_HANDLE = 102
        const val SSH_FXP_DATA = 103
        const val SSH_FXP_NAME = 104
        const val SSH_FXP_ATTRS = 105
        const val SSH_FXP_EXTENDED = 200
    }
}
