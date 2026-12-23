---- MODULE WindowWitness ----
EXTENDS SshChannelFlow
VARIABLES op, exhausted
Start == Init /\ op = <<"Start",0>> /\ exhausted = FALSE
Outbound ==
    /\ \/ BeginWrite /\ op' = <<"Begin",WriteSize>>
       \/ Send(tx.offset,Chunk) /\ op' = <<"Send",Chunk>>
       \/ tx.status = "Waiting" /\ tx.remote = 0 /\ Grant(Packet) /\ op' = <<"Grant",Packet>>
    /\ UNCHANGED exhausted
NoResume == tx.status # "Done"
Step ==
    /\ \E n \in 1..Packet :
        \/ Receive("Out",Len(rx.accepted)+1,n) /\ op' = <<"Receive",n>>
        \/ (rx.queued["Out"] # <<>> /\ Consume("Out",Head(rx.queued["Out"]),n)
            /\ op' = <<"Consume",n>>)
        \/ exhausted /\ Advertise(n) /\ op' = <<"Advertise",n>>
    /\ exhausted' = (exhausted \/ rx'.available = 0)
NoRecovery == ~(exhausted /\ rx.advertised > 0 /\ rx.available = 0 /\ rx.due = 0
                /\ Len(rx.accepted) > 2 /\ op[1] = "Receive")
====
