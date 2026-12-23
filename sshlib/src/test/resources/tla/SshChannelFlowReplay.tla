---- MODULE SshChannelFlowReplay ----
EXTENDS SshChannelFlow
CONSTANT Steps, Scenario
VARIABLE pc
Start == Init /\ pc = 0

\* Observations come from SessionChannel, including IDs from returned
\* payloads, actual write slices and adjustments from SshConnection callbacks.
Observe(condition) == condition /\ UNCHANGED vars
Apply(op,s,id,n) ==
    CASE op = "Receive" -> Receive(s,id,n)
      [] op = "Rejected" -> Observe(phase \in Receiving /\ n > rx.available /\ n <= Packet)
      [] op = "Read" -> Consume(s,id,n)
      [] op = "CancelRead" -> Observe(rx.queued = Empty)
      [] op = "Credit" -> Advertise(n)
      [] op = "Write" -> n = WriteSize /\ BeginWrite
      [] op = "Grant" -> Grant(n)
      [] op = "Chunk" -> Send(id,n)
      [] op = "CancelWrite" -> CancelWrite
      [] op = "Waiting" -> Observe(tx.status = "Waiting" /\ tx.remote = 0)
      [] op \in {"Failed","Cancelled","Done"} -> Observe(tx.status = op)
      [] op \in {"SendEof","ReceiveEof","ReceiveClose","SendClose"} -> Terminate(op)
      [] op = "End" -> Observe(pc+1 = Len(Steps) /\ rx.queued = Empty /\ rx.due = 0)
      [] OTHER -> FALSE

Advance ==
    /\ pc < Len(Steps)
    /\ pc' = pc + 1
    /\ LET e == Steps[pc+1] IN Apply(e[1],e[2],e[3],e[4])

CanStep == pc < Len(Steps) => ENABLED Advance
Seen(op) == \E i \in DOMAIN Steps : Steps[i][1] = op
Complete ==
    pc = Len(Steps) =>
        /\ Steps[pc][1] = "End"
        /\ phase \notin Receiving
        /\ CASE Scenario = "drain" -> phase = "REMOTE_EOF" /\ Seen("CancelRead") /\ Seen("Rejected")
                /\ rx.advertised = 2 /\ Total(rx.read) = 6
             [] Scenario = "peer-close" -> Total(rx.read) = 4 /\ rx.advertised = 0
             [] Scenario = "abort" -> Total(rx.dropped) = 4 /\ rx.advertised = 0
             [] Scenario = "resume" -> Seen("Waiting") /\ Seen("ReceiveEof") /\ Seen("Done")
                /\ Total(rx.read) = 3 /\ rx.advertised = 2
             [] Scenario = "cancel" -> Seen("Cancelled") /\ Seen("Grant") /\ tx.offset = 1
             [] Scenario = "eof" -> Seen("SendEof") /\ Seen("Failed")
             [] Scenario = "closed" -> Seen("ReceiveClose") /\ Seen("Failed")
             [] OTHER -> FALSE
====
