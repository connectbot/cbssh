# SSH verification

Read the [proof strategy](PROOF_STRATEGY.md) for the requirements behind these
checks, their assumptions, open obligations and the change review checklist.
For the independent Lean contracts, tools and publication requirements,
read the [compiled library guide](../../bytecode/README.md).
For changes to channel requests, run the separate
[Lean check on compiled Kotlin methods](../../channel-refinement/README.md).
For key exchange, key derivation, rekey or AEAD changes, also run
`./gradlew :sshlib:checkCryptoVerif` using the
[computational proof instructions](../../cryptoverif/PROOF_STRATEGY.md).

Use Python 3.10 or later and install the checksum-pinned TLC jar from the repository root.

```bash
mise install github:tlaplus/tlaplus
export TLA2TOOLS_JAR="$(mise where github:tlaplus/tlaplus)/tla2tools.jar"
./gradlew :sshlib:checkTla
```

Gradle also accepts `-Ptla2toolsJar=/absolute/path/to/tla2tools.jar`.

Upstream has rebuilt `tla2tools.jar` under the same release tag. When the
checksum changes without a version change, run
`mise install --force github:tlaplus/tlaplus` to refresh an existing
installation. CI installs into a clean tool directory. Review the
[release asset](https://github.com/tlaplus/tlaplus/releases), its published
SHA-256 and the source revision in the JAR manifest before changing
[the pin](../../../../../mise.toml).

| Gradle task in :sshlib | Checks |
|---|---|
| checkTla, formalVerificationCoverage | PR suite and L4+ report for all registered requirements and controls |
| checkSshStateMachineHostilePeerTla | CI group for the hostile-peer search |
| checkTlaModels | Local aggregate of the protocol and progress groups |
| checkTlaProtocol | CI group for the remaining baseline models, comparisons and contracts |
| checkTlaProgressAndMutations | CI group for progress and mutation checks |
| checkTlaKotlin | CI group for replay, trace recording, implementation checks, Kotlin tests and coverage gate tests |
| checkTlaCorrespondence | CI group for the bounded command menus, schedule exploration, exact Kotlin effects and private mutation replays |
| checkTlaContracts | Admission decisions, exec reply ownership, service races and concurrent SFTP settlement |
| formalKotlin | Kotlin observations for the register, including both generation checks |
| testFormalCoverage | Unit tests for the coverage gate |
| checkTlaReference | Run the existing SSH lifecycle invariants on one channel without state projection |
| checkTlaComparisons | Check independent specifications against SSH, SFTP and request behavior in both directions, then run 16 comparison mutations |
| checkTlaMutations | SSH and SFTP mutations with and without projection, plus writer and request mutations |
| checkTlaChannelFlow | Check receive and send credit, conditional progress and seven Kotlin session recordings |
| checkTlaSystem | Compose requests and writer, replay independent witnesses and check forwarding ownership and sustained load |
| checkTlaProgress | Small writer and request models, success witnesses and stalled controls |
| checkTlaTraces | Check packet, channel and receipt events from the regular test classes |
| checkTlaCounterexamples | Generate eight disabled global-request inputs with TLC and replay them in Kotlin |
| checkTlaImplementation | Compare observed Kotlin states to the request and writer models, including seven seeded Kotlin faults |
| checkTlaExtended | Two channels unreduced, larger queues, expanded comparisons, duplex flow control and overlapping rekeys |

Run ./gradlew :sshlib:generateTla after changing runtime transition declarations.
Unit tests compare the generated modules to the declarations. Keep the reference
rules handwritten. Normal JVM tests do not require TLC. Generated scenarios,
recordings and diagnostic logs live under sshlib/build/tla. Replay failures
report a one-based event index matching the line in the corresponding trace.

## Critical requirement coverage

Run the full gate from the repository root with the comparison commit available locally.

```bash
FORMAL_BASE="$(git rev-parse origin/main)" ./gradlew :sshlib:formalVerificationCoverage
```

The [coverage checker](../../python/formal_coverage.py) reads successful
profile manifests under `sshlib/build/tla/evidence` and JUnit XML from
`formalKotlin` and `recordSshTraces`. The main profiles clear old evidence
before running. Use the aggregate task to produce a complete report in
`sshlib/build/tla/coverage/coverage.md` and `coverage.json`. A failed
prerequisite can prevent report generation. The CI job supplies the PR
base or previous push and publishes the report when available. Without
`FORMAL_BASE` the local run checks current evidence only.

CI runs six TLA+ groups in [three jobs](../../bytecode/README.md#what-publication-requires).
Each job runs two groups in one Gradle invocation and uploads a separate
`formal-shard-*` artifact for each. The Kotlin group supplies
JUnit XML for [all declared suites](kotlin-suites.tsv). The register
requires 37 fully qualified test classes and at least 619 executed cases.
Keep its case counts current when adding coverage. All named witnesses
and adverse cases in the requirements register must have passed individually.
The required
**TLA+ model checks** job combines the artifacts, verifies the complete
run and applies the same coverage checker used locally. It also checks
the [verification receipts and JAR hashes](../../bytecode/README.md#what-publication-requires)
from the Lean and CryptoVerif jobs. A failed job or missing evidence
fails the gate. Locally use `:sshlib:checkTla` in one invocation for the
baseline because separate invocations clear earlier evidence. Run
`:sshlib:checkTlaExtended` for the larger bounds and
`:sshlib:checkFormalVerification` for the full publication check.

Use one tab-separated row per stable ID in [requirements.tsv](requirements.tsv).
After the source and obligation, list model properties (`Profile/case.Property`
or `Configuration.Property`), witnesses, controls, positive Kotlin tests
and adverse Kotlin tests. Separate multiple required references in a cell
with `;`. Test names use `ClassName.JUnit display name` without trailing
parentheses. For each negative run record the case, module and intended
violation in [controls.tsv](controls.tsv). When revising an existing row,
review the reported change and put its digest and a specific reason on a
tab-separated line in [coverage-changes.tsv](coverage-changes.tsv).
See the [evidence levels and limits](PROOF_STRATEGY.md#measuring-critical-requirements)
before adding or retiring obligations.

## Inspecting L4+ correspondence

Read the [scope and audit procedure](PROOF_STRATEGY.md#bounded-implementation-correspondence)
before interpreting a percentage. Begin with [the requirement](requirements.tsv)
and its [family and mutation links](correspondence-requirements.tsv).
The coverage report gives per-family totals. The JSON also lists the
declared and measured trace digests and the actual control observations.

Run the bounded replay group on its own during development.

```bash
./gradlew :sshlib:checkTlaCorrespondence
cd sshlib
python3 -B -m unittest discover -s src/test/python -p 'test_*.py'
diff -u src/test/resources/tla/correspondence.tsv build/tla/Correspondence/proposed-inventory.tsv
```

The [programs](schedules.tsv) use five tab-separated fields. A row gives
the family, prefix, racing operations, precedence pairs and suffix. Use
commas for sequences and pairs, `A<B` for a required order, `A|B` for
alternative fixed inputs and `-` for an empty field. Race labels must be
distinct within a row. The runner accepts up to seven per row. TLC explores
legal orderings and Python checks their completeness separately.

Names ending in `Tasks` reserve the first state field for the sorted names
of runnable continuations joined with `+`, or `-` if none are ready.
Use `ResumeA` to select a later activation of `A`. The checker compares
each ready set with the children in the prefix tree on the model and JVM
sides. The report counts each distinct prefix and next-task pair as one
ready choice. Programs with no racing operations still exercise a fixed
input partition but contribute no continuation choices.

Use these files in `sshlib/build/tla/Correspondence/` to reproduce a failure.

| File | Use |
|---|---|
| `machines/result.log`, `schedules/result.log` | Find the TLC-exported menu or complete schedule and compare the rule with the independent contract. |
| `proposed-inventory.tsv` | Diff all model-derived family counts and trace digests against [the reviewed inventory](correspondence.tsv). Only change the source row after reviewing the underlying paths and effects. |
| `baseline.inputs`, `clean.inputs`, `mutants.inputs` | Look up the zero-based case ID, family and ordered Kotlin commands. The private runs also record a selector. |
| `*.observations` | Read case ID, zero-based step, command, result flag, projected state and ordered effects. An empty final field means silence. |
| `baseline.observations.transitions` | Compare the actual initial leaves and triggered transition commands with [the Kotlin register](kotlin-transitions.tsv). |
| `*.differences` | Read the path, one-based step, operation, field, expected value and actual value for each mismatch. Only the mutant run should produce differences. |

For an intentional change, check the relevant independent model first.
Review the proposed inventory diff, the real observations and the
[required first failures](correspondence-mutations.tsv). Update the linked
rows, including [controls.tsv](controls.tsv), and rerun the aggregate
against the base. A new or changed fault must still pass with the selector
off. Never accept a different crash, timeout or failure as detection.
See [the regression policy](PROOF_STRATEGY.md#regression-policy) for how
to document changes.

## Independent comparison checks

Run `./gradlew :sshlib:checkTlaComparisons` to test for both extra and missing
behavior. The [comparison strategy](PROOF_STRATEGY.md#comparing-independent-specifications-with-the-generated-models)
describes the state mappings and the assumptions behind them. The comparison
suite is included in `checkTla`. The separately named `checkTlaReference`
predates the handwritten models and checks the original SSH invariants
without a view.

| Comparison | Examples that must fail `Required` | Examples that must fail `Allowed` |
|---|---|---|
| Global dispatch and reply queue | missing-global-send, missing-global-reply | global-wrong-result, discard-cancelled, early-global |
| Channel lifecycle | missing-open | eof-wrong-direction, missing-late-eof |
| Transport and authentication | missing-kex, missing-auth, missing-timer | wrong-resume |
| SFTP lifecycle and requests | missing-read | premature-close, retain-failed-open, misroute-data |

Inspect `sshlib/build/tla/Comparisons/<case>/result.log`. A missing step
prints its input or expected outcome before the invariant failure. For an
unexpected step, inspect the last two states, including the event, target IDs
and effects. The isolated directory also contains the exact `check.cfg` and
modules used by TLC. Change the handwritten rules only when the requirement
changes. Regenerate only the implementation side.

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

The [epoch contract](KeyEpochs.tla) checks directional NEWKEYS switches
across the initial exchange and two rekeys. [Buffered replies](SshBufferedReplies.tla)
checks promise identity across delayed dispatch and channel reuse.
[SFTP identifiers](SftpIdentifiers.tla) checks non-reuse through exhaustion
in a scaled ID space. See the [proof strategy](PROOF_STRATEGY.md#obligations-by-protocol-boundary)
for the associated real connection schedules and bytecode proofs.

SshWriter covers one post-authentication rekey, two reserved control messages,
two ordinary packets (three in the extended job), batches of at most two, and cancellation
of one caller. SshRequests covers two global requests (three in the extended job) and one
reply-bearing request on each of two channels. Cancelled callers retain their
reply slots. A global reply claims a writer-selected slot before rekey
buffering and consumes it once at dispatch. These are finite worklists with no replenishment. Exhaustion of
the real control queue is exercised by a recorded test. The progress models
assume weak fairness of enabled admission completion, worker and peer actions.
The worker includes eventual transport return. There is no claim about a
silent peer, an indefinitely blocked transport or an infinite rekey storm.
Failure-free profiles exclude shutdown as a way of satisfying progress.
Stalled profiles require a temporal counterexample. NoDrain must be falsified
by a successful execution.

### Channel flow control

Run `./gradlew :sshlib:checkTlaChannelFlow` for the [flow obligations](PROOF_STRATEGY.md#channel-flow-control).
The task runs in the Kotlin correspondence group. Inspect `sshlib/build/tla/ChannelFlow/*.steps`
and the matching case's `result.log`. Each row records operation, stream,
packet ID or send offset, and byte count. A dash denotes no stream.
For `CanStep` failures the offending input is line `pc + 1`.

| Recording | Required observation |
|---|---|
| drain | Cancel a blocked read, exhaust the shared window, reject excess stderr, combine two reads into one adjustment, reuse credit and drain after EOF |
| peer-close, abort | Preserve unread stdout and stderr on peer close, discard them on local close |
| resume | Stall a write, replenish receive credit independently, accept peer EOF, resume with two grants and finish with a short chunk |
| cancel | Cancel a partially admitted write and observe no further send on a later grant |
| eof, closed | Release a blocked writer with failure on local EOF or peer CLOSE |

### From TLC to Kotlin

Run `./gradlew :sshlib:checkTlaCounterexamples` to generate and replay
negative tests. [SshRequestInputs](SshRequestInputs.tla) uses `ENABLED` on
the original SshRequests actions. A disabled input ends the trace without
changing the request state. TLC must falsify the test-only invariant
`EveryInputAccepted` for each scenario. A violation of `Safety`, a missing
counterexample or a tool error fails the check.

The scenarios cover unsolicited and extra replies, an extra reply after
cancellation and two completions, a late reply, submission after shutdown
and repeated shutdown. Two more traces try to claim a reply before
writer selection or claim a second reply before the first is dispatched.
The two-ID bound limits generation only.
GlobalRequestReplay runs the ordinary GlobalRequestStateMachine, checks
acceptance and each deferred after every step, then probes for state changes
after rejection. The success payload identifies the step that supplied it.
This checks the queue component directly. The packet dispatcher and
authentication guards are covered separately by connection tests.

Each directory under `sshlib/build/tla/Counterexamples/` contains TLC's
`trace.json` and the corresponding `request.steps` replay input.

Run `./gradlew :sshlib:checkTlaSystem` for [system checks and generated witnesses](PROOF_STRATEGY.md#system-checks-and-generated-witnesses).
Under `sshlib/build/tla/System/`, inspect each case's `result.log` and the
witness `trace.json`. The numbered `*.steps` files are inputs to SystemReplay.
Transport rows include refused commands and expected effects. Channel rows
give the prefix, source, attempted command, acceptance, destination and
effects. Window rows give the operation, size and balances. SFTP rows give
the operation, abstract request and handle slots and expected effect.
The CI failure artifact includes these files.

### From Kotlin to TLC

The dedicated verification tasks install in-memory test sinks. A row contains
an event name, numeric identity and numeric detail (message type or channel).
No payloads are serialized. The test dispatcher serializes observations.
Each recording ends with End. Recipient and Data both carry a packet ID and
a local channel number. PacketIO records Recipient from the parsed payload
before buffering or registry lookup. SessionChannel records Data after its
ingress queue accepts the data. For the recorded sessions, each accepted
data packet needs exactly one matching enqueue. After local CLOSE, acceptance
without delivery is allowed until peer CLOSE. This measures queue admission.
It cannot establish payload equality, application consumption or delivery on
forwarded and agent channels.

## Verification coverage matrix

Each row groups related checks. The last column names representative failing
cases in [check_tla.py](../../python/check_tla.py) or a separate TLC profile.
The generated models share transition declarations with Kotlin. Their queue,
handle and environment abstractions still require independent review.

| Requirement and source | Kotlin boundary | TLC check | Bound or assumption | Negative controls |
|---|---|---|---|---|
| Input, trust and policy decisions | Packet IO, handshake, agent and forwarding tests | [SshAdmission](SshAdmission.tla) | Finite input classes and external validity predicates | Accept invalid frames or unverified hosts |
| Extension, probe, open and exit races | Client and session tests | [SshServices](SshServices.tla) | One probe and one open | Accept foreign pong or overwrite first exit |
| Forwarded agent request | Agent channel, protocol and worker tests | [SshAgentWorker](SshAgentWorker.tla) | One request, fair provider and write | Ignore provider or transport failure |
| SFTP completion | Dispatcher and client tests | [SftpSettlement](SftpSettlement.tla) | Two slots, independent receipts and replies | Deliver before receipt |
| [Key exchange order and activation](https://www.rfc-editor.org/rfc/rfc4253.html#section-7) | SshClientStateMachine, SshConnection | KexEventsAreStrictlySequenced, NewKeysRequiresVerifiedTranscript, ValidEvent | Verification outcomes are inputs. One recorded connection observes activation in each direction | no-kex-init, missing-transport, missing-InboundKeys, missing-OutboundKeys |
| Strict KEX extension and sequence reset | SshClientStateMachine, PacketIO | StrictKexProtectionSwitchesResetSequenceNumbers, StrictInitialKexRejectsNonKexPackets, SshTerrapin.NoTerrapin | Separate server-to-client prefix model with one injected packet and a sequence range of 0 to 2 | no-reset, strict-ignore, late-strict, non-strict Terrapin profile |
| [Rekey and traffic gating](https://www.rfc-editor.org/rfc/rfc4253.html#section-9) | SshConnection, PacketWriter | AutomaticRekeyRequiresAuthentication, RekeyStartIsWellFormed, RekeyCompletionIsWellFormed, RekeyTransitionsPreserveChannels, SshWriter.Safety | One rekey in the writer model. Buffered and overlapping runs are finite traces | early-byte-rekey, early-timer-rekey, lost-byte-rekey, lost-timer-rekey, rekey, wrong-resume, rekey-overwrite, data-during-kex, gate-bypass |
| [Peer authentication and packet roles](https://www.rfc-editor.org/rfc/rfc4253.html#section-7) | SshClientStateMachine | HostileKexReplyRequiresPossessionProof, ProtectedHostilePacketsRequireTransportAuthentication, HostileClientRolePacketsNeverAdvance | Connection only. On-path and hostile-peer profiles differ in host-key ownership. No cryptographic computation | UnsafeProof profile, invalid-transport, wrong-role, ignored-rejection |
| [User authentication](https://www.rfc-editor.org/rfc/rfc4252.html#section-5) | SshClientStateMachine, SshConnection | AuthenticationRequestIsGuarded, AuthenticationSuccessIsGuarded, AuthenticationRequestResponseClearsPending, ValidEvent | Password denial followed by success in lifecycle recording | pending-auth, early-auth-success, uncleared-auth, missing-Authenticated |
| [Channel isolation and termination](https://www.rfc-editor.org/rfc/rfc4254.html#section-5.3) | SshChannelStateMachine, SessionChannel | ChannelIsolation, IndependentChannelRules, InboundTerminationClosesStreams, DisconnectedClosesChannels | Two channel slots, including late EOF after local close | sibling, ignored-eof, early-close, missed-close, disconnect |
| [Receive window](https://www.rfc-editor.org/rfc/rfc4254.html#section-5.2) | SessionChannel, LocalChannelWindow | ReceiveSafety, Progress, CanStep, Complete | Shared stdout/stderr credit, bounded packets, fair drain | free-data, double-credit, lose-tail, drain-wrong-head, drain-early-credit, flow-inbound-stall |
| [Send window](https://www.rfc-editor.org/rfc/rfc4254.html#section-5.2) | SessionChannel.write, onWindowAdjust | SendSafety, Progress, CanStep, Complete | One writer, bounded grants, fair peer | overgrant, reuse-credit, oversize, stuck-writer, resume-oversize, cancel-late-write, flow-outbound-stall |
| [Session data routing](https://www.rfc-editor.org/rfc/rfc4254.html#section-5.2) | PacketIO, SshConnection, SessionChannel | SshTraceReplay.ValidEvent | Messages 94 and 95, two open sessions followed by one closed sibling | wrong-open, wrong-closed, dropped, duplicate, packet-id, missing-Recipient |
| [Global request outcomes](https://www.rfc-editor.org/rfc/rfc4254.html#section-4) | SshClientStateMachine, GlobalRequestStateMachine | GlobalRequestEffects, StateMatches | Authenticated sends and replies. Empty success, peer refusal and exceptional teardown have distinct outcomes | inverted-global, requests-deny-success, requests-accept-failure |
| [Global reply FIFO](https://www.rfc-editor.org/rfc/rfc4254.html#section-4) and caller cancellation | GlobalRequestStateMachine, SshConnection.requestGlobalReply | SshRequests.Safety, StateMatches, CanStep, ValidEvent | Two or three global slots. Two overlapping forwarding requests in the trace, first caller cancelled | lifo, drop-cancelled, requests-lifo, disconnect-drop-cancelled, lifecycle-lifo |
| [Channel request replies](https://www.rfc-editor.org/rfc/rfc4254.html#section-5.4) | SshChannelStateMachine, SshConnection | ChannelRequestsWithReplyAreAnswered, ChannelRequestsWithoutReplyAreSilent, ValidEvent | One local pending request per channel. Inbound reply obligation checked at effect generation | lost-reply, extra-reply, cancel-wrong-reply |
| Writer receipts and shutdown (library contract) | PacketWriter, PacketIO | SshWriter.Safety, StateMatches, CanStep, ValidEvent, Complete | Two-packet batch, bounded queues, transport return precedes receipt | batch-reversed, batch-permit-leak, batch-early-completion, batch-gate-bypass, shutdown-lost-failure |
| Registration through teardown | GlobalRequestStateMachine, PacketWriter, SshConnection | SshPipeline.Consistent, Outcomes, Drain | Two global slots, one exchange, fair finite work | early-reply, lost-outcome, leaked-permit |
| Forwarding ownership and credit | SshChannelRegistry, ForwardingChannel, ChannelDeliveryResources | SshForwarding.Safety, Progress | Two local IDs sharing one remote number in succession, two writers and two adjustments | stale-retirement, cancelled-handoff, free-write, lost-adjustment |
| Sustained progress | PacketWriter selection and peer credit | SshSustained.Safety, Progress | Two readers, one control producer, recurring service outside KEX | sustained-Priority, sustained-Reader, sustained-Livelock |
| Independent witness replay | SshClientStateMachine, SshChannelStateMachine, LocalChannelWindow, SftpClientImpl | TransportWitness, ChannelWitness, WindowWitness, SftpWitness | Selected reachable paths and channel command menus | Disabled calls, excess credit, early strict negotiation and wrong SFTP response |
| Eventual completion (library contract) | PacketWriter, SshConnection | SshWriter.Progress, SshRequests.Progress | Finite worklists and weak fairness as described above | Both stall profiles. Both NoDrain witnesses require a successful path |
| [SFTP v3 initialization and handles](https://datatracker.ietf.org/doc/html/draft-ietf-secsh-filexfer-02#section-4) | SftpStateMachine, SftpClientImpl | NoOperationsBeforeInitialization, ClosedSessionClosesHandles, HandleTypeOKAndOperationsGuarded, HandleIsolation, HandlePromotionSafety | Two handles. ReceiveHandle snapshots the target before clearing its request mapping | premature-open, leak-handle, read-directory, wrong-handle, no-promotion |
| [All L4+ requirements](correspondence-requirements.tsv) | Five state machines and [test-only Kotlin fixtures](../../kotlin/org/connectbot/sshlib/client/verification) | [Command menus](CorrespondenceMenus.tla) and [programs](CorrespondenceSchedules.tla) | [Declared bounded paths and observations](correspondence.tsv) | [Targeted implementation mutations](correspondence-mutations.tsv) |
| [SFTP response correlation](https://datatracker.ietf.org/doc/html/draft-ietf-secsh-filexfer-02#section-7) | SftpStateMachine, SftpClientImpl | RequestCorrelationAndNonInterference, ResponseSemanticMatching | Two request IDs and abstract response types | wrong-request, wrong-response |

### How the checks connect to Kotlin

Run `./gradlew :sshlib:checkTlaImplementation` with the same jar as above.
The regular build compiles `VERIFY_TRANSITIONS` as false. Keep all extra
observer calls and snapshot construction inside the constant guards.
[The verification runner](../../python/kotlin_refinement.py) compiles private
copies of PacketWriter, SshConnection and GlobalRequestStateMachine using the project's Kotlin compiler.
It enables the probes in those copies and loads them first in fresh child
JVMs. The library and normal tests never load the copies.

Each fixture runs on a single test scheduler. The recorder uses object
identity to link each distinct payload to its packet ID at enqueue. It
retains no payload bytes in the output. See the numeric observations in
`build/tla/Implementation/*.steps` and each case's `result.log`.

| Fixture | Kotlin observations | Model comparison |
|---|---|---|
| batch | Two callers, one cancelled after enqueue, gate held then released, successful transport return | Compare free permits after each acquisition and release, gate depth, exact pending and active order, cancelled callers, completion outcomes and closed state |
| blocked | Same inputs, close during a suspended write | Both receipts fail, both permits return and no successful write is observed |
| requests | Two registered forwarding requests, first caller cancelled, empty success followed by failure | Compare the actual deferred queue with submission order and the writer's send order. Check which deferred resolved and whether its result was null, non-null or exceptional |
| disconnect | Same requests and cancellation, connection closes before either reply | The cancelled caller keeps its slot until shutdown fails both deferreds and clears the queue |

[SshWriterRefinement](SshWriterRefinement.tla) checks each admission,
enqueue, selection, transport return and individual receipt. It observes
shutdown after the worker drains failures. The fixture controls one gate
directly and uses two ordinary packets with distinct buffers. Nested gates,
control-slot admission and larger batches are outside this comparison.
[SshRequestsRefinement](SshRequestsRefinement.tla) observes registration,
writer selection, arrival, caller cancellation, reply dispatch and shutdown.
The fixture binds packet IDs explicitly, without assuming adjacent events.
The expected success or failure comes from the dispatched message type.
The recorder reads the completed deferred independently. It never exports
the payload. The generated connection model checks authentication and
event-to-effect mapping. The separate request model checks FIFO eligibility
without adding the queue to the connection state space. Kotlin tests exercise
the actual 128-slot limit, unsolicited replies and pending slots across rekey.

TLC checks that the next operation is enabled (CanStep), compares the actual
post-state (StateMatches), and checks Safety and terminal outcomes. The same
specification runs first on each baseline and then on each corresponding
mutant. A negative case must reach its intended invariant at the expected
operation. A compiler error, crashed fixture or unrelated counterexample
fails verification. These checks cover four executions and their mutations.
They do not quantify over all coroutine schedules.

### Maintaining the controls

Every SSH and SFTP baseline INVARIANT except the structural TypeOK needs a
registered negative control. The runner checks this set against the configs.
It mutates isolated copies, checks the named invariant with and without
ModelView, and requires a TLC counterexample. UnsafeProof runs separately.
The three hostile mutations limit injected classes to service accept and
client service request to reach short witnesses. Positive profiles use the
full alphabet. The temporal properties in the lifecycle config are separate
from this invariant coverage check. Add controls for new trace and progress
claims alongside their scenarios and update this matrix.
