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

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.connectbot.sshlib.SshException
import org.connectbot.sshlib.client.ChannelDeliveryResources
import org.connectbot.sshlib.client.ForwardingChannel
import org.connectbot.sshlib.client.LocalChannelWindow
import org.connectbot.sshlib.client.SessionChannel
import org.connectbot.sshlib.client.SshConnection
import org.connectbot.sshlib.protocol.DeferredIo

private fun History.channelConnection(): SshConnection {
    val connection = mockk<SshConnection>()
    every { connection.deliveryResources } returns ChannelDeliveryResources()
    every { connection.protocolTrace } returns null
    coEvery { connection.sendChannelClose(any()) } coAnswers { effect("close" + firstArg<Int>()) }
    coEvery { connection.notifyChannelClosed(any(), any()) } coAnswers { effect("retire" + firstArg<Int>()) }
    coEvery { connection.sendChannelEof(any()) } coAnswers { effect("eof" + firstArg<Int>()) }
    coEvery { connection.transportFailed(any()) } coAnswers { effect("transportFailed") }
    return connection
}

private fun window(owner: Any) = owner.javaClass.getDeclaredField("window").apply {
    isAccessible = true
}.get(owner) as LocalChannelWindow

internal fun History.sessionSend(ops: List<String>) = send(ops, false)
internal fun History.forwardSend(ops: List<String>) = send(ops, true)

@OptIn(ExperimentalCoroutinesApi::class)
private fun History.send(ops: List<String>, forward: Boolean) = runTest {
    val connection = channelConnection()
    fun chunk(peer: Int, data: ByteArray) {
        check(peer == 7)
        val id = data.first().toInt() / 10
        val part = when {
            data.contentEquals(byteArrayOf((10 * id).toByte(), (10 * id + 1).toByte())) -> "a"
            data.contentEquals(byteArrayOf((10 * id + 2).toByte())) -> "b"
            else -> "invalid"
        }
        effect("chunk$id$part")
    }
    coEvery { connection.sendChannelData(any(), any(), any(), any()) } coAnswers {
        val offset = arg<Int>(2)
        chunk(firstArg(), secondArg<ByteArray>().copyOfRange(offset, offset + arg<Int>(3)))
    }
    coEvery { connection.sendChannelData(any(), any()) } coAnswers { chunk(firstArg(), secondArg()) }
    val forwarded = if (forward) ForwardingChannel(connection, backgroundScope, 1, 7, 2, 0) else null
    val session = if (!forward) SessionChannel(connection, backgroundScope, 1, 7, 2, 0) else null
    val credit = window(forwarded ?: checkNotNull(session))
    fun start(id: Int) = backgroundScope.async {
        val bytes = ByteArray(3) { (10 * id + it).toByte() }
        try {
            if (forwarded != null) forwarded.sendData(bytes) else checkNotNull(session).write(bytes)
            "Sent"
        } catch (_: SshException) {
            "Closed"
        }
    }
    fun state(d: Deferred<String>) = when {
        !d.isCompleted -> "Blocked"
        d.isCancelled -> "Cancelled"
        else -> d.getCompleted()
    }
    lateinit var first: Deferred<String>
    lateinit var second: Deferred<String>
    for (op in ops) {
        val accepted = try {
            when (op) {
                "Blocked" -> {
                    first = start(1)
                    second = start(2)
                }

                "Cancel" -> first.cancel()

                "GrantA", "GrantB" -> if (forwarded != null) forwarded.onWindowAdjust(3) else checkNotNull(session).onWindowAdjust(3)

                "Close" -> if (forwarded != null) forwarded.close() else checkNotNull(session).close()

                "Eof" -> if (forwarded != null) forwarded.sendEof() else checkNotNull(session).sendEof()

                "Remote" -> if (forwarded != null) forwarded.onClose() else checkNotNull(session).onClose()

                else -> error(op)
            }
            true
        } catch (_: SshException) {
            false
        }
        runCurrent()
        observe(accepted, state(first), state(second), credit.remoteRemaining)
    }
    runCurrent()
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun History.streams(ops: List<String>) = runTest {
    val connection = channelConnection()
    val receipts = mutableMapOf<String, CompletableDeferred<Unit>>()
    var reading = ""
    coEvery { connection.sendWindowAdjust(any(), any()) } coAnswers {
        val receipt = CompletableDeferred<Unit>()
        check(receipts.put(reading, receipt) == null)
        checkNotNull(currentCoroutineContext()[DeferredIo]).add(receipt)
        effect("credit" + firstArg<Int>() + "x" + secondArg<Int>())
    }
    val channel = SessionChannel(connection, backgroundScope, 1, 7, 2, initialWindowSize = 4)
    val remaining = LocalChannelWindow::class.java.getDeclaredField("localRemaining").apply { isAccessible = true }
    val statuses = mutableMapOf<String, String>()
    fun held(stream: String) = receipts[stream]?.isCompleted == false
    for (op in ops) {
        val accepted = try {
            when (op) {
                "Fill" -> {
                    channel.onData(byteArrayOf(1, 2))
                    channel.onExtendedData(1, byteArrayOf(3, 4))
                }

                "Overflow" -> channel.onExtendedData(1, byteArrayOf(5))

                "Out", "Err" -> {
                    reading = op
                    val result = (if (op == "Out") channel.stdout else channel.stderr).tryReceive()
                    val bytes = result.getOrNull()
                    val value = when {
                        result.isClosed -> "Closed"
                        bytes.contentEquals(byteArrayOf(1, 2)) -> "Out"
                        bytes.contentEquals(byteArrayOf(3, 4)) -> "Err"
                        else -> error("No complete message for $op")
                    }
                    statuses[op] = value
                    if (bytes != null) effect("read$value")
                }

                "ReleaseOut", "ReleaseErr" -> receipts[op.removePrefix("Release")]?.complete(Unit)

                "Remote" -> channel.onClose()

                "PeerEof" -> channel.onEof()

                "Abort" -> channel.close()

                else -> error(op)
            }
            true
        } catch (_: SshException) {
            false
        }
        runCurrent()
        observe(
            accepted,
            statuses["Out"] ?: "Unread",
            statuses["Err"] ?: "Unread",
            remaining.getLong(window(channel)),
            held("Out"),
            held("Err"),
            channel.isOpen,
        )
    }
    receipts.values.forEach { it.complete(Unit) }
    runCurrent()
}
