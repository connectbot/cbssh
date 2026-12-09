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

@file:Suppress("DEPRECATION", "removal")

package org.connectbot.sshlib.crypto.ed25519

import java.security.AccessController
import java.security.InvalidParameterException
import java.security.PrivilegedAction
import java.security.Provider

// Android only has the Provider(String, double, String) constructor.
internal class Ed25519Provider : Provider(NAME, 1.0, "ConnectBot Ed25519 JCA Provider") {
    init {
        AccessController.doPrivileged(
            PrivilegedAction {
                setup()
                null
            },
        )
    }

    private fun setup() {
        putService(Ed25519Service(this, "KeyFactory", Ed25519KeyFactory::class.java.name, ::Ed25519KeyFactory))
        putService(Ed25519Service(this, "KeyPairGenerator", Ed25519KeyPairGenerator::class.java.name, ::Ed25519KeyPairGenerator))
    }

    private class Ed25519Service(
        provider: Ed25519Provider,
        type: String,
        className: String,
        private val create: () -> Any,
    ) : Service(provider, type, KEY_ALGORITHM, className, ALIASES, emptyMap()) {
        override fun newInstance(constructorParameter: Any?): Any {
            if (constructorParameter != null) {
                throw InvalidParameterException("$type does not accept a constructor parameter")
            }
            return create()
        }
    }

    companion object {
        const val NAME = "ConnectBot Ed25519 Provider"
        const val KEY_ALGORITHM = "Ed25519"
        private val ALIASES = listOf("1.3.101.112", "EdDSA", "OID.1.3.101.112")
    }
}
