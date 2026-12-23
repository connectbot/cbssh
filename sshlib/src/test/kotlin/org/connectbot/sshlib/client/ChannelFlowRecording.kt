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

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.SshException
import java.io.File
import kotlin.test.assertFailsWith

/** Observe real session delivery and send callbacks on a deterministic scheduler. */
@OptIn(ExperimentalCoroutinesApi::class)
internal object ChannelFlowRecording {
    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File(args.single()).apply { mkdirs() }
        for (scenario in listOf("drain", "peer-close", "abort", "resume", "cancel", "eof", "closed")) {
            runTest { record(File(dir, "$scenario.steps"), scenario) }
        }
    }

    private suspend fun TestScope.record(file: File, scenario: String) {
        val steps = mutableListOf<String>()
        val callbacks = mutableListOf<String>()
        val connection = mockk<SshConnection>(relaxed = true)
        coEvery { connection.sendWindowAdjust(any(), any()) } coAnswers {
            check(firstArg<Int>() == 7)
            callbacks.add("Credit - 0 ${secondArg<Int>()}")
        }
        coEvery { connection.sendChannelData(any(), any(), any(), any()) } coAnswers {
            check(firstArg<Int>() == 7)
            val offset = arg<Int>(2)
            val count = arg<Int>(3)
            val bytes = secondArg<ByteArray>()
            check((offset until offset + count).all { bytes[it].toInt() == it })
            callbacks.add("Chunk - $offset $count")
        }
        val channel = SessionChannel(
            connection,
            backgroundScope,
            0,
            7,
            maxPacketSize = 2,
            remoteWindowSizeInitial = 1,
            initialWindowSize = 4,
            bufferedStdout = scenario == "drain",
        )

        // A sibling starts with no send credit and a full receive window.
        // Neither direction can borrow credit from the channel under test.
        val sibling = SessionChannel(connection, backgroundScope, 1, 8, maxPacketSize = 2, initialWindowSize = 4)
        sibling.onData(byteArrayOf(1, 2))
        sibling.onExtendedData(1, byteArrayOf(3, 4))
        val blocked = async { sibling.write(byteArrayOf(1)) }
        runCurrent()
        check(!blocked.isCompleted)

        fun settle() {
            runCurrent()
            steps.addAll(callbacks)
            callbacks.clear()
        }

        suspend fun receive(stream: String, id: Int, size: Int) {
            val data = ByteArray(size) { id.toByte() }
            if (stream == "Out") channel.onData(data) else channel.onExtendedData(1, data)
            steps.add("Receive $stream $id $size")
            settle()
        }

        suspend fun read(stream: String) {
            val data = if (stream == "Out") checkNotNull(channel.read()) else channel.stderr.receive()
            val id = data.first().toInt()
            check(data.all { it.toInt() == id })
            steps.add("Read $stream $id ${data.size}")
            settle()
        }

        suspend fun terminate(op: String) {
            steps.add("$op - 0 0")
            when (op) {
                "SendClose" -> channel.close()
                "ReceiveClose" -> channel.onClose()
                "ReceiveEof" -> channel.onEof()
                "SendEof" -> channel.sendEof()
                else -> error(op)
            }
            settle()
        }

        suspend fun grant(n: Long) {
            steps.add("Grant - 0 $n")
            channel.onWindowAdjust(n)
            settle()
        }

        try {
            when (scenario) {
                "drain" -> {
                    val reader = async { channel.read() }
                    runCurrent()
                    check(!reader.isCompleted)
                    reader.cancelAndJoin()
                    steps.add("CancelRead - 0 0")
                    receive("Out", 1, 1)
                    receive("Err", 2, 1)
                    receive("Out", 3, 2)
                    read("Out")
                    // A single consumed byte is still below the adjustment threshold.
                    assertFailsWith<SshException> { channel.onExtendedData(1, byteArrayOf(5)) }
                    steps.add("Rejected Err 4 1")
                    read("Err")
                    receive("Err", 4, 2)
                    terminate("ReceiveEof")
                    read("Err")
                    read("Out")
                }

                "peer-close", "abort" -> {
                    receive("Out", 1, 2)
                    receive("Err", 2, 2)
                    if (scenario == "abort") terminate("SendClose")
                    terminate("ReceiveClose")
                    if (scenario == "peer-close") {
                        read("Err")
                        read("Out")
                    }
                }

                else -> {
                    steps.add("Write - 0 5")
                    val writer = async {
                        try {
                            channel.write(ByteArray(5) { it.toByte() })
                            "Done"
                        } catch (_: SshException) {
                            "Failed"
                        }
                    }
                    settle()
                    check(!writer.isCompleted)
                    steps.add("Waiting - 0 0")
                    when (scenario) {
                        "resume" -> {
                            receive("Out", 1, 2)
                            receive("Err", 2, 1)
                            read("Out")
                            check(!writer.isCompleted)
                            steps.add("Waiting - 0 0")
                            terminate("ReceiveEof")
                            read("Err")
                            grant(3)
                            check(!writer.isCompleted)
                            steps.add("Waiting - 0 0")
                            grant(1)
                        }

                        "cancel" -> {
                            writer.cancelAndJoin()
                            steps.add("CancelWrite - 0 0")
                            grant(3)
                        }

                        "eof" -> terminate("SendEof")

                        "closed" -> terminate("ReceiveClose")
                    }
                    check(writer.isCompleted)
                    val status = if (writer.isCancelled) "Cancelled" else writer.await()
                    steps.add("$status - 0 0")
                    if (scenario != "closed") terminate("ReceiveClose")
                }
            }
            settle()
            check(channel.read() == null && channel.stderr.receiveCatching().isClosed)
            settle()
            check(sibling.isOpen && !blocked.isCompleted)
            assertFailsWith<SshException> { sibling.onData(byteArrayOf(5)) }
            blocked.cancelAndJoin()
            sibling.onClose()
            check(sibling.read()!!.contentEquals(byteArrayOf(1, 2)))
            check(sibling.stderr.receive().contentEquals(byteArrayOf(3, 4)))
            runCurrent()
            check(callbacks.isEmpty())
            coVerify(exactly = 0) { connection.transportFailed(any()) }
            steps.add("End - 0 0")
            file.writeText(steps.joinToString("\n", postfix = "\n"))
        } finally {
            blocked.cancel()
            sibling.close()
            channel.close()
            runCurrent()
        }
    }
}
