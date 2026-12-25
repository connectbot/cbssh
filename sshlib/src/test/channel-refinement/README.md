# SSH channel request refinement

For the broadest statement, read [`buffered_execution`](BufferedHistory.lean).
It covers the reader, channel requests, registry changes, cancellation
checks, packet eligibility and key changes. It combines the [actor
execution theorem](TheoremActors.lean) with a separate rule for the
identity of a reply held during rekey. The public SSH history covers
channel behavior. Reader decisions and key effects have their own
specifications.

For the core request theorem, read [`every_execution`](Theorem.lean) and its conclusion,
[`permittedHistory`](Observable.lean). For every schedule, one execution of
the [abstract SSH contract](ChannelSpec.lean) must match the whole public
history of CBSSH’s compiled request methods. The proof uses the
[scheduling contract](Protocol.lean) below. The implementation starts at
[`routedStep`](Implementation.lean). `finite_execution` covers both the final
state and the outputs of every finite prefix. `finite_history` proves the
public contract for those outputs by extending the prefix with idle steps.
The prefix can end in the middle of a request. `every_schedule` shows that
the interpreter produces a run for every infinite sequence of inputs.

The conclusion has two parts. `referenceHistory` requires a single matching
run of the reference machine. `publicRules` independently constrains the
inputs and visible observations without executing either machine. It
requires one consistent assignment of channel numbers and authorizations
for all packets and Boolean results, including after channel number reuse.

The public history includes invocation arguments, caller results, outgoing
requests and replies, exit notifications and protocol violations. Packet
observations carry the peer recipient and omit the private caller and
session identities. The outgoing boundary is selection for packet I/O.
A transport may fail before the peer receives that packet. A write receipt
is a separate event, and does not establish remote delivery.

The statement applies to [ChannelRequests.kt](../../main/kotlin/org/connectbot/sshlib/client/ChannelRequests.kt)
in an established channel. It covers arbitrary interleavings and arbitrary
numbers of requests, callers, channel generations and responses. The
connection, registry, coroutine runtime and writer must implement the
environment described below. The proof does **not** establish that every
execution of the entire JVM, transport stack or SSH library satisfies
those assumptions.

## Reproduce the check

