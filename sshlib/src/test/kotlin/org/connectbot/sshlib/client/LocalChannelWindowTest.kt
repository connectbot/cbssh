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

import org.connectbot.sshlib.SshException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.test.assertFailsWith

class LocalChannelWindowTest {

    @Test
    fun `batched credit stays unavailable to the peer until advertised`() {
        val window = LocalChannelWindow(initialSize = 1024, adjustmentThreshold = 512)
        window.consumeLocal(1024)
        assertEquals(0, window.releaseLocal(256))
        assertFailsWith<SshException> { window.consumeLocal(1) }
        assertEquals(512, window.releaseLocal(256))
        window.consumeLocal(512)
        assertEquals(512, window.releaseLocal(512))
        assertEquals(512, window.releaseLocal(512))
        assertFailsWith<SshException> { window.releaseLocal(1) }
    }

    @Test
    fun `consumeLocal rejects data exceeding window`() {
        val w = LocalChannelWindow(initialSize = 1024)
        assertFailsWith<SshException> { w.consumeLocal(1025) }
    }

    @Test
    fun `consumeLocal accepts data exactly filling window`() {
        val w = LocalChannelWindow(initialSize = 1024)
        w.consumeLocal(1024)
        assertFailsWith<SshException> { w.consumeLocal(1) }
    }

    @Test
    fun `releaseLocal restores consumed capacity`() {
        val w = LocalChannelWindow(initialSize = 1024)
        w.consumeLocal(600)
        assertEquals(600, w.releaseLocal(600))
        w.consumeLocal(1024)
    }

    @Test
    fun `window arithmetic rejects invalid signed inputs without changing credit`() {
        val window = LocalChannelWindow(Int.MAX_VALUE, remoteInitial = 1L, adjustmentThreshold = Int.MAX_VALUE)
        for (amount in listOf(Long.MIN_VALUE, -1L, 0L, 0xffff_ffffL, Long.MAX_VALUE)) {
            assertFailsWith<SshException> { window.adjustRemote(amount) }
            assertEquals(1L, window.remoteRemaining)
        }
        for (size in listOf(Int.MIN_VALUE, -1, 2, Int.MAX_VALUE)) {
            assertFailsWith<SshException> { window.consumeRemote(size) }
            assertEquals(1L, window.remoteRemaining)
        }
        window.consumeLocal(Int.MAX_VALUE)
        assertEquals(0, window.releaseLocal(Int.MAX_VALUE - 1))
        assertFailsWith<SshException> { window.releaseLocal(Int.MAX_VALUE) }
        assertEquals(Int.MAX_VALUE, window.releaseLocal(1))
        window.consumeLocal(Int.MAX_VALUE)
    }

    @Test
    fun `full unsigned credit spans more than one signed chunk`() {
        val window = LocalChannelWindow(1, 0xffff_ffffL)
        repeat(2) {
            assertEquals(Int.MAX_VALUE, window.sendChunkSize(Int.MAX_VALUE, Int.MAX_VALUE))
            window.consumeRemote(Int.MAX_VALUE)
        }
        assertEquals(1, window.sendChunkSize(Int.MAX_VALUE, Int.MAX_VALUE))
        window.consumeRemote(1)
        assertEquals(0, window.sendChunkSize(1, 1))
        window.adjustRemote(0xffff_ffffL)
        assertEquals(0xffff_ffffL, window.remoteRemaining)
    }

    @Test
    fun `adjustRemote rejects zero`() {
        val w = LocalChannelWindow(initialSize = 1024)
        assertFailsWith<SshException> { w.adjustRemote(0) }
    }

    @Test
    fun `adjustRemote rejects negative`() {
        val w = LocalChannelWindow(initialSize = 1024)
        assertFailsWith<SshException> { w.adjustRemote(-1) }
    }

    @Test
    fun `adjustRemote rejects overflow past uint32 max`() {
        val w = LocalChannelWindow(initialSize = 1024, remoteInitial = 64 * 1024L)
        val overflow = LocalChannelWindow.MAX_WINDOW_SIZE - 64 * 1024L + 1L
        assertFailsWith<SshException> { w.adjustRemote(overflow) }
    }

    @Test
    fun `adjustRemote accepts value reaching exactly uint32 max`() {
        val w = LocalChannelWindow(initialSize = 1024, remoteInitial = 64 * 1024L)
        val maxAdd = LocalChannelWindow.MAX_WINDOW_SIZE - 64 * 1024L
        w.adjustRemote(maxAdd)
        assertEquals(LocalChannelWindow.MAX_WINDOW_SIZE, w.remoteRemaining)
    }

    @Test
    fun `consumeRemote decrements remote window`() {
        val w = LocalChannelWindow(initialSize = 1024, remoteInitial = 1000L)
        w.consumeRemote(300)
        assertEquals(700L, w.remoteRemaining)
    }

    @Test
    fun `sendChunkSize handles uint32 remote window without overflow`() {
        val w = LocalChannelWindow(initialSize = 1024, remoteInitial = LocalChannelWindow.MAX_WINDOW_SIZE)

        assertEquals(32768, w.sendChunkSize(64 * 1024, 32768))
    }
}
