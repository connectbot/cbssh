---- MODULE ChannelSchedules ----
EXTENDS ScheduleHistory
\* Two FIFO writers of three bytes, a two-byte packet limit and zero initial
\* credit. Each grant admits one complete writer, unless already terminated.
Grants(s) == SelectSeq(s, LAMBDA a : a \in {"GrantA","GrantB"})
Sends(s) ==
    LET revoked == Has(s,"Remote") \/ Has(s,"Eof")
        canSend == SelectSeq(s,LAMBDA a : a \in {"GrantA","GrantB"}
                           /\ Earlier(s,a,"Remote") /\ Earlier(s,a,"Eof"))
        cancel == Earlier(s,"Cancel","Eof") /\ Earlier(s,"Cancel","Remote")
                  /\ Earlier(s,"Cancel","GrantA") /\ Earlier(s,"Cancel","GrantB")
        waiting == IF revoked THEN "Closed" ELSE "Blocked"
        one == IF cancel THEN "Cancelled" ELSE IF canSend # <<>> THEN "Sent" ELSE waiting
        two == IF Len(canSend) >= (IF cancel THEN 1 ELSE 2) THEN "Sent" ELSE waiting
    IN <<one,two>>
SendStep(s) ==
    LET a == Last(s)
        states == Sends(s)
        was == Sends(Prior(s))
        chunk(i) == IF states[i] = "Sent" /\ was[i] # "Sent"
                    THEN <<"chunk" \o ToString(i) \o "a","chunk" \o ToString(i) \o "b">> ELSE <<>>
        ok == ~(Has(Prior(s),"Remote") /\ a \in {"GrantA","GrantB"})
        count == Cardinality({g \in Members(Grants(s)) : Earlier(s,g,"Remote")})
        spent == Cardinality({i \in 1..2 : states[i] = "Sent"})
        credit == (count-spent)*3
        terminal == CASE a = "Eof" -> <<"eof7">>
                      [] a = "Remote" -> <<"close7","retire1">>
                      [] a = "Close" -> <<"close7">>
                      [] OTHER -> <<>>
    IN <<a,ok,Append(states,credit),chunk(1) \o chunk(2) \o terminal>>

\* Each stream consumes half the inbound window. Credit is released only
\* on delivery. Peer closure preserves unread bytes. Local abort abandons them.
StreamStep(s) ==
    LET a == Last(s)
        read == a \in {"Out","Err"}
        delivered(x) == Earlier(s,x,"Abort")
        eligible(x) == delivered(x) /\ Earlier(s,x,"Remote") /\ Earlier(s,x,"PeerEof")
        available == 2 * Cardinality({x \in {"Out","Err"} : delivered(x)})
        retained(x) == eligible(x) /\ ~Has(s,"Release" \o x)
        status(x) == IF ~Has(s,x) THEN "Unread" ELSE IF delivered(x) THEN x ELSE "Closed"
        close == a \in {"Remote","Abort"} /\ ~Has(Prior(s),"Remote") /\ ~Has(Prior(s),"Abort")
        effects == Only(read /\ delivered(a),"read" \o a) \o Only(read /\ eligible(a),"credit7x2")
                   \o Only(close,"close7") \o Only(a = "Remote","retire1")
    IN <<a,a # "Overflow",<<status("Out"),status("Err"),available,retained("Out"),retained("Err"),
                           ~Has(s,"Remote") /\ ~Has(s,"Abort")>>,effects>>
====
