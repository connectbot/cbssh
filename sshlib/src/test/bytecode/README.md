# What the packaged SSH library implements

Start with one row in [methods.tsv](methods.tsv). Find the independent
contract below, then read the corresponding `step` and `exactStep` in the
implementation proof. Inspect the extracted instructions, the external
operations they use and the [packaged callers](callers.tsv). A change to a
caller can change the protocol even if the callee's theorem still holds.

CI checks two related claims.

1. Selected JVM methods implement their stated contracts for all valid
   states and allowed inputs. Lean checks the proof against instructions
   extracted from the actual `sshlib` JAR.
2. Selected executions of the surrounding Kotlin code implement the required
   scheduling, call order, inputs and observable effects. TLA+ replay, the
   channel adapter tests and the CryptoVerif peer exercise these boundaries.
   Their implementation coverage is bounded.

The [channel proof](../channel-refinement/README.md) goes further for channel
requests. It connects the request kernel, several of these decisions and an
explicit scheduler to a public SSH trace contract. These statements do not
establish refinement of every execution of the JVM or a security theorem
about the complete library.

## How to run the checks

From the repository root use Python 3.12, JDK 17 for Gradle and a JDK 25
toolchain for the class file API and probes. Bytecode evidence must match the Lean version
pinned in [mise.channel.toml](../../../../mise.channel.toml). With both JDKs visible
to Gradle, run the following.

```sh
export MISE_ENV=channel
mise install github:leanprover/lean4
export LEAN="$(mise where github:leanprover/lean4)/bin/lean"
./gradlew --dependency-verification strict :sshlib:checkBytecodeRefinement :sshlib:checkChannelRefinement -PjdkVersion=25
```

