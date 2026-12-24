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

import kotlinx.coroutines.runBlocking
import org.connectbot.sshlib.protocol.SshMsgChannelData
import org.connectbot.sshlib.protocol.SshMsgIgnore
import org.connectbot.sshlib.protocol.createByteString
import org.connectbot.sshlib.protocol.toByteArray
import org.connectbot.sshlib.transport.ByteArrayTransport
import org.connectbot.sshlib.transport.PacketIO
import org.connectbot.sshlib.transport.PacketIOTest
import org.connectbot.sshlib.transport.SshProtocolTraceSink
import org.connectbot.sshlib.transport.Transport
import org.connectbot.sshlib.transport.TransportException
import java.nio.ByteBuffer

internal fun PacketIO.counter(name: String): Long = PacketIO::class.java.getDeclaredField(name + "SequenceNumber").apply { isAccessible = true }.getLong(this)

internal fun History.banner(ops: List<String>) = runBlocking {
    val prefix = "SSH-2.0-T"
    val op = ops.single()
    val line = when (op) {
        "LF" -> "$prefix\n"
        "CRLF" -> "$prefix\r\n"
        "Repeated" -> "$prefix\r\r\n"
        "Legacy" -> "SSH-1.99-T\r\n"
        "Limit" -> prefix.padEnd(253, 'x') + "\r\n"
        "Over" -> prefix.padEnd(254, 'x') + "\r\n"
        "Nul" -> "$prefix\u0000\n"
        "Stray" -> "$prefix\rX\n"
        "Truncated" -> prefix
        "Prefix" -> "BAD-2.0-T\n"
        else -> error(op)
    }
    val following = if (op == "Truncated") byteArrayOf() else byteArrayOf(0, 0, 0, 12)
    val transport = ByteArrayTransport(line.encodeToByteArray() + following)
    val version = try {
        PacketIO(transport).readBanner().protoVersion()
    } catch (_: TransportException) {
        null
    }
    val remaining = transport.bytesRemaining
    if (version != null) {
        check(version == line.removePrefix("SSH-").removeSuffix("\n"))
        effect("version" + version.length)
        effect("next" + transport.read(following.size).toHexString())
    }
    observe(version != null, remaining)
}

private fun History.ingress(): SshProtocolTraceSink = object : SshProtocolTraceSink {
    private var next = 0
    override fun nextId() = ++next
    override fun requestId(token: Any) = error("Unexpected request")
    override fun record(kind: String, id: Int, value: Int) {
        effect("$kind$id.$value")
    }
}

/** Track read sizes as well as the outcome. Refusing after an unbounded read is too late. */
internal fun History.length(ops: List<String>) = runBlocking {
    val op = ops.single()
    val ignore = SshMsgIgnore().apply {
        setData(createByteString(ByteArray(34990)))
        _check()
    }
    val length = when (op) {
        "Below" -> 5
        "Negative" -> -1
        "Limit" -> 35000
        "Above" -> 35001
        "Truncated" -> 12
        else -> 6
    }
    val wire = ByteBuffer.allocate(35004).putInt(length)
    when (op) {
        "Min" -> wire.put(4).put(21).putInt(0)
        "Limit" -> wire.put(4).put(2).put(ignore.toByteArray()).putInt(0)
        "NoPayload" -> wire.put(5).put(21).putInt(0)
        "Padding" -> wire.put(3).put(21).putInt(0)
        "Truncated" -> wire.put(4).put(21)
    }
    val source = ByteArrayTransport(wire.array().copyOf(wire.position()))
    val transport = object : Transport by source {
        override suspend fun read(count: Int): ByteArray {
            effect("read$count")
            return source.read(count)
        }
    }
    val reader = PacketIO(transport).apply { trace = ingress() }
    val result = try {
        reader.readPacketWithSequence().messageNumber
    } catch (_: TransportException) {
        -1
    }
    observe(result != -1, reader.counter("receive"), source.bytesRemaining)
}

internal fun History.protection(ops: List<String>) = runBlocking {
    val mode = ops.first().lowercase()
    val fixture = PacketIOTest()
    val source = ByteArrayTransport()
    val reader = PacketIO(source, decodeChannelData = true).apply {
        fixture.protect(this, mode)
        trace = ingress()
    }
    val target = ByteArrayTransport()
    val writer = PacketIO(target).apply { fixture.protect(this, mode) }
    val data = SshMsgChannelData().apply {
        setRecipientChannel(7)
        setData(createByteString(byteArrayOf(7, 8)))
        _check()
    }.toByteArray()
    var offset = 0
    for ((i, op) in ops.withIndex()) {
        var ok = true
        if (i > 0) {
            writer.writePacket(94, if (op == "BadField") data.dropLast(1).toByteArray() else data)
            val written = target.getWrittenData()
            val packet = written.copyOfRange(offset, written.size)
            offset = written.size
            if (op == "BadTag") packet[packet.lastIndex] = (packet.last().toInt() xor 1).toByte()
            source.appendInputData(if (op == "Truncated") packet.dropLast(1).toByteArray() else packet)
            try {
                val received = reader.readPacketWithSequence()
                val channel = received.payload.channelData()
                effect("data" + received.sequenceNumber + "." + channel.recipientChannel() + "." + channel.data().data().toHexString())
            } catch (_: TransportException) {
                ok = false
            }
        }
        observe(ok, writer.counter("send"), reader.counter("receive"))
    }
}
