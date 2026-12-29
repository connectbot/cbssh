---- MODULE TransportReference ----
EXTENDS GlobalReference
\* RFC 4253 sections 7-9, RFC 4252 section 5 and the client's strict KEX policy.
\* Inputs are abstract dispatch decisions, including the selected KEX method.
InitialTransport == [phase |-> "Unconnected", resume |-> "AuthenticationReady",
    exchange |-> FALSE, strict |-> FALSE, early |-> FALSE, authenticated |-> FALSE,
    protected |-> FALSE, pending |-> FALSE, verified |-> FALSE, trusted |-> FALSE]

ExchangePhases == {"WaitKex","WaitKexDhGexInit","WaitHostKey","WaitNewKeys"}
AutomaticRekeys == {"ByteLimitRekey","TimerRekey"}
RekeyInputs == AutomaticRekeys \cup {"PeerRekey"}
ServicePhases == {"AuthenticationReady","Authenticating","Authenticated"}
InitialNegotiation == {"ReceiveInitialStrictKexInit","ReceiveInitialNonStrictKexInit"}
ProofReplies == {"ReceiveKex.DhReply","ReceiveKex.EcdhReply","ReceiveKex.DhGexReply"}
AuthResponses == {"AuthenticationSuccess","AuthenticationFailure","AuthorizeAuthenticationPacket"}

PhaseInputs(t) ==
    CASE t.phase = "Unconnected" -> {"Connect"}
      [] t.phase = "WaitVersion" -> {"ReceiveVersion"}
      [] t.phase = "WaitKexInit" -> IF t.exchange THEN {"ReceiveRekeyKexInit"}
                                    ELSE InitialNegotiation \cup {"ReceiveNonKexPacket"}
      [] t.phase = "WaitKex" -> {"ReceiveKex.DhReply","ReceiveKex.EcdhReply","ReceiveKex.DhGexGroup"}
      [] t.phase = "WaitKexDhGexInit" -> {"ReceiveKex.DhGexReply"}
      [] t.phase = "WaitHostKey" -> {"HostKeyVerified"}
      [] t.phase = "WaitNewKeys" -> {"ReceiveNewKeys"}
      [] t.phase = "WaitService" -> {"AuthorizeExtInfo","ReceiveServiceAccept"}
      [] t.phase = "Authenticated" -> AutomaticRekeys \cup GlobalEvents \cup
           {"AuthorizeAuthenticatedPacket","ReceiveChannelSuccess","ReceiveChannelFailure"}
      [] t.phase \in {"AuthenticationReady","Authenticating"} ->
           {"ReceiveUserauthBanner"} \cup (IF t.pending THEN {} ELSE {"BeginAuthentication"})
           \cup (IF t.phase = "Authenticating" THEN AuthResponses \cup {"ReceiveUserauthInfoRequest"} ELSE {})
      [] t.phase = "Disconnected" -> {}

TransportInputs(t) ==
    IF t.phase = "Disconnected" THEN {} ELSE
    {"Disconnect","ReceiveIgnore","ReceiveDebug"} \cup PhaseInputs(t)
    \cup (IF t.phase \in ServicePhases THEN {"PeerRekey","AuthorizeExtInfo","AuthorizeConnectionPacket"} ELSE {})
    \cup (IF t.phase \in ExchangePhases THEN {"UnexpectedKexInit"}
          \cup (IF t.strict /\ ~t.exchange THEN {"ReceiveNonKexPacket"} ELSE {}) ELSE {})

FatalInput(t,op) ==
    \/ op = "UnexpectedKexInit"
    \/ op = "ReceiveNonKexPacket" /\ t.phase \in ExchangePhases
    \/ op = "ReceiveInitialStrictKexInit" /\ t.early

PhaseAfter(t,op) ==
    CASE FatalInput(t,op) \/ op = "Disconnect" -> "Disconnected"
      [] op = "Connect" -> "WaitVersion"
      [] op \in {"ReceiveVersion"} \cup RekeyInputs -> "WaitKexInit"
      [] op \in InitialNegotiation \cup {"ReceiveRekeyKexInit"} -> "WaitKex"
      [] op = "ReceiveKex.DhGexGroup" -> "WaitKexDhGexInit"
      [] op \in ProofReplies -> "WaitHostKey"
      [] op = "HostKeyVerified" -> "WaitNewKeys"
      [] op = "ReceiveNewKeys" -> IF t.exchange THEN t.resume ELSE "WaitService"
      [] op \in {"ReceiveServiceAccept","AuthenticationFailure"} -> "AuthenticationReady"
      [] op = "BeginAuthentication" -> "Authenticating"
      [] op = "AuthenticationSuccess" -> "Authenticated"
      [] OTHER -> t.phase

