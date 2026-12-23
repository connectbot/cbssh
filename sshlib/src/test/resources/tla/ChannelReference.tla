---- MODULE ChannelReference ----
EXTENDS SshProtocolRequirements

\* RFC 4254 section 5. Connection-owned actions have a second, outer label.
OuterActions == {"AllocateLocalOpen","OpenConfirmed","OpenFailed","SendRequest"}
DirectActions == {"AcceptRemoteOpen","ReceiveData","ReceiveEof","ReceiveClose",
    "ReceiveRequest","ReceiveRequestWithoutReply","ReceiveWindowAdjust",
    "SendClose","SendData","SendEof","SendWindowAdjust"}

ChannelCommands(s) ==
    CASE s = "Unallocated" -> {"AllocateLocalOpen","AcceptRemoteOpen"}
      [] s = "OPENING" -> {"OpenConfirmed","OpenFailed"}
      [] s = "CLOSE_SENT" -> {"ReceiveData","ReceiveEof","ReceiveClose","ReceiveRequest",
                               "ReceiveRequestWithoutReply","ReceiveWindowAdjust"}
      [] s \in Live ->
          {"ReceiveClose","SendClose","SendRequest","ReceiveRequest",
           "ReceiveRequestWithoutReply","ReceiveWindowAdjust"}
          \cup (IF s \in Sending THEN {"SendData","SendEof"} ELSE {})
          \cup (IF s \in Receiving THEN {"ReceiveData","ReceiveEof","SendWindowAdjust"} ELSE {})
      [] OTHER -> {}

ChannelAfter(s,op) ==
    CASE op = "AllocateLocalOpen" -> "OPENING"
      [] op \in {"OpenConfirmed","AcceptRemoteOpen"} -> "OPEN"
      [] op \in {"OpenFailed","ReceiveClose"} -> "CLOSED"
      [] op = "SendClose" -> "CLOSE_SENT"
      [] s = "CLOSE_SENT" -> s
      [] op = "SendEof" -> IF s = "OPEN" THEN "LOCAL_EOF" ELSE "BOTH_EOF"
      [] op = "ReceiveEof" -> IF s = "OPEN" THEN "REMOTE_EOF" ELSE "BOTH_EOF"
      [] OTHER -> s

ChannelOutput(s,op) ==
    CASE s = "CLOSE_SENT" -> IF op = "ReceiveClose" THEN {"CLOSE_CHANNEL"} ELSE {}
      [] op = "AllocateLocalOpen" -> {"SEND_OPEN"}
      [] op = "AcceptRemoteOpen" -> {"SEND_OPEN_CONFIRMATION"}
      [] op = "OpenConfirmed" -> {"COMPLETE_OPEN"}
      [] op = "OpenFailed" -> {"FAIL_OPEN"}
      [] op = "SendClose" -> {"SEND_CLOSE","CLOSE_INBOUND_STREAMS"}
      [] op = "ReceiveClose" -> {"SEND_CLOSE","CLOSE_INBOUND_STREAMS","CLOSE_CHANNEL"}
      [] op = "ReceiveEof" -> {"CLOSE_INBOUND_STREAMS"}
      [] op = "SendEof" -> {"SEND_EOF"}
      [] op = "ReceiveData" -> {"DELIVER_DATA"}
      [] op = "SendData" -> {"SEND_DATA"}
      [] op = "ReceiveWindowAdjust" -> {"ADJUST_WINDOW"}
      [] op = "SendWindowAdjust" -> {"SEND_WINDOW_ADJUST"}
      [] op = "ReceiveRequest" -> {"DELIVER_REQUEST","SEND_REQUEST_REPLY"}
      [] op = "ReceiveRequestWithoutReply" -> {"DELIVER_REQUEST"}
      [] op = "SendRequest" -> {"SEND_REQUEST"}

OuterLabel(op) ==
    CASE op = "AllocateLocalOpen" -> <<"OpenChannel", {"SendChannelOpen"}>>
      [] op = "OpenConfirmed" -> <<"ReceiveChannelOpenConfirmation", {"ReceiveChannelOpenConfirmation"}>>
      [] op = "OpenFailed" -> <<"ReceiveChannelOpenFailure", {"ReceiveChannelOpenFailure"}>>
      [] op = "SendRequest" -> <<"SendChannelRequest", {"SendChannelRequest"}>>
      [] OTHER -> <<"None",{}>>

\* Direct attempts include invalid IDs and rejected operations. Such attempts
\* must be observable no-ops. Connection-owned actions require a legal target.
ChannelInputs(phase, slots, i) ==
    IF phase = "Authenticated" /\ i \in DOMAIN slots
    THEN DirectActions \cup (OuterActions \cap ChannelCommands(slots[i]))
    ELSE DirectActions

ChannelResult(slots, authenticated, phase, i, op) ==
    IF authenticated /\ phase # "Disconnected" /\ i \in DOMAIN slots /\ op \in ChannelCommands(slots[i])
    THEN <<[slots EXCEPT ![i] = ChannelAfter(@,op)], ChannelOutput(slots[i],op)>>
    ELSE <<slots,{}>>

ChannelSource(op) ==
    IF op \in {"AllocateLocalOpen","SendRequest","SendData","SendEof","SendClose","SendWindowAdjust"}
    THEN "LocalCommand" ELSE "ParsedPacket"
====
