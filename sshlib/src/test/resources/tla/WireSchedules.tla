---- MODULE WireSchedules ----
EXTENDS ScheduleHistory
Identification(s) ==
    LET a == Last(s)
        ok == a \in {"LF","CRLF","Repeated","Legacy","Limit"}
        remaining == CASE a \in {"Nul","Stray"} -> 5
                       [] a = "Truncated" -> 0
                       [] OTHER -> 4
        size == CASE a = "Limit" -> 250
                  [] a \in {"Repeated","Legacy"} -> 7
                  [] a = "CRLF" -> 6
                  [] OTHER -> 5
    IN <<a,ok,<<remaining>>,IF ok THEN <<"version" \o ToString(size),"next0000000c">> ELSE <<>>>>

FrameLength(s) ==
    LET a == Last(s)
        ok == a \in {"Min","Limit"}
        body == a \notin {"Below","Above","Negative"}
        read == body /\ a # "Truncated"
        count == CASE a = "Limit" -> 35000
                   [] a = "Truncated" -> 12
                   [] OTHER -> 6
        message == IF a = "Limit" THEN "Parsed1.2" ELSE "Parsed1.21"
        effects == <<"read4">> \o Only(body,"read" \o ToString(count))
                 \o (IF ok THEN <<"Ingress1.0",message>> ELSE <<>>)
    IN <<a,ok,<<IF read THEN 1 ELSE 0,IF a = "Truncated" THEN 2 ELSE 0>>,effects>>

Protection(s) ==
    LET a == Last(s)
        n == Len(s) - 1
        ok == a \notin {"BadField","BadTag","Truncated"}
        acceptedFrame == n > 0 /\ (ok \/ a = "BadField")
        effects == Only(acceptedFrame,"Ingress" \o ToString(n) \o ".0")
                 \o (IF ok /\ n > 0 THEN <<"Parsed" \o ToString(n) \o ".94",
                                           "Recipient" \o ToString(n) \o ".7",
                                           "data" \o ToString(n-1) \o ".7.0708">>
                    ELSE <<>>)
    IN <<a,ok,<<n,IF n = 0 \/ acceptedFrame THEN n ELSE n-1>>,effects>>
====
