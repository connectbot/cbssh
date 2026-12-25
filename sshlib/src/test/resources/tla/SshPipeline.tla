---- MODULE SshPipeline ----
EXTENDS SshRequests, FiniteSets
\* Reuse the writer's ordinary packet class for global requests. The protocol
\* executor serializes registration through enqueue. Replies have no wire ID.
VARIABLES reserved, inbound, pending, active, sent, settled, failed, gate, wire,
          valid, abandoned, permits, buffered, rejected, sawBuffer, writeError
W == INSTANCE SshWriter WITH StallWriter <- FALSE, cancelled <- abandoned
writer == <<reserved,inbound,pending,active,sent,settled,failed,gate,wire,valid,abandoned>>
extra == <<permits, buffered, rejected, sawBuffer, writeError>>
all == <<vars,writer,extra>>
Start == Init /\ W!Init /\ permits = Capacity /\ buffered = <<>>
         /\ rejected = {} /\ sawBuffer = FALSE /\ writeError = FALSE
Exchange == gate \/ (W!InitId \in sent /\ ~inbound)
Register ==
    /\ ~Exchange /\ W!Admitted \cap Global = W!Members(registered)
    /\ reserved \cap Global = {}
    /\ Submit(Len(registered)+1) /\ Len(registered) < Capacity
    /\ UNCHANGED <<writer,extra>>
Reserve ==
    /\ \E i \in W!Members(registered) \ W!Admitted : W!Admit(i)
    /\ permits > 0 /\ permits' = permits - 1
    /\ UNCHANGED <<vars,buffered,rejected,sawBuffer,writeError>>
SelectGlobal ==
    /\ W!SelectLimit(1)
    /\ IF Head(active') \in Global THEN SelectRequest(Head(active')) ELSE UNCHANGED vars
    /\ UNCHANGED extra
Pump ==
    /\ (W!Write \/ W!Receipt \/ W!PeerKeys \/ W!Admit(W!InitId) \/ W!Admit(W!KeysId)
        \/ \E i \in W!Ids : W!Enqueue(i))
    /\ permits' = permits + Cardinality((settled' \ settled) \cap Global)
    /\ UNCHANGED <<vars,buffered,rejected,sawBuffer,writeError>>
Arrive ==
    /\ ~closed
    /\ LET i == Len(replied) + Len(buffered) + 1
       IN /\ ClaimThrough(i,Len(selected))
          /\ buffered' = Append(buffered,i)
    /\ sawBuffer' = (sawBuffer \/ Exchange)
    /\ UNCHANGED <<writer,permits,rejected,writeError>>
Dispatch ==
    /\ ~Exchange /\ buffered # <<>> /\ Reply(Head(buffered))
    /\ buffered' = Tail(buffered)
    /\ UNCHANGED <<writer,permits,rejected,sawBuffer,writeError>>
Stop ==
    /\ Shutdown /\ W!Shutdown
    /\ rejected' = waiting /\ buffered' = <<>>
    /\ permits' = permits + Cardinality(failed' \cap Global)
    /\ writeError' = ((W!Members(active) \cap Global) \ sent # {})
    /\ UNCHANGED sawBuffer
Work == SelectGlobal \/ Reserve \/ Pump \/ Arrive \/ Dispatch
Step == Register \/ Work \/ Stop \/ (\E i \in Global : Cancel(i) /\ UNCHANGED <<writer,extra>>)
\* Each work action consumes a finite opportunity (including one rekey).
Run == Start /\ [][Step]_all /\ WF_all(Work)
Consistent ==
    /\ Safety /\ W!Safety
    /\ sent \cap Global = 1..Cardinality(sent \cap Global)
    /\ (~closed => W!Members(selected) = (sent \cup W!Members(active)) \cap Global)
    /\ (~closed => arrived = replied \o buffered)
    /\ W!Members(replied \o buffered) \subseteq W!Members(selected)
Outcomes ==
    /\ W!Members(registered) = waiting \cup done
    /\ done = W!Members(replied) \cup rejected
    /\ W!Members(replied) \cap rejected = {}
    /\ Len(replied) = Cardinality(W!Members(replied))
    /\ permits + Cardinality((reserved \cup W!Members(active \o pending)) \cap Global) = Capacity
    /\ (closed => permits = Capacity /\ waiting = {} /\ buffered = <<>>)
Drain == Progress /\ W!Progress /\ (permits < Capacity ~> permits = Capacity)
NoBufferedCancel == ~(sawBuffer /\ 1 \in cancelled /\ replied = <<1,2>> /\ ~closed)
NoWriteFailure == ~(writeError /\ rejected = Global /\ 1 \in cancelled /\ closed)
====