From the repository root on Linux x86-64, use Gradle on JDK 17, a JDK 25 toolchain, Python 3.10 or later
and [mise](https://mise.jdx.dev/dev-tools/backends/github.html). Lean is
pinned by version and SHA-256 in [mise.channel.toml](../../../../mise.channel.toml).
The optional profile keeps the Lean download out of ordinary builds.

```sh
export MISE_ENV=channel
mise install github:leanprover/lean4
export LEAN="$(mise where github:leanprover/lean4)/bin/lean"
./gradlew --dependency-verification strict :sshlib:checkChannelRefinement -PjdkVersion=25
cat sshlib/build/channel-refinement/summary.md
```

With `LEAN` exported, `./gradlew spotlessApply` [formats](../../../../README.md#source-formatting)
the Lean sources and Java probes together.

A local Lean executable of the same version can also be supplied through
`LEAN` or `PATH`. No mathlib installation, native compilation of proofs,
Docker daemon or live SSH server is required. The [CI workflow](../../../../.github/workflows/ci.yml)
runs this task alongside the bytecode proofs in one Lean job and requires
the separate channel receipt for publication.
All analysis, instrumentation and deliberately faulty builds are test-only.

## What is checked

Start a review with [ChannelSpec.lean](ChannelSpec.lean). It imports no JVM
model. The reference records the whole outstanding ticket and the winning
program’s identity. Kotlin keeps a promise reference and three booleans.
[Refinement.lean](Refinement.lean) relates the two representations. The
result comparison includes the return value, the receiver, argument,
exceptional status and heap at **each** deferred completion.

| Obligation | Rule and evidence |
| --- | --- |
| Ordered responses on one channel, independent siblings, [RFC 4254 §4](https://www.rfc-editor.org/rfc/rfc4254.html#section-4) | CBSSH restricts the FIFO to one reply-bearing request. The API refuses a second such request locally. `routed_reply` checks preservation of siblings. `reply_ownership` requires an earlier invocation, enqueue and write of the same request on that generation, to its own peer number. |
| Closure and reuse, [§5.3](https://www.rfc-editor.org/rfc/rfc4254.html#section-5.3) | Local close bars new commands and preserves the pending response. Peer close or disconnect fails a reservation or an issued request. `observer_isolation`, `close_owed`, `shutdown_unpublishes` and `retire_owed` check these rules. A later channel with the same numbers gets a new generation. |
| Request and response timing, [§5.4](https://www.rfc-editor.org/rfc/rfc4254.html#section-5.4) | `writer_head` makes the writer’s selection the point at which the request becomes answerable. `premature_reply` and `requires_issued` reject a response before that point or after retirement. A no-reply request leaves the slot untouched. |
| Program starts, [§6.5](https://www.rfc-editor.org/rfc/rfc4254.html#section-6.5) | `request_names` checks the three exact names. `one_accepted_program` rules out two successful decisions for any combination of those programs during one generation. A refusal permits retry. Cancellation cannot undo peer success. |
| Incoming requests and [exit reports](https://www.rfc-editor.org/rfc/rfc4254.html#section-6.10) | `incoming`, `reply_bit` and `peer_recipient` check exit delivery and the reply decision. Only sessions have an exit sink. Unknown requests on open channels get failure when a reply is requested. Replies use the peer number. `exit_once` proves the source and permanence of the first exit, including cancellation and unknown exit on close. |
| Coroutine API | `allowed_result` checks the source of every result. `successful_trace` requires a strictly ordered invocation, queue entry, write and receipt. A requested peer decision must succeed before a caller can see success. `at_most_once` counts actual result observations across an arbitrary history. A cancelled waiter cannot receive a second result. |
| Promise ownership | `reachable_slots` gives each pending promise a unique channel and an admitted invocation. `settlement_once` excludes a second completion by a peer reply, admission failure, peer close or disconnect even when the caller has gone away. |
| Delivery | [`peer_delivery`](Completion.lean) requires the caller’s first resumption after both a receipt and a peer decision to deliver that exact decision if it has no previous result or cancellation. `committed_delivery` also covers no-reply sends and exceptional completions. |
| Progress | The safety theorem allows unfair scheduling. An open peer can remain silent. The delivery theorems require a resumption. [CHAN-06](../resources/tla/PROOF_STRATEGY.md#channel-reply-ownership-and-exec) separately checks bounded progress under fairness assumptions. |

The environment distinguishes submission, the owner’s last cancellation
check, admission, writer selection, receipt, incoming reply and resumption.
If cancellation wins before the owner selects a submitted command, that
command can never send a packet. A selected command can finish after
cancellation. A response can precede its receipt. If that write fails,
the caller can observe a transport failure
even though the peer decision remains recorded. Once both the receipt
and the decision are settled, a later disconnect cannot erase them.

The single-slot limit, local refusal, cancellation policy and first-wins
exit sink are CBSSH API choices. Incoming requests after local CLOSE are
ignored by the channel lifecycle. Outbound requests already admitted to the
writer can still reach packet I/O ahead of the reciprocal CLOSE after a
peer close. The old reservation is failed during peer close. That packet
cannot make another generation’s request eligible for a reply.

## Proof chain

1. [Extract.java](Extract.java) uses the JDK class-file API to verify and
   decode Gradle’s production classes. It requires the reviewed fields,
   methods, call descriptors, constants and forward branches. It rejects
   exception handlers, unsupported instructions and extra entry points.
   Inspect the emitted `Compiled.lean` alongside `javap -p -c` on the
   `ChannelRequests` and `ChannelRequestsKt` classes. [verify.py](verify.py)
   takes both classes from a single snapshot of the library JAR. Each class
   must occur exactly once and match the compiler output byte for byte.
   The gate rejects version-specific overrides, private mutation selectors
   and changes to the JAR during verification.
2. [Jvm.lean](Jvm.lean) interprets locals, the operand stack, heap fields,
   branches, reference equality, the session open flag, boxed booleans
   and completion calls. Each instruction consumes
   a cell, or jumps farther forward. The per-method bound is its own code
   length. Every typed input must return normally. An interpreter error or
   falling off the end fails the theorem.
3. [Refinement.lean](Refinement.lean) proves the constructor and every
   method case by reduction. The identities of promises, errors and exit
   payloads are arbitrary natural numbers. They remain symbolic throughout
   the proof. The only comparisons on strings use the three program names.
4. [Scripts.lean](Scripts.lean) allows an environment to allocate objects
   and choose its next command based on earlier answers.
   [Composition.lean](Composition.lean) decodes real return values and
   effects and proves agreement for every such finite script.
5. [Histories.lean](Histories.lean) composes the methods with the scheduler.
   [Routing.lean](Routing.lean) proves that both number spaces resolve the
   same live session. [Implementation.lean](Implementation.lean) looks up
   the original peer number and runs the extracted `isCurrentSession`
   bytecode. The reference looks up the generation directly. A different
   session with the same peer number must be rejected. `routed_execution`
   reduces all such steps to the core simulation. Inapplicable scheduler
   choices stutter. A genuinely unexpected peer reply produces a protocol
   violation.
6. Check the scheduling contract itself. [Safety.lean](Safety.lean) and
   [ChannelRules.lean](ChannelRules.lean) state per-operation requirements.
   [Returns.lean](Returns.lean), [Publication.lean](Publication.lean) and
   [Exits.lean](Exits.lean) check the caller and exit projections.
   [Causality.lean](Causality.lean), [Wire.lean](Wire.lean) and
   [WireHistory.lean](WireHistory.lean) require witnesses in the history
   for an API success. Merely setting an internal flag would be insufficient.
7. [Ledger.lean](Ledger.lean) and [Projection.lean](Projection.lean) retain
   the channel registry, reservation and shared writer queue. The invariant
   in [Ownership.lean](Ownership.lean) says that projecting the writer queue
   onto a live channel gives precisely its unsent reservation while the
   writer is healthy. Each issued ticket has a prior write. [Queue.lean](Queue.lean)
   preserves the invariant through every projected transition.
   [Replies.lean](Replies.lean) and [Starts.lean](Starts.lean) use this
   invariant to match peer decisions and bound successful starts per session.
8. [Cancellation.lean](Cancellation.lean) proves that cancellation while
   still submitted excludes a write for that caller anywhere in the trace.
   [Shutdown.lean](Shutdown.lean) proves that after disconnect no step can
   queue a packet, select a write or settle a request with a peer decision.
   Cleanup can still fail outstanding promises and publish exits. Callers can
   resume with a result that was already decided.
   [Obligations.lean](Obligations.lean) tracks the identities of reservations
   and issued requests, including entries in teardown. [Finality.lean](Finality.lean)
   proves that resolving a promise leaves it unowned and permanently
   ineligible for another reservation. This also covers an admission
   that reserves and fails the promise within the same step.
   [Retention.lean](Retention.lean) checks that a receipt cannot disappear
   and a decision can change only on an observed completion.
   [Delivery.lean](Delivery.lean) preserves a ready result across every
   later step. [Completion.lean](Completion.lean) derives readiness from
   actual receipt and decision observations, even in the opposite order.
   This checks the race in which shutdown overtakes the exec caller.
9. [Bindings.lean](Bindings.lean) traces live generations to earlier channel
   opens. [Stream.lean](Stream.lean) checks the FIFO prefix property. At
   every point the entire output sequence must be a prefix of authorized
   packets, even if the same bytes occur many times. [PacketHistory.lean](PacketHistory.lean)
   requires an earlier matching invocation for each outgoing request and
   a peer request with the reply bit set for each answer. No invocation
   can authorize two packets.
10. [Decisions.lean](Decisions.lean) links the Boolean result to that same
    authorization. A local refusal excludes a send at any point. A peer
    decision requires a send to the peer and a response on the corresponding
    local channel. The send must precede both the response and the receipt.
    [Failures.lean](Failures.lean) requires an earlier input with the same
    failure identity. A preparation or admission error must concern that
    caller. A peer close must target its channel generation. Only writer
    failure and disconnect are shared causes. [Public.lean](Public.lean)
    combines this evidence with exit sources, finality of results and
    the possible sources of protocol
    violations. These declarative rules are additional checks on the shared
    scheduling contract. The full reference history still applies.

## From scheduler opportunities to public histories

The core proof takes a sequence of channel events as input. The next
layer checks several production decisions that determine those events.
It uses the shared [bytecode interpreter and contracts](../bytecode/README.md).
The aggregate requires `Kernel.lean` from the channel check to match
each of the three bytecode groups' `Compiled.lean` files byte for byte.

1. [IndexBridge](IndexBridge.lean), [IndexEdits](IndexEdits.lean),
   [Pending](Pending.lean) and [ActorRegistration](ActorRegistration.lean)
   relate the two lookup tables to the abstract set of live channels.
   They execute the reviewed registration, binding, promotion and removal
   operations. The owner passed to admission and the target of a reply
   must agree with that generation.
2. [ActorScheduling](ActorScheduling.lean) uses the compiled readiness
   and cancellation checks for owner selection and the writer guard for
   packet types 98, 99 and 100. A blocked opportunity leaves an idle
   event. The environment supplies readiness and the final activity
   observation. The projection takes an invocation with no result yet
   as active at this checkpoint. An intervening cancellation is modeled
   by its ordering relative to the checkpoint. This does not prove how
   a JVM samples a racing Job state.
3. [ActorStep](ActorStep.lean) composes these operations with the
   compiled channel requests and key changes. A permitted key callback
   executes the directional installation and gate logic. An inapplicable
   key opportunity stutters. The independent reference uses the channel
   state, gate depth and key contract. [TheoremActors](TheoremActors.lean)
   shows agreement for every finite list and infinite input stream.
   The reference projection depends on inputs and reference state alone.
4. [Arrival](Arrival.lean) distinguishes immediate delivery, buffering
   and draining. A buffered reply needs a live session and the result
   of its compiled `issuedOwner` method. Keep the local recipient, exact
   promise identity and success bit. Reject a duplicate claim. On drain
   check that the same issued owner still exists. A late selection or
   reuse of the number cannot authorize an earlier packet. An immediate
   reply cannot bypass this queue. A violation stops the reader, while
   writer, caller and shutdown steps can still run.
5. [BufferedHistory](BufferedHistory.lean) states `reader_total` for
   every infinite sequence, `buffered_prefix` for every finite prefix
   and `buffered_execution` for every such execution from the initial
   state. A prefix can end while a packet, write receipt or resumption is
   outstanding. The reader observation distinguishes a rejected packet
   from a channel event. Shutdown after a reader error is a separate
   driver obligation.

The proofs use explicit models of calls and scheduling. The actual
reader must classify new and queued packets, serialize the first owner
observation before deferral, enforce the buffer limit and process
packets in order. The abstract backlog projects out unrelated packets.
The model does not treat socket arrival time as an atomic protocol
observation. [CHAN-07 and the real connection schedules](../resources/tla/PROOF_STRATEGY.md#channel-reply-ownership-and-exec)
exercise this boundary. [KEX-11](../resources/tla/KeyEpochs.tla)
checks overlapping rekeys separately, including transport failures.

## Assumptions and integration evidence

The scheduling contract is shared by the concrete and abstract executions.
Its agreement with Kotlin outside the extracted methods is an explicit
proof obligation for reviewers. The following rows identify the boundary.

| Assumption | Check when changing Kotlin |
| --- | --- |
| Serialized calls | [ProtocolExecutor](../../main/kotlin/org/connectbot/sshlib/client/ProtocolExecutor.kt) checks caller activity before executing on its own job. Its protocol owner and [PacketWriter](../../main/kotlin/org/connectbot/sshlib/client/PacketWriter.kt) use the same single-parallelism dispatcher. A synchronous request transition has no suspension point. |
| Session identity | [SshChannelRegistry](../../main/kotlin/org/connectbot/sshlib/client/SshChannelRegistry.kt) must implement the modeled registration, removal and lookup operations. The two references passed to the compiled guard denote the original caller and the current entry. `isOpen` must reflect lifecycle and local close. Callbacks capture the original object. Replies carry no request ID. After reuse the peer must respect SSH ordering. |
| Wire effects | [SshConnection](../../main/kotlin/org/connectbot/sshlib/client/SshConnection.kt) maps the request type, payload, recipient, reply bit and decoded fields faithfully. The packet writer preserves request order. Writer selection precedes transport I/O. Receipt means the write completed. The gate and directional handoff are checked separately. Actual NEWKEYS timing, framing, encryption, byte delivery and other packet classes remain driver obligations. |
| Caller effects | [SessionChannel](../../main/kotlin/org/connectbot/sshlib/client/SessionChannel.kt) uses a fresh independent deferred per response. Awaiting a promise does not transfer ownership. Cancellation and resumption have the ordinary Kotlin job semantics. Deferred completion is first-wins. Completion callbacks return normally. The API waits for write receipts before using a reply. |
| Teardown | The registry unpublishes all entries before disconnect cleanup. Retirements and continuations can interleave. A blocked final protocol-error write observes the configured disconnect deadline. A zero deadline permits an indefinite wait. |
| Toolchain | Trust the JDK bytecode decoder, the reviewed mapping into the restricted JVM semantics, and the Lean kernel. The theorem concerns the extracted class files. JIT, Android bytecode conversion, memory exhaustion, reflection and arbitrary external mutation of private state are outside this claim. |

[Scenarios.lean](Scenarios.lean) runs the reference without the extracted
instructions. [ChannelRequestReplay.kt](../kotlin/org/connectbot/sshlib/client/verification/ChannelRequestReplay.kt)
gets only operations and arguments. Its test peer decodes real packets.
At each dispatcher barrier, compare wire order, request-specific fields,
recipients and reply bits, caller results, exits, disconnect errors and
the pending and started states. Retain old session entries and the actual
deferreds observed in their slots. Compare every promise result in order,
including after the caller leaves. The replay checks exception classes for
callers, promises and connection errors. It does not compare exception
messages or object identity. These integration cases are finite.

The race matrix pauses the write after delivery and holds the exec
caller’s continuation on a controlled dispatcher. Each history orders the
release of that write, release of the caller, cancellation and shutdown.
There are 24 orders with no peer response. Inserting success or failure
before shutdown gives 60 more orders per verdict. The peer cannot send a
new packet after transport teardown. The checker derives these orders
independently in Lean and Python. The other histories cover overlapping
requests, both channel number namespaces, delayed sends, exits and retries.
The `directReuse` case bypasses the public lifecycle guard to test admission
itself. It supplies a retired session after its peer number is reassigned.
The stale command must be refused and the replacement must still accept
its own request.

In `siblingClose` two sessions use crossed recipient numbers. A close
must fail only its own request. In `writeFailure`, the peer has accepted
the first program and a second channel has a queued request. The transport
then fails the first write before returning a receipt. Both callers see
write errors. The first promise retains its success and the second fails
during disconnect. `writeCancelled` checks that teardown still releases
the promise when cancellation has already ended the caller.

## Failure handling and changes

[verify.py](verify.py) uses a fresh Lean import directory, treats warnings
as errors and audits the named judgments with `#print axioms`. The
constructor, compiled method proofs and mutation witnesses require no axioms. Other
proofs may use propositional extensionality and quotient soundness.
Inspect `axioms.txt`, `Compiled.lean`, `Kernel.lean`, `expected.tsv` and `observed.tsv`
under `sshlib/build/channel-refinement`.

[differential.py](differential.py) compares the instruction interpreter
with actual JVM calls on the packaged classes. Review `interpreter.tsv`
and `jvm.tsv`. The 611 comparisons include callback-time snapshots as
well as final state. Reversing the interpreter's session identity test
must change exactly the two designated results. These tests can expose
translation mistakes even when a proof about the translated code succeeds.
They do not prove the translator or the JVM.

[controls.py](controls.py) compiles isolated Kotlin variants. Each witness
must give a normal interpreter result and a Lean proof that the result
differs from the independent contract. A compiler error, timeout, stale
mutation or unsupported opcode fails the job. No fault selector is
compiled into the shipping library.

[adapters.py](adapters.py) independently requires the reviewed operation
sequences and arguments. In its inventory, `exec@1` targets the second
session and `cancel@1` cancels the second caller. An omitted argument is
zero. This keeps the crossed IDs and reuse cases distinct even when two
histories use the same operations. The matrix includes all pairs of program
names, both initial decisions and both cancellation choices.
The `submittedCancel` history enters the real
API and suspends for the protocol owner before cancelling. Skipping the
owner’s activity check must produce a spurious shell request.
The verifier puts the same JAR snapshot first on the replay classpath
and removes the main Kotlin classes directory. It compares that run and
a clean private build before trying each adapter fault in a fresh JVM.
A fault must finish
the history and first differ at the named step with the expected incorrect
wire, caller, slot, promise or disconnect observation. A crash or unrelated
difference fails verification. The private classes are deleted on exit.
The publication job checks the saved `observed.tsv` and `clean.tsv` against
`expected.tsv`. It checks the full histories in `adapter-controls.tsv`,
including the steps after the first divergence. It repeats the direct
probe comparison and the two required differences in `wrong-interpreter.tsv`.
[test_verifier.py](test_verifier.py) checks that the gate rejects incomplete
histories, missing judgments, untrusted axioms, wrong mutation outcomes and
substituted JAR contents.

For a new operation, write its SSH rule and a failing peer or caller test
first. Extend the class-file vocabulary only when necessary, check both
success and failure effects and add a distinguishing mutation. Review the
actor assumptions, update the [TLA+ register](../resources/tla/requirements.tsv)
where applicable, and rerun both gates. Keep any additional trusted
primitive visible in this document.
