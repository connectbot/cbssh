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

import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.client.ForwardingListener.Companion.acceptForwardedConnections
import org.slf4j.Logger
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertSame

class ForwardingListenerTest {
    @Test
    fun `accept failure ends the listener without retrying`() = runTest {
        val server = mockk<ServerSocket>()
        val logger = mockk<Logger>(relaxed = true)
        val failure = IOException("Listener closed")
        coEvery { server.accept() } throws failure

        val listener = acceptForwardedConnections(server, logger) { error("Unexpected connection") }
        listener.join()

        assertFalse(listener.isCancelled)
        coVerify(exactly = 1) { server.accept() }
        verify { logger.debug("Accept loop ended", failure) }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `listener stops accepting until a setup slot is free`() = runTest {
        val server = mockk<ServerSocket>()
        val first = mockk<Socket>(relaxUnitFun = true)
        val second = mockk<Socket>(relaxUnitFun = true)
        coEvery { server.accept() } returns first andThen second coAndThen { awaitCancellation() }
        val release = CompletableDeferred<Unit>()
        val listener = acceptForwardedConnections(server, mockk(), maxPending = 1) {
            if (it === first) release.await() else awaitCancellation()
            null
        }
        runCurrent()
        coVerify(exactly = 1) { server.accept() }
        release.complete(Unit)
        runCurrent()
        coVerify(exactly = 2) { server.accept() }
        listener.cancelAndJoin()
        verify { first.close() }
        verify { second.close() }
    }

    @Test
    fun `stopping the listener closes a socket awaiting channel setup`() = runTest {
        val server = mockk<ServerSocket>()
        val socket = mockk<Socket>(relaxUnitFun = true)
        coEvery { server.accept() } returns socket coAndThen { awaitCancellation() }
        val started = CompletableDeferred<Socket>()
        val listener = acceptForwardedConnections(server, mockk()) {
            started.complete(it)
            awaitCancellation()
        }

        assertSame(socket, started.await())
        listener.cancelAndJoin()

        verify(exactly = 1) { socket.close() }
    }
}
