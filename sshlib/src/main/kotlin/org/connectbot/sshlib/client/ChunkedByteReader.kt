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

import java.nio.ByteBuffer

/**
 * Reads exact byte counts from a stream that arrives in chunks of arbitrary size.
 *
 * SSH channel data has no message boundaries, so a chunk may end anywhere in a message and may
 * also contain several of them. A range within one chunk is returned as a view of it. Only a range
 * that spans chunks is copied, and every byte at most once.
 *
 * Not thread-safe. If [nextChunk] throws or a read is cancelled, the position in the stream is lost.
 *
 * @param nextChunk suspends until there is another chunk, or returns null at the end of the stream.
 *   It is only called when all previous chunks are consumed. The reader keeps the chunk, so nobody
 *   may modify it afterwards.
 */
internal class ChunkedByteReader(private val nextChunk: suspend () -> ByteBuffer?) {
    private var buffered = ByteBuffer.allocate(0).asReadOnlyBuffer()

    /** Read exactly [count] bytes as a read-only buffer, or return null if the stream ends before that. */
    suspend fun readExact(count: Int): ByteBuffer? {
        val chunk = fill() ?: return null
        if (chunk.remaining() >= count) return take(count)
        val result = ByteBuffer.allocate(count)
        while (result.hasRemaining()) {
            val input = fill() ?: return null
            result.put(take(minOf(input.remaining(), result.remaining())))
        }
        result.flip()
        return result.asReadOnlyBuffer()
    }

    /** Read what is left of the current chunk without waiting for another one. */
    fun readBuffered(): ByteBuffer = take(buffered.remaining())

    private suspend fun fill(): ByteBuffer? {
        while (!buffered.hasRemaining()) buffered = nextChunk() ?: return null
        return buffered
    }

    private fun take(count: Int): ByteBuffer {
        val view = buffered.slice()
        view.limit(count)
        buffered.position(buffered.position() + count)
        return view.slice().asReadOnlyBuffer()
    }
}
