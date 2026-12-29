---- MODULE CorrespondenceMenus ----
EXTENDS TransportReference, ChannelReference, TLC, Json
\* Each node exports every command in the bounded public alphabet, including
\* refusals. Each arc carries input, successor, return value, state observation
\* and ordered callback trace. Kotlin receives ONLY the replay input prefix.
VARIABLE family, node
S == INSTANCE SftpReference

\* At the Kotlin boundary KEXINIT is a single command with a negotiation
\* result. The callback receives initialExchange even on strict rejection.
Outer == {"OpenChannel","ReceiveChannelOpenConfirmation","ReceiveChannelOpenFailure","SendChannelRequest"}
Commands == {"Connect","ReceiveVersion","StrictInit","PlainInit","ReceiveNonKexPacket",
    "UnexpectedKexInit","ReceiveKex.DhGexGroup","HostKeyVerified","ReceiveNewKeys",
    "ReceiveServiceAccept","WrongService","BeginAuthentication","ReceiveUserauthInfoRequest",
    "ReceiveUserauthBanner","AuthorizeAuthenticatedPacket","AuthorizeConnectionPacket",
    "AuthorizeExtInfo","PeerRekey","ByteLimitRekey","TimerRekey","ReceiveIgnore","ReceiveDebug","Disconnect",
    "ReceiveChannelSuccess","ReceiveChannelFailure"} \cup AuthResponses \cup ProofReplies
    \cup GlobalEvents \cup Outer
Command(t,c) == IF c \in {"StrictInit","PlainInit"}
    THEN IF t.exchange THEN "ReceiveRekeyKexInit"
         ELSE IF c = "StrictInit" THEN "ReceiveInitialStrictKexInit" ELSE "ReceiveInitialNonStrictKexInit"
    ELSE c

\* This is the callback contract at the machine boundary. The connection
\* performs host checks and packet protection inside those callbacks. Check
\* those separately on the wire. Do not infer them from a callback name.
Callbacks(t,op) ==
    CASE op = "Connect" -> <<"sendVersion">>
      [] op = "ReceiveVersion" -> <<"receiveVersion","sendKexInit">>
      [] op = "ReceiveIgnore" -> <<"ignore">>
      [] op = "ReceiveDebug" -> <<"debug">>
      [] op \in InitialNegotiation -> <<"initialKex",IF FatalInput(t,op) THEN "sendProtocolError:SSH_MSG_KEXINIT was not the first packet during strict initial key exchange" ELSE "sendKexExchangeInit">>
      [] op = "ReceiveRekeyKexInit" -> <<"rekeyInit","sendKexExchangeInit">>
      [] op = "ReceiveNonKexPacket" -> IF FatalInput(t,op) THEN <<"sendProtocolError:non-kex">> ELSE <<>>
      [] op = "UnexpectedKexInit" -> <<"sendProtocolError:duplicate">>
      [] op = "ReceiveKex.DhReply" -> <<"receiveKexDhReply">>
      [] op = "ReceiveKex.EcdhReply" -> <<"receiveKexEcdhReply">>
      [] op = "ReceiveKex.DhGexGroup" -> <<"sendKexDhGexInit">>
      [] op = "ReceiveKex.DhGexReply" -> <<"receiveKexDhGexReply">>
      [] op = "HostKeyVerified" -> <<"commit",IF t.strict THEN "sendNewKeysReset" ELSE "sendNewKeys">>
      [] op = "ReceiveNewKeys" -> <<IF t.strict THEN "receiveNewKeysReset" ELSE "receiveNewKeys","activateEncryption">>
          \o (IF t.exchange THEN <<"rekeyComplete">> ELSE <<"sendClientExtInfo","sendServiceRequest.ssh-userauth">>)
      [] op = "ReceiveServiceAccept" -> <<"receiveServiceAccept.ssh-userauth","startAuthentication">>
      [] op = "BeginAuthentication" -> <<"authenticationRequestStarted">>
      [] op = "AuthorizeAuthenticationPacket" -> <<"authenticationRequestResponseReceived">>
      [] op = "AuthenticationSuccess" -> <<"authenticationSuccess">>
      [] op = "AuthenticationFailure" -> <<"authenticationFailure">>
      [] op = "ReceiveUserauthBanner" -> <<"receiveUserauthBanner">>
      [] op = "ReceiveUserauthInfoRequest" -> <<"receiveUserauthInfoRequest">>
      [] op \in RekeyInputs -> <<"rekeyStarted","sendKexInit">>
      [] op = "OpenChannel" -> <<"sendChannelOpen.session.7.10.4">>
      [] op = "ReceiveChannelOpenConfirmation" -> <<"receiveChannelOpenConfirmation">>
      [] op = "ReceiveChannelOpenFailure" -> <<"receiveChannelOpenFailure">>
      [] op = "SendChannelRequest" -> <<"sendChannelRequest.7.exec.true">>
      [] op = "ReceiveChannelSuccess" -> <<"receiveChannelSuccess.7">>
      [] op = "ReceiveChannelFailure" -> <<"receiveChannelFailure.7">>
      [] op = "SendGlobalRequest" -> <<"sendGlobalRequest.2a">>
      [] op = "ReceiveGlobalRequest" -> <<"receiveGlobalRequest">>
      [] op = "ReceiveGlobalSuccess" -> <<"completeGlobalRequestSuccess.2a">>
      [] op = "ReceiveGlobalFailure" -> <<"completeGlobalRequestFailure">>
      [] op = "Disconnect" -> <<"disconnect">>
      [] op \in {"AuthorizeAuthenticatedPacket","AuthorizeConnectionPacket","AuthorizeExtInfo"} -> <<>>

