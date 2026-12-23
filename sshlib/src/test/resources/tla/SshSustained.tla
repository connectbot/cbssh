---- MODULE SshSustained ----
EXTENDS Sequences, Naturals
\* Two busy channels and a control producer. One outstanding packet per
\* producer. A slow reader holds its channel's only credit until consumption.
CONSTANT Fault
Data == {1,2}
Producers == Data \cup {3}
VARIABLES q, blocked, kex, tick
vars == <<q,blocked,kex,tick>>
Init == q = <<1,2,3>> /\ blocked = {} /\ kex = FALSE
        /\ tick = [i \in Producers |-> FALSE]
Read(i) ==
    /\ i \in blocked /\ ~(Fault = "Reader" /\ i = 2)
    /\ blocked' = blocked \ {i}
    /\ q' = Append(q,i) /\ UNCHANGED <<kex,tick>>
\* 3 is eligible during KEX. It immediately refills at the tail. The
\* starvation control instead lets it jump ahead of ordinary packets.
Serve ==
    LET eligible == {j \in DOMAIN q : ~kex \/ q[j] = 3}
        pos == CHOOSE j \in eligible : \A k \in eligible : j <= k
        i == q[pos]
        rest == SubSeq(q,1,pos-1) \o SubSeq(q,pos+1,Len(q))
    IN /\ tick' = [tick EXCEPT ![i] = ~@]
       /\ blocked' = IF i \in Data THEN blocked \cup {i} ELSE blocked
       /\ q' = IF i \in Data THEN rest ELSE
               IF Fault = "Priority" THEN <<3>> \o rest ELSE Append(rest,3)
       /\ UNCHANGED kex
Exchange == kex' = ~kex /\ UNCHANGED <<q,blocked,tick>>
OrdinaryOpportunity == ~kex /\ Serve
Next == Serve \/ Exchange \/ (\E i \in Data : Read(i))
Spec == Init /\ [][Next]_vars /\ WF_vars(Exchange)
        /\ (\A i \in Data : WF_vars(Read(i)))
        /\ (IF Fault = "Livelock" THEN WF_vars(Serve) ELSE SF_vars(OrdinaryOpportunity))
Safety == /\ {q[j] : j \in DOMAIN q} = Producers \ blocked
          /\ \A i,j \in DOMAIN q : q[i] = q[j] => i = j
Progress == \A i \in Producers : ([]<>tick[i]) /\ ([]<>(~tick[i]))
NoService == ~(kex /\ blocked = {} /\ (\A i \in Producers : tick[i]))
====
