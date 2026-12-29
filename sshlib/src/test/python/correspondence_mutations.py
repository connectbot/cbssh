"""Source-level, single-fault controls for bounded replay.

Only compile copies in the private build directory. A changed or ambiguous
anchor fails the check. The runner activates one fault per fresh fixture and
requires that the same compiled classes, with no fault active, match TLC.
"""
from pathlib import Path

from kotlin_refinement import replace

MAIN = Path("src/main/kotlin/org/connectbot/sshlib")


def mutants(expected):
    applied, files, originals = set(), {}, {}

    def change(source, name, before, after, count=1):
        if name in applied or after.count("@fault") != 1:
            raise ValueError(f"Invalid mutation {name}")
        applied.add(name)
        filename = Path(source).name
        if filename not in files:
            files[filename] = originals[filename] = (MAIN / source).read_text()
        if originals[filename].count(before) != count:
            raise ValueError(f"Stale Kotlin mutation anchor {name} in {source}")
        enabled = f'(System.getProperty("cbssh.mutation") == "{name}")'
        files[filename] = replace(files[filename], before, after.replace("@fault", enabled), count)

    source = "protocol/HostKeyUpdateStateMachine.kt"
    change(source, "no-advertisement",
           'it.event.begin()',
           'if (!@fault) it.event.begin()')

    source = "protocol/SshClientStateMachine.kt"
    change(source, "no-start-auth",
           'callbacks.startAuthentication()',
           'if (!@fault) callbacks.startAuthentication()')
    change(source, "no-activate",
           'callbacks.activateEncryption()\n                callbacks.sendClientExtInfo()',
           'if (!@fault) callbacks.activateEncryption()\n                callbacks.sendClientExtInfo()')
    change(source, "no-newkeys-reset",
           'callbacks.sendNewKeys(strictKexEnabled)',
           'callbacks.sendNewKeys(!@fault && strictKexEnabled)')
    change(source, "omit-early-marker",
           'receivedNonKexBeforeInitialKexInit = true',
           'receivedNonKexBeforeInitialKexInit = !@fault')
    change(source, "early-byte-rekey",
           'process(SshEvent.ByteLimitRekey)',
           'process(if (@fault) SshEvent.PeerRekey else SshEvent.ByteLimitRekey)')
    change(source, "early-timer-rekey",
           'process(SshEvent.TimerRekey)',
           'process(if (@fault) SshEvent.PeerRekey else SshEvent.TimerRekey)')
    change(source, "no-rekey-start",
           'callbacks.rekeyStarted()',
           'if (!@fault) callbacks.rekeyStarted()')
    change(source, "lost-auth-success",
           'callbacks.authenticationSuccess()',
           'if (!@fault) callbacks.authenticationSuccess()')
    change(source, "lost-global",
           'callbacks.sendGlobalRequest(it.event.payload, it.event.reply)',
           'if (!@fault) callbacks.sendGlobalRequest(it.event.payload, it.event.reply)')
    change(source, "wrong-recipient",
           'callbacks.receiveChannelSuccess(it.event.recipientChannel)',
           'callbacks.receiveChannelSuccess(if (@fault) 0 else it.event.recipientChannel)')

    source = "protocol/SshChannelStateMachine.kt"
    change(source, "no-eof-effect",
           'setOf(SshChannelEffect.SEND_EOF)',
           'if (@fault) emptySet() else setOf(SshChannelEffect.SEND_EOF)')

    source = "protocol/SftpStateMachine.kt"
    change(source, "sftp-wrong-kind",
           'SftpTransitionId.READ_DIR_READY,\n            admits = SftpPendingRequest.NAME,',
           'SftpTransitionId.READ_DIR_READY,\n            admits = if (@fault) SftpPendingRequest.READ else SftpPendingRequest.NAME,')
    change(source, "sftp-rejected-init",
           'sendInit() = process(SftpEvent.SendInit)',
           'sendInit() = !@fault && process(SftpEvent.SendInit)')

    source = "client/GlobalRequestStateMachine.kt"
    change(source, "global-registered",
           'if (received >= selected) return false',
           'if (received >= (if (@fault) pending.size else selected)) return false')
    change(source, "global-double-claim",
           'if (received >= ',
           'if ((!@fault || received == 0) && received >= ')
    change(source, "global-wrong-selection",
           'pending[selected] !== request',
           '(!@fault && pending[selected] !== request)')
    change(source, "swapped-global",
           'val request = pending.removeFirst()',
           'val request = if (@fault) pending.removeLast() else pending.removeFirst()')
    change(source, "lost-global-close",
           'pending.forEach { it.completeExceptionally(transition.event.cause) }',
           'if (!@fault) pending.forEach { it.completeExceptionally(transition.event.cause) }')
    change(source, "no-global-limit",
           'pending.size < 128',
           'pending.size < 128 || @fault')
    change(source, "global-as-failure",
           'request.complete(result)',
           'request.complete(if (@fault) null else result)')

    source = "client/PacketWriter.kt"
    change(source, "epoch-single-gate",
           'keyExchanges++',
           'if (!@fault || keyExchanges == 0) keyExchanges++')
    change(source, "writer-early-receipt",
           'active.forEach { it.before() }',
           'active.forEach { it.before(); if (@fault) it.completion.complete(Unit) }')
    change(source, "writer-permit",
           'completed.permits.release()',
           'if (!@fault) completed.permits.release()')
    change(source, "writer-lost-failure",
           'it.completion.completeExceptionally(cause)',
           'if (!@fault) it.completion.completeExceptionally(cause)')
    change(source, "writer-ungated",
           'eligible(keyExchanges, it.type)',
           '@fault || eligible(keyExchanges, it.type)')
    change(source, "starve-slow",
           'completed.completion.complete(Unit)',
           'if (!@fault || completed.type != 95) completed.completion.complete(Unit)')

    source = "client/ProtocolExecutor.kt"
    change(source, "owner-undelivered",
           'command.result.completeExceptionally(closed ?:',
           'if (!@fault) command.result.completeExceptionally(closed ?:')
    change(source, "owner-buffered",
           'commands.cancel()',
           'if (!@fault) commands.cancel()')

    source = "client/SshChannelRegistry.kt"
    change(source, "stale-unregister",
           'if (!ownsChannel(removed, channel))',
           'if (!@fault && !ownsChannel(removed, channel))')

    source = "client/sftp/SftpDispatcher.kt"
    change(source, "sftp-misroute",
           'val requestId = header.requestId().toInt()',
           'val requestId = header.requestId().toInt().let { if (@fault) 3 - it else it }')
    change(source, "sftp-stale",
           'header.requestId().toInt()',
           'header.requestId().toInt().let { if (@fault && it == 7) 2 else it }')
    change(source, "sftp-leak",
           'if (slot.serial > 0) pending.remove(slot.id, slot)',
           'if (slot.serial > 0 && !@fault) pending.remove(slot.id, slot)')
    change(source, "sftp-no-timeout",
           'if (timeoutMs == 0L)',
           'if (@fault || timeoutMs == 0L)')
    change(source, "sftp-drop-failure",
           'pending.values.forEach { it.response.completeExceptionally(cause) }',
           'if (!@fault) pending.values.forEach { it.response.completeExceptionally(cause) }')
    change(source, "sftp-wrong-read",
           'SSH_FXP_READ -> stateMachine.readFile(slot, register)',
           'SSH_FXP_READ -> if (@fault) stateMachine.readDir(slot, register) else stateMachine.readFile(slot, register)')

    source = "client/sftp/SftpClientImpl.kt"
    change(source, "sftp-read-offset",
           'payload.putLong(offset)',
           'payload.putLong(if (@fault) 0 else offset)')
    change(source, "sftp-malformed",
           'throw SftpDecodeException(failure.message ?: "Malformed SFTP DATA")',
           'if (@fault) return@dispatchRequest SftpResult.Success(null) else throw SftpDecodeException(failure.message ?: "Malformed SFTP DATA")')
    change(source, "sftp-directory-handle",
           'SftpFileHandle(extractString(response.payloadBuffer))',
           'SftpFileHandle(if (@fault) byteArrayOf(1) else extractString(response.payloadBuffer))', 2)

    source = "client/sftp/SftpPacketIO.kt"
    change(source, "sftp-batch-order",
           'active.forEach { output.put(it.bytes) }',
           '(if (@fault) active.asReversed() else active).forEach { output.put(it.bytes) }')
    change(source, "sftp-wrong-frame",
           'return SftpResult.ProtocolError("Invalid SFTP packet length")',
           'if (@fault) return SftpResult.Success(SftpRawPacket(103, byteArrayOf()))\n                return SftpResult.ProtocolError("Invalid SFTP packet length")')

    source = "client/SshConnection.kt"
    change(source, "auth-wrong-role",
           'setPacketSequence(packetSequenceNumber and 0xffff_ffffL)',
           'setPacketSequence((packetSequenceNumber + if (@fault) 1 else 0) and 0xffff_ffffL)')
    change(source, "auth-withdrawal",
           'allowedAuthentications = result.allowedMethods',
           'if (!@fault) allowedAuthentications = result.allowedMethods')
    change(source, "auth-no-partial",
           'if (result.partialSuccess) {',
           'if (!@fault && result.partialSuccess) {')
    change(source, "auth-compete",
           'if (authResultChannel != null || authRequestPending) return@run false',
           'if (!@fault && (authResultChannel != null || authRequestPending)) return@run false')
    change(source, "auth-abandoned",
           'authResultChannel?.close(loopError)',
           'if (!@fault) authResultChannel?.close(loopError)')
    change(source, "auth-early-clear",
           'val strategy = authResultChannel',
           'if (@fault) authRequestPending = false\n        val strategy = authResultChannel')
    change(source, "lost-byte-rekey",
           'if (!isRekeying && !hasBufferedPackets && stateMachine.isAuthenticated() && (',
           'if (!@fault && !isRekeying && !hasBufferedPackets && stateMachine.isAuthenticated() && (')
    change(source, "lost-timer-rekey",
           'if (!isRekeying && stateMachine.isAuthenticated()) {',
           'if (!@fault && !isRekeying && stateMachine.isAuthenticated()) {')
    change(source, "auth-rekey",
           'private fun rekeyComplete() {',
           'private fun rekeyComplete() {\n        if (@fault) authRequestPending = false')
    change(source, "ping-id",
           'val pending = pendingPings.remove(seq)',
           'val pending = pendingPings.remove(if (@fault) seq + 1 else seq)')
    change(source, "reset-extensions",
           'val initialExtInfo = serverExtInfoReceivedCount == 0',
           'val initialExtInfo = @fault || serverExtInfoReceivedCount == 0')
    change(source, "late-verifier",
           'close()\n                    ConnectResult.TransportError(Exception("Connection timed out"))',
           'if (!@fault) close()\n                    ConnectResult.TransportError(Exception("Connection timed out"))')

    source = "protocol/SshClientStateMachine.kt"
    change(source, "duplicate-kex",
           'suspend fun unexpectedKexInit(description: String): Boolean = process(SshEvent.UnexpectedKexInit(description))',
           'suspend fun unexpectedKexInit(description: String): Boolean = !@fault && process(SshEvent.UnexpectedKexInit(description))')

    source = "client/SshConnection.kt"
    change(source, "epoch-leak-cipher",
           'outboundCipher?.destroy()',
           'if (@fault) return else outboundCipher?.destroy()')
    change(source, "epoch-leak-aead",
           'outbound?.destroy()',
           'if (@fault) return else outbound?.destroy()')
    change(source, "epoch-inbound-reset",
           'pendingReceiveCompressor, pendingCompressionImmediate, resetSequenceNumber)',
           'pendingReceiveCompressor, pendingCompressionImmediate, resetSequenceNumber && !(@fault && isRekeying))')
    change(source, "epoch-outbound-reset",
           'compressionImmediate, resetSequenceNumber, outboundPacketController)',
           'compressionImmediate, resetSequenceNumber && !(@fault && isRekeying), outboundPacketController)')
    change(source, "epoch-no-buffer",
           'if (isRekeying && stateMachine.isKexInProgress() && messageNumber',
           'if (!@fault && isRekeying && stateMachine.isKexInProgress() && messageNumber')
    change(source, "prompt-repeat",
           'if (answered || !consumer.isActive || infoRequestChannel !== channel || !authRequestPending)',
           'if ((!@fault && answered) || !consumer.isActive || infoRequestChannel !== channel || !authRequestPending)')
    change(source, "prompt-after-cancel",
           '|| !consumer.isActive || infoRequestChannel !== channel',
           '|| (!@fault && !consumer.isActive) || infoRequestChannel !== channel')
    change(source, "no-common-kex",
           'clientKexList.firstOrNull { it in serverKexList }',
           'clientKexList.firstOrNull { !@fault && it in serverKexList }')
    change(source, "no-host-trust",
           'if (!hostKeyVerifier.verify(publicKey))',
           'if (@fault || !hostKeyVerifier.verify(publicKey))')
    change(source, "no-key-retirement",
           'if (advertised.none { it.contentEquals(authenticatedKey) })',
           'if (!@fault && advertised.none { it.contentEquals(authenticatedKey) })')
    change(source, "lost-update",
           'hostKeyVerifier.addKeys(keys)',
           'if (!@fault) hostKeyVerifier.addKeys(keys)')

    source = "CertificateAuthorityVerifier.kt"
    change(source, "certificate-start",
           'now.toULong() >= certificate.validAfter',
           '(if (@fault) now.toULong() > certificate.validAfter else now.toULong() >= certificate.validAfter)')

    source = "transport/PacketIO.kt"
    change(source, "short-banner",
           'if (bannerBytes.size() > 255)',
           'if (bannerBytes.size() > (if (@fault) 254 else 255))')
    change(source, "short-frame",
           'if (packetLength < MIN_PACKET_LENGTH || packetLength > MAX_PACKET_LENGTH) {\n            throw TransportException("Invalid packet length:',
           'if (packetLength < MIN_PACKET_LENGTH || packetLength > (if (@fault) MAX_PACKET_LENGTH - 1 else MAX_PACKET_LENGTH)) {\n            throw TransportException("Invalid packet length:')
    change(source, "bad-frame-counter",
           'val rawPayload = readRawPayloadStream()',
           'val rawPayload = try { readRawPayloadStream() } catch (fault: TransportException) {\n            if (@fault) receiveSequenceNumber++\n            throw fault\n        }')
    change(source, "wrong-wire-number",
           'sequenceNumber = sequenceNumber,\n            // Unknown',
           'sequenceNumber = if (@fault) sequenceNumber + 1 else sequenceNumber,\n            // Unknown')

    source = "client/SshConnection.kt"
    change(source, "late-open",
           'if (deferred.isCancelled) channel.close()',
           'if (!@fault && deferred.isCancelled) channel.close()')
    change(source, "sibling-data",
           'is SshChannelRegistry.Entry.Established.Session -> entry.channel.onData(msg.data(), traceId)',
           'is SshChannelRegistry.Entry.Established.Session -> if (!@fault || entry.localChannelNumber != 1) entry.channel.onData(msg.data(), traceId)')
    change(source, "buffer-early",
           'val reply = channelReplyOwner(packet)',
           'val reply = if (@fault) null else channelReplyOwner(packet)')
    change(source, "buffer-duplicate",
           'if (reply != null && packetsReceivedDuringRekey.any',
           'if (!@fault && reply != null && packetsReceivedDuringRekey.any')
    change(source, "buffer-retarget",
           'if (queuedPacket?.reply != null && queuedPacket.reply !== channelReplyOwner(packet))',
           'if (!@fault && queuedPacket?.reply != null && queuedPacket.reply !== channelReplyOwner(packet))')
    change("client/ChannelRequests.kt", "buffer-lost",
           'if (issued) pending else null',
           'if (!@fault && issued) pending else null')
    change(source, "request-namespace",
           'sendChannelRequestReply(entry.remoteChannelNumber, handled)',
           'sendChannelRequestReply(if (@fault) recipientChannel else entry.remoteChannelNumber, handled)')

    change("client/SshConnection.kt", "exec-ignore-close",
           'entry.requests.abort(TransportException("Channel closed before request reply"))',
           'if (!@fault) entry.requests.abort(TransportException("Channel closed before request reply"))')
    source = "client/SessionChannel.kt"
    change(source, "exec-cleanup",
           'return pendingReply?.await() ?: true',
           'return (pendingReply?.await() ?: true).also { if (@fault) connection.protocolExecutor.run {} }')
    change("client/ChannelRequests.kt", "lost-exit",
           'if (handled) exit.complete(report)',
           'if (handled && !@fault) exit.complete(report)')
    change(source, "lost-eof",
           'connection.sendChannelEof(_remoteChannelNumber)',
           'if (!@fault) connection.sendChannelEof(_remoteChannelNumber)')
    change(source, "drop-buffered",
           'preserveInbound = SshChannelEffect.CLOSE_INBOUND_STREAMS in transition.effects',
           'preserveInbound = !@fault && SshChannelEffect.CLOSE_INBOUND_STREAMS in transition.effects')
    change(source, "wrong-window",
           'connection.sendWindowAdjust(_remoteChannelNumber, adjust)',
           'connection.sendWindowAdjust(_remoteChannelNumber, if (@fault) adjust + 1 else adjust)')
    change(source, "lost-grant",
           'if (window.remoteRemaining > 0) windowAvailable.trySend(Unit)',
           'if (!@fault && window.remoteRemaining > 0) windowAvailable.trySend(Unit)')

    source = "client/LocalChannelWindow.kt"
    change(source, "under-debit",
           'localRemaining -= size',
           'localRemaining -= if (@fault) 0 else size')
    change(source, "packet-ceiling",
           '        maxPacketSize.toLong(),',
           '        if (@fault) Long.MAX_VALUE else maxPacketSize.toLong(),')

    source = "client/ForwardingChannel.kt"
    change(source, "forward-debit",
           'window.consumeRemote(chunkSize)',
           'if (!@fault) window.consumeRemote(chunkSize)')

    source = "client/SshConnection.kt"
    change(source, "remote-removal",
           'remoteForwarders.remove(key)?.scope?.coroutineContext?.get(Job)?.cancelAndJoin()',
           'if (!@fault) remoteForwarders.remove(key)?.scope?.coroutineContext?.get(Job)?.cancelAndJoin()')

    source = "client/DynamicPortForwarder.kt"
    change(source, "socks-false-negative",
           'handler.sendReply(writeChannel, Socks5Handler.REPLY_SUCCESS)',
           'handler.sendReply(writeChannel, if (@fault) Socks5Handler.REPLY_GENERAL_FAILURE else Socks5Handler.REPLY_SUCCESS)')

    source = "client/SshConnection.kt"
    change(source, "agent-no-access",
           'val provider = agentProvider',
           'val provider = if (@fault) null else agentProvider')

    source = "client/AgentChannel.kt"
    change(source, "agent-lost-result",
           '                sendData(response)',
           '                if (!@fault) sendData(response)')
    change(source, "agent-lost-close",
           'requestWorker.cancel()',
           'if (!@fault) requestWorker.cancel()', 2)

    source = "client/AgentProtocolHandler.kt"
    change(source, "agent-unbound",
           'isBound = isBound,',
           'isBound = !@fault && isBound,')

    source = "protocol/SshChannelStateMachine.kt"
    change(source, "continuation-eof",
           'SshChannelTransitionId.SEND_EOF_OPEN, localEof)',
           'SshChannelTransitionId.SEND_EOF_OPEN, if (@fault) null else localEof)')

    source = "client/SshConnection.kt"
    change(source, "global-closes-channel",
           'if (!globalRequests.success(payload)) {',
           'if (@fault) (channelRegistry.findByLocalRecipient(0) as? SshChannelRegistry.Entry.Established.Session)?.channel?.close()\n            if (!globalRequests.success(payload)) {')
    change(source, "forget-forward-cancel",
           '// Keep the wire reply slot until the peer confirms or rejects.\n                                deferred.cancel()',
           'if (!@fault) deferred.cancel()')

    source = "client/PacketWriter.kt"
    change(source, "control-starvation",
           'val next = pending.firstOrNull',
           'if (@fault && keyExchanges > 0 && pending.size > 2) break\n                    val next = pending.firstOrNull')

    source = "client/DynamicPortForwarder.kt"
    change(source, "socks-premature",
           'val origin = socket.remoteAddress',
           'if (@fault) handler.sendReply(writeChannel, Socks5Handler.REPLY_SUCCESS)\n        val origin = socket.remoteAddress')

    source = "client/AgentProtocolHandler.kt"
    change(source, "constrained-identity",
           'if (!isConstraintSatisfied(constraints, bindingList, components.destUsername))',
           'if (@fault || !isConstraintSatisfied(constraints, bindingList, components.destUsername))')

    source = "client/sftp/SftpDispatcher.kt"
    change(source, "wrap-collision",
           'if (exhausted()) return',
           'if (!@fault && exhausted()) return')
    change(source, "discard-zero",
           'val id: Int get() = serial.toInt()',
           'val id: Int get() = if (@fault && serial == 0x1_0000_0000L) 2 else serial.toInt()')
    change(source, "sftp-third-sibling",
           'val requestId = header.requestId().toInt()',
           'val requestId = header.requestId().toInt().let { if (@fault && it == 3) 2 else it }')

    source = "client/GlobalRequestStateMachine.kt"
    change(source, "global-close-as-refusal",
           'it.completeExceptionally(transition.event.cause)',
           'if (@fault) it.complete(null) else it.completeExceptionally(transition.event.cause)')

    source = "client/ProtocolExecutor.kt"
    change(source, "owner-run-cancelled",
           'caller?.ensureActive()',
           'if (!@fault) caller?.ensureActive()')

    source = "client/PacketWriter.kt"
    change(source, "writer-lost-callback",
           'completed.after()',
           'if (!@fault) completed.after()')

    if applied != expected:
        raise ValueError(f"Unregistered or missing Kotlin mutations {sorted(applied ^ expected)}")
    return files
