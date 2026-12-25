---- MODULE SshRequests ----
EXTENDS SshProtocolRequirements
CONSTANT Capacity, StallReply, AllowFailure
\* Global IDs followed by one request per local channel.
Global == 1..Capacity
Local == (Capacity+1)..(Capacity+2)
Ids == Global \cup Local
VARIABLES queue, waiting, cancelled, done, closed, registered, selected, arrived, replied
vars == <<queue, waiting, cancelled, done, closed, registered, selected, arrived, replied>>
Init ==
    /\ queue = <<>> /\ waiting = {} /\ cancelled = {} /\ done = {}
    /\ closed = FALSE /\ registered = <<>> /\ selected = <<>> /\ arrived = <<>> /\ replied = <<>>
Submit(i) ==
    /\ ~closed /\ i \notin waiting \cup done
    /\ waiting' = waiting \cup {i}
    /\ queue' = IF i \in Global THEN Append(queue,i) ELSE queue
    \* Independent observer in submission order, never derived from queue.
    /\ registered' = IF i \in Global THEN Append(registered,i) ELSE registered
    /\ UNCHANGED <<cancelled, done, closed, selected, arrived, replied>>
Cancel(i) ==
    /\ i \in waiting \ cancelled
    /\ cancelled' = cancelled \cup {i}
    /\ UNCHANGED <<queue, waiting, done, closed, registered, selected, arrived, replied>>
\* The writer calls beforeWrite once. A receipt can follow the peer reply.
SelectRequest(i) ==
    /\ i \in waiting \cap Global
    /\ LET j == Len(selected) - Len(replied) + 1 IN j \in DOMAIN queue /\ queue[j] = i
    /\ selected' = Append(selected,i)
    /\ UNCHANGED <<queue, waiting, cancelled, done, closed, registered, arrived, replied>>
\* Arrival reserves an eligible slot even if dispatch is delayed by rekey.
ClaimThrough(i,limit) ==
    /\ i \in waiting \cap Global
    /\ Len(arrived) < limit
    /\ queue[Len(arrived) - Len(replied) + 1] = i
    /\ arrived' = Append(arrived,i)
    /\ UNCHANGED <<queue, waiting, cancelled, done, closed, registered, selected, replied>>
Claim(i) == ClaimThrough(i,Len(selected))
Reply(i) ==
    /\ ~StallReply /\ i \in waiting
    /\ (i \in Global => Len(replied) < Len(arrived) /\ HeadMatches(queue,i))
    /\ replied' = IF i \in Global THEN Append(replied,i) ELSE replied
    /\ UNCHANGED <<registered,selected,arrived>>
    /\ waiting' = waiting \ {i}
    /\ queue' = IF i \in Global THEN Tail(queue) ELSE queue
    /\ done' = done \cup {i}
    /\ UNCHANGED <<cancelled, closed>>
Shutdown ==
    /\ AllowFailure /\ ~closed /\ closed' = TRUE
    /\ done' = done \cup waiting /\ waiting' = {} /\ queue' = <<>>
    /\ UNCHANGED <<registered, selected, arrived, replied, cancelled>>
Next == Shutdown \/ \E i \in Ids : Submit(i) \/ Cancel(i) \/ SelectRequest(i) \/ Claim(i) \/ Reply(i)
Spec == Init /\ [][Next]_vars /\ \A i \in Ids : WF_vars(SelectRequest(i)) /\ WF_vars(Claim(i)) /\ WF_vars(Reply(i))
Safety ==
    /\ Len(replied) <= Len(arrived) /\ Len(arrived) <= Len(selected) /\ Len(selected) <= Len(registered)
    /\ replied = SubSeq(arrived,1,Len(replied))
    /\ arrived = SubSeq(selected,1,Len(arrived))
    /\ selected = SubSeq(registered,1,Len(selected))
    /\ (~closed => registered = replied \o queue)
    /\ waiting \cap done = {}
    /\ cancelled \subseteq waiting \cup done
    /\ waiting \cap Global = {queue[j] : j \in DOMAIN queue}
    /\ (closed => waiting = {})
Progress == \A i \in Ids : (i \in waiting ~> i \in done)
NoDrain == ~(done = Ids /\ cancelled # {} /\ ~closed)
====
