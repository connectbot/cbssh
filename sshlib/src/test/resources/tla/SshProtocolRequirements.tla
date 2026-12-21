---- MODULE SshProtocolRequirements ----
EXTENDS Naturals, Sequences

\* RFC 4254 section 5.3. EOF is directional, CLOSE ends both directions.
Live == {"OPEN", "LOCAL_EOF", "REMOTE_EOF", "BOTH_EOF"}
Sending == {"OPEN", "REMOTE_EOF"}
Receiving == {"OPEN", "LOCAL_EOF"}
InboundClosed(s) == s \in {"REMOTE_EOF", "BOTH_EOF", "CLOSE_SENT", "CLOSED"}

\* RFC 4253 section 7.1, after sending KEXINIT until sending NEWKEYS.
WireAllowed(kex, msg) == ~kex \/ msg \in (1..4 \cup 7..19 \cup 21..49)

\* RFC 4254 section 4. Cancelled callers retain their place.
HeadMatches(q, id) == IF Len(q) = 0 THEN FALSE ELSE Head(q) = id
====
