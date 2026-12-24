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

import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ContinuationSchedulesTest {
    @Test
    fun `a truncated schedule fails even with an empty runnable set`() {
        var cleaned = false
        val failure = assertFailsWith<IllegalStateException> {
            runChoices { scheduler ->
                launch(scheduler + CoroutineName("Blocked"), start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        cleaned = true
                    }
                }
            }
        }
        assertEquals("A suspended coroutine outlived its schedule", failure.message)
        assertTrue(cleaned)
    }

    @Test
    fun `a forgotten runnable fails before cleanup can execute it`() {
        var ran = false
        val failure = assertFailsWith<IllegalStateException> {
            runChoices { scheduler ->
                launch(scheduler + CoroutineName("Ready")) { ran = true }
            }
        }
        assertEquals("Unscheduled continuations [Ready]", failure.message)
        assertFalse(ran)
    }
}
