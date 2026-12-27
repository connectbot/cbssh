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

import org.connectbot.sshlib.crypto.CipherEntry

/** Local compatibility options for an unauthenticated server proposal. Empty additions mean manual review only. */
class LegacyOffer internal constructor(
    val category: AlgorithmCategory,
    val additions: Map<AlgorithmCategory, List<String>> = emptyMap(),
    val minimumDhBits: Int? = null,
)

internal class ProposalMismatch(
    message: String,
    val category: AlgorithmCategory,
    val failed: List<String>,
    val kex: List<String>,
    val hostKeys: List<String>,
    val ciphers: List<List<String>>,
    val macs: List<List<String>>,
    val compressionMatches: Boolean,
) : SshException(message) {
    fun analyze(): LegacyOffer? {
        val defaults = SshCryptoPolicy.resolve()
        val legacy = SshCryptoPolicy.resolve(CryptoPolicyPreset.LEGACY)
        fun extra(kind: AlgorithmCategory) = legacy.algorithms.getValue(kind) - defaults.algorithms.getValue(kind).toSet()
        if (extra(category).none { it in failed }) return null

        val manual = LegacyOffer(category)
        if (!compressionMatches) return manual
        val additions = mutableMapOf<AlgorithmCategory, List<String>>()

        // A single client list serves both directions. Prefer one shared fallback to two distinct ones.
        fun cover(kind: AlgorithmCategory, offers: List<List<String>>): Boolean {
            val missing = offers.filter { names -> defaults.algorithms.getValue(kind).none { it in names } }
            if (missing.isEmpty()) return true
            val candidates = extra(kind)
            val shared = candidates.firstOrNull { name -> missing.all { name in it } }
            additions[kind] = if (shared != null) {
                listOf(shared)
            } else {
                val required = missing.map { names -> candidates.firstOrNull { it in names } ?: return false }
                candidates.filter { it in required }
            }
            return true
        }

        if (!cover(AlgorithmCategory.KEX, listOf(kex)) ||
            !cover(AlgorithmCategory.HOST_KEY, listOf(hostKeys)) ||
            !cover(AlgorithmCategory.CIPHER, ciphers)
        ) {
            return manual
        }

        val cipherOrder = defaults.algorithms.getValue(AlgorithmCategory.CIPHER) + additions[AlgorithmCategory.CIPHER].orEmpty()
        val requiredMacs = macs.filterIndexed { index, _ ->
            val cipher = cipherOrder.first { it in ciphers[index] }
            CipherEntry.fromSshName(cipher)?.isAead != true
        }
        if (!cover(AlgorithmCategory.MAC, requiredMacs) || additions.isEmpty()) return manual
        val minimum = additions[AlgorithmCategory.KEX]?.single()?.let { SshCryptoPolicy.fixedDhBits(it) }
            ?.takeIf { it < defaults.minimumDhBits }
        val resolved = SshCryptoPolicy.resolve(
            overrides = additions.mapValues { (_, names) -> names.joinToString(",") { "+$it" } },
            minimumDhBits = minimum,
        )
        if (resolved.warnings.isNotEmpty()) return manual
        return LegacyOffer(category, additions, minimum)
    }
}
