---- MODULE AuthenticationSchedules ----
EXTENDS ScheduleHistory
Authentication(s) ==
    LET a == Last(s)
        strategy == Has(s,"Discover")
        direct == Has(s,"Keyboard")
        retry == Has(s,"Retry")
        started == direct \/ strategy \/ Has(s,"Password")
        unsolicited == ~started /\ Has(s,"Success")
        dead == Has(s,"Stop") \/ Has(s,"Duplicate") \/ unsolicited
        success == started /\ Has(s,"Success")
        failed == Has(s,"Reject") \/ Has(s,"Withdraw")
        done == success \/ failed
        secondary == IF success THEN "Success" ELSE IF dead THEN "Error" ELSE "Waiting"
        result == CASE ~started -> "Idle"
                    [] Has(s,"Cancel") -> "Cancelled"
                    [] failed /\ ~Has(s,"Cancel") ->
                       IF Has(s,"Withdraw") THEN "Methodskeyboard-interactive" ELSE "Methodspassword"
                    [] OTHER -> secondary
        second == IF retry THEN secondary ELSE IF Has(s,"Overlap") \/ Has(s,"Compete") THEN "Error" ELSE "Idle"
        prompt == direct /\ Has(s,"Challenge") /\ ~Has(s,"Answer") /\ ~Has(s,"Cancel") /\ ~dead
        pending == ~dead /\ ((started /\ ~done) \/ (retry /\ ~success))
        phase == IF dead THEN "Disconnected" ELSE IF success THEN "Authenticated"
                 ELSE IF pending THEN "Authenticating" ELSE "AuthenticationReady"
        \* Byte debt survives a rejected attempt. Time spent logging in does
        \* not count toward the first interval. Observe completed exchanges.
        byteDue == success /\ Has(s,"ByteLimit")
        timerDue == success /\ Earlier(s,"Success","Deadline") /\ Has(s,"Deadline")
        exchanges == IF byteDue \/ timerDue \/ Has(s,"Rekey") THEN 1 ELSE 0
        effects == CASE a = "WrongRole" -> <<IF success THEN "unimplemented5" ELSE "unimplemented4">>
                     [] a = "Discover" -> <<"requestnone">>
                     [] a = "Offer" -> <<"offerkeyboard-interactive+password","requestkeyboard-interactive">>
                     [] a = "Withdraw" -> <<"offerkeyboard-interactive">>
                     [] a = "Challenge" -> IF strategy THEN <<"promptloginOTPfalse","response1">>
                                           ELSE <<"enterloginOTPfalse">>
                     [] a = "Answer" /\ ~Has(s,"Cancel") -> <<"leave","response1">>
                     [] a = "Cancel" /\ ~Has(s,"Answer") -> <<"leave">>
                     [] a = "Keyboard" -> <<"requestkeyboard-interactive">>
                     [] a \in {"Partial","Fallback"} -> <<"offerpassword","password","requestpassword">>
                     [] a = "Reject" /\ strategy -> <<"offerpassword">>
                     [] a \in {"Password","Retry"} -> <<"requestpassword">>
                     [] OTHER -> <<>>
    IN Result(s,<<result,second,prompt,pending,phase,exchanges,dead>>,effects)
====
