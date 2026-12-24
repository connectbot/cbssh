---- MODULE ExtensionSchedules ----
EXTENDS ScheduleHistory
\* Initial capability bits persist. A second EXT_INFO can replace the
\* algorithm list. All further announcements are ignored.
ExtensionStep(s) ==
    LET a == Last(s)
        full == Has(s,"Full")
        dead == a = "Stop"
        sent == Has(s,"Pair")
        ending == IF dead THEN "Failed" ELSE "Waiting"
        one == IF ~full THEN "Unsupported"
               ELSE IF Earlier(s,"Cancel","One") THEN "Cancelled"
               ELSE IF Has(s,"One") THEN "Success" ELSE ending
        two == IF ~full THEN "Unsupported" ELSE IF Has(s,"Two") THEN "Success" ELSE ending
        count == IF sent THEN (IF one = "Waiting" THEN 1 ELSE 0) + (IF two = "Waiting" THEN 1 ELSE 0) ELSE 0
        sig == IF Has(s,"Update") THEN "rsa-sha2-256" ELSE "ssh-ed25519"
        probes == IF sent THEN <<one,two>> ELSE <<>>
        effects == IF a = "Pair" /\ full THEN <<"ping0000000000000000","ping0000000000000001">> ELSE <<>>
    IN Result(s,<<full,full,sig,dead,count>> \o probes,effects)
====
