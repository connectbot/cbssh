---- MODULE ConnectionSchedules ----
EXTENDS ScheduleHistory
\* The peer owns channel numbers 7 and 8. The client owns 0 and 1.
\* Keep a cancelled OPEN in the registry until its reply. A late
\* confirmation requires a matching CLOSE using the peer's number.
Opening(s) ==
    LET a == Last(s)
        kind == IF s[1] = "Session" THEN "session" ELSE "direct-tcpip"
        terminals == {"Confirm","Refuse","Invalid","Stop"}
        cancelled == Has(s,"Cancel") /\ \A k \in terminals : Earlier(s,"Cancel",k)
        dead == Has(s,"Stop") \/ Has(s,"Duplicate")
        rejected == Has(s,"Refuse") \/ Has(s,"Invalid")
        active == Has(s,"Confirm")
        result == CASE cancelled -> "Cancelled"
                    [] ~cancelled /\ active -> "Open"
                    [] ~cancelled /\ rejected -> "Refused"
                    [] OTHER -> IF dead THEN "Failed" ELSE "Waiting"
        owned == IF dead \/ rejected \/ Has(s,"Remote") THEN "-" ELSE
                 IF ~active THEN "pending0.-" ELSE IF cancelled THEN "closing0.7" ELSE "live0.7"
        close == a = "Invalid" \/ (a = "Confirm" /\ cancelled) \/ (a = "Remote" /\ ~cancelled)
    IN Result(s,<<result,owned,dead>>,
              Only(Len(s) = 1,"open" \o kind \o "0") \o Only(close,"close7"))

Sessions(s) ==
    LET a == Last(s)
        stop == a = "Stop"
        leftClosed == Has(s,"Remote") \/ stop
        inboundClosed == leftClosed \/ Has(s,"PeerEof")
        owned == IF stop THEN "-" ELSE IF leftClosed THEN "live1.8" ELSE "live0.7+live1.8"
        result == IF Earlier(s,"Status","Signal") THEN "status23"
                  ELSE IF Has(s,"Signal") THEN "signalTERMtruemsg"
                  ELSE IF leftClosed THEN "None" ELSE "Waiting"
        global == CASE ~Has(s,"Global") -> "Idle"
                    [] Has(s,"Success") -> "Port2222"
                    [] Has(s,"Failure") -> "Refused"
                    [] OTHER -> IF stop THEN "Failed" ELSE "Pending"
        effects == CASE a = "Pair" -> <<"opensession0","opensession1">>
                     [] a = "Status" -> <<"reply99.7">>
                     [] a = "Unknown" -> <<"reply100.8">>
                     [] a = "Global" -> <<"globaltcpip-forward1">>
                     [] a = "LocalEof" -> <<"eof7">>
                     [] a = "Remote" -> <<"close7">>
                     [] a = "Left" -> <<"out0.03">>
                     [] a = "Right" -> <<"out1.04">>
                     [] a = "Error" -> <<"err1.05">>
                     [] OTHER -> <<>>
    IN Result(s,<<owned,stop,IF Has(s,"Rekey") THEN 1 ELSE 0,global,
                  result,inboundClosed,inboundClosed,IF stop THEN "None" ELSE "Waiting",stop,stop>>,effects)

\* A transmitted request owns its reply slot even when its waiter is cancelled.
\* Resume releases the caller. Busy holds all local permits, Keep leaves the
\* transport running after the last channel closes.
Exec(s) ==
    LET terminal == {"Success","Refusal","Remote","Stop"}
        settled == \E k \in terminal : Has(s,k)
        cancelled == Has(s,"Cancel") /\
                     (~Earlier(s,"Resume","Cancel") \/ \A k \in terminal : ~Earlier(s,k,"Cancel"))
        outcome == IF cancelled THEN "Cancelled"
                   ELSE IF ~settled \/ ~Has(s,"Resume") THEN "Waiting"
                   ELSE IF Has(s,"Success") THEN "Success"
                   ELSE IF Has(s,"Refusal") THEN "Refused" ELSE "Closed"
        stopped == Has(s,"Stop") \/ (Has(s,"Remote") /\ s[1] # "Keep")
        effects == CASE Len(s) = 1 -> <<"opensession0","requestexec100.1">>
                     [] Last(s) = "Remote" -> <<"close100">>
                     [] OTHER -> <<>>
    IN Result(s,<<outcome,~settled,stopped>>,effects)
\* Allow one undelivered reply for a selected request. A successful or
\* unsuccessful peer decision survives cancellation, but still waits for
\* dispatch. Expire ends the disconnect grace period for a rejected packet.
BufferedReplies(s) ==
    LET a == Last(s)
        issued == s[1] \in {"Writing","Sent"}
        decision == IF Has(s,"Success") THEN "Success" ELSE "Refusal"
        answer == a \in {"Success","Refusal"}
        settled == Has(s,"Release")
        replaced == Has(s,"Replace")
        closed == Has(s,"Expire") \/ Has(s,"Stop") \/ (replaced /\ settled)
        cancel == Earlier(s,"Cancel","Release") /\ Earlier(s,"Cancel","Expire")
        caller == CASE cancel -> "Cancelled"
                    [] replaced -> "Failed"
                    [] settled -> decision
                    [] closed -> "Failed"
                    [] OTHER -> "Waiting"
        effects == CASE answer /\ issued -> <<"Buffered" \o decision>>
                     [] a = "Release" /\ ~replaced -> <<"Dispatch" \o decision,"Settled","Accepted" \o decision>>
                     [] OTHER -> <<>>
        owner == Only(replaced,IF settled THEN "Failed" ELSE "Waiting")
    IN Result(s,<<caller,~settled /\ ~closed,closed>> \o owner,effects)
====
