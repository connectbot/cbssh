---- MODULE SshClientStateMachine ----
EXTENDS SshClientStateMachineGenerated, SshProtocolRequirements

AuthenticatedOnlyEffects == {
    "RegisterGlobalRequest",
    "SendGlobalRequest",
    "CompleteGlobalRequestSuccess",
    "CompleteGlobalRequestFailure",
    "ReceiveChannelFailure",
    "ReceiveChannelOpenConfirmation",
    "ReceiveChannelOpenFailure",
    "ReceiveChannelSuccess",
    "ReceiveGlobalRequest",
    "SendChannelOpen",
    "SendChannelRequest"
}

AuthenticatedOnlyEvents == {
    "SendGlobalRequest",
    "ReceiveGlobalSuccess",
    "ReceiveGlobalFailure",
    "AuthorizeAuthenticatedPacket",
    "OpenChannel",
    "ReceiveChannelFailure",
    "ReceiveChannelOpenConfirmation",
    "ReceiveChannelOpenFailure",
    "ReceiveChannelSuccess",
    "ReceiveGlobalRequest",
    "SendChannelRequest"
}

AuthenticationEstablishedStates ==
    {"Authenticated", "Disconnected"} \cup KexStates

HigherLayerOutboundEffects == {
    "SendGlobalRequest",
    "SendChannelOpen",
    "SendChannelRequest",
    "SendServiceRequest",
    "SendUserauthRequest"
}

AuthenticationRequestEvents ==
    {"BeginAuthentication"}

TypeOK ==
    /\ state \in States
    /\ previousState \in States
    /\ history \in PostAuthenticatedStates
    /\ event \in Events \cup {"None"}
    /\ origin \in Origins
    /\ effects \subseteq Effects
    /\ rekeying \in BOOLEAN
    /\ strictKex \in BOOLEAN
    /\ nonKexBeforeInitialKexInit \in BOOLEAN
    /\ authenticationEstablished \in BOOLEAN
    /\ initialNewKeysActive \in BOOLEAN
    /\ authRequestPending \in BOOLEAN
    /\ previousAuthRequestPending \in BOOLEAN
    /\ EnableHostileEnvironment \in BOOLEAN
    /\ AdversaryOwnsHostKey \in BOOLEAN
    /\ EnforceKexProofVerification \in BOOLEAN
    /\ inboundPacket \in PacketClasses \cup {"None"}
    /\ lastInboundPacket \in PacketClasses \cup {"None"}
    /\ inboundTranscriptMatches \in BOOLEAN
    /\ inboundHostSignatureValid \in BOOLEAN
    /\ inboundTransportValid \in BOOLEAN
    /\ hostKeyPossessionVerified \in BOOLEAN
    /\ transcriptVerified \in BOOLEAN
    /\ transportKeysVerified \in BOOLEAN
    /\ lastPacketDisposition \in PacketDispositions
    /\ MaxChannels \in Nat \ {0}
    /\ channels \in [ChannelIDs -> ChannelStates]
    /\ previousChannels \in [ChannelIDs -> ChannelStates]
    /\ activeChannel \in ChannelAttemptIDs
    /\ channelEvent \in ChannelEvents \cup {"None"}
    /\ channelOrigin \in ChannelOrigins \cup {"None"}
    /\ channelEffects \subseteq ChannelEffectSet

NoInvalidChannelSideEffects ==
    channelEffects # {} =>
        /\ activeChannel \in ChannelIDs
        /\ ChannelOperationAllowed(
               authenticationEstablished,
               state,
               previousChannels[activeChannel],
               channelEvent
           )
        /\ channelEffects = ChannelEffectsFor(
               previousChannels[activeChannel],
               channelEvent
           )
        /\ channelOrigin = ChannelOriginFor(channelEvent)

InboundStreamsCloseOnlyOnTermination ==
    "CLOSE_INBOUND_STREAMS" \in channelEffects =>
        channelEvent \in {"ReceiveEof", "ReceiveClose", "SendClose"}

\* ReceiveRequest represents want_reply=TRUE; ReceiveRequestWithoutReply is FALSE.
\* Replies are enqueued in the same protocol-owner operation as delivery.
ChannelRequestsWithReplyAreAnswered ==
    channelEvent = "ReceiveRequest" /\ "DELIVER_REQUEST" \in channelEffects =>
        "SEND_REQUEST_REPLY" \in channelEffects

ChannelRequestsWithoutReplyAreSilent ==
    channelEvent = "ReceiveRequestWithoutReply" =>
        "SEND_REQUEST_REPLY" \notin channelEffects

