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

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.client.ProtocolExecutor
import org.connectbot.sshlib.transport.TransportException

/** Stop while buffered, handed to a suspended receive, or waiting for authorization. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.owner(ops: List<String>) = runTest {
    val executor = ProtocolExecutor(backgroundScope, StandardTestDispatcher(testScheduler))
    var ready = ops.first() != "Gated"
    if (ops.first() != "Buffered") runCurrent()
    val callers = (1..2).map { id ->
        backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
            try {
                executor.run(awaitWrites = false, ready = { ready }) { effect("run$id") }
                "Done"
            } catch (_: TransportException) {
                "Failed"
            }
        }
    }
    for (op in ops) {
        when (op) {
            "Buffered", "Handed" -> Unit

            "Gated" -> runCurrent()

            "Cancel" -> callers.first().cancel()

            "Run" -> {
                ready = true
                if (!executor.isClosed) {
                    backgroundScope.async { executor.run(awaitWrites = false) { } }
                }
                runCurrent()
            }

            "Stop" -> {
                executor.cancel()
                runCurrent()
            }

            else -> error(op)
        }
        val results = callers.map {
            when {
                !it.isCompleted && !it.isCancelled -> "Waiting"
                it.isCancelled -> "Cancelled"
                else -> it.getCompleted()
            }
        }
        observe(true, executor.isClosed, *results.toTypedArray())
    }
}
