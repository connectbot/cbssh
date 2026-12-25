---- MODULE SshBufferedReplies ----
EXTENDS Naturals, Sequences
\* One recipient number, two independent lifetimes, either reply bit. The
\* writer may be paused before or after selecting the original request.
\* A preceding buffered CLOSE can retire it before this reply is dispatched.
VARIABLES owner, selected, gated, cancelled, held, result, audit
vars == <<owner, selected, gated, cancelled, held, result, audit>>
Init ==
    /\ owner = 1 /\ selected \in BOOLEAN /\ gated = TRUE /\ cancelled = FALSE
    /\ held = <<>> /\ result = "Waiting" /\ audit = <<>>
Claimed == {held[i].id : i \in DOMAIN held}
Receive ==
    /\ gated /\ result = "Waiting" /\ Len(audit) < 2
    /\ LET accept == selected /\ owner \notin Claimed
           packet(bit) == [id |-> owner, success |-> bit]
       IN /\ audit' = Append(audit,[issued |-> selected, previous |-> owner \in Claimed, ok |-> accept])
          /\ result' = IF accept THEN "Waiting" ELSE "Rejected"
          /\ \E bit \in BOOLEAN : held' = IF accept THEN Append(held,packet(bit)) ELSE held
    /\ UNCHANGED <<owner,selected,gated,cancelled>>
Cancel ==
    /\ ~cancelled /\ cancelled' = TRUE
    /\ UNCHANGED <<owner,selected,gated,held,result,audit>>
Release ==
    /\ gated /\ gated' = FALSE
    /\ UNCHANGED <<owner,selected,cancelled,held,result,audit>>
Reuse ==
    /\ owner = 1 /\ result = "Waiting" /\ owner' = 2 /\ selected' = FALSE
    /\ UNCHANGED <<gated,cancelled,held,result,audit>>
Select ==
    /\ ~gated /\ ~selected /\ result = "Waiting" /\ selected' = TRUE
    /\ UNCHANGED <<owner,gated,cancelled,held,result,audit>>
Drain ==
    /\ ~gated /\ Len(held) > 0 /\ result = "Waiting"
    /\ result' = IF selected /\ Head(held).id = owner
                 THEN IF Head(held).success THEN "Success" ELSE "Refusal"
                 ELSE "Stale"
    /\ UNCHANGED <<owner,selected,gated,cancelled,held,audit>>
Next == Receive \/ Cancel \/ Release \/ Reuse \/ Select \/ Drain
Spec == Init /\ [][Next]_vars /\ WF_vars(Drain)

\* Check both acceptance and refusal. A checker that drops every response
\* cannot pass by avoiding a completion. Cancellation must preserve the slot.
Safety ==
    /\ Len(held) + (IF result = "Rejected" THEN 1 ELSE 0) = Len(audit)
    /\ \A i \in DOMAIN audit :
         audit[i].ok = (audit[i].issued /\ ~audit[i].previous)
    /\ (result = "Rejected") = (\E i \in DOMAIN audit : ~audit[i].ok)
    /\ IF result \in {"Success","Refusal","Stale"}
       THEN /\ ~gated /\ Len(held) > 0
            /\ IF held[1].id # owner \/ ~selected THEN result = "Stale"
               ELSE (result = IF held[1].success THEN "Success" ELSE "Refusal")
       ELSE TRUE
Progress == (~gated /\ held # <<>>) ~> (result # "Waiting")

NoPremature == ~(result = "Rejected" /\ ~selected /\ held = <<>>)
NoDuplicate == ~(result = "Rejected" /\ Len(audit) = 2 /\ audit[2].previous)
NoStale == ~(owner = 2 /\ selected /\ result = "Stale")
NoDelayed == ~(cancelled /\ result = "Success")
====