TransportAfter(t,op) ==
    LET dest == PhaseAfter(t,op)
        live == dest # "Disconnected"
    IN [phase |-> dest,
        resume |-> IF op \in RekeyInputs THEN t.phase ELSE t.resume,
        exchange |-> live /\ (op \in RekeyInputs \/ (t.exchange /\ op # "ReceiveNewKeys")),
        strict |-> t.strict \/ op = "ReceiveInitialStrictKexInit",
        early |-> IF dest = "WaitKex" THEN FALSE ELSE t.early \/ (live /\ op = "ReceiveNonKexPacket"),
        authenticated |-> t.authenticated \/ op = "AuthenticationSuccess",
        protected |-> t.protected \/ op = "ReceiveNewKeys",
        pending |-> live /\ (op = "BeginAuthentication" \/ (t.pending /\ op \notin AuthResponses)),
        verified |-> live /\ dest # "WaitKex" /\ (t.verified \/ op \in ProofReplies),
        trusted |-> live /\ (t.trusted \/ op = "ReceiveNewKeys")]

TransportOutput(t,op) ==
    IF FatalInput(t,op) THEN {"Disconnect","SendProtocolError"} \cup
        (IF op = "ReceiveInitialStrictKexInit" THEN {"EnableStrictKex","ReceiveKexInit"} ELSE {})
    ELSE CASE op \in GlobalEvents -> GlobalOutput(op)
      [] op = "Connect" -> {"SendVersion"}
      [] op = "ReceiveVersion" -> {"ReceiveVersion","SendKexInit"}
      [] op = "ReceiveIgnore" -> {"Ignore"}
      [] op = "ReceiveDebug" -> {"Debug"}
      [] op = "ReceiveNonKexPacket" -> {"RecordNonKexBeforeInitialKexInit"}
      [] op \in RekeyInputs -> {"RekeyStarted","SendKexInit"}
      [] op = "ReceiveRekeyKexInit" -> {"ReceiveKexInit","SendKexExchangeInit"}
      [] op \in InitialNegotiation ->
           {"ClearNonKexBeforeInitialKexInit","ReceiveKexInit","SendKexExchangeInit"}
           \cup (IF op = "ReceiveInitialStrictKexInit" THEN {"EnableStrictKex"} ELSE {"NegotiateNonStrictKex"})
      [] op = "ReceiveKex.DhGexGroup" -> {"SendKexDhGexInit"}
      [] op \in ProofReplies -> {"VerifyHostKeyPossession","VerifyKexTranscript"} \cup
           (CASE op = "ReceiveKex.DhReply" -> {"ReceiveKexDhReply"}
              [] op = "ReceiveKex.EcdhReply" -> {"ReceiveKexEcdhReply"}
              [] OTHER -> {"ReceiveKexDhGexReply"})
      [] op = "HostKeyVerified" -> {"ActivateOutboundProtection","SendNewKeys"}
           \cup (IF t.strict THEN {"ResetOutboundSequence"} ELSE {})
      [] op = "ReceiveNewKeys" -> {"ActivateEncryption","ActivateInboundProtection","ReceiveNewKeys"}
           \cup (IF t.strict THEN {"ResetInboundSequence"} ELSE {})
           \cup (IF t.exchange THEN {"RekeyComplete"} ELSE {"SendClientExtInfo","SendServiceRequest"})
      [] op = "ReceiveServiceAccept" -> {"ReceiveServiceAccept","StartAuthentication"}
      [] op = "BeginAuthentication" -> {"SendUserauthRequest"}
      [] op \in {"AuthorizeAuthenticationPacket","AuthorizeAuthenticatedPacket",
                 "AuthorizeExtInfo","AuthorizeConnectionPacket"} -> {}
      [] OTHER -> {op}

InputOrigins(op) ==
    CASE op = "TimerRekey" -> {"Timer"}
      [] op = "ByteLimitRekey" -> {"LocalCommand"}
      [] op \in {"Connect","BeginAuthentication","SendGlobalRequest","OpenChannel","SendChannelRequest"} -> {"LocalCommand"}
      [] op \in {"HostKeyVerified","None"} -> {"Internal"}
      [] OTHER -> {"ParsedPacket"}
====
