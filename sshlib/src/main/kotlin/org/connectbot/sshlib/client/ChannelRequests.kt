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

import kotlinx.coroutines.CompletableDeferred
import org.connectbot.sshlib.SessionExit

/** SSH channel numbers can be reused. A delayed command belongs to its original session. */
internal fun isCurrentSession(caller: SessionChannel, registered: SessionChannel): Boolean = registered === caller && registered.isOpen

/**
 * The request state machine for one established session. The protocol owner
 * and the writer run these non-suspending transitions on the same dispatcher.
 * KStateMachine controls the lifetime of the enclosing channel.
 *
 * RFC 4254 sections 4 and 5.4 give replies no request ID. Keep at most one
 * reply owed, even after cancellation. A no-reply send bypasses this slot.
 */
internal class ChannelRequests {
    private var pending: CompletableDeferred<Boolean>? = null
    private var issued = false
    private var starting = false
    private var started = false

    fun hasPending(): Boolean = pending != null

    /** Only this identity can survive a delay between arrival and dispatch. */
    fun issuedOwner(): CompletableDeferred<Boolean>? = if (issued) pending else null

    fun admit(type: String, reply: CompletableDeferred<Boolean>?): Boolean {
        val program = type == "exec" || type == "shell" || type == "subsystem"
        if (program && (started || reply == null)) return false
        if (reply != null) {
            if (pending != null) return false
            pending = reply
            starting = program
        }
        return true
    }

    /** Only the writer can advance a queued request to one the peer can answer. */
    fun writing() {
        if (pending != null) issued = true
    }

    fun reply(success: Boolean): CompletableDeferred<Boolean>? {
        if (!issued) return null
        val owner = pending ?: return null
        pending = null
        issued = false
        // Section 6.5 permits only one successful program start per channel.
        if (starting && success) started = true
        starting = false
        owner.complete(success)
        return owner
    }

    /** A rejected send, peer CLOSE or disconnect retires any outstanding reply. */
    fun abort(cause: Throwable) {
        val owner = pending
        pending = null
        issued = false
        starting = false
        owner?.completeExceptionally(cause)
    }
}

/**
 * A null return means silence. Only session channels have an exit sink, and
 * the first exit-status or exit-signal wins even for a no-reply request.
 */
internal fun answerChannelRequest(
    wantReply: Boolean,
    exit: CompletableDeferred<SessionExit?>?,
    report: SessionExit?,
): Boolean? {
    val handled = exit != null && report != null
    if (handled) exit.complete(report)
    return if (wantReply) handled else null
}
