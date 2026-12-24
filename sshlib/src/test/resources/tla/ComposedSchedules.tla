---- MODULE ComposedSchedules ----
EXTENDS ScheduleHistory
\* SFTP v3 read: type 5, request ID, one-byte handle, offset, length.
ReadBytes(i) == "00000016050000000" \o ToString(i) \o "000000010" \o ToString(i)
                \o "000000000000000" \o ToString(i) \o "00000001"
Subsystem(s) ==
    LET a == Last(s)
        ended == Has(s,"Stop") \/ Has(s,"Remote")
        waiting == IF ended THEN "IoError" ELSE "Waiting"
        one == CASE Has(s,"First") /\ Earlier(s,"First","Cancel") -> "Data01"
                 [] Earlier(s,"Cancel","Remote") /\ Earlier(s,"Cancel","Stop") -> "Cancelled"
                 [] OTHER -> waiting
        two == IF Has(s,"Second") THEN "Data02" ELSE waiting
        effects == CASE a = "Start" -> <<"opensession0","requestsubsystem100.1","bytes100.000000050100000003">>
                     [] a = "Pair" -> <<"bytes100." \o ReadBytes(1) \o ReadBytes(2)>>
                     [] a = "Remote" -> <<"close100">>
                     [] OTHER -> <<>>
    IN Result(s, <<3,~ended,IF Has(s,"Rekey") THEN 1 ELSE 0,Has(s,"Stop")>>
                 \o (IF Has(s,"Pair") THEN <<one,two>> ELSE <<>>), effects)

\* The first reply frees a slot even when its waiter's cancellation was first.
\* The rejected submission never creates a slot. Observe every call by index.
Capacity(s) ==
    LET a == Last(s)
        replied == Has(s,"Success") \/ Has(s,"Failure")
        both == Has(s,"Success") /\ Has(s,"Failure")
        first == IF Earlier(s,"Success","Failure") THEN "Success" ELSE "Failure"
        retry == Earlier(s,first,"Retry")
        count == IF Has(s,"Retry") THEN 130 ELSE IF Has(s,"Probe") THEN 129 ELSE 128
        call(i) == CASE i = 1 /\ Earlier(s,"Cancel",first) -> "Cancelled"
                     [] i = 1 /\ replied -> IF first = "Success" THEN "Port1" ELSE "Refused"
                     [] i = 2 /\ both -> IF first = "Success" THEN "Refused" ELSE "Port2"
                     [] i = 129 \/ (i = 130 /\ ~retry) \/ Has(s,"Stop") -> "Failed"
                     [] OTHER -> "Waiting"
        request(i) == "request" \o ToString(i) \o ".1"
        effects == IF a = "Fill" THEN [i \in 1..128 |-> request(i)]
                   ELSE Only(a = "Retry" /\ retry, request(130))
    IN Result(s,<<Has(s,"Stop")>> \o [i \in 1..count |-> call(i)],effects)
====
