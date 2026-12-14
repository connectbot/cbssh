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

import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.Logger

internal fun CoroutineScope.acceptForwardedConnections(
    serverSocket: ServerSocket,
    logger: Logger,
    handleConnection: suspend (Socket) -> Unit,
): Job = launch {
    while (isActive) {
        val socket = try {
            serverSocket.accept()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.debug("Accept loop ended", failure)
            break
        }

        // SSH may disconnect between accept and channel open. Contain failures
        // in the child so one socket cannot cancel the listener and its siblings.
        launch {
            try {
                handleConnection(socket)
            } catch (cancelled: CancellationException) {
                socket.close()
                throw cancelled
            } catch (failure: Exception) {
                socket.close()
                logger.debug("Failed to set up forwarded connection", failure)
            }
        }
    }
}
