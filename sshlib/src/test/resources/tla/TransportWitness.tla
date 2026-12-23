---- MODULE TransportWitness ----
EXTENDS TransportReference
VARIABLES t, denied, label, retried, restored
Alphabet == {"Connect","ReceiveVersion","ReceiveInitialStrictKexInit","ReceiveNonKexPacket",
             "ReceiveRekeyKexInit","ReceiveKex.EcdhReply","HostKeyVerified","ReceiveNewKeys",
             "ReceiveServiceAccept","BeginAuthentication","AuthenticationFailure",
             "AuthenticationSuccess","RekeyStarted"}
Denied(x) == {"AuthenticationSuccess","BeginAuthentication","RekeyStarted","ReceiveNewKeys"} \ TransportInputs(x)
Start == t = InitialTransport /\ denied = Denied(t) /\ label = <<"Start",{}>> /\ retried = FALSE /\ restored = FALSE
Next ==
    \E op \in Alphabet \cap TransportInputs(t) :
        /\ label' = <<op,TransportOutput(t,op)>>
        /\ t' = TransportAfter(t,op)
        /\ denied' = Denied(t')
        /\ retried' = (retried \/ op = "AuthenticationFailure")
        /\ restored' = (restored \/ (t.exchange /\ t.pending /\ op = "ReceiveNewKeys"
                                       /\ t'.phase = "Authenticating"))
NoRetry == ~(retried /\ restored /\ t.strict /\ t.authenticated)
NoStrictError == ~(t.early /\ t.strict /\ t.phase = "Disconnected")
====