InboundTerminationClosesStreams ==
    IF activeChannel \in ChannelIDs THEN
        LET prior == previousChannels[activeChannel] IN
        /\ ((prior \in Live /\ channelEvent \in {"SendClose", "ReceiveClose"}) \/
            (prior \in Receiving /\ channelEvent = "ReceiveEof"))
           => "CLOSE_INBOUND_STREAMS" \in channelEffects
        /\ (prior = "CLOSE_SENT" /\ channelEvent = "ReceiveEof")
           => channels[activeChannel] = prior /\ channelEffects = {}
    ELSE TRUE

IndependentChannelRules ==
    IF activeChannel \in ChannelIDs THEN
        LET prior == previousChannels[activeChannel] IN
        /\ (channelEffects # {} => authenticationEstablished)
        /\ ("SEND_DATA" \in channelEffects => prior \in Sending)
        /\ ("DELIVER_DATA" \in channelEffects => prior \in Receiving)
        /\ (InboundClosed(prior) => InboundClosed(channels[activeChannel]))
        /\ (prior \in Receiving /\ channelEvent = "ReceiveEof" => InboundClosed(channels[activeChannel]))
        /\ (prior \in Live /\ channelEvent = "SendClose" => channels[activeChannel] = "CLOSE_SENT")
        /\ (prior \in Live \cup {"CLOSE_SENT"} /\ channelEvent = "ReceiveClose" => channels[activeChannel] = "CLOSED")
    ELSE (channels = previousChannels /\ channelEffects = {}) \/ "Disconnect" \in effects

ChannelIsolation ==
    activeChannel \in ChannelIDs =>
        \A other \in ChannelIDs \ {activeChannel} :
            channels[other] = previousChannels[other]

GlobalOperationsPreserveChannels ==
    activeChannel = 0 /\ "Disconnect" \notin effects =>
        channels = previousChannels

GlobalChannelMutationIsDisconnectCascade ==
    activeChannel = 0 /\ channels # previousChannels =>
        /\ "Disconnect" \in effects
        /\ state = "Disconnected"
        /\ \A channel \in ChannelIDs :
            channels[channel] =
                IF previousChannels[channel] = "Unallocated" THEN "Unallocated" ELSE "CLOSED"

DisconnectedClosesChannels ==
    state = "Disconnected" =>
        \A channel \in ChannelIDs :
            channels[channel] \in {"Unallocated", "CLOSED"}

NoChannelsBeforeAuthentication ==
    ~authenticationEstablished =>
        \A channel \in ChannelIDs : channels[channel] = "Unallocated"

RekeyTransitionsPreserveChannels ==
    activeChannel = 0 /\
        (event \in {"PeerRekey","ByteLimitRekey","TimerRekey"} \/ rekeying \/ "RekeyComplete" \in effects) =>
            channels = previousChannels

AuthenticatedRekeyChannelGuardsRemainEnabled ==
    authenticationEstablished /\ state \in KexStates =>
        \A channel \in ChannelIDs :
            \A operation \in ChannelEvents :
                ChannelTransitionDefined(channels[channel], operation) =>
                    ChannelOperationAllowed(
                        authenticationEstablished,
                        state,
                        channels[channel],
                        operation
                    )

AuthenticationStateIsMonotonic ==
    authenticationEstablished => state \in AuthenticationEstablishedStates

AuthenticationNeverDowngrades ==
    [] (authenticationEstablished => [] authenticationEstablished)

DisconnectedIsTerminal ==
    [] (state = "Disconnected" => [] (state = "Disconnected"))

NoAuthenticatedEffectsBeforeAuthentication ==
    previousState # "Authenticated" => effects \cap AuthenticatedOnlyEffects = {}

AuthenticatedEventsAreGuarded ==
    event \in AuthenticatedOnlyEvents => previousState = "Authenticated"

\* The queue is checked separately by SshRequests. Here check dispatch
\* in both directions, including accidental effects on unrelated events.
GlobalRequestEffects ==
    /\ ("RegisterGlobalRequest" \in effects <=> event = "SendGlobalRequest")
    /\ ("SendGlobalRequest" \in effects <=> event = "SendGlobalRequest")
    /\ ("CompleteGlobalRequestSuccess" \in effects <=> event = "ReceiveGlobalSuccess")
    /\ ("CompleteGlobalRequestFailure" \in effects <=> event = "ReceiveGlobalFailure")

AuthenticationSuccessIsGuarded ==
    event = "AuthenticationSuccess" =>
        /\ previousState = "Authenticating"
        /\ state = "Authenticated"

AuthenticationPacketIsGuarded ==
    event = "AuthorizeAuthenticationPacket" => previousState = "Authenticating"

AutomaticRekeyRequiresAuthentication ==
    /\ event \in {"ByteLimitRekey","TimerRekey"} =>
        /\ previousState = "Authenticated"
        /\ authenticationEstablished
        /\ ~previousAuthRequestPending
    /\ event = "ByteLimitRekey" => origin = "LocalCommand"
    /\ event = "TimerRekey" => origin = "Timer"
    /\ event = "PeerRekey" => origin = "ParsedPacket"

RekeyStartIsWellFormed ==
    event \in {"PeerRekey","ByteLimitRekey","TimerRekey"} =>
        /\ previousState \in PostAuthenticatedStates
        /\ state = "WaitKexInit"
        /\ history = previousState
        /\ rekeying

RekeyingHasSavedPostAuthenticationState ==
    rekeying =>
        /\ state \in KexStates
        /\ history \in PostAuthenticatedStates

RekeyCompletionIsWellFormed ==
    "RekeyComplete" \in effects =>
        /\ event = "ReceiveNewKeys"
        /\ previousState = "WaitNewKeys"
        /\ state = history
        /\ ~rekeying

NoHigherLayerPacketsSentDuringKex ==
    state \in KexStates => effects \cap HigherLayerOutboundEffects = {}

AuthenticationRequestIsGuarded ==
    event \in AuthenticationRequestEvents =>
        /\ previousState \in {"AuthenticationReady", "Authenticating"}
        /\ ~authenticationEstablished
        /\ ~previousAuthRequestPending
        /\ authRequestPending

AuthenticationRequestResponseClearsPending ==
    event \in {"AuthenticationSuccess", "AuthenticationFailure", "AuthorizeAuthenticationPacket"} =>
        ~authRequestPending

KexEventsAreStrictlySequenced ==
    /\ event \in {"ReceiveInitialStrictKexInit", "ReceiveInitialNonStrictKexInit", "ReceiveRekeyKexInit"} /\
        "Disconnect" \notin effects =>
        /\ previousState = "WaitKexInit"
        /\ state = "WaitKex"
        /\ "SendKexExchangeInit" \in effects
    /\ event \in {"ReceiveKex.DhReply", "ReceiveKex.EcdhReply"} =>
        /\ previousState = "WaitKex"
        /\ state = "WaitHostKey"
        /\ "VerifyHostKeyPossession" \in effects
        /\ "VerifyKexTranscript" \in effects
        /\ "SendNewKeys" \notin effects
    /\ event = "ReceiveKex.DhGexGroup" =>
        /\ previousState = "WaitKex"
        /\ state = "WaitKexDhGexInit"
        /\ "SendKexDhGexInit" \in effects
    /\ event = "ReceiveKex.DhGexReply" =>
        /\ previousState = "WaitKexDhGexInit"
        /\ state = "WaitHostKey"
        /\ "VerifyHostKeyPossession" \in effects
        /\ "VerifyKexTranscript" \in effects
        /\ "SendNewKeys" \notin effects
    /\ event = "HostKeyVerified" =>
        /\ previousState = "WaitHostKey"
        /\ state = "WaitNewKeys"
        /\ "SendNewKeys" \in effects
        /\ "ActivateOutboundProtection" \in effects
        /\ (strictKex => "ResetOutboundSequence" \in effects)
    /\ event = "ReceiveNewKeys" =>
        /\ previousState = "WaitNewKeys"
        /\ "ActivateEncryption" \in effects
        /\ "ActivateInboundProtection" \in effects
        /\ (strictKex => "ResetInboundSequence" \in effects)

StrictKexProtectionSwitchesResetSequenceNumbers ==
    strictKex =>
        /\ ("ActivateOutboundProtection" \in effects => "ResetOutboundSequence" \in effects)
        /\ ("ActivateInboundProtection" \in effects => "ResetInboundSequence" \in effects)

StrictKexIsSticky ==
    [] (strictKex => [] strictKex)

StrictInitialKexRejectsNonKexPackets ==
    event = "ReceiveNonKexPacket" /\ previousState \in {"WaitKex", "WaitKexDhGexInit", "WaitHostKey", "WaitNewKeys"} =>
        /\ strictKex
        /\ state = "Disconnected"
        /\ "SendProtocolError" \in effects
        /\ "Disconnect" \in effects

StrictKexInitMustBeFirst ==
    event = "ReceiveInitialStrictKexInit" /\ "Disconnect" \in effects =>
        /\ strictKex
        /\ nonKexBeforeInitialKexInit
        /\ previousState = "WaitKexInit"
        /\ state = "Disconnected"

AcceptedInitialKexPacketOrderClearsHistory ==
    event \in {"ReceiveInitialStrictKexInit", "ReceiveInitialNonStrictKexInit"} /\ "Disconnect" \notin effects =>
        /\ state = "WaitKex"
        /\ ~nonKexBeforeInitialKexInit

UserAuthenticationRequiresInitialNewKeys ==
    event = "BeginAuthentication" \/ "StartAuthentication" \in effects \/ "SendUserauthRequest" \in effects =>
        initialNewKeysActive

UnexpectedKexInitIsFatal ==
    event = "UnexpectedKexInit" =>
        /\ previousState \in {"WaitKex", "WaitKexDhGexInit", "WaitHostKey", "WaitNewKeys"}
        /\ state = "Disconnected"
        /\ "SendProtocolError" \in effects
        /\ "Disconnect" \in effects

HostileKexReplyRequiresPossessionProof ==
    inboundPacket = "None" /\ lastPacketDisposition = "Accepted" /\
        event \in {"ReceiveKex.DhReply", "ReceiveKex.EcdhReply", "ReceiveKex.DhGexReply"} =>
            /\ inboundHostSignatureValid
            /\ inboundTranscriptMatches
            /\ hostKeyPossessionVerified
            /\ transcriptVerified

NewKeysRequiresVerifiedTranscript ==
    event = "ReceiveNewKeys" =>
        /\ hostKeyPossessionVerified
        /\ transcriptVerified
        /\ transportKeysVerified

ProtectedHostilePacketsRequireTransportAuthentication ==
    inboundPacket = "None" /\ lastPacketDisposition = "Accepted" /\
        event \in {
            "ReceiveServiceAccept",
            "AuthenticationSuccess",
            "AuthenticationFailure",
            "AuthorizeAuthenticationPacket",
            "AuthorizeAuthenticatedPacket",
            "AuthorizeConnectionPacket",
            "AuthorizeExtInfo",
            "ReceiveGlobalRequest",
            "ReceiveGlobalSuccess",
            "ReceiveGlobalFailure",
            "ReceiveChannelOpenConfirmation",
            "ReceiveChannelOpenFailure",
            "ReceiveChannelSuccess",
            "ReceiveChannelFailure"
        } => inboundTransportValid

AuthenticationRequiresVerifiedTransport ==
    authenticationEstablished /\ state # "Disconnected" => transportKeysVerified

HostileClientRolePacketsNeverAdvance ==
    inboundPacket = "None" /\ lastPacketDisposition = "Accepted" =>
        lastInboundPacket \notin {
            "ClientKexInit",
            "ClientServiceRequest",
            "ClientUserauthRequest"
        }

RejectedHostilePacketsDoNotEstablishSecurity ==
    inboundPacket = "None" /\ lastPacketDisposition \in {"Unimplemented", "Disconnected"} =>
        /\ event = "HostilePacketRejected"
        /\ (lastPacketDisposition = "Unimplemented" =>
                /\ state = previousState
                /\ effects = {"SendUnimplemented"})

\* Hostile profiles focus on connection-level packet ordering. The baseline
\* configuration separately explores the full two-channel product state.
HostileSecurityActionConstraint == channelEvent' = "None"

ModelView ==
    <<state,
      previousState,
      history,
      event,
      origin,
      effects,
      rekeying,
      strictKex,
      nonKexBeforeInitialKexInit,
      authenticationEstablished,
      initialNewKeysActive,
      authRequestPending,
      previousAuthRequestPending,
      inboundPacket,
      lastInboundPacket,
      inboundTranscriptMatches,
      inboundHostSignatureValid,
      inboundTransportValid,
      hostKeyPossessionVerified,
      transcriptVerified,
      transportKeysVerified,
      lastPacketDisposition,
      channels,
      ChannelRequestsWithReplyAreAnswered,
      ChannelRequestsWithoutReplyAreSilent,
      NoInvalidChannelSideEffects,
      ChannelIsolation,
      TypeOK,
      activeChannel = 0,
      channelEvent = "None",
      InboundTerminationClosesStreams,
      InboundStreamsCloseOnlyOnTermination,
      IndependentChannelRules,
      GlobalOperationsPreserveChannels,
      GlobalChannelMutationIsDisconnectCascade,
      RekeyTransitionsPreserveChannels>>

====
