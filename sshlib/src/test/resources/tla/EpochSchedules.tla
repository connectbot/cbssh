---- MODULE EpochSchedules ----
EXTENDS ScheduleHistory
\* Hold the client NEWKEYS writes after peer delivery. Begin the next
\* exchange before the first transport return, then release them in order.
\* Positions count real KEX, authentication, channel-open and data packets.
EpochStep(s) ==
    LET a == Last(s)
        bit(b) == IF b THEN 1 ELSE 0
        strict == Head(s) \in {"Strict","StrictGcm"}
        hold == Has(s,"Hold")
        begin == Has(s,"Begin")
        first == Has(s,"First")
        last == Has(s,"Last")
        read == Has(s,"Read")
        rounds == bit(hold) + bit(first)
        gates == bit(hold) + bit(begin) - bit(first) - bit(last)
        closed == Has(s,"Stop") \/ Has(s,"FailFirst") \/ Has(s,"FailLast")
        cancelled == \A e \in {"Last","Stop","FailFirst","FailLast"} : Earlier(s,"Cancel",e)
        result == CASE ~Has(s,"Queue") -> "Idle"
                    [] cancelled -> "Cancelled"
                    [] last -> "Done"
                    [] closed -> "Failed"
                    [] OTHER -> "Waiting"
        tx == CASE ~strict -> 6 + 2*bit(hold) + 3*bit(first) + 2*bit(last)
                [] last -> 1
                [] first -> 2
                [] hold -> 5
                [] OTHER -> 3
        rx == CASE ~strict -> 6 + 3*bit(hold) + bit(begin) + 2*bit(first) + bit(read)
                [] first -> bit(read /\ Earlier(s,"First","Read"))
                [] hold -> bit(begin) + bit(read)
                [] OTHER -> 3
        pending == bit(hold /\ ~last /\ ~closed)
        live == IF closed THEN <<>> ELSE <<strict,gates,tx,rx,TRUE>>
        buffered == Earlier(s,"Begin","Read") /\ Earlier(s,"Read","First")
        deliver == <<"DispatchData","AcceptedData","read09">>
        stage == <<"Staged","EnqueuedKeys","WriteKeys","InboundKeys">>
        release == <<"WrittenKeys","OutboundKeys","ReceiptKeys">>
        effects == CASE a = "Hold" -> stage
                     [] a = "Queue" -> <<"EnqueuedData">>
                     [] a = "First" -> release \o stage \o (IF buffered THEN deliver ELSE <<>>)
                     [] a = "Read" -> IF buffered THEN <<"BufferedData">> ELSE deliver
                     [] a = "Last" -> release \o <<"WriteData","WrittenData","ReceiptData","bytes100.05">>
                     [] a \in {"Stop","FailFirst","FailLast"} /\ ~last -> <<"FailedKeys","FailedData">>
                     [] OTHER -> <<>>
    IN Result(s,<<result,closed,rounds,FALSE,pending,0>> \o live,effects)
====
