---- MODULE GlobalReference ----
EXTENDS Naturals, Sequences
\* RFC 4254 section 4. Authentication permits dispatch. Outstanding
\* submissions determine whether a dispatched response has a recipient.
GlobalEvents == {"SendGlobalRequest","ReceiveGlobalRequest","ReceiveGlobalSuccess","ReceiveGlobalFailure"}
GlobalOutput(op) ==
    CASE op = "SendGlobalRequest" -> {"RegisterGlobalRequest","SendGlobalRequest"}
      [] op = "ReceiveGlobalRequest" -> {"ReceiveGlobalRequest"}
      [] op = "ReceiveGlobalSuccess" -> {"CompleteGlobalRequestSuccess"}
      [] op = "ReceiveGlobalFailure" -> {"CompleteGlobalRequestFailure"}

\* Reconstruct obligations from history, independently of the queue being tested.
Outstanding(submitted, completed) == SelectSeq(submitted, LAMBDA i : i \notin completed)
Recipient(submitted, completed, id) ==
    LET due == Outstanding(submitted,completed)
    IN Len(due) > 0 /\ Head(due) = id

\* Single-use IDs in the bounded workload. Channel-local completions can
\* interleave freely but cannot discharge a global obligation.
EmptyLedger == [submitted |-> <<>>, responses |-> <<>>, admitted |-> {},
                completed |-> {}, cancelled |-> {}, closed |-> FALSE]
LedgerOutcomes(book, globalIDs, allIDs) ==
    LET pending == book.admitted \ book.completed
        eligible == {i \in pending : i \notin globalIDs \/ Recipient(book.submitted,book.completed,i)}
    IN IF book.closed THEN {} ELSE
       {[book EXCEPT !.closed = TRUE, !.completed = book.admitted]}
       \cup {[book EXCEPT !.admitted = @ \cup {i},
                          !.submitted = IF i \in globalIDs THEN Append(@,i) ELSE @]
             : i \in allIDs \ book.admitted}
       \cup {[book EXCEPT !.cancelled = @ \cup {i}] : i \in pending \ book.cancelled}
       \cup {[book EXCEPT !.completed = @ \cup {i},
                          !.responses = IF i \in globalIDs THEN Append(@,i) ELSE @]
             : i \in eligible}
====
