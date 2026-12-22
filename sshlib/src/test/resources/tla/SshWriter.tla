---- MODULE SshWriter ----
EXTENDS SshProtocolRequirements, FiniteSets
CONSTANT Capacity, StallWriter, AllowFailure
\* One authenticated session, one rekey. IDs 1..Capacity are ordinary
\* packets. Two reserved control slots let KEX bypass a full data queue.
Data == 1..Capacity
InitId == Capacity + 1
KeysId == Capacity + 2
Ids == 1..KeysId
Msg(i) == CASE i = InitId -> 20 [] i = KeysId -> 21 [] OTHER -> 94
VARIABLES reserved, cancelled, inbound, pending, active, sent, settled, failed, gate, wire, closed, valid
vars == <<reserved, cancelled, inbound, pending, active, sent, settled, failed, gate, wire, closed, valid>>
Members(q) == {q[i] : i \in DOMAIN q}
Admitted == reserved \cup Members(pending) \cup Members(active) \cup settled \cup failed
Init ==
    /\ reserved = {} /\ cancelled = {} /\ inbound = FALSE
    /\ pending = <<>> /\ active = <<>>
    /\ sent = {} /\ settled = {} /\ failed = {}
    /\ gate = FALSE /\ wire = FALSE /\ closed = FALSE /\ valid = TRUE
Admit(i) ==
    /\ (i = KeysId => gate)
    /\ ~closed /\ i \notin Admitted \cup cancelled
    /\ reserved' = reserved \cup {i}
    /\ UNCHANGED <<cancelled, inbound, pending, active, sent, settled, failed, gate, wire, closed, valid>>
\* The observer cancels the first caller before or after its permit is taken.
Cancel ==
    /\ cancelled = {} /\ ~closed /\ cancelled' = {1}
    /\ UNCHANGED <<reserved, inbound, pending, active, sent, settled, failed, gate, wire, closed, valid>>
Enqueue(i) ==
    /\ i \in reserved
    /\ reserved' = reserved \ {i}
    /\ UNCHANGED <<cancelled, inbound>>
    /\ (i = KeysId => InitId \in Admitted \ reserved)
    /\ pending' = Append(pending, i)
    /\ gate' = (gate \/ i = InitId)
    /\ UNCHANGED <<active, sent, settled, failed, wire, closed, valid>>

Eligible == {j \in DOMAIN pending : ~gate \/ pending[j] > Capacity}
Select ==
    /\ UNCHANGED <<reserved, cancelled, inbound>>
    /\ ~closed /\ active = <<>> /\ Eligible # {}
    /\ LET j == CHOOSE k \in Eligible : \A n \in Eligible : k <= n
           batch == IF j = 1 /\ Len(pending) >= 2
                    THEN pending[1] \in Data /\ pending[2] \in Data ELSE FALSE
           end == IF batch THEN 2 ELSE j
       IN /\ active' = SubSeq(pending,j,end)
          /\ pending' = SubSeq(pending,1,j-1) \o SubSeq(pending,end+1,Len(pending))
    /\ UNCHANGED <<sent, settled, failed, gate, wire, closed, valid>>
Write ==
    /\ UNCHANGED <<reserved, cancelled, inbound>>
    /\ ~closed /\ active # <<>> /\ Members(active) \cap sent = {}
    /\ valid' = (valid /\ \A i \in Members(active) : WireAllowed(wire,Msg(i)))
    /\ sent' = sent \cup Members(active)
    /\ wire' = IF InitId \in Members(active) THEN TRUE ELSE IF KeysId \in Members(active) THEN FALSE ELSE wire
    /\ UNCHANGED <<pending, active, settled, failed, gate, closed>>
\* Model checking settles a batch atomically. Replay can observe each
\* individual completion while the writer drains that same batch.
ReceiptN(n) ==
    /\ UNCHANGED <<reserved, cancelled, inbound>>
    /\ ~closed /\ active # <<>> /\ Members(active) \subseteq sent
    /\ LET completed == Members(SubSeq(active,1,n))
       IN /\ gate' = (gate /\ KeysId \notin completed)
          /\ settled' = settled \cup completed
    /\ active' = SubSeq(active,n+1,Len(active))
    /\ UNCHANGED <<pending, sent, failed, wire, closed, valid>>
Receipt == ReceiptN(Len(active))
PeerKeys ==
    /\ ~closed /\ ~inbound /\ InitId \in sent /\ inbound' = TRUE
    /\ UNCHANGED <<reserved, cancelled, pending, active, sent, settled, failed, gate, wire, closed, valid>>
Shutdown ==
    /\ reserved' = {} /\ UNCHANGED <<inbound, cancelled>>
    /\ AllowFailure /\ ~closed
    /\ closed' = TRUE /\ failed' = Admitted \ settled
    /\ pending' = <<>> /\ active' = <<>>
    /\ UNCHANGED <<sent, settled, gate, wire, valid>>
Worker == ~StallWriter /\ (Select \/ Write \/ Receipt)
Next == Worker \/ Shutdown \/ Cancel \/ PeerKeys \/ \E i \in Ids : Admit(i) \/ Enqueue(i)
Spec == Init /\ [][Next]_vars /\ WF_vars(Worker) /\ WF_vars(Admit(KeysId))
        /\ WF_vars(PeerKeys) /\ (\A i \in Ids : WF_vars(Enqueue(i)))
Safety ==
    /\ valid /\ settled \subseteq sent /\ settled \cap failed = {}
    /\ (closed => pending = <<>> /\ active = <<>>)
    /\ (KeysId \in sent => InitId \in sent)
    /\ (KeysId \in settled => ~gate)
Progress ==
    /\ (gate ~> (inbound \/ closed))
    /\ (gate ~> (~gate \/ closed))
    /\ \A i \in Ids : (i \in Admitted ~> i \in settled \cup failed)
NoDrain == settled # Ids
====
