---- MODULE SshAdmission ----
EXTENDS Naturals, Sequences
\* Finite input partitions at the SSH client boundary. Trust, binding and
\* integrity checks supply decisions. They are not computed here.
VARIABLES input, actions
Init == input = <<>> /\ actions = <<>>
Pick(kind,values,effects) ==
    /\ input = <<>> /\ input' = <<kind,values>> /\ actions' = effects

Banner ==
    \E bytes \in {1,253,254,255}, ending \in {"LF","CRLF","Bad"}, syntax \in BOOLEAN :
        LET total == bytes + (IF ending = "CRLF" THEN 2 ELSE 1)
        IN Pick("Banner",<<bytes,ending,syntax>>,
            IF syntax /\ ending # "Bad" /\ total <= 255 THEN <<"Version">> ELSE <<"Reject">>)
BannerSafety ==
    IF input = <<>> THEN TRUE ELSE IF input[1] # "Banner" THEN TRUE ELSE
    LET x == input[2]
    IN (actions = <<"Version">>) <=>
       (x[3] /\ ((x[2] = "LF" /\ x[1] <= 254) \/ (x[2] = "CRLF" /\ x[1] <= 253)))
NoBanner == actions # <<"Version">>

Frame ==
    \E ssh,whole,intact,fields \in BOOLEAN,
       n \in {0,1,5,6,35000,35001,262144,262145} :
        LET inRange == IF ssh THEN n \in 6..35000 ELSE n \in 1..262144
        IN Pick("Frame",<<ssh,n,whole,intact,fields>>,
            IF ~inRange THEN <<"Reject">>
            ELSE IF ~whole THEN <<"Read">>
            ELSE IF ~intact \/ ~fields THEN <<"Read","Reject">>
            ELSE <<"Read","Dispatch">>)
FrameSafety ==
    IF input = <<>> THEN TRUE ELSE IF input[1] # "Frame" THEN TRUE ELSE
    LET x == input[2]
        valid == x[2] >= (IF x[1] THEN 6 ELSE 1) /\ x[2] <= (IF x[1] THEN 35000 ELSE 262144)
    IN /\ (actions[1] = "Read" <=> valid)
       /\ (actions[Len(actions)] = "Dispatch" <=> valid /\ x[3] /\ x[4] /\ x[5])
       /\ (actions = <<"Read">> <=> valid /\ ~x[3])

\* The advertised candidate must be common and locally allowed. Verification
\* precedes trust. Additional keys require proof before persistence.
Trust ==
    \E common,allowed,proof,approved,update,updateProof \in BOOLEAN :
        Pick("Trust",<<common,allowed,proof,approved,update,updateProof>>,
            IF ~common \/ ~allowed THEN <<"Reject">>
            ELSE IF ~proof THEN <<"Verify","Reject">>
            ELSE IF ~approved THEN <<"Verify","Consult","Reject">>
            ELSE <<"Verify","Consult","Activate">> \o
                (IF update /\ updateProof THEN <<"Persist">> ELSE <<>>))
TrustSafety ==
    IF input = <<>> THEN TRUE ELSE IF input[1] # "Trust" THEN TRUE ELSE
    LET x == input[2]
        ok(k) == \A i \in 1..k : x[i]
        at(i,a) == IF Len(actions) >= i THEN actions[i] = a ELSE FALSE
    IN /\ (at(1,"Verify") <=> ok(2))
       /\ (at(2,"Consult") <=> ok(3))
       /\ (at(3,"Activate") <=> ok(4))
       /\ (at(4,"Persist") <=> ok(6))

\* A constrained, forwarded signing request. "path" includes the origin
\* edge and every intermediate hop. The terminal binding must authenticate.
Agent ==
    \E enabled,frame,exposed,path,final,hostbound,matches,approved \in BOOLEAN :
        Pick("Agent",<<enabled,frame,exposed,path,final,hostbound,matches,approved>>,
            IF ~enabled THEN <<"RefuseOpen">>
            ELSE IF ~frame \/ ~exposed \/ ~path \/ ~final \/ ~hostbound \/ ~matches
                 THEN <<"Open","Deny">>
            ELSE <<"Open","Ask",IF approved THEN "Answer" ELSE "Deny">>)
AgentSafety ==
    IF input = <<>> THEN TRUE ELSE IF input[1] # "Agent" THEN TRUE ELSE
    LET x == input[2]
    IN /\ (actions[1] = "Open" <=> x[1])
       /\ (Len(actions) = 3 <=> (\A i \in 1..7 : x[i]))
       /\ (actions[Len(actions)] = "Answer" <=> (\A i \in 1..8 : x[i]))

\* After a partial success the server controls which factor can follow.
\* A fresh challenge may not consume an old answer or invoke a second waiter.
Factor ==
    \E offered,configured,waiting,challenge,aborted \in BOOLEAN :
        Pick("Factor",<<offered,configured,waiting,challenge,aborted>>,
            IF ~offered \/ ~configured \/ waiting THEN <<"Decline">>
            ELSE IF ~challenge THEN <<"Request">>
            ELSE <<"Request","Prompt",IF aborted THEN "Abort" ELSE "Answer">>)
FactorSafety ==
    IF input = <<>> THEN TRUE ELSE IF input[1] # "Factor" THEN TRUE ELSE
    LET x == input[2]
        eligible == x[1] /\ x[2] /\ ~x[3]
    IN /\ (actions[1] = "Request" <=> eligible)
       /\ (Len(actions) = 3 <=> eligible /\ x[4])
       /\ (actions[Len(actions)] = "Answer" <=> eligible /\ x[4] /\ ~x[5])
Certificate ==
    \E host,time,principal,options,ca,signature,revoked \in BOOLEAN :
        Pick("Certificate",<<host,time,principal,options,ca,signature,revoked>>,
            IF revoked \/ ~ca \/ ~signature \/ ~time \/ ~host \/ ~principal \/ ~options
            THEN <<"Reject">> ELSE <<"TrustCertificate">>)
CertificateSafety ==
    IF input = <<>> THEN TRUE ELSE IF input[1] # "Certificate" THEN TRUE ELSE
    (actions = <<"TrustCertificate">>) <=> ((\A i \in 1..6 : input[2][i]) /\ ~input[2][7])
NoCertificate == actions # <<"TrustCertificate">>

Forward ==
    \E listener,slot,request,authorized,confirmed,cancelled \in BOOLEAN :
        Pick("Forward",<<listener,slot,request,authorized,confirmed,cancelled>>,
             IF ~listener \/ ~slot THEN <<"Wait">>
             ELSE IF ~request \/ ~authorized THEN <<"Deny">>
             ELSE <<"Open",IF cancelled \/ ~confirmed THEN "Release" ELSE "Acknowledge">>)
ForwardSafety ==
    IF input = <<>> THEN TRUE ELSE IF input[1] # "Forward" THEN TRUE ELSE
    LET x == input[2]
    IN /\ (actions[1] = "Open" <=> (\A i \in 1..4 : x[i]))
       /\ (actions[Len(actions)] = "Acknowledge" <=> (\A i \in 1..5 : x[i]) /\ ~x[6])
NoForward == actions # <<"Open","Acknowledge">>

\* Model event order, not wall clock time. With no deadline the timer
\* cannot decide a race. Caller cancellation still terminates the attempt.
Handshake ==
    \E finite,expired,caller,connected \in BOOLEAN :
        Pick("Deadline",<<finite,expired,caller,connected>>,
             IF caller THEN <<"Close","Cancel">>
             ELSE IF finite /\ expired THEN <<"Close","Timeout">>
             ELSE IF connected THEN <<"Connected">> ELSE <<"Close","Failure">>)
DeadlineSafety ==
    IF input = <<>> THEN TRUE ELSE IF input[1] # "Deadline" THEN TRUE ELSE
    LET x == input[2]
    IN /\ (actions[1] = "Connected" <=> x[4] /\ ~x[3] /\ (~x[1] \/ ~x[2]))
       /\ (actions = <<"Close","Cancel">> <=> x[3])
       /\ (actions = <<"Close","Timeout">> <=> x[1] /\ x[2] /\ ~x[3])
NoUnlimited == IF actions = <<"Connected">> THEN ~input[2][2] ELSE TRUE

Next == Forward \/ Handshake \/ Banner \/ Certificate \/ Frame \/ Trust \/ Agent \/ Factor
NoFrame == IF actions = <<"Read","Dispatch">> THEN ~input[2][1] ELSE TRUE
NoSftpFrame == IF actions = <<"Read","Dispatch">> THEN input[2][1] ELSE TRUE
NoTrust == actions # <<"Verify","Consult","Activate","Persist">>
NoAgent == actions # <<"Open","Ask","Answer">>
NoFactor == actions # <<"Request","Prompt","Answer">>
====
