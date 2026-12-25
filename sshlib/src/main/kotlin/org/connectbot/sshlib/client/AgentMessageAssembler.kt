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

import io.kaitai.struct.ByteBufferKaitaiStream
import io.kaitai.struct.KaitaiStream
import org.connectbot.sshlib.protocol.SshAgentFrameHeader

/**
 * Reassembles agent messages from the data of an agent channel.
 *
 * The agent protocol is a byte stream, and CHANNEL_DATA boundaries mean nothing in it.
 * OpenSSH clients write the length and the body of a request separately, so the server
 * may forward one request in several packets.
 *
 * Not thread-safe. It belongs to the worker of a single channel.
 */
internal class AgentMessageAssembler {
    private var buffered = ByteArray(0)

    /**
     * Add [data] and return all messages that are complete now, each with its length prefix.
     *
     * Behind an invalid length there is no way to find the next message. Everything buffered is
     * returned as it is then, so the handler can reject it.
     */
    fun append(data: ByteArray): List<ByteArray> {
        buffered += data
        val messages = mutableListOf<ByteArray>()
        while (buffered.size >= LENGTH_SIZE) {
            val size = messageSize() ?: buffered.size
            if (buffered.size < size) break
            messages += buffered.copyOf(size)
            buffered = buffered.copyOfRange(size, buffered.size)
        }
        return messages
    }

    /** Size of the first buffered message including its length prefix, or null if the length is invalid. */
    private fun messageSize(): Int? {
        val header = SshAgentFrameHeader(ByteBufferKaitaiStream(buffered.copyOf(LENGTH_SIZE)))
        return try {
            header._read()
            LENGTH_SIZE + header.length().toInt()
        } catch (_: KaitaiStream.ValidationFailedError) {
            null
        }
    }

    private companion object {
        const val LENGTH_SIZE = 4
    }
}
