---- MODULE AgentSchedules ----
EXTENDS ScheduleHistory
\* The client starts with a forwarding binding. Approve a constrained
\* signature only on the declared origin -> hop A -> user@B path and
\* for the authenticated destination's session, host key and method.
AgentBinding(s) ==
    LET a == Last(s)
        bind == a \in {"Bind","WrongHop","Forward","BadProof"}
        no == "answer0000000105"
        yes == "answer0000000106"
        approved == Has(s,"Bind") /\ a \in {"Sign","Failure","Deny"}
        effects == CASE bind -> <<"verify202122.01.02",IF a = "BadProof" THEN no ELSE yes>>
                     [] a \in {"Replay","Malformed"} -> <<no>>
                     [] approved -> <<"lookup","sign02.202122.true.0",IF a = "Sign" THEN "answer000000060e0000000107" ELSE no>>
                     [] OTHER -> <<"lookup",no>>
    IN Result(s,<<IF approved THEN 1 ELSE 0>>,effects)

AgentWorker(s) ==
    LET a == Last(s)
        active == Has(s,"Allow") /\ Has(s,"Open")
        dead == Has(s,"Stop") \/ Has(s,"WriteFault")
        closed == Has(s,"Close") \/ dead
        sent == (Earlier(s,"Return","Close") /\ Earlier(s,"Return","Stop")) \/ Earlier(s,"Throw","Close")
        release == a \in {"Return","Throw"} /\ sent
        twice == Has(s,"Again") /\ sent
        calls == IF twice THEN 2 ELSE IF Has(s,"Ask") THEN 1 ELSE 0
        busy == calls > 0 /\ ~closed /\ ~sent
        owned == IF active /\ ~closed THEN "live0.7" ELSE "-"
        packet == IF a = "Throw" THEN "bytes7.0000000105" ELSE "bytes7.000000050c00000000"
        effects == CASE a = "Open" -> <<IF active THEN "accept7.0" ELSE "reject7.3">>
                     [] a = "Ask" -> <<"begin">>
                     \* After a local write receipt the worker may process
                     \* the next request before the peer consumes that reply.
                     [] release -> <<"end","credit7.5">> \o
                                  (IF twice THEN <<"begin","end",packet,"credit7.5",packet>> ELSE <<packet>>)
                     [] a = "WriteFault" -> <<"end">>
                     [] a = "Close" -> Only(~sent,"end") \o <<"close7">>
                     [] a = "Stop" /\ ~Has(s,"Close") /\ ~Has(s,"WriteFault") /\ ~sent /\ calls > 0 -> <<"end">>
                     [] OTHER -> <<>>
    IN Result(s,<<calls,busy,owned,dead>>,effects)
====
