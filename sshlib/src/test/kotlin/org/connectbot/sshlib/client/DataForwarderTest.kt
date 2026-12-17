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

import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.readByte
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DataForwarderTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `cancelling a relay allows a suspending SSH close to complete`() = runTest {
        val connection = mockk<SshConnection>(relaxed = true)
        val channel = ForwardingChannel(connection, backgroundScope, 1, 2, 32768, 32768)
        var closed = false
        coEvery { connection.sendChannelClose(2) } coAnswers {
            yield()
            closed = true
        }
        val relay = backgroundScope.launch { DataForwarder(channel, ByteChannel(), ByteChannel()).run() }
        runCurrent()
        relay.cancelAndJoin()
        assertTrue(closed)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `reply read timeout starts after TCP EOF and resets when SSH data arrives`() = runTest {
        val connection = mockk<SshConnection>(relaxed = true)
        val channel = ForwardingChannel(connection, backgroundScope, 1, 2, 32768, 32768)
        val tcpRead = ByteChannel()
        val tcpWrite = ByteChannel()
        val forwarder = backgroundScope.launch { DataForwarder(channel, tcpRead, tcpWrite).run() }

        try {
            advanceTimeBy(180_000)
            runCurrent()
            assertFalse(tcpWrite.isClosedForWrite)

            tcpRead.flushAndClose()
            runCurrent()
            coVerify(exactly = 1) { connection.sendChannelEof(2) }
            advanceTimeBy(179_999)
            channel.onData(byteArrayOf(42))
            runCurrent()
            assertEquals(42.toByte(), tcpWrite.readByte())

            advanceTimeBy(179_999)
            runCurrent()
            assertFalse(tcpWrite.isClosedForWrite)

            advanceTimeBy(1)
            runCurrent()
            assertTrue(tcpWrite.isClosedForWrite)
            coVerify(exactly = 1) { connection.sendChannelClose(2) }
        } finally {
            forwarder.cancelAndJoin()
        }
    }
}
