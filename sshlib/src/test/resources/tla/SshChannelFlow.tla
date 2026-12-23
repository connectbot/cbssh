---- MODULE SshChannelFlow ----
EXTENDS ChannelReference, FiniteSets

\* RFC 4254 sections 5.2-5.3. One session, independent stream FIFOs, one
\* shared receive window. The duplex profile interleaves both directions.
CONSTANT Direction, MaxInputs, Stall
Window == 4
Threshold == 2
Packet == 2
WriteSize == 5
InitialRemote == 1
\* Scale the uint32 ceiling down so one extra byte can overflow it.
MaxRemote == 6
Streams == {"Out","Err"}
Empty == [s \in Streams |-> <<>>]
VARIABLES phase, rx, tx
vars == <<phase,rx,tx>>
Init ==
    /\ phase = "OPEN"
    /\ rx = [accepted |-> <<>>, queued |-> Empty, read |-> Empty, dropped |-> Empty,
             available |-> Window, batch |-> 0, due |-> 0, advertised |-> 0]
    /\ tx = [status |-> "Idle", remote |-> InitialRemote, granted |-> 0,
             offset |-> 0, wire |-> <<>>]

\* Packet identity is its one-based position in accepted. Ignore stream
\* scheduling across stdout and stderr, but never reorder within a stream.
Receive(s,id,n) ==
    /\ phase \in Receiving /\ s \in Streams /\ n \in 1..Packet
    /\ id = Len(rx.accepted)+1 /\ id <= MaxInputs /\ n <= rx.available
    /\ rx' = [rx EXCEPT !.accepted = Append(@,<<s,n>>),
                         !.queued[s] = Append(@,id), !.available = @ - n]
    /\ UNCHANGED <<phase,tx>>

Consume(s,id,n) ==
    /\ s \in Streams /\ HeadMatches(rx.queued[s],id) /\ rx.accepted[id][2] = n
    /\ rx.due = 0
    /\ LET total == rx.batch + n
           flush == total >= Threshold /\ phase \in Receiving
       IN rx' = [rx EXCEPT !.queued[s] = Tail(@), !.read[s] = Append(@,id),
                         !.batch = IF flush THEN 0 ELSE total,
                         !.due = IF flush THEN total ELSE 0]
    /\ UNCHANGED <<phase,tx>>

\* Credit is reusable at the sendWindowAdjust callback boundary. A pending
\* update can become obsolete between consumption and admission.
Advertise(n) ==
    /\ phase \in Receiving /\ n > 0 /\ n = rx.due
    /\ rx' = [rx EXCEPT !.due = 0, !.available = @ + n, !.advertised = @ + n]
    /\ UNCHANGED <<phase,tx>>

BeginWrite ==
    /\ phase \in Sending /\ tx.status = "Idle"
    /\ tx' = [tx EXCEPT !.status = "Waiting"]
    /\ UNCHANGED <<phase,rx>>

Grant(n) ==
    /\ phase \in Live /\ n > 0 /\ tx.remote + n <= MaxRemote
    /\ tx' = [tx EXCEPT !.remote = @ + n, !.granted = @ + n]
    /\ UNCHANGED <<phase,rx>>

Min(a,b) == IF a < b THEN a ELSE b
Chunk == Min(Packet,Min(tx.remote,WriteSize - tx.offset))
Send(offset,n) ==
    /\ phase \in Sending /\ tx.status = "Waiting"
    /\ offset = tx.offset /\ n = Chunk /\ n > 0
    /\ tx' = [tx EXCEPT !.offset = @ + n, !.remote = @ - n,
                         !.wire = Append(@,<<offset,n>>),
                         !.status = IF offset+n = WriteSize THEN "Done" ELSE "Waiting"]
    /\ UNCHANGED <<phase,rx>>

CancelWrite ==
    /\ tx.status = "Waiting"
    /\ tx' = [tx EXCEPT !.status = "Cancelled"]
    /\ UNCHANGED <<phase,rx>>

