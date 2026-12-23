---- MODULE SftpWitness ----
EXTENDS SftpReference
VARIABLES state, label, readDone, refused
Start ==
    /\ state = <<"UNINITIALIZED",<<"Unallocated">>,<<"None","None">>,<<0,0>>>>
    /\ label = <<"Start",0,0,"None">> /\ readDone = FALSE /\ refused = FALSE
Next ==
    LET moves == SftpMoves(state[1],state[2],state[3],state[4])
    IN /\ ~refused
       /\ \/ \E m \in moves :
                /\ m[1] \in {"SendInit","ReceiveVersion","OpenFile","ReceiveHandle",
                              "ReadFile","ReceiveData","CloseHandle","ReceiveStatus"}
                /\ (m[1] = "CloseHandle" => readDone)
                /\ (m[1] = "ReadFile" => m[2] = 2)
                /\ (m[1] = "OpenFile" => m[2] = 1)
                /\ label' = m
                /\ state' = SftpAfter(state[1],state[2],state[3],state[4],m[1],m[2],m[3])
                /\ readDone' = (readDone \/ m[1] = "ReceiveData")
                /\ UNCHANGED refused
          \/ \E r \in DOMAIN state[3] :
                /\ state[3][r] = "PendingRead"
                /\ ~(\E m \in moves : m[1] = "ReceiveHandle" /\ m[2] = r)
                /\ label' = <<"ReceiveHandle",r,1,"Reject">> /\ refused' = TRUE
                /\ UNCHANGED <<state,readDone>>
NoFile == ~(readDone /\ state[2][1] = "Closed" /\ state[3] = <<"None","None">>)
NoRefusal == ~refused
====
