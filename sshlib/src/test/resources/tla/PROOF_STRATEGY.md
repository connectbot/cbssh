# What cbssh must establish with TLA+

The goal is to show that the SSH client takes only permitted protocol steps,
produces the right observable effects, and finishes admitted work under stated
conditions. A change that preserves the names of the states can still lose a
reply, deliver data to a sibling channel, or acknowledge an unwritten packet.
Those outcomes are part of the specification.

This guide explains the [requirements register](requirements.tsv). The [verification guide](README.md)
maps requirements to Kotlin classes, commands, fixtures and negative controls.
Use both when changing a transition, callback, packet handler, queue or observer.

**Scope of a green run.** TLC checks reachable behaviors of configured finite
models, subject to their projections, action constraints and fairness assumptions.
Replay compares selected Kotlin executions with those models in both directions.
There is no general refinement proof for the JVM implementation, no proof for
arbitrary bounds and no end-to-end proof of SSH security. The library models
a client. Peer behavior, transport outcomes and verification results are inputs.

The [bytecode proof guide](../../bytecode/README.md) identifies the
independent Lean contracts for flow control, SFTP serials, global replies,
channel ownership, packet selection and directional key changes. It also
explains how the CI evidence and Maven builder check the exact JAR digests.
A theorem about a compiled decision still depends on the caller invoking it
with the right arguments at the right time.

Channel requests also have a [Lean trace refinement proof](../../channel-refinement/README.md).
It checks the compiled request methods under a scheduling contract for
arbitrary finite and infinite event sequences. Keep that claim scoped to
those methods and assumptions. The coverage percentages below measure the
bounded TLA+ work separately.

The [CryptoVerif proof strategy](../../cryptoverif/PROOF_STRATEGY.md)
covers the computational assumptions behind selected inputs to these
state machines. Its combined games connect the RFC 10042 exchange and
installation to AEAD traffic in both directions within a qualified epoch.
Separate proofs cover directional key derivation and one switch in each
direction. Bounded executions compare successful and rejected model traces
with Kotlin through the initial exchange and two rekeys. Only the first switch
is covered by the cutover game. Check the
[assumptions](../../cryptoverif/reviewed.tsv) and [symbolic probability
bounds](../../cryptoverif/reviewed-bounds.tsv) when reviewing changes.
Changes at this boundary need all three verification layers. Keep the
denominators separate.
A computational judgment, a finite TLC property and a successful Kotlin
execution answer different questions.

## Measuring critical requirements

