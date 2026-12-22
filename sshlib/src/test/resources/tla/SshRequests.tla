---- MODULE SshRequests ----
EXTENDS SshProtocolRequirements
CONSTANT Capacity, StallReply, AllowFailure
\* Global IDs followed by one request per local channel.
Global == 1..Capacity
Local == (Capacity+1)..(Capacity+2)
Ids == Global \cup Local
VARIABLES queue, waiting, cancelled, done, closed, issued, replied
vars == <<queue, waiting, cancelled, done, closed, issued, replied>>
Init ==
    /\ queue = <<>> /\ waiting = {} /\ cancelled = {} /\ done = {}
    /\ closed = FALSE /\ issued = <<>> /\ replied = <<>>
Submit(i) ==
    /\ ~closed /\ i \notin waiting \cup done
    /\ waiting' = waiting \cup {i}
    /\ queue' = IF i \in Global THEN Append(queue,i) ELSE queue
    \* Independent observer in submission order, never derived from queue.
    /\ issued' = IF i \in Global THEN Append(issued,i) ELSE issued
    /\ UNCHANGED <<cancelled, done, closed, replied>>
Cancel(i) ==
    /\ i \in waiting \ cancelled
    /\ cancelled' = cancelled \cup {i}
    /\ UNCHANGED <<queue, waiting, done, closed, issued, replied>>
Reply(i) ==
    /\ ~StallReply /\ i \in waiting
    /\ (i \in Global => queue[1] = i)
    /\ replied' = IF i \in Global THEN Append(replied,i) ELSE replied
    /\ UNCHANGED issued
    /\ waiting' = waiting \ {i}
    /\ queue' = IF i \in Global THEN Tail(queue) ELSE queue
    /\ done' = done \cup {i}
    /\ UNCHANGED <<cancelled, closed>>
Shutdown ==
    /\ AllowFailure /\ ~closed /\ closed' = TRUE
    /\ done' = done \cup waiting /\ waiting' = {} /\ queue' = <<>>
    /\ UNCHANGED <<issued, replied, cancelled>>
Next == Shutdown \/ \E i \in Ids : Submit(i) \/ Cancel(i) \/ Reply(i)
Spec == Init /\ [][Next]_vars /\ \A i \in Ids : WF_vars(Reply(i))
Safety ==
    /\ replied = SubSeq(issued,1,Len(replied))
    /\ (~closed => issued = replied \o queue)
    /\ waiting \cap done = {}
    /\ cancelled \subseteq waiting \cup done
    /\ waiting \cap Global = {queue[j] : j \in DOMAIN queue}
    /\ (closed => waiting = {})
Progress == \A i \in Ids : (i \in waiting ~> i \in done)
NoDrain == ~(done = Ids /\ cancelled # {} /\ ~closed)
====
