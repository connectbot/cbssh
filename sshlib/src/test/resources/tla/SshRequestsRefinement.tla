---- MODULE SshRequestsRefinement ----
EXTENDS SshRequests
CONSTANT Steps, Blocked
VARIABLES pc, transmitted, successes
Start == Init /\ pc = 0 /\ transmitted = <<>> /\ successes = {}

Advance ==
    /\ pc < Len(Steps)
    /\ pc' = pc + 1
    /\ successes' = IF Steps[pc+1][1] = "Success" THEN successes \cup {Steps[pc+1][2]} ELSE successes
    /\ LET op == Steps[pc+1][1]
           i == Steps[pc+1][2]
       IN IF op = "Send"
          THEN /\ i \in waiting
               /\ transmitted' = Append(transmitted,i)
               /\ UNCHANGED vars
          ELSE /\ UNCHANGED transmitted
               /\ CASE op = "Submit" -> i \in Global /\ Submit(i)
                    [] op = "Cancel" -> Cancel(i)
                    [] op \in {"Success","Failure"} -> Len(replied) < Len(transmitted) /\ Reply(i)
                    [] op = "Shutdown" -> Shutdown
                    [] OTHER -> FALSE

\* The registration queue and the writer's actual order are observed
\* separately. A cancelled caller still occupies its slot on the wire.
StateMatches ==
    /\ transmitted = SubSeq(issued,1,Len(transmitted))
    /\ (pc > 0 =>
        LET completed == {replied[j] : j \in DOMAIN replied}
        IN SubSeq(Steps[pc],3,6) = <<queue,completed,done \ completed,successes>>)

CanStep == IF pc < Len(Steps) THEN ENABLED Advance
           ELSE /\ closed /\ cancelled = {1} /\ done = Global
                /\ transmitted = issued
                /\ IF Blocked THEN replied = <<>> ELSE replied = issued /\ successes = {1}
====