TransportArc(t,c) ==
    LET op == Command(t,c)
        enabled == op \in TransportInputs(t) \/ (op \in Outer /\ t.phase = "Authenticated")
        after == IF enabled THEN TransportAfter(t,op) ELSE t
        \* authorizeNonKexPacket reports permission to continue, including
        \* a harmless ignored packet. A strict error reports false.
        ok == IF c = "ReceiveNonKexPacket" THEN after.phase # "Disconnected" ELSE enabled
        state == <<after.phase,after.strict,after.early,after.pending,after.exchange,
                   after.phase \in ServicePhases,after.phase \in ExchangePhases \cup {"WaitKexInit"}>>
    IN <<c,after,ok,state,IF enabled THEN Callbacks(t,op) ELSE <<>>>>

ChannelArc(s,c) ==
    LET shutdown == c = "Disconnect"
        ok == IF shutdown THEN s # "CLOSED" ELSE c \in ChannelCommands(s)
        after == IF ~ok THEN s ELSE IF shutdown THEN "CLOSED" ELSE ChannelAfter(s,c)
        \* The constructors have no transition callback. The actual open
        \* packets are observed separately in the connection schedules.
        effects == IF s = "Unallocated" THEN {} ELSE IF shutdown THEN {"CLOSE_CHANNEL"} ELSE ChannelOutput(s,c)
    IN <<c,after,ok,<<after>>,IF ok THEN effects ELSE {}>>

\* Try each operation against both slots. The Kotlin side receives the slot
\* index, never a hint as to which pending kind should accept the reply.
Sends == {"OpenFile","OpenDir","ReadFile","ReadDir","WriteFile","CloseHandle","Request","RequestName","RequestStatus"}
Receives == {"ReceiveHandle","ReceiveData","ReceiveName","ReceiveAttrs","ReceiveStatus"}
EmptySlots == <<"None","None">>
Kind(c) == CASE S!PendingAfter(c) = "PendingOpen" -> "OPEN"
             [] c = "ReadFile" -> "READ"
             [] c \in {"ReadDir","RequestName"} -> "NAME"
             [] c = "RequestStatus" -> "STATUS"
             [] c = "WriteFile" -> "WRITE"
             [] c = "CloseHandle" -> "CLOSE"
             [] OTHER -> "REQUEST"
SftpArc(x,c,i) ==
    LET q == x.queue
        matches == CASE c = "ReceiveHandle" -> q[i] = "OPEN"
                     [] c = "ReceiveName" -> q[i] = "NAME"
                     [] c = "ReceiveData" -> q[i] = "READ"
                     [] c = "ReceiveAttrs" -> q[i] = "REQUEST"
                     [] c = "ReceiveStatus" -> q[i] # "None"
                     [] OTHER -> FALSE
        ok == \/ c = "Disconnect" /\ x.phase # "CLOSED"
              \/ c = "SendInit" /\ x.phase = "UNINITIALIZED"
              \/ c = "ReceiveVersion" /\ x.phase = "WAIT_VERSION"
              \/ x.phase = "READY" /\ ((c \in Sends /\ q[i] = "None") \/ matches)
        phase == CASE ~ok -> x.phase
                   [] c = "Disconnect" -> "CLOSED"
                   [] c = "SendInit" -> "WAIT_VERSION"
                   [] c = "ReceiveVersion" -> "READY"
                   [] OTHER -> x.phase
        pending == CASE ~ok -> q
                     [] c = "Disconnect" -> EmptySlots
                     [] c \in Sends -> [q EXCEPT ![i] = Kind(c)]
                     [] c \in Receives -> [q EXCEPT ![i] = "None"]
                     [] OTHER -> q
        callback == ok /\ (c = "Disconnect" \/ c \in Sends)
        op == IF c \in Sends \cup Receives THEN c \o "@" \o ToString(i) ELSE c
    IN <<op,[phase |-> phase,queue |-> pending],ok,<<phase>> \o pending,IF callback THEN <<"action">> ELSE <<>>>>