Our release target is [L4+](#bounded-implementation-correspondence) for **every row** in the
[critical requirements register](requirements.tsv), detection of every
[registered control](controls.tsv), and an explanation for every changed or
retired baseline row. Count requirements, including newly identified gaps.
Never use states explored, test counts or a percentage of lines as the
denominator. One weakly covered obligation blocks the target even if a
different subsystem has thousands of checks.

### Scope and applicability

A row covers one client behavior whose failure could admit an unauthorized
operation, corrupt or misroute a message, lose data or a reply, strand a
caller, leak ownership or prevent progress under promised service conditions.
The inventory has 61 rows. It groups related inputs that share a
single decision and lists the evidence for each. Audit the inventory when
adding a feature, changing an assumption or investigating a defect.

| IDs | Source and applicability |
|---|---|
| WIRE, KEX | [SSH transport](https://www.rfc-editor.org/rfc/rfc4253.html), the client handshake deadline, configured trust, algorithm and automatic rekey policies, strict KEX, OpenSSH certificates and host updates. Check ordering, acceptance, rejection and effects. |
| EXT, AUTH | [Extension negotiation](https://www.rfc-editor.org/rfc/rfc8308.html), [user authentication](https://www.rfc-editor.org/rfc/rfc4252.html), [interactive challenges](https://www.rfc-editor.org/rfc/rfc4256.html) and ping correlation. Include failed, repeated, interrupted and partial attempts. |
| CHAN, FLOW, REQ | [SSH connection protocol](https://www.rfc-editor.org/rfc/rfc4254.html) and client delivery contracts. Include pending work, wrong recipients, both stream directions, backpressure, cancellation and close. |
| WRITE, LIVE | Client writer ownership, shutdown and conditional service under replenishment. Include both queue admission and receipt. |
| FWD, AGENT | Direct and forwarded TCP channels, dynamic forwarding admission, delivery workers and constrained forwarded agent access. |
| SFTP | [SFTP v3](https://datatracker.ietf.org/doc/html/draft-ietf-secsh-filexfer-02), local frame limits, handle promotion, concurrent request correlation, deadlines and teardown. |

This is an initial inventory of critical client contracts. Completeness is
a human judgment. CI cannot discover a missing requirement from its absence
in the register. The scope excludes server implementations, unsupported
protocol versions, UI and configuration ergonomics, and throughput targets.
Cryptographic algorithms, peer validity, time, randomness and trust decisions
are external inputs to these models. We check how the client uses those
inputs. Mathematical security, external provider behavior and arbitrary
wire encodings require separate assurance. Do not exclude a client-side
guard just because its input comes from a cryptographic provider.

### Evidence levels

| Level | Evidence for one obligation |
|---|---|
| L0 | Identified with a stable ID, source and observable contract. |
| L1 | An executable expectation independent of the implementation. Review the property itself and its scope. |
| L2 | All listed positive model runs completed and included the named properties. |
| L3 | A named reachability witness or validated concrete recording exercises the premise. Each required fault is detected at its intended property. |
| L4 | All named positive and adverse Kotlin observations also passed. For concurrency include representative competing schedules and identify the completion boundary. |
| L4+ | Every linked bounded schedule, state-machine command and observable effect matches independent expectations in Kotlin. All linked implementation mutations fail as specified. |
| L5 | A general refinement proof under explicit assumptions. Outside this gate. |

Each level requires the previous level. The automated gate awards no credit
for a missing model result. It cannot decide independence, whether assertions
are sufficiently strong or whether a test still exercises the intended
boundary. Review those links against the actual code. Evidence at L4 can be
direct Kotlin assertions, model-driven replay and observed histories.
A single test with multiple outcomes can supplement the two distinct
positive and adverse tests. A finite run cannot establish scheduler fairness.

For example, SFTP-04 checks isolation with two abstract handles and request
IDs. The Kotlin scenario opens two files, replies in reverse order, checks
the returned handle bytes, sends a wrong-kind response to one read and
verifies its sibling remains pending until its own DATA arrives. The fake
session parses every complete frame in a transport write. The handles are
opaque in Kotlin. The abstract file and directory types describe legal
operations, with no claim that arbitrary user-supplied handles are validated
locally or that server resources disappear when a client disconnects.

## Bounded implementation correspondence

L4+ asks a second question about each L4 row. Do the decisions, outcomes
and observable effects of the running client agree with the independent
contract for **every declared input and ordering**? A single missing
observation or unexplained difference fails the run. There is no list of
allowed divergences.

### How to audit an obligation

1. Choose a row in [requirements.tsv](requirements.tsv). Read the source,
   inspect the Kotlin entry point and follow the code to a caller-visible
   outcome, including failure, cancellation and cleanup. Write down what
   the caller, other callers and peer should observe. Compare this list
   with the registered claims before looking at the coverage number.
2. Find its ID in [correspondence-requirements.tsv](correspondence-requirements.tsv).
   Each row must name at least one bounded program family and one Kotlin
   fault exercised in a linked family. Verify that each link tests the
   specific obligation. CI can check the links and execution, while a
   reviewer must judge their relevance and identify omitted paths.
3. Read the independent [command menus](CorrespondenceMenus.tla) and the
   relevant [schedule definitions](schedules.tsv). Inspect the rule for
   each step in [CorrespondenceSchedules](CorrespondenceSchedules.tla) or
   its imported modules. Check the bounds and ordering constraints against
   the implementation. Removing a legal order can hide precisely the race
   under investigation.
4. Compare the rule with the [Kotlin probes](../../kotlin/org/connectbot/sshlib/client/verification).
   An observer must read the actual state, emitted packet, effect or
   completion. It must never fill in an expected outcome from the input.
   Confirm that callbacks have the right arguments, order, multiplicity
   and recipient, and that unexpected callbacks would be visible.
5. Check the [fault location](../../python/correspondence_mutations.py)
   and the [first required divergence](correspondence-mutations.tsv).
   Try a variation that the model ought to reject. If it survives, review
   the schedule, projection and assertion before adding it as a control.

For example, follow SFTP-04 and SFTP-08 from a READ through admission,
framing, the response router and the suspended caller. In `Wrap` the
first request spends ID 1. The test advances the cursor so that the last
two available IDs are 4294967295 and zero. The next call and a later retry
must both fail before framing. The original request can still be live or
cancelled. Distinct data bytes identify each caller even when replies
arrive out of order. A delayed response for ID 1 must never settle a new
request. The cursor jump keeps this a short test. The
[serial proof](../../bytecode/Sftp.lean) covers the full ID space.

### What the gate counts

| Reviewed denominator | Required observation |
|---|---|
| 61 critical rows | All L4 prerequisites and every mapped L4+ family and mutation pass. Unmapped rows, families and mutations fail. |
| 5,741 command cases | Try each outgoing input from every reachable bounded menu node, including refusals, self-loops and returns to visited states. |
| 123 Kotlin transitions and six constructor outcomes | Fire every declared protocol transition in the five machines. Match startup leaves and the commands triggering each transition. |
| 2,930 bounded programs | Exercise every legal ordering of the declared alternatives, including fixed boundary cases. |
| 1,248 runnable choices | At each of the 813 distinct prefixes with runnable work, exercise every reported next coroutine. Check this independently on the TLC and JVM traces. |
| 13,997 distinct steps | Compare 9,231 positive and 4,766 negative results with their post-state. A schedule step can report successful delivery of an input whose protocol outcome is rejection in the state or effects. |
| 3,770 effect slots and 12,066 silent steps | Compare each ordered observable value at its exact step. Require an empty sequence for silence. Multiple effects can occur at one step. |
| 112 implementation mutations | Detect 105 targeted replay faults and seven snapshot faults at the intended observation. These are included in the 315 registered control runs. |

These counts describe the current [inventory](correspondence.tsv).
The [report](README.md#critical-requirement-coverage) gives measured and
declared totals per family. The unit of a step is a distinct command prefix
within one family. If ten programs share their first three operations,
those operations contribute three steps. **Every** occurrence is compared.
One complete command path or schedule counts once. The SHA-256 digest pins
the sorted full traces, including each command, acceptance, state and effect
sequence. Equal counts cannot conceal a changed trace. The runner derives
a second inventory from the actual JVM output and requires equality.

### How inputs and observations are obtained

**State machines.** TLC exports a complete finite graph from handwritten
rules. The [runner](../../python/correspondence.py) chooses a shortest
reaching prefix per node and appends each possible command in turn. This
tests both required and forbidden inputs at those nodes. It does not
enumerate all histories leading to a node. The client receives just the
input sequence on a fresh fixture. Separate checks compare the command
alphabet with Kotlin and attach a test listener to the actual machines.
[TransitionCoverage](../../kotlin/org/connectbot/sshlib/client/verification/TransitionCoverage.kt)
walks the hierarchy, including guarded and inherited transitions. It checks
that every declared transition fired and records its triggering command in
[kotlin-transitions.tsv](kotlin-transitions.tsv). Automatic framework startup
has already run when the listener attaches. Observe its resulting leaf
separately for each constructor, including local and remote channel opens.

**Scheduling.** A plan specifies a fixed prefix, distinct racing operations,
happens-before pairs and a fixed suffix. Alternatives represent separate
input partitions. TLC retains the entire order in state and exports a trace
for every completed plan. Python separately enumerates every permutation
that respects the constraints and requires exactly that set of traces.
An impossible plan, duplicated trace or omitted ordering fails. Most plans
control external events and advance a coroutine test scheduler to quiescence
between them. Timeout steps advance virtual time. This covers the stated
suspension and service boundaries.

Five families also choose the next runnable Kotlin continuation directly.
[The dispatcher](../../kotlin/org/connectbot/sshlib/client/verification/ContinuationSchedules.kt)
runs one named task at a time, including resumptions. Each step compares
the real ready set with [the model](ContinuationSchedules.tla). Across the
prefix tree every ready choice must have a child, and no run may leave
runnable or suspended work behind. Count each pair of prefix and ready
coroutine once, even when several complete runs choose the same successor.
The following 443 programs are included in the schedule count.

| Family | Orders | What becomes observable between resumptions |
|---|---:|---|
| ChannelTasks | 24 | Write receipt, cancellation, local EOF and remote close on one channel. |
| SftpTasks | 16 | Two callers and the reader, including buffered replies, cancellation and a second suspension. |
| GlobalTasks | 64 | Two FIFO slots settle on replies or disconnect. Cancellation can prevent the first caller from observing a successful result. |
| OwnerTasks | 206 | Commands in the queue or handed to the worker, cancellation before execution, shutdown, caller return and worker cleanup. |
| [WriterTasks](../../kotlin/org/connectbot/sshlib/client/verification/WriterSchedules.kt) | 133 | A two-packet batch reaches the transport, success or failure becomes available, then writer resumption, close, cancellation and caller return compete. |

This exploration is exhaustive at those named choices within each fixture.
It excludes JVM preemption inside one runnable task. Other families use
fixed input cases or external event permutations.

**Effects.** Compare every row in order, including unchanged state after
refusal, terminal results, sibling state and empty effect lists. An empty
channel transition callback and no callback have different observations.
Only the members of a set-valued callback are sorted. A sequence of packets
or callbacks retains order. The comparison uses the projection defined
per family. A packet may contribute a tag, ID and selected payload fields,
or a complete payload for the chosen example. It cannot establish equality
of omitted fields, private state or arbitrary bytes.

### Path and observation boundaries

| Families | What to inspect |
|---|---|
| Transport, Channel, Global, HostUpdate, Sftp | Run the five real machines. Check transport phase and flags, callback arguments, channel effect sets, two FIFO promises, one-shot advertisement and two typed SFTP slots. |
| Banner, Length, Protection, Handshake | Identification and trailing bytes, framing limits, packet outcomes and counters, negotiated policy, trust callback, key activation, rekey and handshake expiry. |
| Epochs | Three key epochs, two overlapping holds, strict and legacy counters, directional transfer, queued application data and cleanup at either failure. |
| BufferedReplies | Writer eligibility at first observation, duplicate replies, cancellation, release of a buffered decision and reader error. |
| Authentication, Extensions, Certificate, Trust | Direct and strategy ownership, challenges, method changes and retry, extension retention, ping recipients, trust decisions, advertisement and update completion alongside forwarding requests. |
| Opening, Exec, Sessions, Ownership, RemoteForward, Socks | Session and forwarding opens, exec decisions during teardown, cancellation, sibling traffic, EOF and exit notifications, local and remote ID reuse, forwarding handlers and SOCKS reply timing. |
| SessionSend, ForwardSend, Streams, ChannelTasks | Window grants and debit, packet boundaries, stdout and stderr retention, blocked reads, local and remote close, EOF, cancellation and write resumption. |
| Owner, OwnerTasks, Writer, WriterTasks, Sustained, Pipeline, Capacity, GlobalTasks | Protocol executor ownership, permits, selection, transport return, receipts, gate and shutdown, two outstanding global requests in the connection and the real 128-request boundary. |
| Agent, Binding | Worker responses and close, agent access, session binding, destination constraints and sign outcomes. |
| Dispatcher, FrameQueue, SftpTasks, Pending, Wrap | Up to three callers, receipts before or after replies, failure, timeout, cancellation, stale IDs, writer backpressure, teardown, final ID zero, irreversible exhaustion and live-slot preservation. |
| File, Handles, Subsystem | Nineteen SFTP operations crossed with thirteen response classes, malformed frames, file and directory handle routing, and the SFTP client on an SSH session through initialization, two reads, cancellation, rekey and close. |

`Pipeline` and `Subsystem` compare composed executions. For example,
a subsystem request must survive the SSH channel and writer, the peer's
reply must pass through the session and SFTP parser, and the original
caller must see the correct result. A green individual machine cannot
replace that end-to-end observation.

### Sensitivity and production isolation

Run the complete unmodified suite first. Then compile selected production
source copies under the build directory with named fault switches. Each
anchor must still match the expected number of times in the original
and edited source. Replay the targeted inputs on those classes once with
all faults off, then with one fault selected per fresh fixture. Require
the first difference on the reviewed path, one-based step, operation,
field and wrong value. An empty value is written as `-`. Long values use
a SHA-256 digest. A crash, missing observation, compilation error,
different first failure or surviving mutation fails the check. Compare
the independent snapshot controls separately.

The replay dispatcher, observers, reflection, mutation compiler and
coverage accounting run only in verification. Main classes are checked for
the private fault switches and replay package references. The existing
snapshot probes remain behind constant guards and are enabled only in
private copies. Correctness fixes to ordinary protocol behavior can change
execution costs. This isolation check says nothing about throughput.

### Regressions to preserve

The implementation checks exposed the following failure modes. Preserve
the adverse histories when changing how the client represents ownership
or schedules a callback.

| Requirement | Behavior the regression must observe |
|---|---|
| WIRE-05 | Expiring a handshake while trust verification is suspended closes the transport. Releasing the verifier later cannot install keys. A zero deadline still permits the wait. |
| AUTH-02, AUTH-04 | Direct and strategy-based authentication share one owner. An interactive challenge keeps the request pending. Closing the connection releases an outstanding result wait. |
| AUTH-04 | A retained prompt response can send at most one answer. After cancellation or a new attempt, invoking it must produce no packet. |
| CHAN-06 | A successful or refused exec reply stays settled when the last channel closes before the caller runs. Closing a channel without a reply releases the waiter even if the connection remains live. |
| REQ-05, WRITE-03 | Shutdown settles buffered commands and a command already handed to a worker that has yet to resume. None of these commands may run after shutdown wins. |
| FWD-01 | A close callback from an old channel cannot retire a replacement with the same local and remote numbers. Inspect both indexes. |
| SFTP-04, SFTP-05, SFTP-06 | Match response kind and ownership to the actual request ID. Out-of-order STATUS, stale replies and cancelled calls must leave each live sibling intact. |

### Additional bounded contracts

* [SshAdmission](SshAdmission.tla) enumerates finite decision tables. It
  checks banner length with the terminator, SSH and SFTP frame limits,
  completeness and integrity, host proof before consultation, authorization
  before activation, revocation, secondary host proofs, constrained agent
  access, authentication factors, forwarding setup and deadline decisions.
  A separate predicate checks the allowed output for each input. Nested
  parser correctness is represented by a validity flag. Kotlin tests supply
  concrete malformed and valid packets. One-step decisions do not model a
  byte stream.
* [SshServices](SshServices.tla) interleaves up to three advertisements,
  one ping, one open with cancellation, two exit reports and closure. The
  first advertisement controls ping support. A foreign pong cannot complete
  a probe. The first exit report wins. The model assumes weak fairness of
  a matching reply or open resolution while pending. It does not impose a
  network latency guarantee.
* [SshAgentWorker](SshAgentWorker.tla) follows one forwarded request through
  the provider and the reply write. Provider failure must produce a failure
  reply if written. A write failure must close the connection. Closing can
  cancel the request before either outcome. Progress assumes weak fairness
  of the provider and writer. This abstraction treats each callback as atomic.
* [SftpSettlement](SftpSettlement.tla) separates two callers, admissions, receipts,
  arrivals, cancellation and stop. A sender can wait behind an outstanding
  frame. Shutdown must release it. A response may arrive before its write
  receipt. Delivery requires both, for the same ID. Pending callers must
  finish under weak fairness of the finite worker actions. Failure or stop
  may terminate outstanding work. Kotlin tests cover cancellation before
  and after a receipt, reordered replies and malformed sibling responses.
  The separate [identifier model](SftpIdentifiers.tla) checks exhaustion
  and delayed packets. Arbitrary outstanding depths remain outside TLC's bound.
* The replenished writer test alternates the delayed producer over eight
  rekey gates per run. It checks actual packet selection and receipts under
  a deterministic schedule. The simultaneous stream adjustment test holds
  two receipts, resolves them in reverse order and also closes with both
  outstanding. These are specific schedules for the sustained and credit
  obligations. Neither test establishes the assumptions for all JVM schedules.

### Regression policy

Each control run has a case ID, a model and the expected violation. Count
projected and full runs separately because a projection can hide a defect.
The count includes seeded Kotlin faults, corrupted observations and
deliberately stalled progress. A witness search that intentionally falsifies
a test-only invariant is excluded. A surviving fault, different failure,
missing case, duplicate ID or unrelated tool error fails verification.
A green baseline is required independently of the controls.

Compare the register, control list, family inventory, requirement links,
[Kotlin suites and minimum case counts](kotlin-suites.tsv), transitions
and mutation expectations with the PR base or previous push.
Each edited or removed row needs a change-specific rationale in
[coverage-changes.tsv](coverage-changes.tsv). The checker reports the digest
of the ID, previous row and replacement. Review the explanation with the
diff. A rationale cannot waive missing current evidence. A base predating
the register establishes an initial baseline only. Report that distinction.

## How to establish a claim

1. **Specify the external rule.** Identify the protocol section or library
   contract. State the precondition, allowed input, required effect, forbidden
   effects, and what must remain unchanged. Specify the rejection path too.
   Keep expected behavior independent of the code under test. For example,
   derive the next global recipient from submission order, never from the
   queue entry the implementation removed.
2. **Explore the abstract state space.** Start with initial states and consider
   every modeled next step. An invariant must hold initially and after every
   reachable step. Check both directions of safety rules where applicable.
   “Only CLOSE can close a stream” would miss a CLOSE that does nothing.
   Use temporal properties for persistence and conditional progress.
3. **Establish reachability and sensitivity.** Show a successful execution
   reaching the interesting condition. Introduce a fault that should violate
   the claim and demand the intended counterexample. An implication can pass
   because its premise never occurs. A mutant can also make a previously
   unreachable premise reachable, so it cannot replace a positive witness.
4. **Connect the model to execution.** Identify the Kotlin operation and
   the point when its effect becomes observable. Compare independently observed
   inputs, state and outcomes. Exercise disabled inputs against Kotlin where
   possible. A shared declaration establishes correspondence of the description
   only. It cannot establish that the callback ran or did the right work.
5. **Record residual risk.** Name the bounds, omitted behavior, environmental
   assumptions and evidence still needed. Keep an obligation open if its only
   evidence is a guard that assumes the desired result.

## Comparing independent specifications with the generated models

Run `./gradlew :sshlib:checkTlaComparisons`. The expected behavior lives in
handwritten modules. They import no generated definitions. They use the same
observable labels so that a reviewer can compare the two sides. Only the
comparison modules import both sides. Keep this dependency direction when
adding a protocol operation. Derive the expectation from the protocol or an
explicit client policy before inspecting the generated transition.

| Boundary | Independent decision | Comparison |
|---|---|---|
| [Transport and authentication](TransportReference.tla) | From the phase, saved state, pending authentication, strict negotiation and verification facts, compute legal inputs, their origins, resulting state and effects. Include protocol-error exits and rekey initiated locally, by a timer or by the peer. | [SshComparison](SshComparison.tla) observes the generated SSH `Next` relation. |
| [Channel lifecycle](ChannelReference.tla) | Derive commands from the open handshake, directional EOF and close state. Distinguish connection-owned operations from direct attempts. Predict the updated slot vector and effects, including silent late packets and invalid IDs. | The same SSH comparison also checks the generated eligibility decision. An accepted late EOF and a refused attempt can both have empty effects. |
| [Global requests](GlobalReference.tla) | Require authenticated dispatch, registration, writer selection, arrival claims and completion effects. Derive outstanding obligations from submission history minus completed IDs. Cancellation never changes that difference. | SSH checks dispatch. [GlobalComparison](GlobalComparison.tla) compares the separate [request model](SshRequests.tla) with the history specification, including interleaved channel replies and shutdown. Kotlin replay supplies the implementation evidence. |
| [SFTP v3](SftpReference.tla) | Compute commands from usable handles and free request IDs. Derive responses from pending request types and the original target. Predict session, handle and request tables, event origin and effect. | [SftpComparison](SftpComparison.tla) observes the generated SFTP `Next` relation for every reachable table. |

### Why the comparison runs in both directions

For a reachable implementation state, map its protocol fields to a reference
state. Check the initial mapping first. Then enforce two independent obligations.

- **`Allowed`** requires every implementation step to be permitted. The adapter
  runs the actual `Next` and records whether the observed label, result and
  post-state agree. A mismatch sets `agrees` to false. Never use agreement as a
  guard on `Next`. That would silently remove the edge we want TLC to report.
- **`Required`** asks whether every reference input has an enabled implementation
  step, including the relevant origin or target IDs. The request comparison
  asks for each permitted ledger outcome. `ENABLED` ranges over the entire
  implementation `Next`, so deleting a branch while leaving its definition
  intact fails. The diagnostic prints the missing label or outcome and TLC
  reports the prefix that reached the state.

For example, remove the authentication success branch. A rule about the
previous state of successful authentications can still hold vacuously.
`Required` fails in the authenticating phase. Conversely, if the branch exists
but produces the wrong effects, `Allowed` fails on that edge. A rejected
channel attempt has an explicit no-op representation. Most other prohibited
inputs have no enabled step. A mandatory protocol error is a required step
with disconnect effects, so silently dropping it also fails.

The reference describes the **client's chosen behavior** within its input
alphabet. A required step means that the client must support that input in
that state. It does not require that the environment eventually choose it.
The comparison checks immediate availability and safety. Fairness and
eventual settlement are separate obligations. Sets of effects cannot establish
ordering or multiplicity within a callback. Hostile packet injection, raw
bytes, scheduler choices and the full product of dispatch with queue state
remain outside these comparisons.

### Bounds and regression controls

The [SSH comparison](SshComparison.cfg) runs with one channel and a view
retaining transport facts, channel slots and the agreement flag. Retaining
the flag prevents an incorrect edge to an already seen state from disappearing.
The extended job also checks one channel without the view and two with it.
The [request comparison](GlobalComparison.cfg) uses two global IDs, three in
the extended job, plus two local IDs. The [SFTP comparison](SftpComparison.cfg)
uses two handles and two request IDs. Neither request nor SFTP comparison
merges states using a view.

The [comparison runner](../../python/check_tla.py) checks unmodified baselines
first. It then mutates isolated generated files or the explicit request queue
while holding the reference fixed. Removed inputs must violate `Required`.
Unexpected transitions, changed results, discarded obligations and incorrect
state updates must violate `Allowed`. Each replacement must have exactly one
target. The older invariant mutations and implementation faults remain
separate controls.

## Obligations by protocol boundary

The names below refer to executable checks. The linked configurations determine
which checks run together. Some obligations span several models. A row describes
the part checked at that boundary. The [open obligations](#open-obligations)
describe what would justify a stronger claim.

### Transport, authentication and rekey

The [SSH lifecycle specification](SshClientStateMachine.tla) checks the
[generated transitions](SshClientStateMachineGenerated.tla) using the
[baseline configuration](SshClientStateMachine.cfg). The requirements come
from [SSH transport](https://www.rfc-editor.org/rfc/rfc4253.html#section-7),
[user authentication](https://www.rfc-editor.org/rfc/rfc4252.html#section-5),
the strict KEX extension and the client's lifecycle contract.

| Obligation | Checks |
|---|---|
| Keep states, events, effects and channel slots in their declared domains. | `TypeOK` |
| Sequence KEXINIT, the algorithm-specific exchange including group exchange, host verification, outbound NEWKEYS and inbound NEWKEYS. An unexpected KEXINIT during the exchange must cause a protocol error and disconnect. | `KexEventsAreStrictlySequenced`, `UnexpectedKexInitIsFatal` |
| Remember traffic preceding initial KEXINIT until negotiation resolves. Check the strict rejection path, clear history on acceptance, reject non-KEX traffic during strict initial exchange and reset the corresponding sequence number on each protection switch. | `StrictKexInitMustBeFirst`, `AcceptedInitialKexPacketOrderClearsHistory`, `StrictInitialKexRejectsNonKexPackets`, `StrictKexProtectionSwitchesResetSequenceNumbers` |
| Require initial key activation before starting authentication. Allow one outstanding authentication request and clear its pending flag on the modeled responses. Accept authentication packets and success in the appropriate phase. | `UserAuthenticationRequiresInitialNewKeys`, `AuthenticationRequestIsGuarded`, `AuthenticationRequestResponseClearsPending`, `AuthenticationPacketIsGuarded`, `AuthenticationSuccessIsGuarded` |
| Restrict authenticated events and effects to their permitted phase. Keep the established-authentication fact across rekey. Do not allocate channels before authentication. | `AuthenticatedEventsAreGuarded`, `NoAuthenticatedEffectsBeforeAuthentication`, `AuthenticationStateIsMonotonic`, `NoChannelsBeforeAuthentication` |
| Allow byte-limit and timer rekey only after authentication succeeds. A peer KEXINIT can interrupt a pending authentication request. | `AutomaticRekeyRequiresAuthentication`, `SshComparison.Allowed`, `SshComparison.Required` |
| Save and restore the correct state across rekey. Preserve channel state and eligibility for local channel operations. Suppress higher-layer send effects during KEX. Check actual writer gating separately. | `RekeyStartIsWellFormed`, `RekeyingHasSavedPostAuthenticationState`, `RekeyCompletionIsWellFormed`, `RekeyTransitionsPreserveChannels`, `AuthenticatedRekeyChannelGuardsRemainEnabled`, `NoHigherLayerPacketsSentDuringKex` |
| Once established, authentication and strict KEX stay established. A disconnected connection never resumes. These temporal safety properties make no promise that a session reaches those states. | `AuthenticationNeverDowngrades`, `StrictKexIsSticky`, `DisconnectedIsTerminal` |

#### Automatic rekey during login

[KEX-12](requirements.tsv) is a client interoperability policy. The
[transport reference](TransportReference.tla) separates `PeerRekey`,
`ByteLimitRekey` and `TimerRekey`. The lifecycle check treats the two
automatic triggers as inputs. It checks when each can start an exchange.
[Transport witnesses](TransportWitness.tla) probe refusals before login,
both successful starts and a peer exchange that restores pending authentication.

[Authentication schedules](AuthenticationSchedules.tla) exercise the
connection with a simulated peer and virtual time. A large banner crosses
the byte limit before success or on either side of a failed attempt.
The next successful login must complete one exchange. A login lasting
longer than the configured interval must wait a full interval after
success before the first timed exchange. The replay checks the peer's
exchange count, pending request and authentication result after each step.
These finite schedules assume a responsive peer. They do not prove progress
under arbitrary timing, packet sizes or repeated interruptions.

#### Directional key changes and overlapping exchanges

[KEX-11](requirements.tsv) spans the writer, reader and key callbacks.
[KeyEpochs](KeyEpochs.tla) starts on a clear transport with a nonzero
counter prefix. It permits an initial exchange and two rekeys. Each
stage assumes a verified exchange and fresh material. Count gate holds
independently of the active send and receive epochs. Sending NEWKEYS uses
the old protection. Only a successful transport return can activate
outbound protection and release that hold. Processing the peer's NEWKEYS
activates inbound protection before reading another packet. In strict
mode reset only that direction. Preserve the counter in legacy mode.

An inbound packet can be decrypted and counted before dispatch is
permitted. Preserve its epoch. Keep a queued outbound packet gated after
the first return if the second exchange has already begun. Cancellation
does not retract admitted work. Failure or shutdown must release unused
material and terminate queued work. `Safety` checks the boundaries and
`Progress` assumes weak fairness of the finite `Advance` action. The
three witnesses require overlapping holds, a completed transfer after
cancellation and discard on failure. Eight model controls target the
staging slot, early activation, hold count, both counters, early dispatch,
cleanup and stalled work.

[EpochSchedules](EpochSchedules.tla) drives
[the Kotlin connection](../../kotlin/org/connectbot/sshlib/client/verification/EpochSchedules.kt)
through 112 programs. Pause a real NEWKEYS write after peer delivery
and before return. Interleave a second exchange, cancellation and an
incoming packet. Try failure or stop with either write outstanding.
Compare 424 distinct steps, 1,116 ordered effects and 208 silent steps.
Six Kotlin mutations cover losing a hold, leaking either provider family,
omitting either reset and dispatching too early. The
[Lean contract](../../bytecode/KeysSpec.lean) checks handoff, retirement
calls and the gate for arbitrary allowed histories. Provider behavior,
key quality and actual erasure are separate obligations.

### Untrusted input and trust assumptions

The [on-path](SshClientStateMachineOnPath.cfg) and
[hostile-peer](SshClientStateMachineHostilePeer.cfg) profiles enable hostile
packet injection. Both use one channel slot and exclude channel actions via
`HostileSecurityActionConstraint`. They check a subset of the baseline rules.
In the on-path profile the injector cannot supply a valid host signature or
valid protected transport. In the hostile-peer profile it can supply valid
signatures and, once transport keys are verified, valid protected traffic.
A peer that can authenticate can still send the wrong message for the phase.

| Obligation | Checks |
|---|---|
| An accepted injected KEX reply requires signature and transcript validity. Accept NEWKEYS only with the modeled verification facts. Require verified transport throughout an authenticated live connection. | `HostileKexReplyRequiresPossessionProof`, `NewKeysRequiresVerifiedTranscript`, `AuthenticationRequiresVerifiedTransport` |
| Check transport validity for covered protected packets. Never accept modeled client-only messages as server messages. Rejection must have the specified unimplemented or disconnect disposition. | `ProtectedHostilePacketsRequireTransportAuthentication`, `HostileClientRolePacketsNeverAdvance`, `RejectedHostilePacketsDoNotEstablishSecurity` |

The [unsafe verification control](SshClientStateMachineUnsafeProof.cfg)
must violate `HostileKexReplyRequiresPossessionProof`. The model treats
signature, transcript and transport validity as facts. It does not compute
keys, validate trust-store decisions, or establish secrecy or authenticity
of the underlying cryptography.

For WIRE-03, KEX and trust changes, review the
[cryptographic profiles](../../cryptoverif/profiles.tsv) as well. Check
whether the change affects any signed field, negotiated profile, key
width, sequence reset or activation boundary. The computational models
assume a compatible proposal pair, a pinned server key and specific
primitive properties. The strict-KEX traces still have to establish
message admission and ordering. Neither result implies the other.

The separate [Terrapin model](SshTerrapin.tla) checks the server-to-client
initial exchange with one possible injected IGNORE, an EXT_INFO packet and a
service acceptance. Sequence values range from 0 to 2. The
[strict profile](SshTerrapinStrict.cfg) requires `TypeOK`, `StrictInjectionAborts`
and `NoTerrapin`. The [non-strict profile](SshTerrapinNonStrict.cfg) must
violate `NoTerrapin`. This comparison is specific to the modeled prefix.

### Channels and requests

Use [RFC 4254](https://www.rfc-editor.org/rfc/rfc4254.html#section-4) and
[handwritten direction and ordering rules](SshProtocolRequirements.tla).
Separate the decision to deliver or send from the execution of that effect.

| Obligation | Checks |
|---|---|
| Channel effects require a permitted operation on the target. Check send and receive directions independently, including half-closed states. Preserve siblings. | `NoInvalidChannelSideEffects`, `IndependentChannelRules`, `ChannelIsolation` |
| Close inbound streams on the relevant EOF or CLOSE and only on termination. Late EOF after local CLOSE must leave state and effects unchanged. | `InboundStreamsCloseOnlyOnTermination`, `InboundTerminationClosesStreams` |
| Preserve channels across global operations except for disconnect, which closes every allocated channel and leaves unused slots unallocated. | `GlobalOperationsPreserveChannels`, `GlobalChannelMutationIsDisconnectCascade`, `DisconnectedClosesChannels` |
| A delivered incoming channel request with want_reply requires a reply effect. Requests without it must be silent. | `ChannelRequestsWithReplyAreAnswered`, `ChannelRequestsWithoutReplyAreSilent` |
| Register and send a reply-bearing global request together at the effect boundary. Distinguish success and failure and forbid unrelated events from producing those effects. | `GlobalRequestEffects` |

#### Channel reply ownership and exec

[CHAN-06](requirements.tsv) starts with one transmitted request carrying
`want_reply`. Under [RFC 4254 §§4, 5.3–5.4 and 6.5](https://www.rfc-editor.org/rfc/rfc4254.html#section-5.4),
replies are ordered within a channel. The protocol owner removes the
pending entry before completing its deferred. A cancelled waiter leaves
the entry in place until a reply, channel close or connection teardown.
The caller must never need another command permit to return a result.

[CHAN-07](requirements.tsv) adds the packet reader boundary. A reply
observed during rekey may wait until later dispatch. Testing eligibility
only at dispatch allowed an earlier success or failure to become valid
when the writer selected the queued request in the meantime. At the
first serialized owner observation, require an issued promise and no
earlier buffered reply for it. Retain its identity and decision. At
drain, recheck the identity even if the local number is live again.
A caller cancellation leaves the slot and the decision intact. Packet
arrival at the socket and peer receipt of a write are outside this
observation boundary.

[SshBufferedReplies](SshBufferedReplies.tla) models two lifetimes of
one number and a preceding close. `Safety` distinguishes correct
dispatch, premature, duplicate and stale inputs. `Progress` requires a
result for a released buffered reply under weak fairness of drain. Four
witnesses and seven model controls keep both acceptance and rejection
observable. The 26 `BufferedReplies` schedules exercise the connection
with the request queued, writing or sent. Compare 88 steps, 44 effects
and 68 silent steps. Detect premature acceptance, duplicate claims,
lost decisions and delivery to the wrong owner.

In two schedules the test replaces the issued promise on the serial
owner after buffering a success or refusal. This deliberately bypasses
the normal admission gate, which waits for the drain. It tests the
identity check independently. Removing that check must deliver a stale
success to the replacement in the mutation run. The test makes no claim
that a caller can force this ordering through the public API.

The [buffered history theorem](../../channel-refinement/BufferedHistory.lean)
also covers arbitrary sequences of the modeled reader and actor actions.
It assumes the driver classifies and orders packets correctly and initiates
teardown after a reader failure.

The complementary [channel request proof](../../channel-refinement/README.md)
starts before admission. Each registry generation has a separate object.
The [implementation step](../../channel-refinement/Implementation.lean)
looks up the peer-assigned number and runs the compiled identity and
open-state check. The reference looks up the generation directly.
[Routing.lean](../../channel-refinement/Routing.lean) proves that live
lookups agree and a retired handle cannot target the new owner of an ID.
A cancelled caller can leave an obligation behind. A no-reply command
must preserve it. Only the writer can advance a reservation to a request
the peer may answer, and the caller still needs a successful write receipt.
Peer success for any of exec, shell and subsystem permanently consumes the
one program start on that generation. A refusal permits another attempt.

Read [the public theorem](../../channel-refinement/Theorem.lean) alongside
[the observable contract](../../channel-refinement/Observable.lean). A single
abstract history must explain the caller results, packets, exits and protocol
errors of each execution. The separate [public rules](../../channel-refinement/Observable.lean)
also constrain the input and output trace without running the scheduler.
Every wire prefix must be a prefix of authorized packets. Each send has a
unique source. Boolean results must agree with the same channel assignment
and authorization history. A local refusal excludes any send for its caller.
An exception must be traced to that submission, a peer close on its own
channel, a shared writer failure or disconnect. These requirements also
hold for incomplete histories ending in a pending request or write.
The queue [ownership invariant](../../channel-refinement/Ownership.lean)
connects the shared writer FIFO to the reply slot for each live generation.
Review [the reply history](../../channel-refinement/Replies.lean) and
[program acceptance](../../channel-refinement/Starts.lean) when changing
writer selection, teardown or recipient routing. The proof treats handoff
to packet I/O as a send attempt. Transport delivery can still fail.
The [cancellation theorem](../../channel-refinement/Cancellation.lean)
excludes a send if cancellation wins while the command is submitted.
The [shutdown theorem](../../channel-refinement/Shutdown.lean) forbids new
queue entries, writer selections and peer decisions after disconnect.
Cleanup and resumption of previously decided calls may still run.
The [promise theorem](../../channel-refinement/Finality.lean) separately
excludes two completions of the same reply promise, including after the
caller leaves. Check the completion itself as well as the caller result.
The runtime can silently ignore a second completion.
The [delivery theorem](../../channel-refinement/Completion.lean) requires
a still-waiting caller to return the exact peer decision on resumption
after both the decision and the write receipt. Either can arrive first.
Channel close, number reuse and disconnect may intervene. This theorem
does not assume or guarantee that the caller will be scheduled.

When changing these paths, run `:sshlib:checkChannelRefinement` in addition
to `:sshlib:checkTla`. Review the [independent contract](../../channel-refinement/ChannelSpec.lean),
[scheduling assumptions](../../channel-refinement/Protocol.lean), and
[return rules](../../channel-refinement/Publication.lean) against the API
and wire effects. The gate extracts the methods from the same library
JAR that runs the replay and checks them against the compiler output.
The Lean proof covers those request methods.
Real dispatchers, packet processing, lifecycle callbacks and library
primitives remain implementation correspondence obligations. Keep these
independent checks for them.

- [SshChannelReply](SshChannelReply.tla) separates the peer decision, stored
  result and caller continuation. `Safety` preserves the first outcome and
  permits at most one delivery. `Progress` assumes weak fairness only for
  resuming a settled waiter. The peer can remain silent forever on an open
  channel. There is no assumption of spare local capacity.
- The four reachability checks cover delayed success, refusal at capacity,
  close without a reply on a live connection and cancellation with a late
  reply. Three broken variants overwrite success on shutdown, require a
  permit to resume, or leave an unanswered request pending.
- The independent [Exec schedule contract](ConnectionSchedules.tla) and
  [Kotlin driver](../../kotlin/org/connectbot/sshlib/client/verification/ConnectionSchedules.kt)
  compare 118 programs and 348 distinct steps. The driver holds the
  caller's dispatcher while the reader and protocol worker continue.
  `Busy` holds all eight local permits, `Keep` leaves the transport running
  after close, and `Normal` uses automatic shutdown. Observe the reply
  slot, caller result, transport closure and ordered peer messages.
- [SshChannelDrainTest](../../kotlin/org/connectbot/sshlib/client/SshChannelDrainTest.kt)
  also exercises data, EOF, exit status and close after success. Its
  two-channel case closes one session with an outstanding exec request.
  Only that caller fails. The sibling stays pending until its own success.
  Check both outcomes of a cancelled start, a refusal followed by a retry,
  and a late response after local close.
- [ConnectionBackpressureTest](../../kotlin/org/connectbot/sshlib/client/ConnectionBackpressureTest.kt)
  holds the writer before and after delivery. A premature response while
  the request is still queued is a protocol error. Check that the configured
  disconnect deadline still releases callers when this final write is
  blocked. A legitimate response while the write receipt is outstanding
  must survive until the caller can use it.
- In the bounded replay, retain the old registry entry for observation
  after unregistration. A deleted registry index alone cannot tell us
  whether its original deferred was settled.
  The private Kotlin controls reintroduce a second submission
  and strand a waiter after channel close. Each must diverge at its
  declared step.
- The [Lean replay controls](../../channel-refinement/adapters.py) separately
  compare the shipping build and a clean private build. The private adapter
  mutations must reach the predicted first divergence. A crash, missing
  observation or unrelated failure must fail the job. The held-caller
  matrix exercises every ordering of cancellation, caller release, write
  release and shutdown with either verdict before shutdown or no reply.
  The reuse case submits directly to the owner with a retired handle.
  Retain observed reply promises after cancellation. Compare their
  completion values and exception classes separately from caller results.
  Include a transport failure after the peer sees a packet and before
  the writer supplies its receipt, with another channel queued.
  These controls and the [compiled method mutations](../../channel-refinement/controls.py)
  have their own denominator outside the TLA+ register.

#### Global reply ownership

**Global replies provide a worked example of the evidence chain.** SSH global
replies carry no request ID. For requests A then B, cancellation of A's caller
must leave A at the head. A failure followed by success must resolve A with
a refusal and B with the successful payload. A third reply must be rejected.

[REQ-06](requirements.tsv) defines the earliest point at which a reply
can count. Registration reserves a slot. Writer selection of the exact
next slot just before I/O makes it eligible. Arrival claims the next
eligible slot at the first serialized observation, before any buffering.
Dispatch consumes that claim and completes the head. A write receipt is
independent and may arrive later. Checking only the size of the pending
queue admitted premature replies. Checking at dispatch alone allowed a
selection during rekey to hide that error.

- [SshRequests](SshRequests.tla) records registered, selected, arrived and
  replied IDs separately. `Safety` requires each history to be a prefix
  of the preceding one. While open, the queue is the suffix after replies.
  Shutdown clears waiters. Channel requests use separate IDs.
- [GlobalReference](GlobalReference.tla) derives the legal next event
  independently. [GlobalComparison](GlobalComparison.tla) checks enabled
  and required behavior. The `Global` menu covers 208 cases including
  a wrong selection, early arrival and a second claim without a new
  selection. Check the [compiled prefix and settlement operations](../../bytecode/Global.lean)
  for the 128-slot production capacity and ordered deferred completion.
- [Request refinement](SshRequestsRefinement.tla) compares registration,
  writer selection, arrival, cancellation, observed reply IDs and actual deferred
  outcomes. The inbound message determines the expected result. Empty success,
  refusal and exceptional shutdown are distinct. A cancelled caller can stop
  waiting while its independent deferred remains pending.
- [Negative input generation](SshRequestInputs.tla) asks TLC for a legal prefix
  and one disabled operation. Only the test assertion `EveryInputAccepted`
  should fail. Kotlin must accept the prefix, reject that operation and preserve
  observable outcomes. The replay drives the queue component directly.
  Connection tests cover dispatch, pending requests across rekey and the real
  128-slot limit. Running out of model IDs must never count as a Kotlin rejection.

### Channel flow control

The [compiled window proof](../../bytecode/Flow.lean) additionally
checks all valid local and remote balances and signed input widths.
An adjustment must fit the remaining unsigned 32-bit capacity before
addition. Reject a negative or excessive remote debit. Local release
cannot restore more than has been consumed. The history proof assumes
serialized accounting and correct sizes from the surrounding code.

The [flow model](SshChannelFlow.tla) starts with one open session. Its
[configuration](SshChannelFlow.cfg) and the [profile runner](../../python/check_tla.py)
check the two directions of [RFC 4254 section 5.2](https://www.rfc-editor.org/rfc/rfc4254.html#section-5.2).
The model reuses the handwritten channel lifecycle rules for EOF and CLOSE.
It tracks payload lengths and packet identities. It never imports the Kotlin
window implementation or generated SSH transitions.

**Receive credit.** Standard data and extended data share one receive window
and have separate delivery queues. For each stream, the accepted packet IDs
must equal the sequence of read IDs followed by queued IDs and any locally
discarded tail. This permits stderr to drain before earlier stdout data.
It forbids losing, duplicating or reordering a packet within one stream.
`ReceiveSafety` recomputes byte totals from the accepted packets and checks
both equations at every reachable state.

```text
initial window = available + queued + discarded + batched + due
bytes read     = advertised + batched + due
```

Here `batched` counts consumed bytes still held back, including obsolete
credit after termination. `due` is a pending adjustment. Only admission
of WINDOW_ADJUST returns reusable credit to this model. A peer EOF or CLOSE
seals ingress and permits the tail to drain without further adjustments.
A local CLOSE can discard remaining data. Local EOF leaves receipt enabled.

**Send credit.** The caller starts a five-byte write with one byte of remote
credit. Each chunk must fit the remaining write, the peer window and the
packet limit. `SendSafety` reconstructs offsets and byte counts from the
outbound slices, checks contiguous coverage and requires

```text
initial remote credit + peer grants = remaining remote credit + bytes sent
```

The remaining credit must stay within the modeled range. A successful write
covers exactly the requested bytes. A cancelled write keeps its admitted
prefix. A later grant cannot restart it. Local EOF or either CLOSE fails a
pending write. Peer EOF leaves sending enabled. A send here means admission
to the connection callback. Writer receipts are checked separately.

**Progress and bounds.** The main task explores three incoming packets of
one or two bytes across two streams, with a four-byte receive window and
a two-byte adjustment threshold. A separate run explores a writer with a
two-byte packet limit, a scaled credit ceiling of six and up to seven bytes
of total peer grants in increments of one to three. This lets TLC try a grant
above the ceiling. Actual unsigned 32-bit edge cases remain Kotlin tests.
The extended task increases the incoming workload to four packets and also
interleaves both directions with up to two incoming packets.

`Progress` requires queued input and due adjustments eventually to clear and
waiting writes eventually to finish, fail or be cancelled. It assumes weak
fairness of the reader/adjustment worker, send worker and eligible peer grants
in the directions under test. The worklists are finite. A permanently idle
reader or silent peer invalidates these assumptions. Each direction has a
stalled control and a `NoDrain` counterexample showing successful work across
peer EOF. These witnesses prevent teardown from being the only successful path.

**Kotlin correspondence.** [ChannelFlowRecording](../../kotlin/org/connectbot/sshlib/client/ChannelFlowRecording.kt)
drives real SessionChannel instances with a mocked connection on a deterministic
scheduler. It labels read results using returned bytes and observes adjustment
amounts and write ranges at the connection callbacks. A second channel has
exhausted both windows. Its writer must stay blocked, its full receive window
must reject more bytes, and its original stdout and stderr must remain intact.
[SshChannelFlowReplay](SshChannelFlowReplay.tla) requires each observed step
to be enabled (`CanStep`) and checks scenario-specific outcomes at `End`
(`Complete`). The mixed trace checks that advertising receive credit does
not wake a writer waiting for send credit.

**Limits.** The model serializes consumption while an adjustment is due.
The Kotlin window can restore internal capacity before the callback runs.
Replay compares observations at the callback boundary. It does not establish
wire delivery, arbitrary scheduling between concurrent delivery workers, or
the behavior of a peer racing an in-flight adjustment. The reader cancellation
fixture cancels a suspended read before delivery. It does not cover every
cancellation during handoff. The model checks one session, and the sibling
check covers particular executions only.

### Writer and progress

[Writer safety](SshWriter.tla) requires that wire traffic obey the exchange
gate, successful receipts follow modeled writes, success and failure sets
are disjoint, shutdown clears queued and active work, and NEWKEYS follows
KEXINIT and releases the gate on settlement. The local admission gate and
the wire interval are distinct. Selection, a transport call, its successful
return and receipt completion are separate observations. Transport return
does not imply peer receipt.

| Model | Required `Progress` | Weak fairness assumptions |
|---|---|---|
| Writer | Each admitted ID eventually settles or fails. A raised gate eventually sees inbound keys or closure and eventually clears or closes. | `Worker` as a group, admission of NEWKEYS, peer keys and each reserved item's enqueue. There is no fairness requirement to admit every ordinary caller. |
| Requests | Each waiting ID eventually enters the done set, including outstanding slots whose callers cancelled. | Continuously enabled selection, claim and reply actions for each ID eventually run. Shutdown can also finish requests. |

Weak fairness applies to continuously enabled actions. These claims assume
finite worklists, eventual worker service including transport return, and the
specified peer cooperation. They give no latency bound. Run both models with
shutdown allowed and forbidden. With shutdown forbidden, stalling the worker
or replies must violate `Progress`. Falsifying `NoDrain` separately demonstrates
one successful all-work path. A witness is existential. The progress property
covers all fair behaviors within the model. The lifecycle configurations
disable deadlock checking, so passing their invariants cannot establish progress.

### SFTP v3

[SFTP-08](requirements.tsv) binds wire ID lifetime to a single SFTP
session. There is no generation number in a reply. An ID must remain
spent even if a request failed or its caller timed out. Under the write
mutex, check the session budget before admission. Spend a serial only in
the accepted registration callback. Use the low 32 bits of serials
1 through 2^32. The last two wire values are 4294967295 and 0. After
exhaustion, return `SftpResult.ProtocolError` before registering or sending
a request. Opening a new SFTP session creates a fresh budget.

[SftpIdentifiers](SftpIdentifiers.tla) uses three wire values and a
fourth attempt. It distinguishes the sender of a delayed response from
the wire number visible to the dispatcher. Check unique spending, live
slot ownership, correct results, refusal and shutdown. Reach exhaustion
both with all three slots live and after cancellation and timeout. Reject
reuse and aliasing controls. [Dispatcher](schedules.tsv) includes orders
of three replies and three write receipts, with cancellation, timeout,
failure and stop variants. [Wrap](WrapSchedules.tla) checks the real
unsigned boundary, delayed responses and permanent exhaustion in 54
programs. The [Lean proof](../../bytecode/SftpSpec.lean) uses the full
wire range and a history of consumed IDs. Production keeps only a counter
and the outstanding map. Abstract request slots in the generated lifecycle
model can be reused independently of numeric wire IDs.

The [SFTP specification](SftpClientStateMachine.tla) checks the
[generated model](SftpClientStateMachineGenerated.tla) with
[two handles and two request IDs](SftpClientStateMachine.cfg).
Use the [v3 draft](https://datatracker.ietf.org/doc/html/draft-ietf-secsh-filexfer-02)
for packet semantics.

| Obligation | Checks |
|---|---|
| Keep variables in range, leave handles unallocated until initialization and release handles on session closure. | `TypeOK`, `NoOperationsBeforeInitialization`, `ClosedSessionClosesHandles` |
| Guard file and directory operations by handle state. Promote exactly the mapped pending handle on a handle response and preserve siblings. Capture the target before clearing the mapping. | `HandleTypeOKAndOperationsGuarded`, `HandlePromotionSafety`, `HandleIsolation` |
| Match each covered response type against the prior pending request. Clear that request and preserve other in-flight requests. | `ResponseSemanticMatching`, `RequestCorrelationAndNonInterference` |

An open reserves a slot until the server returns a handle or STATUS.
Only a confirmed file or directory can be closed. STATUS in response to an
open releases the reservation, clears its request-to-handle mapping and
allows reuse. The first independent comparison exposed both premature CLOSE
and a dangling mapping after STATUS in the generator. Keep the
`premature-close` and `retain-failed-open` controls. These findings concern
the abstraction. They do not establish a corresponding runtime defect.

The running dispatcher records the expected response kind on the slot
belonging to the allocated ID. NAME responses cover directory listings,
REALPATH and READLINK. Attribute requests, status-only operations, opens,
reads, writes and closes remain distinct. STATUS may settle any live
request. A wrong-kind reply must fail the targeted caller and preserve
its siblings. The reader, timeout, cancellation, queue failure and
disconnect paths must retire the correct slot even when a response arrives
before the write receipt. Test the actual map as well as the public result.
A separate queue of expected kinds could accidentally consume another
request on out-of-order delivery or retain a cancelled request indefinitely.

## System checks and generated witnesses

Run `./gradlew :sshlib:checkTlaSystem`. The main `checkTla` task includes it.
The [runner](../../python/check_tla.py) checks the unrestricted safety and
progress runs separately from witness searches. A witness test deliberately
asserts that its goal is unreachable. It must fail on the named invariant
with a trace. A passing negation, a different invariant failure or an
incomplete run fails verification. A short witness proves reachability only.

### Request registration through shutdown

[SshPipeline](SshPipeline.tla) composes [SshRequests](SshRequests.tla) with
an instance of [SshWriter](SshWriter.tla). Both share closure. Two ordinary
IDs represent global requests in registration order. Their numbers are
observer identities, absent from the SSH replies. The writer treats them
like other packets barred during KEX. Two additional IDs represent one
KEXINIT and NEWKEYS. The protocol owner serializes registration through
enqueue. The writer can still be active when the next request registers.

* `Consistent` checks each component's safety, the transmitted prefix,
  and the combined order of dispatched and buffered responses. A cooperative
  peer can respond after the modeled write and before local receipt completion.
  Dispatch waits for the local gate to clear and peer keys after KEXINIT.
  A cancelled waiter keeps its position. A reordered or unsolicited response
  cannot be identified from the wire alone. The early-reply mutation tests
  the assumed transmission boundary.
* `Outcomes` partitions registered requests into waiting, replied and failed
  on shutdown. Each replied ID occurs once. Outstanding data reservations,
  queued packets, active writes and free permits must account for both slots.
  Shutdown clears buffered responses and returns every permit. A writer
  receipt and a request response have separate outcomes. A write failure
  after transfer need not undo an already dispatched reply.
* `Drain` requires eventual terminal outcomes, gate progress and permit
  recovery even when closure is allowed. Weak fairness on `Work` suffices
  here because admission, writing, key exchange and replying each consume
  finite opportunities. It assumes the peer and transport eventually act
  if the connection remains open. No fairness forces registration or failure.
* `NoBufferedCancel` requires a reply buffered during exchange and successful
  FIFO drain including a cancelled first slot. `NoWriteFailure` requires
  shutdown with both slots outstanding, one cancelled and an active request
  still unsent. Controls admit an early response, drop a shutdown outcome
  or leak a permit.

[ConnectionBackpressureTest](../../kotlin/org/connectbot/sshlib/client/ConnectionBackpressureTest.kt)
also cancels a sent request, completes rekey and fails the next transport
write. It compares the two registrations, write attempts, receipt, cancellation
and failure in order. The cancelled slot must remain active until teardown
and both deferreds must fail. The model also checks permit accounting. This test does not observe every internal
transition of the product. The separate writer and request recordings remain
necessary.

### Generated Kotlin inputs

[SystemReplay](../../kotlin/org/connectbot/sshlib/protocol/SystemReplay.kt)
consumes steps from handwritten specifications without consulting the
generated transition tables. Keep each projection explicit.

| Witness | Required observation in Kotlin | Boundary |
|---|---|---|
| [Transport](TransportWitness.tla) | Strict initial KEX, failed authentication followed by retry, restoration of an outstanding authentication across rekey, eventual success, and strict rejection after earlier traffic. Probe disabled authentication, rekey and NEWKEYS commands. Compare phase, pending flag, exchange flag, strict mode, callback effects and reset arguments. | ECDH retry and strict initial exchange using fixed-group DH and group exchange with callback doubles. Packet contents, trust decisions and installation of protection remain outside this replay. |
| [Channel](ChannelWitness.tla) | Reach all seven phases from OPENING. Rebuild the prefix in a fresh machine for every command. Compare acceptance, destination and the exact effect set of the single callback. A refusal must leave state unchanged without a callback. | Thirteen operations per phase. Connection-owned creation and disconnection are separate. |
| [Window](WindowWitness.tla) | Exhaust four bytes, consume, advertise and reuse credit. Probe one byte over capacity. Resume a five-byte send from one byte with two grants. Check chunk sizes, remote balance, zero and overflowing adjustments. | The local helper restores credit when it returns the adjustment. The model adds it at advertisement. Compare available plus due between these events. |
| [SFTP](SftpWitness.tla) | Open, read and close one file. Check wire request types, handle bytes, returned data and status through the client and dispatcher. Inject an unrelated response before the matching one. Require a protocol error for HANDLE in place of DATA. | Two abstract request slots can be reused. The fake session echoes actual wire IDs. The wrong-kind trace ends at refusal, with no claim about retaining the pending slot. |

A disabled operation and an accepted transition to a protocol error are
different outcomes. For example, early strict negotiation consumes KEXINIT
and enters Disconnected. A second authentication attempt with an outstanding
request must be refused without another request callback.

### Forwarding ownership and concurrent credit

[SshForwarding](SshForwarding.tla) checks a locally initiated direct channel
followed by a remote forwarded channel sharing one remote recipient number.
Local numbers remain distinct. A pending confirmation can arrive after
cancellation. Registration can roll back, and an old delivery worker can
retire after the replacement takes ownership. Cancellation before handoff
excludes delivery. Only a current handoff or live channel may own the number.

Two single-byte writers compete for one initial credit. Two independent
one-byte releases can both await adjustment. During live operation the
remaining credit plus completed writes equals initial credit plus grants,
and pending plus advertised adjustments equals releases. Close discards
pending work. Weak fairness on finite work and cleanup requires eventual
closure and retirement. `NoReuse` requires overlapping worker lifetimes,
cancellation, both writers and both adjustments pending. Controls clear the
new mapping, deliver after cancellation, lose credit or write for free.

The forwarding test reuses a remote number with an old blocked writer,
observes the replacement's two bytes and checks the delivery ledger.
The abstract releases stress possible overlap. The test does not establish
that two adjustments can be pending in the same forwarding worker. This
model omits listener configuration, byte streams, agent channels and ID wrap.

### Progress under sustained load

[SshSustained](SshSustained.tla) has cycles. Two busy producers each wait
for their own reader to restore one credit. A third producer continuously
refills eligible control traffic. The writer selects the earliest eligible
packet. Repeated exchanges alternate the gate under weak fairness. Each
blocked reader must eventually consume, with no bound on delay.

`Progress` requires each producer's completion bit to take both values
infinitely often. A single completion cannot satisfy it. Strong fairness
on service while the gate is open ensures that recurring opportunities
are eventually used. There is no per-producer fairness on selection.
Weak fairness on the writer alone permits serving only control traffic
during exchanges. The Livelock control demonstrates this schedule. Priority
allows control traffic to jump the queue and Reader withholds one credit.
All three must violate the temporal property. These results are conditional
on the service assumptions. They establish neither JVM scheduler fairness
nor throughput, latency or a bound on queue size in production.

## What justifies trusting a run

### Bounds and reductions

- The SSH baseline uses two channels so a targeted operation can corrupt a
  sibling. The reference check removes `VIEW ModelView` with one channel.
  The extended job repeats the unreduced check with two. A one-channel result
  alone cannot establish isolation. The hostile profiles are separate runs.
- The writer uses two ordinary IDs, two reserved control IDs, batches of at
  most two and one rekey. Requests use two global IDs and one request on each
  of two channels. Extended checks increase ordinary and global IDs to three.
  These IDs are single-use. No cutoff theorem extends the results to larger
  queues or infinite replenishment.
- A view merges states during exploration. Equal views must preserve the truth
  of the checked predicates and allow equivalent future behavior, including
  relevant fairness and temporal observations. Inspect every new variable
  read by a guard, next-state update, constraint or property. Keep the value,
  preserve the necessary observation, or remove the reduction. Comparing
  projected and full runs and killing the same mutations provides evidence
  for the reduction. It does not prove that the view is sound in general.

### Publication evidence

The [publication gate](../../bytecode/README.md#what-publication-requires)
joins six TLA+ groups with the channel, bytecode and CryptoVerif groups.
The five producer jobs share setup within each job. All 12 groups record
both packaged JAR hashes in separate receipts. A passing coverage
percentage alone cannot authorize publication. Preserve the extended
bounds, complete Kotlin XML, mutation expectations and group identities
when changing the sharding. A regression explanation can account for a
reviewed inventory change. It cannot excuse a missing observation or a
surviving control.

### Correspondence and failure criteria

| Evidence | Required result | What could still escape |
|---|---|---|
| Kotlin declaration and generator tests | Regenerated SSH and SFTP modules match checked-in text. Review changes to guards, actions and effect sets alongside the Kotlin definitions. | A shared bug in the declaration and generator, missing callbacks or wrong effect order. |
| [Event replay](SshTraceReplay.tla) | `ValidEvent` checks each observed step and its history. `Complete` checks terminal obligations for the scenario. Include packet identity, recipient, accepted enqueue, write attempt, return and receipt where relevant. | Unrecorded schedules, payload corruption, or failure after an application queue accepts data. |
| [Writer](SshWriterRefinement.tla) and [request](SshRequestsRefinement.tla) snapshots | `CanStep` checks enabledness and final outcomes. `StateMatches` compares actual post-state. Check `Safety` too. A blocked model must not silently truncate the recording. | Unobserved intermediate states, other interleavings or behavior changed by instrumentation. |
| Generated negative inputs | Find the requested test-only violation and replay every step against ordinary Kotlin classes. Compare outcomes after each step and probe for hidden state changes after rejection. | Disabled inputs outside the selected scenarios and higher-level dispatch behavior. |
| [Bounded implementation correspondence](#bounded-implementation-correspondence) | Check exact observed state and effects at every input, each declared runnable choice, all menu cases, each Kotlin transition and constructor. | Omitted observations, larger input domains, unmodeled scheduling boundaries and histories reaching a node by a different route. |
| Fault injection | The unmodified case must pass. The defective case must fail the named property, at the expected operation or event index where specified. | Defects unlike the seeded faults and properties missing from the register. |

The [runner](../../python/check_tla.py) checks negative-control coverage for
baseline SSH and SFTP invariants except structural `TypeOK`. It checks generated
mutants with and without projection. UnsafeProof is a separate control.
The three hostile mutants restrict packet classes for shorter witnesses.
Temporal properties, progress, traces and refinement need separate review.
The [Kotlin fault runner](../../python/kotlin_refinement.py) builds private
instrumented copies for snapshot checks. Keep probe construction within the
compile-time verification guards. Never ship the verification copies.

A parser or compiler error, timeout, missing trace, wrong invariant, or
unexpectedly surviving mutant is a failed verification run. When diagnosing
a failure, preserve the configuration and first divergent step. Compare
the pre-state, input, enabled guard, predicted effect and observed post-state.
Determine whether the implementation, specification, observation or environment
is wrong against the external rule. Add a regression witness before weakening
any expectation. See the [run guide](README.md) for commands and artifacts.

## Open obligations

These are gaps in the evidence. They do not assert that the implementation
is defective. Keep them visible when describing coverage.

| Question still open | Evidence needed to close it |
|---|---|
| What happens when independently checked paths overlap? | Combine interrupted authentication, repeated method changes, host verification and trust updates on a single connection. |
| Does the composed execution match every Kotlin boundary? | Extend Pipeline and Subsystem to partially delivered batches, repeated overlapping rekeys and shutdown at each individual write receipt. |
| Does credit survive all worker schedules? | Extend the named continuation scheduler to listener replacement during delivery, stale callbacks after recipient reuse and simultaneous agent traffic. |
| Which histories remain unchecked? | Exercise more than two concurrent handle operations, independent SFTP session restarts and repeated cancellation between framing and dispatch. Check longer paths to the same menu state. |
| Does production provide the service assumed under load? | Extend the eight-round rekey schedule to delayed reads and arbitrary producer interleavings. Establish when the runtime guarantees service during an open gate. |
| Are trust inputs and byte-level observations faithful? | Extend the fixed framing, handshake and trust examples to more encodings and providers. Keep cryptographic correctness and interoperability evidence separate from the lifecycle result. |

## Change review checklist

- [ ] State the requirement and source, permitted and rejected cases, unchanged
      siblings, terminal outcomes and any fairness assumptions.
- [ ] Update the Kotlin declarations and regenerate with
      `./gradlew :sshlib:generateTla` if applicable. Review the generated diff.
      Maintain handwritten rules independently.
- [ ] Update the independent input, output and state rules. Check both allowed
      and required steps, including a removed-branch control for new inputs.
- [ ] Register each property in every relevant profile. Review the input
      alphabet, bounds, action constraints and view. Explain exclusions.
- [ ] Show a reachable positive case and a fault that fails for the intended
      reason. Include cancellation, failure and shutdown where applicable.
- [ ] Connect the claim to an observable Kotlin effect or document the gap.
      Add a replay, snapshot comparison or direct Kotlin test as appropriate.
- [ ] Update [requirements.tsv](requirements.tsv) and [controls.tsv](controls.tsv).
      Verify each linked test still asserts the stated behavior. Review lost
      coverage and document each changed or retired baseline row.
- [ ] Review the [L4+ mappings](correspondence-requirements.tsv), paths,
      transition list and exact effect projections. Review new bounds and
      first divergence expectations independently of the observed Kotlin output.
- [ ] Update this guide and the [coverage matrix](README.md#verification-coverage-matrix).
      Record any remaining assumptions and what would discharge them.
- [ ] Run relevant Kotlin tests and `:sshlib:checkTla`. Run
      `:sshlib:checkTlaExtended` for the larger bounds and overlapping rekey
      scenario. The [CI workflow](../../../../../.github/workflows/ci.yml)
      runs three TLA+ jobs in parallel with the build matrix. The
      coverage job requires all six groups, including the extended
      suite, and checks their combined evidence.
      Publication requires the coverage job and the build matrix to pass.
