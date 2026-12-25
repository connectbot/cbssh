---- MODULE GlobalComparison ----
EXTENDS SshRequests, GlobalReference, TLC

Missing(label) == Print(<<"Missing required step",label>>,FALSE)

\* The concrete request model has an explicit FIFO. The reference uses
\* admission and completion histories and has no queue variable.
Ledger == [submitted |-> registered, writes |-> selected, claims |-> arrived, responses |-> replied, admitted |-> waiting \cup done,
           completed |-> done, cancelled |-> cancelled, closed |-> closed]
Expected == LedgerOutcomes(Ledger,1..Capacity,1..(Capacity+2))
VARIABLE agrees
Start == Init /\ agrees = (Ledger = EmptyLedger)
Advance == Next /\ agrees' = (Ledger' \in Expected)
Allowed == agrees /\ waiting \cap done = {} /\ queue = Outstanding(registered,done)
Required == \A outcome \in Expected : ENABLED (Next /\ Ledger' = outcome) \/ Missing(outcome)
====
