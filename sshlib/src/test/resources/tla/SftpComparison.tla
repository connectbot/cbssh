---- MODULE SftpComparison ----
EXTENDS SftpClientStateMachineGenerated, SftpReference, TLC

Missing(label) == Print(<<"Missing required step",label>>,FALSE)

VARIABLE agrees
Core == <<state,handles,pendingRequests,requestHandles>>
Expected == SftpMoves(state,handles,pendingRequests,requestHandles)
Start == Init /\ agrees = (state = "UNINITIALIZED"
    /\ handles = [h \in 1..MaxHandles |-> "Unallocated"]
    /\ pendingRequests = [r \in 1..MaxRequests |-> "None"]
    /\ requestHandles = [r \in 1..MaxRequests |-> 0])

\* Observe every generated edge, including edges to already explored states.
Advance ==
    /\ Next
    /\ agrees' = (/\ \E m \in Expected :
                        /\ <<event',activeRequest',activeHandle'>> = <<m[1],m[2],m[3]>>
                        /\ effects' = {m[4]}
                  /\ origin' = SftpSource(event')
                  /\ Core' = SftpAfter(state,handles,pendingRequests,requestHandles,
                                       event',activeRequest',activeHandle'))
Allowed == agrees
Required ==
    \A m \in Expected :
        \/ ENABLED (Next /\ event' = m[1] /\ activeRequest' = m[2] /\ activeHandle' = m[3])
        \/ Missing(m)
====
