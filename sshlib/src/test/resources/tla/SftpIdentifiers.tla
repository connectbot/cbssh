---- MODULE SftpIdentifiers ----
EXTENDS Naturals, Sequences, FiniteSets
\* Scale the unsigned ID space to three values. Admission order is the
\* ghost identity of a caller. Each late input carries its original identity,
\* while dispatch sees only the wire number.
Limit == 3
Waiting == 0
Closed == Limit+2
Exhausted == Limit+3
Cancelled == Limit+4
TimedOut == Limit+5
Calls == 1..(Limit+1)
Wire == 0..(Limit-1)
VARIABLES issued, slots, results, refused, closed
vars == <<issued,slots,results,refused,closed>>
Empty == [n \in Wire |-> 0]
Init == issued = <<>> /\ slots = Empty /\ results = [i \in Calls |-> Waiting]
        /\ refused = FALSE /\ closed = FALSE
Live == {i \in DOMAIN issued : results[i] = Waiting}
Admit ==
    /\ ~closed /\ Len(issued) < Limit
    /\ LET i == Len(issued)+1
           n == i % Limit
       IN /\ issued' = Append(issued,n)
          /\ slots' = [slots EXCEPT ![n] = i]
    /\ UNCHANGED <<results,refused,closed>>
Exhaust ==
    /\ ~closed /\ ~refused /\ Len(issued) = Limit
    /\ refused' = TRUE /\ results' = [results EXCEPT ![Limit+1] = Exhausted]
    /\ UNCHANGED <<issued,slots,closed>>
Retire(i,r) ==
    /\ i \in Live
    /\ slots' = [slots EXCEPT ![issued[i]] = 0]
    /\ results' = [results EXCEPT ![i] = r]
    /\ UNCHANGED <<issued,refused,closed>>
Packet(origin) ==
    /\ origin \in DOMAIN issued /\ ~closed
    /\ LET dst == slots[issued[origin]]
       IN IF dst = 0 THEN UNCHANGED vars ELSE Retire(dst,origin)
Stop ==
    /\ ~closed /\ closed' = TRUE /\ slots' = Empty
    /\ results' = [i \in Calls |-> IF i \in Live THEN Closed ELSE results[i]]
    /\ UNCHANGED <<issued,refused>>
Next == Admit \/ Exhaust \/ Stop \/ \E i \in Calls : Packet(i)
        \/ Retire(i,Cancelled) \/ Retire(i,TimedOut)
Safety ==
    /\ Len(issued) <= Limit
    /\ \A i \in DOMAIN issued :
        /\ issued[i] = i % Limit
        /\ (i \in Live <=> slots[issued[i]] = i)
        /\ (results[i] \in Calls => results[i] = i)
    /\ Cardinality({issued[i] : i \in DOMAIN issued}) = Len(issued)
    /\ \A n \in Wire : slots[n] = 0 \/ (slots[n] \in Live /\ issued[slots[n]] = n)
    /\ (refused => Len(issued) = Limit /\ results[Limit+1] = Exhausted)
    /\ (closed => Live = {})
NoFull == ~(refused /\ Cardinality(Live) = Limit /\ slots[0] = Limit)
NoLate == ~(refused /\ results[1] = Cancelled /\ results[2] = TimedOut /\ results[3] = 3)
====
