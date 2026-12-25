---- MODULE KeyEpochs ----
EXTENDS Naturals
\* Epoch zero is the clear transport. Project away negotiation packets
\* after a nonzero counter prefix. Each Stage stands for a verified exchange.
\* A peer may answer before our NEWKEYS transport write returns. The next
\* negotiation cannot finish until the writer can send its other KEX packets.
Limit == 3
VARIABLES strict, k, tx, rx, data, packet, closed
vars == <<strict,k,tx,rx,data,packet,closed>>
Init ==
    /\ strict \in BOOLEAN
    /\ k = [started |-> 0, staged |-> 0, sent |-> 0, returned |-> 0, gates |-> 0]
    /\ tx = [epoch |-> 0, pos |-> 2, pending |-> FALSE]
    /\ rx = tx
    /\ data = [state |-> "Idle", cancelled |-> FALSE, key |-> 0, started |-> 0]
    /\ packet = [state |-> "Idle", key |-> 0, target |-> 0]
    /\ closed = FALSE

Begin ==
    /\ k.started < Limit /\ k.started = rx.epoch /\ packet.state # "Buffered"
    /\ k' = [k EXCEPT !.started = @ + 1, !.gates = @ + 1]
    /\ UNCHANGED <<tx,rx,data,packet>>
Stage ==
    /\ k.staged < k.started /\ k.staged = tx.epoch
    /\ k' = [k EXCEPT !.staged = @ + 1]
    /\ tx' = [tx EXCEPT !.pending = TRUE]
    /\ rx' = [rx EXCEPT !.pending = TRUE]
    /\ UNCHANGED <<data,packet>>
SendKeys ==
    /\ k.sent < k.staged /\ data.state # "Writing"
    /\ k' = [k EXCEPT !.sent = @ + 1]
    /\ UNCHANGED <<tx,rx,data,packet>>
ReturnKeys ==
    /\ k.returned < k.sent
    /\ k' = [k EXCEPT !.returned = @ + 1]
    /\ tx' = [tx EXCEPT !.pos = @ + 1]
    /\ UNCHANGED <<rx,data,packet>>
InstallTx ==
    /\ tx.pending /\ k.returned > tx.epoch
    /\ tx' = [epoch |-> k.staged, pos |-> IF strict THEN 0 ELSE tx.pos, pending |-> FALSE]
    /\ k' = [k EXCEPT !.gates = @ - 1]
    /\ UNCHANGED <<rx,data,packet>>
InstallRx ==
    /\ rx.pending
    /\ rx' = [epoch |-> k.staged, pos |-> IF strict THEN 0 ELSE rx.pos + 1, pending |-> FALSE]
    /\ UNCHANGED <<k,tx,data,packet>>

\* This is an admitted write. Cancellation detaches its caller. It cannot
\* retract the packet or release its gate. Selection fixes the outgoing key.
Admit ==
    /\ rx.epoch > 0 /\ data.state = "Idle"
    /\ data' = [data EXCEPT !.state = "Queued"]
    /\ UNCHANGED <<k,tx,rx,packet>>
Cancel ==
    /\ data.state \in {"Queued","Writing"} /\ ~data.cancelled
    /\ data' = [data EXCEPT !.cancelled = TRUE]
    /\ UNCHANGED <<k,tx,rx,packet>>
SelectData ==
    /\ data.state = "Queued" /\ k.gates = 0
    /\ data' = [data EXCEPT !.state = "Writing", !.key = tx.epoch, !.started = k.started]
    /\ UNCHANGED <<k,tx,rx,packet>>
ReturnData ==
    /\ data.state = "Writing"
    /\ data' = [data EXCEPT !.state = "Done"]
    /\ tx' = [tx EXCEPT !.pos = @ + 1]
    /\ UNCHANGED <<k,rx,packet>>

\* One authenticated application packet can arrive during a rekey. Only
\* dispatch is deferred. Decryption and the counter advance have happened.
ReadData ==
    /\ rx.epoch > 0 /\ packet.state = "Idle"
    /\ packet' = [state |-> IF rx.epoch < k.started THEN "Buffered" ELSE "Done",
                  key |-> rx.epoch, target |-> k.started]
    /\ rx' = [rx EXCEPT !.pos = @ + 1]
    /\ UNCHANGED <<k,tx,data>>
Dispatch ==
    /\ packet.state = "Buffered" /\ rx.epoch = packet.target
    /\ packet' = [packet EXCEPT !.state = "Done"]
    /\ UNCHANGED <<k,tx,rx,data>>
Stop ==
    /\ ~closed /\ closed' = TRUE
    /\ tx' = [tx EXCEPT !.pending = FALSE]
    /\ rx' = [rx EXCEPT !.pending = FALSE]
    /\ data' = [data EXCEPT !.state = IF @ \in {"Queued","Writing"} THEN "Failed" ELSE @]
    /\ packet' = [packet EXCEPT !.state = IF @ = "Buffered" THEN "Discarded" ELSE @]
    /\ UNCHANGED <<strict,k>>

Advance == ~closed /\ UNCHANGED <<strict,closed>> /\
           (Stage \/ SendKeys \/ ReturnKeys \/ InstallTx \/ InstallRx \/ SelectData \/ ReturnData \/ Dispatch)
Next == Stop \/ Advance \/ (~closed /\ UNCHANGED <<strict,closed>> /\ (Begin \/ ReadData \/ Admit \/ Cancel))
Spec == Init /\ [][Next]_vars /\ WF_vars(Advance)

Settled == data.state \notin {"Queued","Writing"} /\ packet.state # "Buffered"
Progress == <>[](Settled /\ (closed \/ (tx.epoch = k.started /\ rx.epoch = k.started)))
One(b) == IF b THEN 1 ELSE 0
Safety ==
    /\ tx.epoch <= k.returned /\ k.returned <= k.sent /\ k.sent <= k.staged
    /\ rx.epoch <= k.staged /\ k.staged <= k.started /\ k.started <= Limit
    /\ k.staged <= tx.epoch + 1 /\ k.started <= rx.epoch + 1
    /\ k.gates + tx.epoch = k.started
    /\ tx.pending = (~closed /\ tx.epoch < k.staged)
    /\ rx.pending = (~closed /\ rx.epoch < k.staged)
    /\ data.key = data.started /\ (data.state = "Writing" => k.sent = tx.epoch)
    /\ (packet.state = "Done" => rx.epoch >= packet.target)
    /\ (closed => Settled)
    /\ tx.pos = (IF strict /\ tx.epoch > 0
                 THEN k.returned - tx.epoch + One(data.state = "Done" /\ data.key = tx.epoch)
                 ELSE 2 + k.returned + One(data.state = "Done"))
    /\ rx.pos = (IF strict /\ rx.epoch > 0
                 THEN One(packet.key = rx.epoch)
                 ELSE 2 + rx.epoch + One(packet.key > 0))

NoOverlap == ~(k.started = Limit /\ k.gates = 2 /\ rx.epoch = 2 /\ k.sent = 2 /\ k.returned = 1)
NoTransfer == ~(strict /\ tx.epoch = Limit /\ data.key = Limit /\ data.cancelled /\ data.state = "Done"
                /\ packet.key = 2 /\ packet.target = Limit /\ packet.state = "Done")
NoDiscard == ~(closed /\ k.staged > tx.epoch /\ packet.state = "Discarded" /\ data.state = "Failed")
====
