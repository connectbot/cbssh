---- MODULE ChannelWitness ----
EXTENDS ChannelReference
VARIABLES phase, op, menu
Commands == (DirectActions \cup OuterActions) \ {"AllocateLocalOpen","AcceptRemoteOpen"}
Menu(s) == {IF c \in ChannelCommands(s) THEN <<c,TRUE,ChannelAfter(s,c),ChannelOutput(s,c)>>
            ELSE <<c,FALSE,s,{}>> : c \in Commands}
Start == phase = "OPENING" /\ op = "Start" /\ menu = Menu(phase)
Next == \E c \in Commands \cap ChannelCommands(phase) :
        /\ op' = c /\ phase' = ChannelAfter(phase,c) /\ menu' = Menu(phase')
NoBoth == phase # "BOTH_EOF"
NoRemote == phase # "REMOTE_EOF"
NoLocal == phase # "LOCAL_EOF"
NoClose == phase # "CLOSE_SENT"
NoClosed == phase # "CLOSED"
====
