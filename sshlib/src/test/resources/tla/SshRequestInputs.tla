---- MODULE SshRequestInputs ----
EXTENDS SshRequests
CONSTANT Scenario
VARIABLES input, rejected

Start == Init /\ input = "Init" /\ rejected = FALSE

\* IDs are allocated once. Exhausting the model's ID domain is not a
\* rejection by the implementation, whose queue has a different bound.
Inputs ==
    {"Success", "Failure", "Disconnect", "Receive"}
    \cup (IF Len(selected) < Len(registered) THEN {"Send"} ELSE {})
    \cup (IF Len(registered) < Capacity THEN {"Submit"} ELSE {})
    \cup (IF Len(queue) = 2 /\ cancelled = {} THEN {"CancelFirst"} ELSE {})

Apply(op) ==
    CASE op = "Submit" -> Submit(Len(registered) + 1)
      [] op = "Send" -> SelectRequest(Len(selected)+1)
      [] op = "Receive" -> Claim(Len(arrived)+1)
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
    CASE Scenario = "unsolicited" -> ~closed /\ registered = <<>> /\ input = "Success"
      [] Scenario = "duplicate" -> ~closed /\ Len(replied) = 1 /\ input = "Failure"
      [] Scenario = "cancelled" -> ~closed /\ Len(replied) = 2 /\ cancelled = {1} /\ input = "Success"
      [] Scenario = "premature" -> ~closed /\ registered = <<1>> /\ selected = <<>> /\ input = "Receive"
      [] Scenario = "double-claim" -> ~closed /\ selected = <<1>> /\ arrived = selected /\ replied = <<>> /\ input = "Receive"
      [] Scenario = "late" -> closed /\ registered = <<1>> /\ replied = <<>> /\ input = "Failure"
      [] Scenario = "closed" -> closed /\ registered = <<1>> /\ input = "Submit"
      [] Scenario = "double-close" -> input = "Disconnect" /\ closed
EveryInputAccepted == ~(Target /\ rejected)
====
