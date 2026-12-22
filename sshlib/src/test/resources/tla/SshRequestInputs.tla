---- MODULE SshRequestInputs ----
EXTENDS SshRequests
CONSTANT Scenario
VARIABLES input, rejected

Start == Init /\ input = "Init" /\ rejected = FALSE

\* IDs are allocated once. Exhausting the model's ID domain is not a
\* rejection by the implementation, whose queue has a different bound.
Inputs ==
    {"Success", "Failure", "Disconnect"}
    \cup (IF Len(issued) < Capacity THEN {"Submit"} ELSE {})
    \cup (IF Len(queue) = 2 /\ cancelled = {} THEN {"CancelFirst"} ELSE {})

Apply(op) ==
    CASE op = "Submit" -> Submit(Len(issued) + 1)
      [] op = "CancelFirst" -> Cancel(1)
      [] op = "Disconnect" -> Shutdown
      [] OTHER -> \E i \in Global : Reply(i)

Attempt ==
    /\ ~rejected
    /\ \E op \in Inputs :
        /\ (Scenario = "cancelled" /\ Len(replied) = 0 => op # "Success")
        /\ input' = op
        /\ IF ENABLED Apply(op)
              THEN Apply(op) /\ rejected' = FALSE
              ELSE UNCHANGED vars /\ rejected' = TRUE

\* Each false acceptance claim yields a shortest negative test. A rejected
\* attempt is terminal and leaves all SshRequests variables unchanged.
Target ==
    CASE Scenario = "unsolicited" -> ~closed /\ issued = <<>> /\ input = "Success"
      [] Scenario = "duplicate" -> ~closed /\ Len(replied) = 1 /\ input = "Failure"
      [] Scenario = "cancelled" -> ~closed /\ Len(replied) = 2 /\ cancelled = {1} /\ input = "Success"
      [] Scenario = "late" -> closed /\ issued = <<1>> /\ replied = <<>> /\ input = "Failure"
      [] Scenario = "closed" -> closed /\ issued = <<1>> /\ input = "Submit"
      [] Scenario = "double-close" -> input = "Disconnect" /\ closed
EveryInputAccepted == ~(Target /\ rejected)
====
