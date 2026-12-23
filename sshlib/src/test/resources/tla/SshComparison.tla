---- MODULE SshComparison ----
EXTENDS SshClientStateMachineGenerated, TransportReference, ChannelReference, TLC

Missing(label) == Print(<<"Missing required step",label>>,FALSE)

VARIABLE agrees
Transport == [phase |-> state, resume |-> history, exchange |-> rekeying,
    strict |-> strictKex, early |-> nonKexBeforeInitialKexInit,
    authenticated |-> authenticationEstablished, protected |-> initialNewKeysActive,
    pending |-> authRequestPending, verified |-> transcriptVerified, trusted |-> transportKeysVerified]
ComparisonView == <<Transport,hostKeyPossessionVerified,inboundPacket,channels,agrees>>
Start == Init /\ agrees = (Transport = InitialTransport /\ ~hostKeyPossessionVerified
    /\ inboundPacket = "None" /\ channels = [i \in 1..MaxChannels |-> "Unallocated"])

MatchesTransport ==
    /\ event' \in TransportInputs(Transport)
    /\ effects' = TransportOutput(Transport,event')
    /\ Transport' = TransportAfter(Transport,event')
    /\ activeChannel' = 0 /\ channelEffects' = {}
    /\ channels' = IF state' = "Disconnected"
                    THEN [i \in DOMAIN channels |-> IF channels[i] = "Unallocated" THEN "Unallocated" ELSE "CLOSED"]
                    ELSE channels

MatchesChannel ==
    /\ activeChannel' \in 0..(MaxChannels + 1)
    /\ channelEvent' \in ChannelInputs(state,channels,activeChannel')
    /\ channelOrigin' = ChannelSource(channelEvent')
    /\ <<event',effects'>> = OuterLabel(channelEvent')
    /\ Transport' = Transport
    /\ <<channels',channelEffects'>> =
         ChannelResult(channels,authenticationEstablished,state,activeChannel',channelEvent')

Advance ==
    /\ Next
    /\ agrees' = (/\ hostKeyPossessionVerified' = transcriptVerified'
                  /\ inboundPacket' = "None"
                  /\ origin' \in InputOrigins(event')
                  /\ IF channelEvent' = "None" THEN MatchesTransport ELSE MatchesChannel)
\* A tolerated late packet and a rejected attempt can both leave state and
\* effects unchanged. Compare the generated eligibility decision as well.
Allowed ==
    /\ agrees
    /\ \A i \in DOMAIN channels, op \in DirectActions \cup OuterActions :
         ChannelOperationAllowed(authenticationEstablished,state,channels[i],op)
         = (authenticationEstablished /\ state # "Disconnected" /\ op \in ChannelCommands(channels[i]))

\* The reverse inclusion checks the actual Next disjunction. A transition
\* still defined but no longer reachable from Next must fail this check.
Required ==
    /\ \A op \in TransportInputs(Transport) :
         \A source \in InputOrigins(op) :
            \/ ENABLED (Next /\ event' = op /\ channelEvent' = "None" /\ origin' = source)
            \/ Missing(<<op,source>>)
    /\ \A i \in 0..(MaxChannels + 1) :
         \A op \in ChannelInputs(state,channels,i) :
            \/ ENABLED (Next /\ channelEvent' = op /\ activeChannel' = i)
            \/ Missing(<<op,i>>)
====
