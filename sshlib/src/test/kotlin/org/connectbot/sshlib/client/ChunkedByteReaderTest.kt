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

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ChunkedByteReaderTest {
    private val data = ByteArray(40) { it.toByte() }

    private var received = 0

    private fun readerOf(vararg chunks: ByteArray): ChunkedByteReader {
        val left = ArrayDeque(chunks.toList())
        return ChunkedByteReader { left.removeFirstOrNull()?.let { ByteBuffer.wrap(it).also { received++ } } }
    }

    private suspend fun ChunkedByteReader.read(count: Int): ByteArray? = readExact(count)?.toByteArray()

    @Test
    fun `ranges are read independently of the chunk boundaries`() = runTest {
        for (size in 1..data.size) {
            val reader = readerOf(*data.asList().chunked(size) { it.toByteArray() }.toTypedArray())
            assertContentEquals(data.copyOfRange(0, 4), reader.read(4))
            assertContentEquals(data.copyOfRange(4, 34), reader.read(30))
            assertContentEquals(data.copyOfRange(34, 40), reader.read(6))
            assertNull(reader.read(1))
        }
    }

    @Test
    fun `another chunk is only requested when the previous ones are consumed`() = runTest {
        val reader = readerOf(data.copyOf(10), data.copyOf(5))
        reader.readExact(4)
        reader.readExact(6)
        assertEquals(1, received)
        reader.readExact(1)
        assertEquals(2, received)
    }

    @Test
    fun `range within a chunk is a bounded view and a spanning one is a copy`() = runTest {
        val first = data.copyOf(10)
        val second = data.copyOfRange(10, 20)
        val reader = readerOf(first, second)
        val view = reader.readExact(4)!!
        val copy = reader.readExact(8)!!
        first.fill(77)
        second.fill(77)
        for (buffer in listOf(view, copy)) {
            assertTrue(buffer.isReadOnly)
            assertEquals(buffer.remaining(), buffer.capacity())
        }
        assertContentEquals(ByteArray(4) { 77 }, view.toByteArray())
        assertContentEquals(data.copyOfRange(4, 12), copy.toByteArray())
    }

    @Test
    fun `empty chunks are skipped`() = runTest {
        val reader = readerOf(byteArrayOf(), data.copyOf(2), byteArrayOf(), data.copyOfRange(2, 4))
        assertContentEquals(data.copyOf(4), reader.read(4))
    }

    @Test
    fun `stream that ends within a range has no more ranges`() = runTest {
        val reader = readerOf(data.copyOf(3))
        assertNull(reader.readExact(4))
        assertNull(reader.readExact(1))
    }

    @Test
    fun `rest of the current chunk is read without requesting another one`() = runTest {
        val reader = readerOf(data.copyOf(10), data.copyOfRange(10, 20))
        assertEquals(0, reader.readBuffered().remaining())
        assertEquals(0, received)
        reader.readExact(4)
        assertContentEquals(data.copyOfRange(4, 10), reader.readBuffered().toByteArray())
        assertEquals(0, reader.readBuffered().remaining())
        assertEquals(1, received)
        assertContentEquals(data.copyOfRange(10, 20), reader.read(10))
    }
}
