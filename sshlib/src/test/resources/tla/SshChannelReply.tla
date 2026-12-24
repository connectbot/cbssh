---- MODULE SshChannelReply ----
EXTENDS Naturals
\* One transmitted want-reply request. The peer may respond or close.
\* Its decision and the caller's continuation are separate transitions.
VARIABLES peer, slot, closed, shutdown, saturated, caller, delivered
vars == <<peer, slot, closed, shutdown, saturated, caller, delivered>>
Init == /\ peer = "None" /\ slot = "Pending" /\ caller = "Waiting"
        /\ closed = FALSE /\ shutdown = FALSE /\ saturated \in BOOLEAN /\ delivered = 0

Reply ==
    /\ ~closed /\ peer = "None"
    /\ peer' \in {"Success", "Refused"} /\ slot' = peer'
    /\ UNCHANGED <<closed,shutdown,saturated,caller,delivered>>
Close ==
    /\ ~closed /\ closed' = TRUE
    /\ slot' = IF slot = "Pending" THEN "Closed" ELSE slot
    /\ UNCHANGED <<peer,shutdown,saturated,caller,delivered>>
Disconnect ==
    /\ closed /\ ~shutdown /\ shutdown' = TRUE
    /\ UNCHANGED <<peer,slot,closed,saturated,caller,delivered>>
Cancel ==
    /\ caller = "Waiting" /\ caller' = "Cancelled"
    /\ UNCHANGED <<peer,slot,closed,shutdown,saturated,delivered>>
\* Returning a settled result requires neither a live worker nor a permit.
Resume ==
    /\ caller = "Waiting" /\ slot # "Pending"
    /\ caller' = slot /\ delivered' = delivered + 1
    /\ UNCHANGED <<peer,slot,closed,shutdown,saturated>>
Next == Reply \/ Close \/ Disconnect \/ Cancel \/ Resume
Spec == Init /\ [][Next]_vars /\ WF_vars(Resume)
Expected == IF peer # "None" THEN peer ELSE IF closed THEN "Closed" ELSE "Pending"
Safety == /\ slot = Expected
          /\ delivered \in 0..1
          /\ IF caller \in {"Waiting","Cancelled"} THEN delivered = 0
             ELSE delivered = 1 /\ caller = Expected /\ Expected # "Pending"
Progress == (closed \/ peer # "None") ~> (caller # "Waiting")
NoLateSuccess == ~(peer = "Success" /\ shutdown /\ saturated /\ caller = "Waiting")
NoRefusal == ~(peer = "Refused" /\ caller = "Refused" /\ saturated)
NoPendingClose == ~(peer = "None" /\ closed /\ ~shutdown /\ caller = "Closed")
NoCancelledReply == ~(peer = "Success" /\ slot = "Success" /\ caller = "Cancelled")
====
