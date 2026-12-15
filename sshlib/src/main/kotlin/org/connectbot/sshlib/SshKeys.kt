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

import org.connectbot.sshlib.crypto.OpenSshKeyWriter
import org.connectbot.sshlib.crypto.PemKeyWriter
import org.connectbot.sshlib.crypto.PrivateKeyReader
import org.connectbot.sshlib.crypto.ed25519.Ed25519Provider
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.ProviderException
import java.security.Security
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * Key management utilities for SSH private keys.
 *
 * Provides decoding/encoding of private keys in PEM, PKCS#8, and OpenSSH formats,
 * and Ed25519 JCA provider registration for platforms that lack native support.
 */
object SshKeys {

    /**
     * Decode a private key from PEM, PKCS#8, or OpenSSH format.
     *
     * Supports RSA, ECDSA (nistp256/384/521), and Ed25519 keys in:
     * - OpenSSH format (`BEGIN OPENSSH PRIVATE KEY`)
     * - PEM/PKCS#1 RSA (`BEGIN RSA PRIVATE KEY`)
     * - PEM/SEC1 EC (`BEGIN EC PRIVATE KEY`)
     * - PKCS#8 (`BEGIN PRIVATE KEY`)
     * - ML-DSA-44/Ed25519 and ML-DSA-87/P-384 composite keys in OpenSSH or PKCS#8 format
     * - Pure ML-DSA keys in PKCS#8 format
     *
     * ML-DSA requires a capable installed provider. PKCS#8 must include the public
     * key (RFC 5958), or be followed by a matching `BEGIN PUBLIC KEY` PEM block.
     *
     * @param pem Private key contents as a string
     * @param password Passphrase for encrypted keys, or null if unencrypted
     * @return JCA [KeyPair] containing both public and private keys
     * @throws SshException if the key format is unrecognized or decryption fails
     */
    fun decodePemPrivateKey(pem: String, password: String? = null): KeyPair = PrivateKeyReader.read(pem, password).jcaKeyPair

    /**
     * Encode a [KeyPair] to PEM format.
     *
     * - RSA keys are encoded as PKCS#1 (`BEGIN RSA PRIVATE KEY`)
     * - EC keys are encoded as SEC1 (`BEGIN EC PRIVATE KEY`)
     * - Ed25519 keys are encoded as PKCS#8 (`BEGIN PRIVATE KEY`)
     * - ML-DSA and composite keys use PKCS#8 with an embedded public key (RFC 5958)
     *
     * @param keyPair JCA key pair to encode
     * @param password Optional passphrase to encrypt the key. RSA and EC use legacy
     *   PEM AES-256-CBC encryption; Ed25519 and ML-DSA use PBES2 encrypted PKCS#8.
     * @return PEM-encoded private key string
     * @throws SshException if the key type is unsupported
     */
    fun encodePemPrivateKey(keyPair: KeyPair, password: String? = null): String = PemKeyWriter.write(keyPair, password)

    /**
     * Encode a [KeyPair] to OpenSSH format (`BEGIN OPENSSH PRIVATE KEY`).
     * Composite keys require exportable private components. Pure ML-DSA has no
     * defined OpenSSH private-key layout; use [encodePemPrivateKey] instead.
     *
     * @param keyPair JCA key pair to encode
     * @param password Optional passphrase to encrypt the key (AES-256-CTR with bcrypt KDF)
     * @return OpenSSH-formatted private key string
     * @throws SshException if the key type is unsupported
     */
    fun encodeOpenSshPrivateKey(keyPair: KeyPair, password: String? = null): String = OpenSshKeyWriter.write(keyPair, password)

    /**
     * Enable software Ed25519 key generation and decoding for callers using JCA directly.
     * If the installed providers cannot round-trip exportable keys, this registers
     * sshlib's provider at highest priority for the process. SSH operations do not
     * require this opt-in. Call once after installing other providers, off the UI thread.
     */
    fun ensureEd25519Support() {
        if (Security.getProvider(Ed25519Provider.NAME) != null || supportsSoftwareEd25519()) return
        Security.insertProviderAt(Ed25519Provider(), 1)
    }

    // AndroidKeyStore may advertise both services but only accept keystore-backed keys.
    private fun supportsSoftwareEd25519(): Boolean {
        val algorithm = Ed25519Provider.KEY_ALGORITHM
        return try {
            val generator = KeyPairGenerator.getInstance(algorithm)
            generator.initialize(255)
            val pair = generator.generateKeyPair()
            val factory = KeyFactory.getInstance(algorithm)
            factory.generatePublic(X509EncodedKeySpec(pair.public.encoded ?: return false))
            factory.generatePrivate(PKCS8EncodedKeySpec(pair.private.encoded ?: return false))
            true
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: ProviderException) {
            false
        }
    }
}
