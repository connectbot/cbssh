---- MODULE SshAgentWorker ----
EXTENDS Naturals
\* One admitted request. Treat the provider and the channel write as
\* external outcomes. Close can cancel work at either boundary.
VARIABLES stage, providerFailed, writeFailed, reply, closed
vars == <<stage,providerFailed,writeFailed,reply,closed>>
Init ==
    /\ stage = "Ready" /\ providerFailed = FALSE /\ writeFailed = FALSE
    /\ reply = "None" /\ closed = FALSE
Accept ==
    /\ ~closed /\ stage = "Ready" /\ stage' = "Working"
    /\ UNCHANGED <<providerFailed,writeFailed,reply,closed>>
Resolve(failure) ==
    /\ stage = "Working" /\ stage' = "Writing"
    /\ providerFailed' = failure
    /\ UNCHANGED <<writeFailed,reply,closed>>
Write(failure) ==
    /\ stage = "Writing" /\ stage' = "Done"
    /\ writeFailed' = failure /\ closed' = failure
    /\ reply' = IF failure THEN "None" ELSE IF providerFailed THEN "Failure" ELSE "Answer"
    /\ UNCHANGED providerFailed
Close ==
    /\ ~closed /\ closed' = TRUE
    /\ stage' = IF stage = "Done" THEN stage ELSE "Cancelled"
    /\ UNCHANGED <<providerFailed,writeFailed,reply>>
Work == \E b \in BOOLEAN : Resolve(b) \/ Write(b)
Next == Accept \/ Work \/ Close
Spec == Init /\ [][Next]_vars /\ WF_vars(Work)
Safety ==
    /\ (closed => stage \in {"Cancelled","Done"})
    /\ (writeFailed => closed)
    /\ (reply # "None" <=> stage = "Done" /\ ~writeFailed)
    /\ (reply = "Failure" <=> providerFailed /\ stage = "Done" /\ ~writeFailed)
Progress == stage = "Working" ~> stage \in {"Done","Cancelled"}
NoAnswer == reply # "Answer"
NoFailure == reply # "Failure"
NoCancel == ~(stage = "Cancelled" /\ providerFailed)
====
