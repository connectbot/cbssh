---- MODULE SshRequests ----
EXTENDS SshProtocolRequirements
CONSTANT Capacity, StallReply, AllowFailure
\* Global IDs followed by one request per local channel.
Global == 1..Capacity
Local == (Capacity+1)..(Capacity+2)
Ids == Global \cup Local
VARIABLES queue, waiting, cancelled, done, closed, ordered
vars == <<queue, waiting, cancelled, done, closed, ordered>>
Init ==
    /\ queue = <<>> /\ waiting = {} /\ cancelled = {} /\ done = {}
    /\ closed = FALSE /\ ordered = TRUE
Submit(i) ==
    /\ ~closed /\ i \notin waiting \cup done
    /\ waiting' = waiting \cup {i}
    /\ queue' = IF i \in Global THEN Append(queue,i) ELSE queue
    /\ UNCHANGED <<cancelled, done, closed, ordered>>
Cancel(i) ==
    /\ i \in waiting \ cancelled
    /\ cancelled' = cancelled \cup {i}
    /\ UNCHANGED <<queue, waiting, done, closed, ordered>>
Reply(i) ==
    /\ ~StallReply /\ i \in waiting
    /\ (i \in Global => queue[1] = i)
    /\ ordered' = (ordered /\ (i \in Global => HeadMatches(queue,i)))
    /\ waiting' = waiting \ {i}
    /\ queue' = IF i \in Global THEN Tail(queue) ELSE queue
    /\ done' = done \cup {i}
    /\ UNCHANGED <<cancelled, closed>>
Shutdown ==
    /\ AllowFailure /\ ~closed /\ closed' = TRUE
    /\ done' = done \cup waiting /\ waiting' = {} /\ queue' = <<>>
    /\ UNCHANGED <<ordered, cancelled>>
Next == Shutdown \/ \E i \in Ids : Submit(i) \/ Cancel(i) \/ Reply(i)
Spec == Init /\ [][Next]_vars /\ \A i \in Ids : WF_vars(Reply(i))
Safety ==
    /\ ordered /\ waiting \cap done = {}
    /\ cancelled \subseteq waiting \cup done
    /\ waiting \cap Global = {queue[j] : j \in DOMAIN queue}
    /\ (closed => waiting = {})
Progress == \A i \in Ids : (i \in waiting ~> i \in done)
NoDrain == ~(done = Ids /\ cancelled # {} /\ ~closed)
====
