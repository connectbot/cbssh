---- MODULE WriterSchedules ----
EXTENDS ScheduleHistory
\* Two ordinary packets share a full queue and a single transport batch.
\* The reserved NEWKEYS write must return before either can be selected.
\* A caller cancellation is deliberately distinct from a receipt failure.
WriterStep(s) ==
    LET a == Last(s)
        before == Prior(s)
        terminal(x) == Has(x,"Stop") \/ Has(x,"Fault") \/ Has(x,"BrokenKeys")
        stopped == terminal(before)
        keys == Earlier(s,"Keys","Stop")
        success == Earlier(s,"Return","Stop")
        cancelled == Earlier(s,"Cancel","Return") /\ Earlier(s,"Cancel","Stop")
                     /\ Earlier(s,"Cancel","Fault") /\ Earlier(s,"Cancel","BrokenKeys")
        data == CASE ~Has(s,"Queue") -> "Idle"
                  [] success -> "Done"
                  [] terminal(s) -> "Failed"
                  [] OTHER -> "Waiting"
        control == CASE ~Has(s,"Control") -> "Idle"
                     [] keys -> "Done"
                     [] terminal(s) -> "Failed"
                     [] OTHER -> "Waiting"
        permits == IF data = "Waiting" THEN 0 ELSE 2
        first == IF cancelled THEN "Cancelled" ELSE data
        events == CASE a = "Hold" \/ stopped -> <<>>
                    [] a = "Queue" -> <<"Enqueued1","Enqueued2">>
                    [] a = "Control" -> <<"Enqueued3","before3","Write3","wire3">>
                    [] a = "Keys" -> <<"Written3","after3","Receipt3","before1","before2","Write1","Write2","wire1","wire2">>
                    [] a = "Return" -> <<"Written1","Written2","after1","Receipt1","after2","Receipt2">>
                    [] a = "BrokenKeys" -> <<"discard3","Failed3","discard1","Failed1","discard2","Failed2","failure">>
                    [] a = "Fault" -> <<"discard1","Failed1","discard2","Failed2","failure">>
                    [] a = "Stop" /\ ~success -> <<"discard1","Failed1","discard2","Failed2">> \o
                                                   Only(~keys,"discard3") \o Only(~keys,"Failed3")
                    [] OTHER -> <<>>
    IN Result(s,<<first,data,control,permits>>,events)

\* First round fills the ordinary queue. Vary the second round's reader
\* credit and both replenishment orders relative to the control release.
Replenish(s) ==
    LET a == Last(s)
        second == Has(s,"ReleaseAgain")
        writers == SelectSeq(s,LAMBDA e : e \in {"FastAgain","SlowAgain"})
        token(e) == IF e = "FastAgain" THEN "fast2" ELSE "slow2"
        effects == CASE a = "Release" -> <<"control1","fast1","slow1">>
                     [] a = "ReleaseAgain" -> <<"control2">> \o [i \in DOMAIN writers |-> token(writers[i])]
                     [] second /\ a \in Members(writers) -> <<token(a)>>
                     [] OTHER -> <<>>
        count(w) == IF second /\ Has(s,w) THEN 2 ELSE IF Has(s,"Release") THEN 1 ELSE 0
    IN Result(s,<<count("FastAgain"),count("SlowAgain")>>,effects)
====
