# SSH verification

Use Python 3 and install the checksum-pinned TLC jar from the repository root.

```bash
mise install github:tlaplus/tlaplus
export TLA2TOOLS_JAR="$(mise where github:tlaplus/tlaplus)/tla2tools.jar"
./gradlew :sshlib:checkTla
```

Gradle also accepts `-Ptla2toolsJar=/absolute/path/to/tla2tools.jar`.

| Gradle task in :sshlib | Checks |
|---|---|
| checkTla | PR suite including all existing SSH, SFTP and Terrapin profiles |
| checkTlaReference | One channel with no state projection |
| checkTlaMutations | Four seeded errors with and without projection |
| checkTlaProgress | Small writer and request models, success witnesses and stalled controls |
| checkTlaTraces | Record fake-server and writer tests and replay them in TLC |
| checkTlaExtended | Separate PR and scheduled job with two channels unreduced, larger queues and overlapping rekeys |

Run ./gradlew :sshlib:generateTla after changing runtime transition declarations.
Unit tests compare the generated modules to the declarations. Keep the reference
rules handwritten. Normal JVM tests do not require TLC. Generated scenarios,
recordings and diagnostic logs live under sshlib/build/tla. Replay failures
report a one-based event index matching the line in the corresponding trace.

## Evidence and bounds

The connection model exercises initial KEX, user authentication, rekey,
disconnect and two channel slots. Channel-only operations clear connection
observations. The projection retains future inputs and the truth of predicates
that depend on omitted channel observations. When adding a property, update
ModelView or retain its inputs and test a failing variant in both modes.
The hostile configurations constrain away channel operations. They assume
validity facts about signatures, transcripts and transport protection.
The separate Terrapin and SFTP configurations retain their own bounds.

SshProtocolRequirements contains independent rules from RFC 4253 sections 7–9
and RFC 4254 sections 4–5. The lifecycle model checks directional EOF and
close against channel state. Local close aborts delivery, while peer EOF
allows buffered bytes to drain. Late EOF after local close requires no new
close effect. SshTraceReplay checks packet provenance at the Kaitai payload
boundary, RFC 4252 password authentication, session data and reply order.
It distinguishes attempting a write, transport return, activation and
receipt. An attempted write does not establish delivery to the peer.

SshWriter covers one post-authentication rekey, two reserved control messages,
two ordinary packets (three in the extended job), batches of at most two, and cancellation
of one caller. SshRequests covers two global requests (three in the extended job) and one
reply-bearing request on each of two channels. Cancelled callers retain their
reply slots. These are finite worklists with no replenishment. Exhaustion of
the real control queue is exercised by a recorded test. The progress models
assume weak fairness of enabled admission completion, worker and peer actions.
The worker includes eventual transport return. There is no claim about a
silent peer, an indefinitely blocked transport or an infinite rekey storm.
Failure-free profiles exclude shutdown as a way of satisfying progress.
Stalled profiles require a temporal counterexample. NoDrain must be falsified
by a successful execution.

Only the dedicated trace task enables the in-memory test sink. A row contains
an event name, numeric identity and numeric detail (message type or channel).
No payloads are serialized. The test dispatcher serializes observations.
The successful recording ends with End. Batch controls remove, truncate,
reorder and insert unknown observations. A lifecycle control redirects a delivery to a closed sibling channel. Trace checks cover selected executions,
not arbitrary Kotlin schedules or cryptographic correctness.
