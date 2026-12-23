---- MODULE SshForwarding ----
EXTENDS Naturals, FiniteSets
\* A local direct open followed by an inbound forwarded open reusing the
\* same remote number. Local IDs identify generations, including retiring jobs.
VARIABLES id, phase, owner, workers, writers, due, sent, credit, cancelled, delivered, grants, released
vars == <<id,phase,owner,workers,writers,due,sent,credit,cancelled,delivered,grants,released>>
Jobs == {1,2}
Init == /\ grants = 0 /\ released = 0
        /\ id = 0 /\ phase = "Free" /\ owner = 0 /\ workers = {}
        /\ writers = {} /\ due = {} /\ sent = {} /\ credit = 1
        /\ cancelled = {} /\ delivered = {}
Register ==
    /\ phase = "Free" /\ id < 2
    /\ id' = id + 1 /\ phase' = IF id = 0 THEN "Pending" ELSE "Handoff"
    /\ owner' = IF id = 0 THEN 0 ELSE id'
    /\ workers' = workers \cup {id'}
    /\ writers' = {} /\ due' = {} /\ sent' = {} /\ credit' = 1
    /\ grants' = 0 /\ released' = 0 /\ UNCHANGED <<cancelled,delivered>>
Confirm ==
    /\ phase = "Pending" /\ owner' = id /\ phase' = "Handoff"
    /\ UNCHANGED <<id,workers,writers,due,sent,credit,cancelled,delivered,grants,released>>
Cancel ==
    /\ phase \in {"Pending","Handoff"} /\ id \notin cancelled
    /\ cancelled' = cancelled \cup {id}
    /\ UNCHANGED <<id,phase,owner,workers,writers,due,sent,credit,delivered,grants,released>>
Deliver ==
    /\ phase = "Handoff" /\ id \notin cancelled
    /\ delivered' = delivered \cup {id} /\ phase' = "Live"
    /\ writers' = Jobs
    /\ UNCHANGED <<id,owner,workers,due,sent,credit,cancelled,grants,released>>
\* Two one-byte writes share a credit. Each reader releases one byte once.
Write(j) ==
    /\ phase = "Live" /\ j \in writers /\ credit > 0
    /\ writers' = writers \ {j} /\ credit' = credit - 1
    /\ UNCHANGED <<id,phase,owner,workers,due,sent,cancelled,delivered,grants,released>>
Grant ==
    /\ phase = "Live" /\ credit = 0 /\ writers # {} /\ credit' = 1
    /\ grants' = grants + 1
    /\ UNCHANGED <<id,phase,owner,workers,writers,due,sent,cancelled,delivered,released>>
Release(j) ==
    /\ phase = "Live" /\ j \notin due \cup sent /\ due' = due \cup {j}
    /\ released' = released + 1
    /\ UNCHANGED <<id,phase,owner,workers,writers,sent,credit,cancelled,delivered,grants>>
Adjust(j) ==
    /\ phase = "Live" /\ j \in due
    /\ sent' = sent \cup {j} /\ due' = due \ {j}
    /\ UNCHANGED <<id,phase,owner,workers,writers,credit,cancelled,delivered,grants,released>>
\* Includes registration rollback, late confirmation after cancellation,
\* and normal close. Retiring workers cannot clear the next owner's mapping.
Close ==
    /\ phase # "Free" /\ phase' = "Free" /\ owner' = 0
    /\ writers' = {} /\ due' = {}
    /\ UNCHANGED <<id,workers,sent,credit,cancelled,delivered,grants,released>>
Retire(i) ==
    /\ i \in workers /\ (i # id \/ phase = "Free")
    /\ workers' = workers \ {i} /\ owner' = owner
    /\ UNCHANGED <<id,phase,writers,due,sent,credit,cancelled,delivered,grants,released>>
Work == Confirm \/ Deliver \/ Grant \/ (\E j \in Jobs : Write(j) \/ Release(j) \/ Adjust(j) \/ Retire(j))
Cleanup == Close /\ (id \in cancelled \/ (phase = "Live" /\ writers = {} /\ sent = Jobs))
Next == Register \/ Work \/ Cancel \/ Close
Spec == Init /\ [][Next]_vars /\ WF_vars(Work) /\ WF_vars(Cleanup)
Safety ==
    /\ owner = (IF phase \in {"Live","Handoff"} THEN id ELSE 0)
    /\ (phase # "Free" => id \in workers)
    /\ delivered \cap cancelled = {}
    /\ (phase # "Live" => writers = {} /\ due = {})
    /\ due \cap sent = {} /\ credit \in 0..1
    /\ (phase = "Live" => /\ credit + Cardinality(Jobs \ writers) = 1 + grants
                           /\ Cardinality(due) + Cardinality(sent) = released)
Progress == /\ (phase # "Free" ~> phase = "Free")
            /\ \A i \in Jobs : (i \in workers ~> i \notin workers)
NoReuse == ~(owner = 2 /\ 1 \in workers /\ 1 \in cancelled /\ due = Jobs /\ writers = Jobs)
====
