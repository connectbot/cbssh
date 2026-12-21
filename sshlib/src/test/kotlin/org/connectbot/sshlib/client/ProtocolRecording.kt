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

import org.connectbot.sshlib.transport.SshProtocolTraceSink
import java.nio.file.Files
import java.nio.file.Path
import java.util.IdentityHashMap

/** Installed only by the dedicated trace test task on a single test dispatcher. */
internal class ProtocolRecording private constructor(private val file: Path) : SshProtocolTraceSink {
    private val requests = IdentityHashMap<Any, Int>()
    private val events = mutableListOf<String>()
    private var next = 0

    override fun nextId() = ++next
    override fun requestId(token: Any) = requests.getOrPut(token) { nextId() }
    override fun record(kind: String, id: Int, value: Int) {
        events.add("$kind $id $value")
    }

    fun finish() {
        Files.createDirectories(file.parent)
        Files.write(file, events + "End 0 0")
    }

    companion object {
        fun start(name: String?): ProtocolRecording? {
            val dir = System.getProperty("ssh.trace.dir") ?: return null
            return name?.let { ProtocolRecording(Path.of(dir, "$it.trace")) }
        }
    }
}