With `LEAN` exported, `./gradlew spotlessApply` [formats](../../../../README.md#source-formatting)
both the Java probes and the Lean sources. Run `./gradlew spotlessCheck`
to check them without rewriting files.

For a single pair of contracts use `:sshlib:checkBytecodeData`,
`:sshlib:checkBytecodeOwnership` or `:sshlib:checkBytecodeTransport`.
See `sshlib/build/bytecode/<group>/` for the extracted `Compiled.lean`,
`axioms.txt`, JVM and interpreter observations, `results.json` and `summary.md`.
JDK 25 is for verification. The library still targets Java 17.

For the entire publication check, also install the
[TLC tool](../resources/tla/README.md) and the
[CryptoVerif prerequisites](../cryptoverif/PROOF_STRATEGY.md#reproduce-the-checks).
Use one invocation from a stable checkout.

```sh
./gradlew --dependency-verification strict :sshlib:checkFormalVerification -PjdkVersion=25
cat sshlib/build/tla/coverage/coverage.md
cat sshlib/build/formal/aggregate/summary.md
```

When Gradle cannot discover JDK 25, pass
`-Porg.gradle.java.installations.paths=/absolute/path/to/jdk-25`.
Each invocation of Gradle that runs a `verify<group>` task prepares new
inputs and clears prior receipts. To reproduce one CI job, pass all its
tasks to the same invocation. For example, the Lean job runs
`:leanFormatCheck :sshlib:verifyChannel :sshlib:verifyData :sshlib:verifyOwnership :sshlib:verifyTransport`
with the JDK settings above. Do not combine receipts from independent
local invocations or edit verification inputs during a run.

## Claims and assumptions

[Semantics.lean](Semantics.lean) defines a history of inputs and outcomes.
An outcome records return, completion or exception and the ordered effects
such as state writes and callback arguments. For each family, `exactStep`
requires the interpreter to produce `some (spec state input)`. Getting stuck
cannot prove a refusal. `preserves` establishes the invariant on the next
state. For each family, `histories` uses `sameHistories` to prove both
directions for every finite history, including prefixes of a longer run.
An execution of the interpreted methods must be permitted by the reference.
Conversely, each permitted history must execute with the same outcomes and
final state. This catches missing transitions. The two sides share the stated
caller actions and input restrictions. The caller can choose new inputs
after observing earlier results. These are safety theorems. They have no
fairness, scheduling latency or termination conclusion.

The specifications import only the shared semantics. They contain no
extracted method bodies. For each row below inspect `valid`, `allowed` and
`advance`. The last function includes any caller actions assumed between
invocations. Changing one of these can weaken the claim.

| Group and contract | What the proof checks | What the environment must supply |
|---|---|---|
| Data · [Flow](FlowSpec.lean) and [proof](Flow.lean) | Local debit, release threshold and conservation, bounded 32-bit remote credit, send limits and packet-size validation. Includes signed arithmetic and overflow guards. | A valid initial window, JVM-width arguments, serialized updates and accurate byte counts at delivery and release. No eventual credit or network progress guarantee. |
| Data · [SFTP](SftpSpec.lean) and [proof](Sftp.lean) | Request-kind matching and injective mapping of admission serials 1 through 2^32 to wire IDs. From an empty session, `exactBudget` proves the count of spent IDs equals the smaller of the number of allocation opportunities and 2^32. The final ID is zero. Further admissions refuse without changing the cursor. | The write mutex serializes checking and spending an ID. Only an accepted transition spends it. The caller retains the cursor across cancellation, errors and retirement. The history of spent IDs exists only in the proof. Framing and pending-map operations have separate replay checks. |
| Ownership · [Global](GlobalSpec.lean) and [proof](Global.lean) | Capacity, FIFO writer selection, arrival claims and settlement of the head. The claimed prefix fits the selected prefix. Removal precedes completion. The `fifo` theorem compares actual completion targets with successful registrations. They form a prefix, with exactly the remaining slots pending until shutdown. Cancellation and receipts leave ownership intact. | The owner appends an independent deferred, passes its identity to the writer, claims each reply once before buffering and closes the queue on teardown. Incoming payloads are opaque identities. |
| Ownership · [Registry](RegistrySpec.lean) and [proof](Registry.lean) | Registration, peer binding, promotion, lookup, removal and detach preserve the local and remote indexes. A stale owner cannot promote a reused number. | Consistent entry metadata and identities, exclusive registry access and the specified map operations. Number allocation, locking and the lifecycle of the associated resources are outside the method proof. |
| Transport · [Writer](WriterSpec.lean) and [proof](Writer.lean) | Gate depth, eligible packet types, batch limits, ready and cancellation observations, and the final caller checkpoint. Ordinary packets cannot pass an active KEX gate. | Correct queue contents, packet types, batch measurements and job observations. The dispatcher provides serialization and invokes the checkpoint before the operation. |
| Transport · [Keys](KeysSpec.lean) and [proof](Keys.lean) | Directional AEAD and cipher/MAC handoff, retirement calls, field clearing, compression callback, strict sequence reset and outbound gate release. Releasing one of multiple holds leaves ordinary traffic gated. | Distinct owned providers and valid pending material, a gate per exchange, correct NEWKEYS timing and successful external calls. A destroy call establishes the invocation only. Provider erasure and cryptographic secrecy are outside this proof. |

[Key epochs](../resources/tla/KeyEpochs.tla) and
[buffered replies](../resources/tla/SshBufferedReplies.tla) check scheduling
assumptions in bounded models and Kotlin. The [CryptoVerif games](../cryptoverif/PROOF_STRATEGY.md)
address a different question about selected constructions under cryptographic
assumptions. Never add these results to the L4+ denominator.

## Checking the interpreter and its inputs

* [Decode.java](Decode.java) reads the JAR with the JDK class file API.
  It checks owner, descriptor, flags, the approved [fields](fields.tsv)
  and [calls](calls.tsv), and accepts a small acyclic instruction set.
  Unsupported operations, exception handlers and backward branches fail.
  [DecoderChecks.java](DecoderChecks.java) exercises these rejection paths.
  [jvm_extraction.py](../python/jvm_extraction.py) checks the exact method
  inventory and packaged call sites, including private bridges. A matching
  call site is structural evidence. It cannot establish reachability or
  the atomicity of the caller.
* [Bytecode.lean](Bytecode.lean) interprets the resulting opcodes on typed
  values, local slots, a stack and selected fields. It models JVM-width
  arithmetic, identity tests, ordered effects and selected exception classes.
  It abstracts diagnostic strings, heap layout and allocation. Collections,
  callbacks, jobs, provider operations and library primitives have explicit
  models. The decoder, these models, well-typed executable classes, the
  runtime and the extraction and build tools are trusted. Exceptions from
  external libraries, resource exhaustion, other threads mutating the same
  state and arbitrary bytecode are outside the claim.
* [verify.py](verify.py) checks the [judgment inventory](proofs.tsv) in
  a fresh directory with Lean trust level zero and warnings as errors.
  Definitional judgments must have no axioms. Other judgments allow only
  propositional extensionality and quotient soundness. Missing judgments,
  unreviewed files and admissions fail the job.
* [Probe.java](Probe.java) invokes the packaged methods on HotSpot.
  [Probe.lean](Probe.lean) uses the same [input vectors](vectors.py).
  Compare return values, exceptions, post-state and observable callback
  details. This is a finite cross-check on the interpreter, including
  invalid inputs and arithmetic boundaries.
* Each [compiled fault](faults.tsv) needs an explicit divergent input.
  Lean must prove two defined, different outcomes and the JVM must reproduce
  the expected divergence. For caller controls, keep dependent callees clean.
  Each group also deliberately changes one interpreter operation. The
  wrong interpreter must produce the specified wrong observation. An
  unsupported instruction, build error or timeout cannot count as detection.

The three groups cover 42 methods, 719 clean comparisons and 42 compiled
controls. The channel kernel has its own extractor, differential vectors and
controls. It imports the same 42-method program for the actor proofs.
Report this overlap once when counting methods.

## What publication requires

[The workflow](../../../../.github/workflows/ci.yml) runs five verification
jobs on pull requests, pushes and scheduled runs. Each job shares its
tool installation, Gradle startup and JAR build across the groups in its
row. Each group still produces its own `formal-shard-<group>` artifact.

| Job | Groups |
| --- | --- |
| Lean | `Channel`, `Data`, `Ownership`, `Transport` |
| CryptoVerif | `CryptoProofs`, `CryptoKotlin` |
| TLA+ protocol models, progress and mutations | `TlaModels`, `TlaProgress` |
| TLA+ hostile peer and Kotlin correspondence | `TlaHostile`, `TlaKotlin` |
| TLA+ bounded schedules and extended models | `TlaCorrespondence`, `TlaExtended` |

Gradle's `--continue` lets independent checks finish after a failure.
A failed invocation fails the job and blocks the aggregate. The separate
aggregate job checks all 12 receipts in a fresh checkout.
[Gradle](../../../build.gradle.kts) defines the local aggregate.
[formal_evidence.py](../python/formal_evidence.py) enforces the following chain.

1. Build the actual `sshlib` and `protocol` JARs and put them first on the
   clean replay classpath. Reject loose main classes, shadowed production
   classes, duplicate archive entries and known test markers. Verification
   probes, instrumented variants, Lean, TLC and CryptoVerif stay in the test
   build. Use the publication JDK for Gradle because ZIP compression can
   change the digest even with identical uncompressed entries.
2. Bind the source inputs, revision, project version, run ID and both JAR
   hashes before verification. Seal each group only after checking its fresh
   evidence and recomputing the inputs. Keep independent directories for
   each `formal-shard-*` artifact. Model-only groups need the two archives.
   Groups that execute Kotlin also check their replay classpath before and
   after execution. The Kotlin suite reports must cover every
   [registered class](../resources/tla/kotlin-suites.tsv) and its minimum
   case count without skipped or failed cases. Uploaded test reports
   exclude console output. Keep packet logs out of evidence artifacts.
3. Require exactly the declared groups. Validate the receipts, report files,
   matching extracted programs, controls, CryptoVerif review and TLA+
   coverage. The checked-out verifier reconstructs the required judgments,
   axiom limits and vectors. It compares the paired JVM and interpreter
   observations again, including the deliberately wrong interpreters. It
   reads the artifacts as data. Inspect `sshlib/build/formal/aggregate/verified.json`
   for the digests and receipt inventory.
4. Pass both hashes as `expected_jar_sha256` to the pinned reusable Maven
   workflow. It checks the rebuilt staged archives before attestation and
   signing. A changed JAR blocks publication. The shared input is optional
   for other consumers. CBSSH requires both entries. The separate WebAuthn
   extension, documentation, source archives, metadata, downstream
   repackaging and Android bytecode transformations are outside this check.

This chain assumes trusted runners, workflow definitions and dependencies.
It detects missing, stale or inconsistent evidence. It cannot authenticate
a malicious verifier that fabricates a consistent report.

## Changing a verified decision

1. Write down the requirement and its exceptions before editing the contract.
   Check the [TLA+ register](../resources/tla/requirements.tsv) and the
   protocol-level schedules that exercise the caller.
2. Review the bytecode and all changed call sites. For a new opcode or
   primitive, specify its semantics and add positive and negative decoder
   cases and JVM observations. Keep unrecognized behavior fail-closed.
3. Update the independent reference and invariants, then the implementation
   proof. Review any new precondition against production call sites. Do not
   drop an input or effect to restore a passing result.
4. Add a compiled control, make it fail at the intended observation, and
   review the clean and faulty results. Run the affected groups and the
   full aggregate. Investigate mismatched JARs by comparing entries,
   compression, toolchains and build inputs before changing the gate.
