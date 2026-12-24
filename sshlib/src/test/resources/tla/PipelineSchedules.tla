---- MODULE PipelineSchedules ----
EXTENDS ScheduleHistory
\* Observe BOTH slot states and caller states, and the ordered writer and
\* dispatch effects on one timeline. The first request is delivered to
\* the server, but the writer's transport call has not returned. The
\* second is queued. Replies during rekey wait for incoming NEWKEYS.
Pipeline(s) ==
    LET a == Last(s)
        resumed == Earlier(s,"Resume","Stop")
        buffered == Earlier(s,"First","Resume")
        answered == resumed /\ Has(s,"First")
        cancelled == Earlier(s,"Cancel","Stop") /\
                     (Earlier(s,"Cancel","Resume") \/ Earlier(s,"Cancel","First"))
        pending == IF Has(s,"Stop") THEN "Failed" ELSE "Waiting"
        one == IF answered THEN "Success" ELSE pending
        two == IF Has(s,"Second") THEN "Failure" ELSE pending
        callerOne == IF cancelled THEN "Cancelled" ELSE IF answered THEN "Port2222" ELSE pending
        callerTwo == IF Has(s,"Second") THEN "Refused" ELSE pending
        answer == <<"dispatch81","reply1">>
        \* Under this FIFO dispatcher the writer runs the post-write hook
        \* and drains before the reader resumes. Outbound keys release the
        \* queued write. Inbound keys release buffered incoming replies.
        effects == CASE a = "Pair" -> <<"register1","Enqueued1","Write1","peer2222","register2","Enqueued2">>
                     [] a = "Freeze" -> <<"rekey">>
                     [] a = "First" -> IF buffered THEN <<"buffer81">> ELSE answer
                     [] a = "Resume" /\ resumed ->
                         <<"Written1","Receipt1","OutboundKeys","Write2","Written2","Receipt2","InboundKeys">>
                         \o (IF buffered THEN answer ELSE <<>>) \o <<"peer2223">>
                     [] a = "Cancel" /\ resumed /\ cancelled -> <<"cancel1">>
                     [] a = "Second" -> <<"dispatch82","reply2">>
                     [] a = "Stop" /\ ~resumed -> <<"Failed1","Failed2">>
                     [] OTHER -> <<>>
    IN Result(s,<<one,two,callerOne,callerTwo,Has(s,"Stop"),IF resumed THEN 1 ELSE 0>>,effects)
====
