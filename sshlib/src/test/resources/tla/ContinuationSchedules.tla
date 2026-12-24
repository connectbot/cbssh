---- MODULE ContinuationSchedules ----
EXTENDS ScheduleHistory
\* A continuation becomes runnable when its awaited result is available.
\* Cancellation between readiness and dispatch prevents the normal return.
RECURSIVE RunnableNames(_)
RunnableNames(q) ==
    IF Len(q) = 0 THEN "-" ELSE
    Head(q) \o (IF Len(q) = 1 THEN "" ELSE "+" \o RunnableNames(Tail(q)))

ChannelTasks(s) ==
    LET a == Last(s)
        ready == SelectSeq(<<"Cancel","Close","End","Write">>,LAMBDA k : ~Has(s,k))
        eof == Earlier(s,"End","Close")
        closed == Has(s,"Close")
        cancelled == Earlier(s,"Cancel","Write")
        result == IF ~Has(s,"Write") THEN "Waiting" ELSE IF cancelled THEN "Cancelled" ELSE "Done"
        phase == IF closed THEN "CLOSED" ELSE IF eof THEN "LOCAL_EOF" ELSE "OPEN"
        effects == CASE a = "Ready" -> <<"SEND_DATA">>
                     [] a = "Close" -> <<"CLOSE_CHANNEL","CLOSE_INBOUND_STREAMS","SEND_CLOSE","closetrue">>
                     [] a = "End" -> IF eof THEN <<"SEND_EOF","endtrue">> ELSE <<"endfalse">>
                     [] a = "Write" /\ ~cancelled -> <<"senttrue">>
                     [] OTHER -> <<>>
    IN Result(s,<<RunnableNames(ready),phase,result>>,effects)

SftpTasks(s) ==
    LET a == Last(s)
        initial == Has(s,"Buffered")
        read == initial \/ Has(s,"Reader")
        complete(k) == (Has(s,k) /\ (initial \/ Earlier(s,"Reader",k))) \/ Has(s,"Resume" \o k)
        cancelled == Earlier(s,"Cancel","A")
        result(k) == IF ~complete(k) THEN "Waiting" ELSE IF k = "A" /\ cancelled THEN "Cancelled" ELSE "Done"
        ready(k) == ~Has(s,k) \/ (read /\ ~complete(k))
        nextTasks == Only(ready("A"),"A") \o Only(ready("B"),"B")
                 \o Only(initial /\ ~Has(s,"Cancel"),"Cancel") \o Only(~read,"Reader")
        effects == CASE a \in {"Ready","Buffered"} -> <<"request1","request2">>
                     [] a \in {"A","ResumeA"} /\ complete("A") /\ ~cancelled -> <<"A103.01">>
                     [] a \in {"B","ResumeB"} /\ complete("B") -> <<"B103.02">>
                     [] OTHER -> <<>>
    IN Result(s,<<RunnableNames(nextTasks),result("A"),result("B")>>,effects)
\* Each completion makes a distinct caller runnable. Cancelling a waiting
\* coroutine cannot change the slot's outcome or shift a later reply.
GlobalTasks(s) ==
    LET a == Last(s)
        finish == Earlier(s,"Finish","Close")
        closed == Earlier(s,"Close","Finish")
        settled == finish \/ closed
        slot(ok) == IF finish THEN ok ELSE IF closed THEN "Closed" ELSE "Waiting"
        result(k,ok) == IF ~Has(s,k) THEN "Waiting"
                        ELSE IF k = "A" /\ Earlier(s,"Cancel","A") THEN "Cancelled"
                        ELSE slot(ok)
        ready == Only(~Has(s,"A") /\ (settled \/ Has(s,"Cancel")),"A")
                 \o Only(~Has(s,"B") /\ settled,"B") \o Only(~Has(s,"Cancel"),"Cancel")
                 \o Only(~Has(s,"Close"),"Close") \o Only(~Has(s,"Finish"),"Finish")
        effects == CASE a = "Ready" -> <<"registerAtrue","registerBtrue">>
                     [] a = "Finish" -> IF finish THEN <<"successtrue","failuretrue">>
                                        ELSE <<"successfalse","failurefalse">>
                     [] a = "Close" -> <<"disconnecttrue">>
                     [] OTHER -> <<>>
    IN Result(s,<<RunnableNames(ready),slot("Data2a"),slot("Failure"),
                  result("A","Data2a"),result("B","Failure")>>,effects)

\* The first operation can be in a suspended receive rather than the
\* buffer. Closing a handed-off receive returns ownership when the worker
\* is dispatched. A running owner also needs a final cancellation resume.
OwnerTasks(s) ==
    LET ran == Earlier(s,"Owner","Halt")
        halt == Has(s,"Halt")
        owner == Has(s,"Owner")
        readyA == owner \/ Has(s,"Cancel") \/ (halt /\ Has(s,"Buffered"))
        ready == Only(~Has(s,"A") /\ readyA,"A") \o Only(~Has(s,"B") /\ (owner \/ halt),"B")
                 \o Only(~Has(s,"Cancel"),"Cancel") \o Only(~halt,"Halt")
                 \o Only(~owner \/ (ran /\ halt /\ ~Has(s,"ResumeOwner")),"Owner")
        result(k) == IF ~Has(s,k) THEN "Waiting"
                     ELSE IF k = "A" /\ Earlier(s,"Cancel","A") THEN "Cancelled"
                     ELSE IF ran THEN "Done" ELSE "Failed"
        execute == Last(s) = "Owner" /\ ran
    IN Result(s,<<RunnableNames(ready),halt,result("A"),result("B")>>,
              Only(execute /\ ~Has(s,"Cancel"),"runA") \o Only(execute,"runB"))
\* Both writes have reached the peer before the transport signals completion.
\* Even after a successful signal, close can preempt the writer's resumption.
WriterTasks(s) ==
    LET a == Last(s)
        resumed == Has(s,"Writer")
        open == Earlier(s,"Writer","Close")
        success == Has(s,"Released") /\ open
        ready == Only(~Has(s,"A") /\ (resumed \/ Has(s,"Cancel")),"A")
                 \o Only(~Has(s,"B") /\ resumed,"B") \o Only(~Has(s,"Cancel"),"Cancel")
                 \o Only(~Has(s,"Close"),"Close")
                 \o Only(~resumed \/ (success /\ Has(s,"Close") /\ ~Has(s,"ResumeWriter")),"Writer")
        result(k) == IF ~Has(s,k) THEN "Waiting"
                     ELSE IF k = "A" /\ Earlier(s,"Cancel","A") THEN "Cancelled"
                     ELSE IF success THEN "Done" ELSE "Failed"
        effects == CASE a \in {"Released","Fault"} ->
                           <<"Enqueued1","Enqueued2","before1","before2","Write1","Write2","wire1","wire2">>
                     [] a = "Writer" /\ success ->
                           <<"Written1","Written2","after1","Receipt1","after2","Receipt2">>
                     [] a = "Writer" -> <<"discard1","Failed1","discard2","Failed2">> \o Only(open,"failure")
                     [] OTHER -> <<>>
    IN Result(s,<<RunnableNames(ready),result("A"),result("B"),IF resumed THEN 2 ELSE 0>>,effects)
====
