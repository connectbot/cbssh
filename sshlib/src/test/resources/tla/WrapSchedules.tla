---- MODULE WrapSchedules ----
EXTENDS ScheduleHistory
\* Jump to 0xffffffff after a real request using ID 1. The number after
\* 0xffffffff is zero. Exhaustion is permanent even after closing all slots.
WrapStep(s) ==
    LET a == Last(s)
        issued == Has(s,"OriginalRead")
        wrap == Has(s,"Wrap")
        original == IF Earlier(s,"Cancel","Original") THEN "Cancelled"
                    ELSE IF Has(s,"Original") THEN "Data01" ELSE "Waiting"
        high == IF Has(s,"High") THEN "Data02" ELSE "Waiting"
        zero == IF Has(s,"Zero") THEN "Data03" ELSE "Waiting"
        read(id) == "send5." \o id \o ".0000000101000000000000000000000001"
        jobs == Only(issued,original) \o (IF wrap THEN <<high,zero,"Invalid">> ELSE <<>>)
                \o Only(Has(s,"Retry"),"Invalid")
        pending == Only(wrap /\ high = "Waiting","-1.READ") \o Only(wrap /\ zero = "Waiting","0.READ")
                   \o Only(issued /\ original = "Waiting","1.READ")
    IN Result(s,<<3,a # "Stop",a = "Stop">> \o jobs \o pending,
              CASE a = "Ready" -> <<"send1.3.">>
                [] a = "OriginalRead" -> <<read("1")>>
                [] a = "Wrap" -> <<read("4294967295"),read("0")>>
                [] OTHER -> <<>>)
====