Terminate(op) ==
    /\ op \in {"ReceiveEof","SendEof","ReceiveClose","SendClose"}
    /\ op \in ChannelCommands(phase)
    /\ phase' = ChannelAfter(phase,op)
    /\ tx' = IF phase' \notin Sending /\ tx.status = "Waiting"
             THEN [tx EXCEPT !.status = "Failed"] ELSE tx
    /\ LET discard == op = "SendClose"
           sealed == phase' \notin Receiving
       IN rx' = [rx EXCEPT !.queued = IF discard THEN Empty ELSE @,
                          !.dropped = IF discard THEN rx.queued ELSE @,
                          !.batch = IF sealed THEN @ + rx.due ELSE @,
                          !.due = IF sealed THEN 0 ELSE @]

ReadOne ==
    \E s \in Streams :
        /\ rx.queued[s] # <<>>
        /\ LET i == Head(rx.queued[s]) IN Consume(s,i,rx.accepted[i][2])
Drain == ~Stall /\ (ReadOne \/ Advertise(rx.due))
Worker == ~Stall /\ Send(tx.offset,Chunk)
Peer == \E n \in 1..3 : tx.granted + n <= MaxRemote + 1 /\ Grant(n)
Next ==
    \/ \E op \in {"ReceiveEof","SendEof","ReceiveClose","SendClose"} : Terminate(op)
    \/ /\ Direction \in {"Inbound","Duplex"}
       /\ (Drain \/ \E s \in Streams, n \in 1..Packet : Receive(s,Len(rx.accepted)+1,n))
    \/ /\ Direction \in {"Outbound","Duplex"}
       /\ (BeginWrite \/ Worker \/ Peer \/ CancelWrite)
Spec == Init /\ [][Next]_vars
        /\ (Direction # "Outbound" => WF_vars(Drain))
        /\ (Direction # "Inbound" => WF_vars(Worker) /\ WF_vars(Peer))

\* Independent accounting from the packet and write histories.
RECURSIVE Bytes(_)
Bytes(ids) == IF ids = <<>> THEN 0 ELSE rx.accepted[Head(ids)][2] + Bytes(Tail(ids))
Total(q) == Bytes(q["Out"]) + Bytes(q["Err"])
ByStream(s) == SelectSeq([i \in DOMAIN rx.accepted |-> i], LAMBDA i : rx.accepted[i][1] = s)
ReceiveSafety ==
    /\ \A s \in Streams : ByStream(s) = rx.read[s] \o rx.queued[s] \o rx.dropped[s]
    /\ rx.available \in 0..Window
    /\ rx.available + Total(rx.queued) + Total(rx.dropped) + rx.batch + rx.due = Window
    /\ Total(rx.read) = rx.advertised + rx.batch + rx.due
    /\ (phase \in Receiving => rx.batch < Threshold)
    /\ (phase \notin Receiving => rx.due = 0)
    /\ (phase = "CLOSE_SENT" => rx.queued = Empty)
    /\ (phase \in Live => rx.dropped = Empty)
    /\ (rx.due > 0 => rx.due >= Threshold)

RECURSIVE WireBytes(_)
WireBytes(q) == IF q = <<>> THEN 0 ELSE Head(q)[2] + WireBytes(Tail(q))
SendSafety ==
    /\ tx.remote >= 0 /\ tx.remote <= MaxRemote
    /\ tx.remote + WireBytes(tx.wire) = InitialRemote + tx.granted
    /\ tx.offset = WireBytes(tx.wire) /\ tx.offset <= WriteSize
    /\ (tx.status = "Done" <=> tx.offset = WriteSize)
    /\ (phase \notin Sending => tx.status # "Waiting")
    /\ \A i \in DOMAIN tx.wire :
        /\ tx.wire[i][2] \in 1..Packet
        /\ tx.wire[i][1] = WireBytes(SubSeq(tx.wire,1,i-1))

Progress ==
    /\ (rx.queued # Empty \/ rx.due > 0) ~> (rx.queued = Empty /\ rx.due = 0)
    /\ (tx.status = "Waiting") ~> (tx.status \in {"Done","Cancelled","Failed"})
NoDrain == IF Direction = "Inbound"
           THEN ~(rx.advertised >= Window /\ Len(rx.accepted) >= 3 /\ rx.queued = Empty /\ phase = "REMOTE_EOF")
           ELSE ~(tx.status = "Done" /\ phase = "REMOTE_EOF")
====
