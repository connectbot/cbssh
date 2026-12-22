---- MODULE SshTraceReplay ----
EXTENDS SshProtocolRequirements, Integers
CONSTANT Events, Scenario
VARIABLE index
Init == index = 1
Next == index < Len(Events) /\ index' = index + 1
Spec == Init /\ [][Next]_index

\* Each step checks the next observation against the preceding prefix.
current == Events[index]
kind == current[1]
id == current[2]
msg == current[3]
past == 1..(index-1)
Seen(k) == \E j \in past : Events[j][1] = k
Count(k,v) == Len(SelectSeq(SubSeq(Events,1,index-1), LAMBDA e : e[1] = k /\ e[3] = v))
Last(kinds, token) ==
    LET matches == {j \in past : Events[j][1] \in kinds /\ (token = -1 \/ Events[j][2] = token)}
    IN IF matches = {} THEN <<"None",0,0>>
       ELSE Events[CHOOSE j \in matches : \A i \in matches : i <= j]
Inbound == {"Ingress","Parsed","Buffered","Dispatch","Accepted"}
Outbound == {"Enqueued","Write","Written","Receipt","Failed"}
Channel == {"Open","RemoteClose","LocalClose","Eof"}
prior == Last(Inbound \cup Outbound \cup {"Request","Reply","Global","GlobalReply"},id)
dispatched == Last({"Dispatch","Accepted"},-1)
InPacket(types) == dispatched[1] = "Dispatch" /\ dispatched[3] \in types
channel == Last(Channel,id)[1]
kex == Count("Write",20) > Count("Write",21)
Batch == Scenario = "batch"
FailedRun == Scenario \in {"shutdown","exhausted"}
PendingFor(c) ==
    {j \in past : Events[j][1] = "Request" /\ Events[j][3] = c /\
        Last({"Request","Reply"},Events[j][2])[1] = "Request"}
PendingGlobals ==
    SelectSeq(SubSeq(Events,1,index-1),
        LAMBDA e : e[1] = "Global" /\ Last({"Global","GlobalReply"},e[2])[1] = "Global")
