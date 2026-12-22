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

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Runs TLC-generated negative traces against the ordinary library classes. */
internal object GlobalRequestReplay {
    @JvmStatic
    fun main(paths: Array<String>) {
        for (path in paths) replay(File(path))
    }

    private fun replay(file: File) = runBlocking {
        val machine = GlobalRequestStateMachine()
        val requests = mutableListOf<CompletableDeferred<ByteArray?>>()
        val cause = IllegalStateException("disconnected")
        val steps = file.readLines()
        for ((index, line) in steps.withIndex()) {
            val context = "${file.parentFile.name} step ${index + 1}: $line"
            val fields = line.split(' ')
            val accepted = when (fields.first()) {
                "Submit" -> {
                    val request = CompletableDeferred<ByteArray?>()
                    machine.register(request, byteArrayOf()).also {
                        if (it) requests.add(request) else assertFalse(request.isCompleted, context)
                    }
                }

                "Success" -> machine.success(byteArrayOf((index + 1).toByte()))

                "Failure" -> machine.failure()

                "Disconnect" -> machine.disconnect(cause)

                "CancelFirst" -> {
                    val waiter = launch(start = CoroutineStart.UNDISPATCHED) { requests.first().await() }
                    waiter.cancelAndJoin()
                    waiter.isCancelled
                }

                else -> error(context)
            }
            assertEquals(index != steps.lastIndex, accepted, context)
            assertEquals(if (accepted) "accept" else "reject", fields[1], context)
            val results = requests.map {
                when {
                    !it.isCompleted -> "Pending"

                    it.isCancelled -> {
                        assertTrue(runCatching { it.await() }.exceptionOrNull() === cause, context)
                        "Closed"
                    }

                    else -> it.await()?.let { data ->
                        assertEquals(1, data.size, context)
                        "Success${data.single()}"
                    } ?: "Failure"
                }
            }
            assertEquals(fields.drop(2), results, context)
        }
        // Probe for a hidden queue entry or a change of state after rejection.
        assertFalse(machine.failure())
        val probe = CompletableDeferred<ByteArray?>()
        val active = steps.none { it.startsWith("Disconnect accept") }
        assertEquals(active, machine.register(probe, byteArrayOf()))
        assertEquals(active, machine.failure())
        assertEquals(active, probe.isCompleted)
        println("Replayed ${file.parentFile.name} (${steps.size} inputs)")
    }
}
