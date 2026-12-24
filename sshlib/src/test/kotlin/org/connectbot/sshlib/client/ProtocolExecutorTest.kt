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

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.transport.TransportException
import org.junit.jupiter.api.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ProtocolExecutorTest {
    @Test
    fun `shutdown settles commands before the worker starts`() = checkShutdown(receiverParked = false)

    @Test
    fun `shutdown settles a handed off command and its queued sibling`() = checkShutdown(receiverParked = true)

    private fun checkShutdown(receiverParked: Boolean) = runTest {
        val executor = ProtocolExecutor(backgroundScope, StandardTestDispatcher(testScheduler))
        if (receiverParked) runCurrent()
        var executed = false
        val submissions = List(2) {
            backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { executor.run(awaitWrites = false) { executed = true } }
            }
        }
        executor.cancel()
        runCurrent()
        assertFalse(executed)
        submissions.forEach { submission ->
            assertTrue(submission.isCompleted, "Lost command result during shutdown")
            assertIs<TransportException>(submission.await().exceptionOrNull())
        }
    }
}
