---- MODULE SshRequestsRefinement ----
EXTENDS SshRequests
CONSTANT Steps, Blocked
VARIABLES pc, successes
Start == Init /\ pc = 0 /\ successes = {}

Advance ==
    /\ pc < Len(Steps)
    /\ pc' = pc + 1
    /\ successes' = IF Steps[pc+1][1] = "Success" THEN successes \cup {Steps[pc+1][2]} ELSE successes
    /\ LET op == Steps[pc+1][1]
           i == Steps[pc+1][2]
       IN CASE op = "Submit" -> i \in Global /\ Submit(i)
            [] op = "Send" -> SelectRequest(i)
            [] op = "Receive" -> Claim(i)
            [] op = "Cancel" -> Cancel(i)
            [] op \in {"Success","Failure"} -> Reply(i)
            [] op = "Shutdown" -> Shutdown
            [] OTHER -> FALSE

StateMatches ==
    pc > 0 =>
        LET completed == {replied[j] : j \in DOMAIN replied}
        IN SubSeq(Steps[pc],3,6) = <<queue,completed,done \ completed,successes>>

CanStep == IF pc < Len(Steps) THEN ENABLED Advance
           ELSE /\ closed /\ cancelled = {1} /\ done = Global
                /\ selected = registered
                /\ IF Blocked THEN replied = <<>> ELSE replied = registered /\ successes = {1}
====
