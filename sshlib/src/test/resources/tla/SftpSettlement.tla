---- MODULE SftpSettlement ----
EXTENDS Naturals
\* Each ID refers to one admission. Transport receipts and dispatcher
\* responses are independent. A late packet can arrive after cancellation.
Ids == 1..2
VARIABLES waiting, issued, written, arrived, inbox, result, closed
vars == <<waiting,issued,written,arrived,inbox,result,closed>>
Empty == [i \in Ids |-> 0]
Init == waiting = {} /\ issued = {} /\ written = {} /\ arrived = {} /\ inbox = Empty
        /\ result = Empty /\ closed = FALSE
Pending == {i \in issued : result[i] = 0}
\* A single outstanding frame can block admission of the second sender.
Queue(i) ==
    /\ ~closed /\ i \notin issued \cup waiting /\ waiting' = waiting \cup {i}
    /\ UNCHANGED <<issued,written,arrived,inbox,result,closed>>
Submit(i) ==
    /\ i \in waiting /\ Pending \subseteq written
    /\ waiting' = waiting \ {i} /\ issued' = issued \cup {i}
    /\ UNCHANGED <<written,arrived,inbox,result,closed>>
Receipt(i) ==
    /\ i \in Pending \ written /\ written' = written \cup {i}
    /\ UNCHANGED <<waiting,issued,arrived,inbox,result,closed>>
Packet(i) ==
    /\ i \in issued \ arrived /\ ~closed /\ arrived' = arrived \cup {i}
    /\ inbox' = IF i \in Pending THEN [inbox EXCEPT ![i] = i] ELSE inbox
    /\ UNCHANGED <<waiting,issued,written,result,closed>>
Finish(i,value) ==
    /\ i \in Pending
    /\ result' = [result EXCEPT ![i] = value]
    /\ inbox' = [inbox EXCEPT ![i] = 0]
    /\ UNCHANGED <<waiting,issued,written,arrived,closed>>
Deliver(i) == i \in written /\ inbox[i] # 0 /\ Finish(i,inbox[i])
\* 3 represents caller cancellation or deadline, 4 transport shutdown.
Stop ==
    /\ ~closed /\ closed' = TRUE /\ waiting' = {}
    /\ result' = [i \in Ids |-> IF i \in Pending \cup waiting THEN 4 ELSE result[i]]
    /\ inbox' = Empty /\ UNCHANGED <<issued,written,arrived>>
Work == \E i \in Ids : Submit(i) \/ Receipt(i) \/ Packet(i) \/ Deliver(i)
Next == Stop \/ Work \/ (\E i \in Ids : Queue(i) \/ Finish(i,3))
Spec == Init /\ [][Next]_vars /\ WF_vars(Work)
Correlation ==
    /\ (closed => Pending \cup waiting = {})
    /\ \A i \in Ids :
        /\ (inbox[i] # 0 => i \in Pending \cap arrived /\ inbox[i] = i)
        /\ (result[i] \in Ids => i \in written \cap arrived /\ result[i] = i)
        /\ (i \in Pending \cap arrived => inbox[i] = i)
Progress == \A i \in Ids : i \in Pending \cup waiting ~> result[i] # 0
NoBlocked == ~(waiting = {2} /\ 1 \in Pending \ written)
NoOverlap == ~(result[1] = 3 /\ 1 \in arrived /\ result[2] = 2 /\ 1 \notin written)
NoBuffered == ~(inbox[1] = 1 /\ 1 \notin written /\ result[2] = 2)
====
