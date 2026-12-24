---- MODULE ForwardingSchedules ----
EXTENDS ScheduleHistory
\* Ownership includes object identity, not just the current pair of recipient IDs.
Ownership(s) ==
    LET a == Last(s)
        ok == a \notin {"BindOld","PromoteOld","RemoveOld","DuplicateLocal","DuplicateRemote"}
        live == Has(s,"Promote") \/ Has(s,"Old")
        stop == a = "Stop"
        owned == IF stop THEN "-" ELSE IF live THEN "live1.7" ELSE "pending1.7"
        rejected == Cardinality(Members(s) \cap {"DuplicateLocal","DuplicateRemote"})
        workers == Only(Has(s,"Reuse"),"aborted") \o <<IF stop THEN "aborted" ELSE "running">>
                   \o [i \in 1..rejected |-> "aborted"]
    IN <<a,ok,<<owned,IF stop THEN 0 ELSE 1>> \o workers,<<>>>>

RemoteHandlers(s) ==
    LET a == Last(s)
        running == Has(s,"First") /\ ~Has(s,"Release") /\ ~Has(s,"Remove")
        active == IF ~running THEN 0 ELSE IF Has(s,"Second") THEN 2 ELSE 1
        releasing == a = "Release" /\ ~Has(s,"Remove")
        cancelling == a = "Remove" /\ ~Has(s,"Release")
        refusal(i) == <<"finish" \o i,"reject" \o i \o ".2">>
        effects == CASE a = "First" -> <<"start7">>
                     [] a = "Second" /\ Has(s,"Remove") -> <<"reject8.3">>
                     [] a = "Second" /\ ~Has(s,"Remove") -> <<"start8">> \o
                         (IF Has(s,"Release") THEN refusal("8") ELSE <<>>)
                     \* Handler work finishes before the peer drains the queued replies.
                     [] releasing -> <<"finish7">> \o Only(Has(s,"Second"),"finish8")
                                     \o <<"reject7.2">> \o Only(Has(s,"Second"),"reject8.2")
                     [] cancelling -> <<"finish7">> \o Only(Has(s,"Second"),"finish8")
                     [] OTHER -> <<>>
    IN Result(s,<<active,0,a = "Stop">>,effects)

SocksStep(s) ==
    LET a == Last(s)
        bad == Has(s,"Unsupported")
        cancelled == Earlier(s,"Cancel","Confirm") /\ Earlier(s,"Cancel","Refuse")
        confirmed == Has(s,"Confirm")
        refused == Has(s,"Refuse")
        state == CASE cancelled -> "Cancelled"
                   [] ~cancelled /\ (bad \/ refused) -> "Rejected"
                   [] ~cancelled /\ confirmed -> "Forwarding"
                   [] OTHER -> "Waiting"
        owned == IF bad \/ refused \/ a = "Stop" THEN "-" ELSE
                 IF ~confirmed THEN "pending0.-" ELSE IF cancelled THEN "closing0.7" ELSE "live0.7"
        reply == CASE a = "Unsupported" -> <<"socks05ff">>
                   [] a = "Connect" -> <<"opendirect-tcpip0","example.com.80","socks0500">>
                   [] a = "Confirm" -> IF cancelled THEN <<"close7">> ELSE <<"socks05000001000000000000">>
                   [] a = "Refuse" /\ ~cancelled -> <<"socks05010001000000000000">>
                   [] OTHER -> <<>>
    IN Result(s,<<state,owned>>,reply)
====
