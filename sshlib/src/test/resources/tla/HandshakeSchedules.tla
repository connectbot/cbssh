---- MODULE HandshakeSchedules ----
EXTENDS ScheduleHistory
\* Repeated exchanges must retain strict negotiation and the session ID.
\* Neither timeout nor cancellation can be revived by a late trust decision.
Handshake(s) ==
    LET a == Last(s)
        mode == s[1]
        opening == Len(s) = 1
        held == mode \in {"Finite","Unlimited"}
        strict == mode = "Strict"
        rekey == a \in {"Rekey","Again"}
        rounds == Cardinality(Members(s) \cap {"Rekey","Again"})
        aborts == IF mode = "Finite" THEN {"Cancel","Expire"} ELSE {"Cancel"}
        finish == IF held THEN aborts \cup {"Release"} ELSE {}
        first == {k \in finish : Has(s,k) /\ \A j \in finish \ {k} : Earlier(s,k,j)}
        mismatch == mode \in {"Mismatch","Restricted"}
        invalid == mode \in {"BadProof","EarlyStrict","Truncated"}
        result == CASE mismatch -> "Mismatch"
                    [] invalid -> "ProtocolError"
                    [] mode = "Deny" -> "Rejected"
                    [] "Cancel" \in first -> "Cancelled"
                    [] "Expire" \in first -> "Expired"
                    [] held /\ first = {} -> "Waiting"
                    [] OTHER -> "Connected"
        up == result = "Connected" /\ a # "Stop"
        dead == a = "Stop" \/ result \notin {"Connected","Waiting"}
        seq == IF strict THEN (IF rounds = 0 THEN 1 ELSE 0) ELSE 4 + 3 * rounds
        counters == IF up THEN <<IF mode = "Hybrid" THEN "mlkem768x25519-sha256" ELSE "curve25519-sha256",
                                strict,seq,seq + (IF mode = "EarlyPlain" THEN 1 ELSE 0),rounds,TRUE>> ELSE <<>>
        initial == opening \/ rekey
        proof == initial /\ ~mismatch /\ mode # "EarlyStrict"
        activate == up /\ (rekey \/ opening \/ (a = "Release" /\ held))
        effects == Only(initial,"send20") \o Only(opening /\ mode = "EarlyStrict","send1")
              \o Only(proof,"send30") \o Only(proof /\ invalid,"send1")
              \o Only(proof /\ ~invalid,"trustssh-ed25519")
              \o Only(a \in first,"released")
              \o (IF activate THEN <<"send21","OutboundKeys","InboundKeys">> ELSE <<>>)
              \o Only(activate /\ ~rekey,"send5")
    IN Result(s,<<result,result = "Waiting",dead>> \o counters,effects)
====