Destination(packet) == Last({"Recipient"},packet)
Delivered(packet) == Last({"Data"},packet)
DataPacket == {94,95}
GlobalResponses == Count("Accepted",81) + Count("Accepted",82)
ValidEvent ==
    CASE kind \in {"Ingress","Enqueued","Global","Request"} ->
            /\ prior[1] = "None"
            /\ (kind \in {"Global","Request"} => Seen("Authenticated"))
            /\ (kind = "Request" => Last(Channel,msg)[1] = "Open" /\ PendingFor(msg) = {})
      [] kind = "Parsed" -> prior[1] = "Ingress"
      [] kind = "Recipient" ->
            /\ prior[1] = "Parsed" /\ prior[3] \in DataPacket
            /\ Destination(id)[1] = "None"
      [] kind = "Buffered" -> prior = <<"Parsed",id,msg>> /\ msg >= 50
      [] kind = "Dispatch" -> prior[1] \in {"Parsed","Buffered"} /\ prior[3] = msg /\ dispatched[1] # "Dispatch"
      [] kind = "Accepted" ->
            /\ dispatched = <<"Dispatch",id,msg>>
            /\ (msg \in DataPacket =>
                /\ Destination(id)[1] = "Recipient"
                /\ IF Last(Channel,Destination(id)[3])[1] = "LocalClose"
                   THEN Delivered(id)[1] = "None"
                   ELSE Delivered(id)[1] = "Data")
            /\ (msg \in {81,82} => Count("GlobalReply",0) = GlobalResponses + 1)
            /\ (msg = 21 => Count("InboundKeys",0) = Count("Accepted",21)+1)
            /\ (msg = 6 => Count("Write",5) = 1)
            /\ (msg >= 80 => Seen("Authenticated"))
            /\ (msg = 52 => Seen("Authenticated"))
            /\ (msg = 51 => Count("Denied",0) = Count("Accepted",51)+1)
      [] kind = "Write" ->
            /\ prior = <<"Enqueued",id,msg>>
            /\ (Batch => HeadMatches(SelectSeq(SubSeq(Events,1,index-1),
                 LAMBDA e : e[1] = "Enqueued" /\ Last(Outbound,e[2])[1] = "Enqueued"), prior))
            /\ WireAllowed(kex,msg)
            /\ (msg = 21 => kex)
            /\ (msg = 5 => Seen("InboundKeys"))
            /\ (msg = 50 => Count("Accepted",6) > 0 /\ ~Seen("Authenticated"))
            /\ (msg >= 80 => Batch \/ Seen("Authenticated"))
      [] kind = "Written" -> prior = <<"Write",id,msg>>
      [] kind = "Receipt" -> prior[1] = "Written" /\
             (prior[3] = 21 => Count("Written",21) = Count("OutboundKeys",0))
      [] kind = "Failed" -> prior[1] \in {"Enqueued","Write","Written"}
      [] kind = "InboundKeys" -> InPacket({21}) /\ Count("InboundKeys",0) = Count("Accepted",21)
      [] kind = "OutboundKeys" -> Count("Written",21) = Count("OutboundKeys",0)+1
      [] kind \in {"Authenticated","Denied"} ->
            /\ InPacket(IF kind = "Authenticated" THEN {52} ELSE {51})
            /\ ~Seen("Authenticated") /\ Count("Write",50) > Count("Denied",0)
      [] kind = "Open" -> Seen("Authenticated") /\ InPacket({91}) /\ channel = "None"
      [] kind = "LocalClose" -> channel \in {"Open","Eof"}
      [] kind = "RemoteClose" -> InPacket({97}) /\ channel \in {"Open","Eof","LocalClose"}
      [] kind = "Data" ->
            /\ InPacket(DataPacket) /\ dispatched[2] = id
            /\ Destination(id) = <<"Recipient",id,msg>>
            /\ Last(Channel,msg)[1] = "Open"
            /\ Delivered(id)[1] = "None"
      [] kind = "Eof" -> InPacket({96}) /\ channel \in {"Open","LocalClose"}
      [] kind = "Cancelled" -> PendingFor(id) # {}
      [] kind = "Reply" -> InPacket({99,100}) /\ prior = <<"Request",id,msg>>
      [] kind = "GlobalCancelled" ->
            /\ HeadMatches(PendingGlobals,<<"Global",id,0>>)
            /\ Len(PendingGlobals) = 2
      [] kind = "GlobalReply" ->
            /\ InPacket({81,82}) /\ Count("GlobalReply",0) = GlobalResponses
            /\ HeadMatches(PendingGlobals,<<"Global",id,0>>)
      [] kind = "Exhausted" -> Scenario = "exhausted"
      [] kind = "End" -> index = Len(Events)
      [] OTHER -> FALSE
Complete ==
    index = Len(Events) =>
        /\ kind = "End"
        /\ (Batch \/ Seen("Authenticated"))
        /\ \A j \in past : Events[j][1] = "Enqueued" =>
              Last(Outbound,Events[j][2])[1] \in {"Receipt","Failed"}
        /\ (~FailedRun =>
             /\ \A j \in past : Events[j][1] = "Ingress" =>
                   Last(Inbound,Events[j][2])[1] = "Accepted"
             /\ \A j \in past : Events[j][1] = "Request" =>
                   Last({"Request","Reply"},Events[j][2])[1] = "Reply"
             /\ PendingGlobals = <<>>
             /\ ~kex /\ Count("InboundKeys",0) = Count("OutboundKeys",0))
        /\ CASE Batch -> Count("Receipt",0) = 2
             [] Scenario = "lifecycle" -> Seen("Denied") /\ Seen("GlobalCancelled") /\ Count("GlobalReply",0) = 2 /\
                    Seen("Data") /\ Seen("Eof") /\ Seen("LocalClose") /\
                    Last(Channel,0)[1] = "RemoteClose" /\ Last(Channel,1)[1] = "RemoteClose"
             [] Scenario = "overlap" -> Count("InboundKeys",0) = 3 /\ Seen("Data")
             [] Scenario = "cancel" -> Seen("Cancelled") /\ Seen("Reply") /\ Seen("Data")
             [] Scenario = "buffered" -> Seen("Buffered") /\ Count("InboundKeys",0) >= 2 /\ Seen("Data")
             [] Scenario = "shutdown" -> Seen("Failed")
             [] Scenario = "exhausted" -> Seen("Exhausted") /\ Seen("Failed")
             [] OTHER -> FALSE
====
