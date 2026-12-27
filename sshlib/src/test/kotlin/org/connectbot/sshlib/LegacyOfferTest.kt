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

package org.connectbot.sshlib

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LegacyOfferTest {
    private val group1 = "diffie-hellman-group1-sha1"
    private val group14 = "diffie-hellman-group14-sha1"

    private fun offer(
        kex: List<String> = listOf(group1),
        ciphers: List<List<String>> = List(2) { listOf("aes128-ctr") },
        macs: List<List<String>> = List(2) { listOf("hmac-sha2-256-etm@openssh.com") },
    ) = ProposalMismatch("failure", AlgorithmCategory.KEX, kex, kex, listOf("ssh-ed25519"), ciphers, macs, true).analyze()

    @Test
    fun minimumOnlyForFixedGroup() {
        assertEquals(1024, offer()?.minimumDhBits)
        val preferred = checkNotNull(offer(listOf(group1, group14)))
        assertNull(preferred.minimumDhBits)
        assertEquals(mapOf(AlgorithmCategory.KEX to listOf(group14)), preferred.additions)
        assertNull(offer(listOf("unsupported")))
    }

    @Test
    fun sharedFallbackAndDirectionalMac() {
        val first = listOf("aes128-cbc", "aes256-cbc")
        val second = listOf("aes256-cbc")
        val shared = checkNotNull(offer(ciphers = listOf(first, second)))
        assertEquals(second, shared.additions[AlgorithmCategory.CIPHER])
        val asymmetric = checkNotNull(
            offer(
                ciphers = listOf(listOf("aes128-gcm@openssh.com"), second),
                macs = listOf(emptyList(), listOf("hmac-sha2-256")),
            ),
        )
        assertEquals(listOf("hmac-sha2-256"), asymmetric.additions[AlgorithmCategory.MAC])
        assertEquals(emptyMap<AlgorithmCategory, List<String>>(), offer(ciphers = listOf(first, emptyList()))?.additions)
    }
}
