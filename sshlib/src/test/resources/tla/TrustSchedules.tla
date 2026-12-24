---- MODULE TrustSchedules ----
EXTENDS ScheduleHistory
CertificateStep(s) ==
    LET ok == Last(s) \in {"First","Last","Known"}
    IN <<Last(s),ok,<<ok>>,<<>>>>

\* Only a verified proof may start persistence. The old key remains usable
\* until the write callback returns, including timeout or closure while suspended.
TrustStep(s) ==
    LET a == Last(s)
        live == ~Has(s,"Stop") /\ ~Has(s,"Timeout")
        start == a = "Proof" /\ live
        committed == Has(s,"Proof") /\ Has(s,"Release") /\
            \A abort \in {"Stop","Timeout"} :
                Earlier(s,"Proof",abort) /\ Earlier(s,"Release",abort)
        finish == committed /\ a \in {"Proof","Release"}
        port == IF ~Has(s,"Forward") THEN "Idle" ELSE IF Has(s,"Granted") THEN "Port2345" ELSE "Waiting"
        effects == Only(a = "Forward","tcpip-forward1") \o Only(a = "Offer","hostkeys-prove-00@openssh.com1")
              \o Only(start,"add") \o (IF finish THEN <<"persist","retire">> ELSE <<>>)
    IN Result(s,<<committed,committed,port,Has(s,"Stop")>>,effects)
====
