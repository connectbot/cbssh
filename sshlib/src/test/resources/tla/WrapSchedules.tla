---- MODULE WrapSchedules ----
EXTENDS ScheduleHistory
\* Jump to 0xffffffff with ID 1 still in use. Zero is a valid ID and
\* allocation must skip the live ID, even after the signed counter wraps.
WrapStep(s) ==
    LET a == Last(s)
        issued == Has(s,"OriginalRead")
        wrap == Has(s,"Wrap")
        original == IF Earlier(s,"Cancel","Original") THEN "Cancelled"
                    ELSE IF Has(s,"Original") THEN "Data01" ELSE "Waiting"
        high == IF Has(s,"High") THEN "Data02" ELSE "Waiting"
        zero == IF Has(s,"Zero") THEN "Data03" ELSE "Waiting"
        after == IF Has(s,"After") THEN "Data04" ELSE "Waiting"
        read(id) == "send5." \o id \o ".0000000101000000000000000000000001"
        jobs == Only(issued,original) \o (IF wrap THEN <<high,zero,after>> ELSE <<>>)
        pending == Only(wrap /\ high = "Waiting","-1.READ") \o Only(wrap /\ zero = "Waiting","0.READ")
                   \o Only(issued /\ original = "Waiting","1.READ") \o Only(wrap /\ after = "Waiting","2.READ")
    IN Result(s,<<3,a # "Stop",a = "Stop">> \o jobs \o pending,
              CASE a = "Ready" -> <<"send1.3.">>
                [] a = "OriginalRead" -> <<read("1")>>
                [] a = "Wrap" -> <<read("4294967295"),read("0"),read("2")>>
                [] OTHER -> <<>>)
====