\* Each slot records its own phase. The library instead stores two prefix
\* lengths. A confirmed reply can arrive before a write receipt. Neither a
\* second packet nor the eventual dispatch may reserve the same slot twice.
GlobalArc(x,c) ==
    LET q == x.slots
        pending == {i \in DOMAIN q : q[i] \in {"Registered","Selected","Received"}}
        targets == {i \in pending : q[i] = CASE c = "Receive" -> "Selected"
                                             [] c \in {"Success","Failure"} -> "Received"
                                             [] OTHER -> "Registered"}
        first == IF 1 \in targets THEN 1 ELSE 2
        select == c \in {"Select@1","Select@2"}
        ok == ~x.closed /\ (c \in {"Submit","Disconnect"} \/
                             (targets # {} /\ (~select \/ c = "Select@" \o ToString(first))))
        after == CASE ~ok -> q
                   [] c = "Submit" -> Append(q,"Registered")
                   [] c = "Disconnect" -> [i \in DOMAIN q |-> IF i \in pending THEN "Closed" ELSE q[i]]
                   [] select -> [q EXCEPT ![first] = "Selected"]
                   [] c = "Receive" -> [q EXCEPT ![first] = "Received"]
                   [] OTHER -> [q EXCEPT ![first] = c]
        effects == IF ~ok THEN <<>> ELSE
            CASE c = "Submit" -> <<"registered">>
              [] c = "Disconnect" -> SelectSeq(<<"closed1","closed2">>,
                       LAMBDA event : IF event = "closed1" THEN 1 \in pending ELSE 2 \in pending)
              [] select \/ c = "Receive" -> <<>>
              [] OTHER -> <<c \o ToString(first)>>
        closed == x.closed \/ c = "Disconnect"
    IN <<c,[slots |-> after,closed |-> closed],ok,<<IF closed THEN "Closed" ELSE "Active">> \o after,effects>>

Initial(f) == CASE f = "HostUpdate" -> "AwaitAdvertisement"
                [] f = "Transport" -> InitialTransport
                [] f = "Channel" -> "Unallocated"
                [] f = "Sftp" -> [phase |-> "UNINITIALIZED",queue |-> EmptySlots]
                [] f = "Global" -> [slots |-> <<>>,closed |-> FALSE]
Menu(f,x) ==
    CASE f = "HostUpdate" ->
           {<<"Advertise","AdvertisementReceived",x = "AwaitAdvertisement",<<"AdvertisementReceived">>,
              IF x = "AwaitAdvertisement" THEN <<"begin">> ELSE <<>>>>}
      [] f = "Transport" -> {TransportArc(x,c) : c \in Commands}
      [] f = "Channel" ->
           IF x = "Unallocated" THEN {ChannelArc(x,c) : c \in ChannelCommands(x)}
           ELSE {ChannelArc(x,c) : c \in (DirectActions \cup OuterActions \cup {"Disconnect"})
                                     \ {"AllocateLocalOpen","AcceptRemoteOpen"}}
      [] f = "Sftp" -> {SftpArc(x,c,i) : c \in Sends \cup Receives, i \in 1..2}
                         \cup {SftpArc(x,c,1) : c \in {"Disconnect","SendInit","ReceiveVersion"}}
      [] f = "Global" -> {GlobalArc(x,c) : c \in {"Select@1","Select@2","Receive","Success","Failure","Disconnect"}
                                               \cup (IF Len(x.slots) < 2 THEN {"Submit"} ELSE {})}
Init == family \in {"Transport","Channel","Sftp","Global","HostUpdate"} /\ node = Initial(family)
Next == UNCHANGED family /\ \E arc \in Menu(family,node) : node' = arc[2]
Export == PrintT(ToJson(<<"Menu",family,node = Initial(family),node,Menu(family,node)>>))
====
