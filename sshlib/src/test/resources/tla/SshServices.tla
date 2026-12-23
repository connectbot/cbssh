---- MODULE SshServices ----
EXTENDS Naturals, Sequences
\* One authenticated connection. Only the first advertisement controls
\* ping support. An unrelated pong cannot complete a pending ping.
VARIABLES valid, offers, ping, pending, matched, link, reports, exit, closed
vars == <<valid,offers,ping,pending,matched,link,reports,exit,closed>>
Init ==
    /\ valid = TRUE
    /\ offers = <<>> /\ ping = FALSE /\ pending = FALSE /\ matched = FALSE
    /\ link = "Idle" /\ reports = <<>> /\ exit = 0 /\ closed = FALSE
Advertise(b) ==
    /\ Len(offers) < 3 /\ offers' = Append(offers,b)
    /\ ping' = IF offers = <<>> THEN b ELSE ping
    /\ UNCHANGED <<valid,pending,matched,link,reports,exit,closed>>
Probe ==
    /\ ping /\ ~pending /\ ~matched /\ pending' = TRUE
    /\ UNCHANGED <<valid,offers,ping,matched,link,reports,exit,closed>>
Pong(same) ==
    /\ pending /\ pending' = ~same /\ matched' = same
    /\ valid' = (valid /\ (same => matched' /\ ~pending') /\ (~same => pending' /\ ~matched'))
    /\ UNCHANGED <<offers,ping,link,reports,exit,closed>>
Open ==
    /\ link = "Idle" /\ link' = "Opening"
    /\ UNCHANGED <<valid,offers,ping,pending,matched,reports,exit,closed>>
Cancel ==
    /\ link = "Opening" /\ link' = "Cancelled"
    /\ UNCHANGED <<valid,offers,ping,pending,matched,reports,exit,closed>>
Resolve(ok) ==
    /\ link \in {"Opening","Cancelled"}
    /\ link' = IF ~ok THEN "Failed" ELSE IF link = "Cancelled" THEN "Retired" ELSE "Ready"
    /\ UNCHANGED <<valid,offers,ping,pending,matched,reports,exit,closed>>
Report(value) ==
    /\ link = "Ready" /\ Len(reports) < 2
    /\ reports' = Append(reports,value)
    /\ exit' = IF exit = 0 THEN value ELSE exit
    /\ UNCHANGED <<valid,offers,ping,pending,matched,link,closed>>
Close ==
    /\ closed' = TRUE /\ pending' = FALSE /\ link' = "Retired"
    /\ UNCHANGED <<valid,offers,ping,matched,reports,exit>>
Work == Pong(TRUE) \/ Resolve(TRUE) \/ Resolve(FALSE)
Next == ~closed /\ (Probe \/ Work \/ Open \/ Cancel \/ Close \/ Pong(FALSE)
                  \/ (\E b \in BOOLEAN : Advertise(b))
                  \/ (\E v \in {1,2} : Report(v)))
Spec == Init /\ [][Next]_vars /\ WF_vars(Work)
Safety ==
    /\ valid
    /\ ping = (IF offers = <<>> THEN FALSE ELSE Head(offers))
    /\ ((matched \/ pending) => ping)
    /\ (closed => ~pending /\ link = "Retired")
    /\ exit = (IF reports = <<>> THEN 0 ELSE Head(reports))
Progress == /\ (pending ~> (matched \/ closed))
            /\ (link = "Cancelled" ~> link \in {"Failed","Retired"})
NoSession == ~(offers = <<TRUE,FALSE,FALSE>> /\ matched /\ reports = <<1,2>>)
NoLate == ~(link = "Retired" /\ ~closed)
====
