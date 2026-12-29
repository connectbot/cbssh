---- MODULE TransportWitness ----
EXTENDS TransportReference
CONSTANT Method
VARIABLES t, denied, label, retried, restored
Alphabet == {"Connect","ReceiveVersion","ReceiveInitialStrictKexInit","ReceiveNonKexPacket",
             "ReceiveRekeyKexInit","HostKeyVerified","ReceiveNewKeys",
             "ReceiveServiceAccept","BeginAuthentication","AuthenticationFailure",
             "AuthenticationSuccess","PeerRekey","ByteLimitRekey","TimerRekey"} \cup
             CASE Method = "DH" -> {"ReceiveKex.DhReply"}
               [] Method = "GEX" -> {"ReceiveKex.DhGexGroup","ReceiveKex.DhGexReply"}
               [] Method = "ECDH" -> {"ReceiveKex.EcdhReply"}
Denied(x) == {"ReceiveKex.DhGexReply","ReceiveKex.DhGexGroup","ReceiveKex.DhReply",
              "AuthenticationSuccess","BeginAuthentication","PeerRekey","ByteLimitRekey","TimerRekey","ReceiveNewKeys"} \ TransportInputs(x)
Start == t = InitialTransport /\ denied = Denied(t) /\ label = <<"Start",{}>> /\ retried = FALSE /\ restored = FALSE
Next ==
    \E op \in Alphabet \cap TransportInputs(t) :
        /\ label' = <<op,TransportOutput(t,op)>>
        /\ t' = TransportAfter(t,op)
        /\ denied' = Denied(t')
        /\ retried' = (retried \/ op = "AuthenticationFailure")
        /\ restored' = (restored \/ (t.exchange /\ t.pending /\ op = "ReceiveNewKeys"
                                       /\ t'.phase = "Authenticating"))
\* Denied probes exercise both triggers at every prefix, including the pending
\* authentication restored by NoRetry. Also require successful starts after login.
NoByteRekey == label[1] # "ByteLimitRekey"
NoTimerRekey == label[1] # "TimerRekey"
NoDH == ~(Method = "DH" /\ t.phase = "WaitService")
NoGEX == ~(Method = "GEX" /\ t.phase = "WaitService")
NoRetry == ~(retried /\ restored /\ t.strict /\ t.authenticated)
NoStrictError == ~(t.early /\ t.strict /\ t.phase = "Disconnected")
====
