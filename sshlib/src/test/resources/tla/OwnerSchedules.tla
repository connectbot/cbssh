---- MODULE OwnerSchedules ----
EXTENDS ScheduleHistory
OwnerStep(s) ==
    LET ran == Earlier(s,"Run","Stop")
        cancelled == Earlier(s,"Cancel","Run") /\ Earlier(s,"Cancel","Stop")
        result == IF ran THEN "Done" ELSE IF Has(s,"Stop") THEN "Failed" ELSE "Waiting"
        executing == Last(s) = "Run" /\ ran
    IN Result(s,<<Has(s,"Stop"),IF cancelled THEN "Cancelled" ELSE result,result>>,
              Only(executing /\ ~cancelled,"run1") \o Only(executing,"run2"))
====
