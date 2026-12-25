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

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer

class AgentMessageAssemblerTest {
    private val assembler = AgentMessageAssembler()
    private val identities = buildAgentMessage(11, ByteArray(0))
    private val sign = buildAgentMessage(13, ByteArray(300) { it.toByte() })

    private fun assertMessages(expected: List<ByteArray>, actual: List<ByteArray>) {
        assertEquals(expected.size, actual.size)
        expected.zip(actual).forEach { (one, other) -> assertArrayEquals(one, other) }
    }

    @Test
    fun `complete message is returned at once`() = assertMessages(listOf(sign), assembler.append(sign))

    @Test
    fun `message may be split anywhere`() {
        for (at in 1 until sign.size) {
            assertTrue(assembler.append(sign.copyOf(at)).isEmpty())
            assertMessages(listOf(sign), assembler.append(sign.copyOfRange(at, sign.size)))
        }
    }

    @Test
    fun `message may arrive byte by byte`() {
        val messages = (identities + sign).flatMap { assembler.append(byteArrayOf(it)) }
        assertMessages(listOf(identities, sign), messages)
    }

    @Test
    fun `several messages and the beginning of another one`() {
        assertMessages(listOf(identities, sign), assembler.append(identities + sign + identities.copyOf(3)))
        assertMessages(listOf(identities), assembler.append(identities.copyOfRange(3, identities.size)))
    }

    @Test
    fun `largest message is accepted`() {
        val largest = buildAgentMessage(13, ByteArray(256 * 1024 - 1))
        assertMessages(listOf(largest), assembler.append(largest))
    }

    @Test
    fun `invalid length is passed on instead of waiting for the rest`() {
        for (length in listOf(0, 256 * 1024 + 1, -1)) {
            val invalid = ByteBuffer.allocate(6).putInt(length).put(11).put(1).array()
            assertMessages(listOf(invalid), assembler.append(invalid))
            // The next request starts anew.
            assertMessages(listOf(identities), assembler.append(identities))
        }
    }
}
