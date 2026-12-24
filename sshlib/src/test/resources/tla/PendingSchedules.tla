---- MODULE PendingSchedules ----
EXTENDS FileSchedules
\* One read and a directory listing. Observe the actual live request kinds
\* as well as application results. An old status for ID 7 must change neither.
PendingStep(s) ==
    LET a == Last(s)
        first == CHOOSE i \in DOMAIN s : s[i] \in {"First","Cancel","Timeout","Close"} /\
                 \A j \in 1..(i-1) : s[j] \notin {"First","Cancel","Timeout","Close"}
        one == IF Members(s) \cap {"First","Cancel","Timeout","Close"} = {} THEN "Waiting"
               ELSE CASE s[first] = "First" -> "Data08"
                      [] s[first] = "Cancel" -> "Cancelled"
                      [] OTHER -> "IoError"
        two == CASE Earlier(s,"Status","Timeout") -> "ErrorFAILURE"
                 [] Has(s,"Timeout") \/ Has(s,"Close") -> "IoError"
                 [] Has(s,"Malformed") -> "Invalid"
                 [] OTHER -> "Waiting"
        requests == IF a = "Ready" THEN <<>> ELSE
                     Only(one = "Waiting","1.READ") \o Only(two = "Waiting","2.NAME")
        packets == CASE a = "Ready" -> <<"send1.3.">>
                     [] a = "Both" -> <<FileWire("Read",1), FileWire("Readdir",2)>>
                     [] OTHER -> <<>>
        closed == Has(s,"Close") \/ Has(s,"Stop")
        jobs == IF a = "Ready" THEN <<>> ELSE <<one,two>>
    IN Result(s,<<3,~closed,closed>> \o jobs \o requests,packets)
====
