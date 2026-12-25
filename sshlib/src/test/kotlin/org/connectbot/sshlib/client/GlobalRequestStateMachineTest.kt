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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GlobalRequestStateMachineTest {
    @Test
    fun `only outstanding slots accept replies and a success preserves its payload`() = runTest {
        val machine = GlobalRequestStateMachine()
        assertFalse(machine.success(byteArrayOf()))
        assertFalse(machine.failure())
        val first = CompletableDeferred<ByteArray?>()
        val second = CompletableDeferred<ByteArray?>()
        assertTrue(machine.register(first, byteArrayOf()))
        assertTrue(machine.register(second, byteArrayOf()))
        assertFalse(machine.writing(second))
        assertFalse(machine.receiveReply())
        assertFalse(machine.failure())
        assertTrue(machine.writing(first))
        assertFalse(machine.writing(first))
        assertFalse(machine.success(byteArrayOf()))
        assertTrue(machine.receiveReply())
        assertFalse(machine.receiveReply())
        assertTrue(machine.writing(second))
        assertTrue(machine.receiveReply())
        assertFalse(machine.receiveReply())
        assertTrue(machine.success(byteArrayOf(1, 2)))
        assertContentEquals(byteArrayOf(1, 2), first.await())
        assertFalse(second.isCompleted)
        assertTrue(machine.failure())
        assertNull(second.await())
        assertFalse(machine.failure())
    }

    @Test
    fun `a reply frees one slot and teardown fails all remaining slots`() = runTest {
        val machine = GlobalRequestStateMachine()
        val requests = List(129) { CompletableDeferred<ByteArray?>() }
        for (request in requests.take(128)) assertTrue(machine.register(request, byteArrayOf()))
        assertFalse(machine.register(requests.last(), byteArrayOf()))
        assertTrue(machine.writing(requests.first()))
        assertTrue(machine.receiveReply())
        assertTrue(machine.success(byteArrayOf()))
        assertContentEquals(byteArrayOf(), requests.first().await())
        assertTrue(machine.register(requests.last(), byteArrayOf()))
        assertTrue(machine.writing(requests[1]))
        assertTrue(machine.receiveReply())
        assertTrue(machine.writing(requests[2]))
        assertTrue(machine.disconnect(IllegalStateException("closed")))
        assertFalse(machine.receiveReply())
        assertFalse(machine.writing(requests[3]))
        assertTrue(requests.drop(1).all { it.isCancelled })
        assertFalse(machine.register(CompletableDeferred(), byteArrayOf()))
        assertFalse(machine.failure())
    }
}
