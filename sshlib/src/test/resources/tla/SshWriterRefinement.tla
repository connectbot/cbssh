---- MODULE SshWriterRefinement ----
EXTENDS SshWriter
CONSTANT Steps, Blocked
VARIABLE pc
Start == Init /\ pc = 0

\* The fixture controls one gate directly without sending KEX packets.
SetGate(value) ==
    /\ ~closed /\ gate # value /\ gate' = value
    /\ UNCHANGED <<reserved, cancelled, inbound, pending, active, sent,
                   settled, failed, wire, closed, valid>>

Advance ==
    /\ pc < Len(Steps)
    /\ pc' = pc + 1
    /\ LET op == Steps[pc+1][1]
           i == Steps[pc+1][2]
       IN CASE op = "Hold" -> SetGate(TRUE)
            [] op = "Release" -> SetGate(FALSE)
            [] op = "Admit" -> i \in Data /\ Admit(i)
            [] op = "Enqueue" -> i \in Data /\ Enqueue(i)
            [] op = "Cancel" -> i = 1 /\ Cancel
            [] op = "Select" -> Select
            [] op = "Write" -> Write
            [] op = "Receipt" -> HeadMatches(active,i) /\ ReceiptN(1)
            [] op = "Shutdown" -> Shutdown
            [] OTHER -> FALSE

StateMatches ==
    pc > 0 =>
        SubSeq(Steps[pc],3,10) =
            <<pending, active, settled, failed,
              Capacity - Cardinality(reserved \cup Members(pending) \cup Members(active)),
              IF gate THEN 1 ELSE 0, closed, cancelled>>

CanStep == IF pc < Len(Steps) THEN ENABLED Advance
           ELSE /\ closed /\ ~gate /\ cancelled = {1}
                /\ IF Blocked THEN failed = Data /\ sent = {}
                   ELSE settled = Data
====
