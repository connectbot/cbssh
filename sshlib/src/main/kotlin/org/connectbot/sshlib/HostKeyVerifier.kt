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

package org.connectbot.sshlib

import org.connectbot.sshlib.crypto.Base64Compat
import org.connectbot.sshlib.crypto.isCertificateAlgorithm
import java.io.File

/**
 * Verifies the identity of a server by checking its host key.
 *
 * Implementations of this interface determine whether a server's host key
 * is trusted. This is typically done by consulting a `known_hosts` database.
 */
interface HostKeyVerifier {
    /**
     * Verify the server's host key.
     *
     * @param key The server's public key.
     * @return true if the key is trusted, false otherwise.
     */
    suspend fun verify(key: PublicKey): Boolean

    /**
     * Persist the supported keys advertised by an authenticated server after every
     * requested proof of private-key possession has been verified. Runs outside
     * packet routing. Read-only verifiers may keep the default implementation.
     */
    suspend fun addKeys(keys: List<PublicKey>) {
        // Optional persistence hook; read-only verifiers have nothing to store.
    }

    /**
     * Retire the authenticated key when omitted from the advertisement, after
     * [addKeys] returns successfully. Other stored keys are not enumerated or removed.
     */
    suspend fun removeKeys(keys: List<PublicKey>) {
        // Optional persistence hook; read-only verifiers have nothing to remove.
    }
}

/**
 * A generic public key representation.
 *
 * @param type The key type (e.g., "ssh-rsa", "ecdsa-sha2-nistp256").
 * @param encoded The raw key data (wire format).
 */
data class PublicKey(
    val type: String,
    val encoded: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as PublicKey
        if (type != other.type) return false
        if (!encoded.contentEquals(other.encoded)) return false
        return true
    }

    override fun hashCode(): Int {
        var result = type.hashCode()
        result = 31 * result + encoded.contentHashCode()
        return result
    }
}

/**
 * A host key verifier that reads from an OpenSSH-style `known_hosts` file.
 *
 * Currently supports:
 * - Plain hostnames (no hashed hosts yet)
 * - Wildcards (* and ?) in hostnames
 * - Multiple keys per host
 * - Certificate authorities (`@cert-authority`) and revoked keys (`@revoked`)
 * - Negated hostname patterns and optional KRL revocation snapshots
 *
 * @param file The `known_hosts` file to read.
 */
class KnownHostsVerifier(
    private val file: File,
    private val hostname: String,
    private val port: Int = 22,
) : HostKeyVerifier {

    private val hostAlias: String = if (port == 22) hostname else "[$hostname]:$port"

    private val entries: List<Entry> by lazy {
        if (!file.exists()) return@lazy emptyList()
        file.readLines().mapNotNull { parseLine(it) }
    }

    private var revocations: SshKeyRevocationList? = null

    /** Use an application-loaded KRL snapshot in addition to known_hosts revocations. */
    constructor(file: File, hostname: String, port: Int, revocations: SshKeyRevocationList) : this(file, hostname, port) {
        this.revocations = revocations
    }

    constructor(file: File, hostname: String, revocations: SshKeyRevocationList) : this(file, hostname, 22, revocations)

    override suspend fun verify(key: PublicKey): Boolean = try {
        val matching = entries.filter { matchesHostPatterns(it.hosts, hostAlias) }
        val certificate = if (key.type.isCertificateAlgorithm()) SshCertificate.decode(key.encoded) else null
        val revokedKeys = matching.filter { it.marker == "@revoked" }.map { it.key }
        if (revocations?.isRevoked(key) == true || key in revokedKeys ||
            (certificate != null && (certificate.publicKey in revokedKeys || certificate.signatureKey in revokedKeys))
        ) {
            false
        } else if (certificate != null) {
            val authorities = matching.filter { it.marker == "@cert-authority" }.map { it.key }
            // An explicitly pinned certificate still receives the same validity checks.
            val trusted = if (matching.any { it.marker == null && it.key == key }) authorities + certificate.signatureKey else authorities
            verifyHostCertificate(key, hostname, trusted, revocations)
        } else {
            matching.any { it.marker == null && it.key == key }
        }
    } catch (_: Exception) {
        false
    }

    private fun parseLine(line: String): Entry? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return null

        val fields = trimmed.split(Regex("\\s+"))
        val marker = fields.first().takeIf { it.startsWith("@") }
        if (marker != null && marker !in setOf("@cert-authority", "@revoked")) return null
        val parts = if (marker == null) fields else fields.drop(1)
        if (parts.size < 3) return null

        // Format: hostnames algorithm key [comment]
        val hosts = parts[0].split(",")
        val algorithm = parts[1]
        val keyData = try {
            Base64Compat.decode(parts[2])
        } catch (e: IllegalArgumentException) {
            return null
        }

        return Entry(hosts, PublicKey(algorithm, keyData), marker)
    }

    private data class Entry(
        val hosts: List<String>,
        val key: PublicKey,
        val marker: String?,
    )
}
