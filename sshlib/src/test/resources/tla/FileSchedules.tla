---- MODULE FileSchedules ----
EXTENDS ScheduleHistory
\* RFC-style data types on the wire, fixed sample paths f, d and g, handles 01..03.
\* Keep the whole request payload visible, including offsets, flags and lengths.
FileWire(op,id) ==
    LET f == "0000000166"
        d == "0000000164"
        g == "0000000167"
        file == "0000000101"
        dir == "0000000102"
        zero == "00000000"
        pos == zero \o zero
        one == "00000001"
        type(n) == "send" \o ToString(n) \o "." \o ToString(id) \o "."
    IN CASE op = "Open" -> type(3) \o f \o one \o zero
         [] op = "Close" -> type(4) \o file
         [] op = "Read" -> type(5) \o file \o pos \o one
         [] op = "Write" -> type(6) \o file \o pos \o one \o "08"
         [] op = "Lstat" -> type(7) \o f
         [] op = "Fstat" -> type(8) \o file
         [] op = "Setstat" -> type(9) \o f \o zero
         [] op = "Fsetstat" -> type(10) \o file \o zero
         [] op = "Opendir" -> type(11) \o d
         [] op = "Readdir" -> type(12) \o dir
         [] op = "Remove" -> type(13) \o f
         [] op = "Mkdir" -> type(14) \o d \o zero
         [] op = "Rmdir" -> type(15) \o d
         [] op = "Realpath" -> type(16) \o f
         [] op = "Stat" -> type(17) \o f
         [] op = "Rename" -> type(18) \o f \o g
         [] op = "Readlink" -> type(19) \o f
         [] op = "Symlink" -> type(20) \o g \o f
         [] op = "Copy" -> type(200) \o "00000009636f70792d64617461" \o file \o pos
                          \o zero \o one \o "0000000103" \o pos

FileReply(op,r) ==
    LET status == {"Close","Write","Setstat","Fsetstat","Remove","Mkdir","Rmdir","Rename","Symlink","Copy"}
    IN CASE r = "Handle" /\ op \in {"Open","Opendir"} -> "Handle01"
         [] r = "Attrs" /\ op \in {"Stat","Lstat","Fstat"} -> "Size7"
         [] r = "Data" /\ op = "Read" -> "Data08"
         [] r = "Name" /\ op = "Readdir" -> "Namefilelong7"
         [] r = "Name" /\ op \in {"Realpath","Readlink"} -> "Pathfile"
         [] r = "Failure" -> "ErrorFAILURE"
         [] r = "Ok" -> IF op \in status THEN "Ok" ELSE "ErrorOK"
         [] r = "Eof" -> IF op \in {"Read","Readdir"} THEN "End" ELSE "ErrorEOF"
         [] r \in {"Overflow","Truncated","Empty"} -> "IoError"
         [] r = "ShortId" -> "Waiting"
         [] OTHER -> "Invalid"

FileStep(s) ==
    LET n == Len(s)
        a == Last(s)
        fatal == Members(s) \cap {"Overflow","Truncated","Empty"} # {}
        active == ~fatal /\ a # "Stop"
        results == IF n = 1 THEN <<>> ELSE
            IF n = 2 THEN <<"Waiting">> ELSE
                <<FileReply(s[2],s[IF a = "Stop" THEN n-1 ELSE n])>>
        packets == CASE n = 1 -> <<"send1.3.">>
                     [] n = 2 -> <<FileWire(a,1)>>
                     [] OTHER -> <<>>
    IN Result(s,<<3,active,a = "Stop">> \o results,packets)

HandleStep(s) ==
    LET a == Last(s)
        outcome(r,v) == IF Has(s,r) THEN v ELSE "Waiting"
        opens == IF Has(s,"Pair") THEN <<outcome("File","Handle01"),outcome("Directory","Handle02")>> ELSE <<>>
        uses == IF Has(s,"Use") THEN <<outcome("Contents","Data08"),outcome("Entries","Namefilelong7")>> ELSE <<>>
        packets == CASE a = "Ready" -> <<"send1.3.">>
                     [] a = "Pair" -> <<FileWire("Open",1),FileWire("Opendir",2)>>
                     [] a = "Use" -> <<FileWire("Read",3),FileWire("Readdir",4)>>
                     [] OTHER -> <<>>
    IN Result(s,<<3,a # "Stop",a = "Stop">> \o opens \o uses,packets)
====
