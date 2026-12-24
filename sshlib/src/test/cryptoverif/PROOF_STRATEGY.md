# What cbssh verifies with CryptoVerif

**Claim for a passing revision.** CryptoVerif establishes conditional
authentication, key secrecy and record protection results for the SSH models
below. A bounded replay exercises successful paths in the parsed games.
The Kotlin client matches the specified encodings and the projected event
order in nine strict profiles across an initial exchange and one
server-initiated rekey. These are separate statements. We have no general
refinement theorem from the JVM code to the models and no proof of security for
all of SSH.

Start a review with the [required judgments](queries.tsv), [reviewed models
and bounds](reviewed.tsv), [client profiles](profiles.tsv) and [bindings](bindings.tsv).
Use the [TLA+ strategy](../resources/tla/PROOF_STRATEGY.md) for state,
concurrency, queue admission, cancellation and shutdown. Keep the two reports
separate. A new cryptographic proof does not raise the L4+ coverage percentage.

## Reproduce the checks

Run from the repository root on Linux with Python 3.12, a JDK, an OCaml native
toolchain (`ocamlopt`, `ocamllex`, `ocamlyacc` and a C compiler), GNU m4 and
patch. The [CI job](../../../../.github/workflows/ci.yml) uses Ubuntu 24.04
and Java 25. The in-memory peer needs neither Docker nor an SSH server.

```sh
sudo apt-get install ocaml m4 patch
./gradlew --dependency-verification strict :sshlib:checkCryptoVerif -PjdkVersion=25
cat sshlib/build/cryptoverif/coverage.md
```

For an offline verifier build, set `CRYPTOVERIF_ARCHIVE` to the path of the
original `cryptoverif2.13.tar.gz`. Both paths require the same SHA-512 digest.
Gradle dependencies and the selected JDK must also be available locally.
There is no preinstalled verifier fallback. Ordinary `build` and `test` do
not fetch or run CryptoVerif.

| Task in `:sshlib` | Evidence |
|---|---|
| `checkCryptoVerifProofs` | Builds the pinned distribution, expands the templates, executes the games, proves the required queries and exercises the model controls. |
| `checkCryptoVerifKotlin` | Executes the client, then builds isolated test copies for byte comparisons and mutation checks. |
| `testCryptoVerif` | Exercises the inventory, verdict parser, input pin, correspondence and incomplete evidence checks. |
| `checkCryptoVerif` | Runs all three, checks raw logs, model identities, ordered traces and reviewed terms, then publishes a report only on success. |

Inspect `sshlib/build/cryptoverif/`. The CI artifact `cryptoverif-evidence`
contains `coverage.md`, `proofs.json` (model digests, final judgments, symbolic
probability bounds, warnings and replay results), `witnesses.json` (public
observation names and ordered client traces)
and `bindings.json` (profile and model links). Local `proofs/<case>/` also
contains `model.ocv`, `proof.log` and `diagnostics.log`. Keep generated
sources, private classes, debug logs, keys, transcripts and packet data out
of the artifact. No verifier, models, probes or runtime switches ship in
the library.

## What a proof counts

[CryptoVerif](https://bblanche.gitlabpages.inria.fr/cryptoverif/) works in
the computational model. Here a judgment is a final proved query for one
expanded model and library. Parameters such as the number of sessions and
oracle calls appear in probability bounds. The number of test sessions does
not bound those parameters. Some models deliberately fix particular protocol
steps. The checks do not calculate a security level in bits or instantiate
every advantage term.

| Proof family | Runs | Judgments | Required result |
|---|---:|---:|---|
| `upstream-auth`, `upstream-keys` | 2 | 10 | Historical SSH authentication, agreement and key secrecy examples. |
| `upstream-odh`, `upstream-kem`, `upstream-kem-pq` | 3 | 24 | Unmodified upstream hybrid example in each proof configuration. |
| `initial-*` | 3 | 24 | RFC 10042 transcript and output agreement with the first exchange hash as the session identifier. |
| `rekey-*` | 3 | 24 | The same obligations given an agreed public first exchange hash. |
| [Key schedule](key-schedule.ocv) | 1 | 17 | Correct context for six labels and two expansions, plus individual secrecy of eight blocks in each stage. |
| [AEAD records](records.ocv) | 1 | 2 | Equal-length challenge confidentiality and injective delivery correspondence in both directions. |
| [Strict rekey](cutover.ocv) | 1 | 4 | Challenge confidentiality and three delivery correspondences across one client-to-server switch. |

That is 34 upstream and 71 project judgments. The 105 judgments include
repeated statements under different assumptions. Count neither the inherited
examples nor a second proof configuration as additional Kotlin coverage.

### 1. Reproduce the published work

[proofs.py](proofs.py) verifies the [opam digest for CryptoVerif
2.13](https://opam.ocaml.org/packages/cryptoverif/cryptoverif.2.13/), builds
the release and runs its SSH examples without editing them. The files
`cv2OCaml/ssh/ssh.ocv` and `ssh-secrecy-key-indiff.ocv` come from the work of
[Cadé and Blanchet](https://bblanche.gitlabpages.inria.fr/publications/CadeBlanchetJoWUA13.html).
The hybrid template in `examples/pq-ssh/` models an earlier draft. See
[Blanchet and Jacomme, section IV.C and theorems 4 and 5](https://bblanche.gitlabpages.inria.fr/publications/BlanchetJacommeCSF24.pdf#page=13).
The original examples establish a reproducible baseline. The published work
does not cover our Kotlin implementation or the following adaptations.

### 2. Bind the hybrid exchange to SSH

[rfc10042.patch](rfc10042.patch) adapts a copy of the pinned template.
Review the expanded `initial-odh`, `initial-kem` and `rekey-*` files
alongside [RFC 10042 section 2](https://www.rfc-editor.org/rfc/rfc10042.html#section-2).
Both roles have a fixed compatible proposal, fresh cookies and a pinned
server public key. The endpoint identifiers and both KEXINIT payloads enter
the hash. The model assumes typed, unambiguously decodable encodings, valid
group inputs, fresh randomness, correct encapsulation and decapsulation and
honest client ephemeral state.

The intended byte interpretation is as follows. `string` means a four-byte
big-endian length followed by exactly that many octets. `||` denotes
concatenation.

```text
C_INIT  = client KEM public key || client group share
S_REPLY = server KEM ciphertext || server group share
K       = HASH(K_PQ || K_CL)
H       = HASH(string(V_C) || string(V_S) || string(I_C) || string(I_S)
               || string(K_S) || string(C_INIT) || string(S_REPLY) || string(K))
```

The combiner inputs are fixed-width raw octets. The upstream primitive
takes a group element first, so `combine(pq, cl) = dPRF(cl, pq)` is
interpreted as the hash in the order shown above. `sidC` and `sidS` are the
public transcript prefixes before `string(K)`. SSH's session identifier is
the first **hash** `H`.

For each configuration require all eight queries.

* Each qualified client completion has a unique corresponding server event
  agreeing on the transcript prefix, exchange hash and all six outputs.
  A second server event for the same transcript and hash must name the same
  server session. These events precede application traffic.
* Each server output remains secret in CryptoVerif's indistinguishability
  sense with the other five declared public. The exchange hash is public.
  The model exposes the server signing key on corruption. Qualification
  follows the upstream rules for the matching honest client share and,
  after corruption, a matching prior server transcript. Other outputs can
  be exposed. There is no client user authentication claim.

All three configurations assume a collision-resistant exchange hash,
unforgeability of signatures during authentication and a **joint PRF**
for the exchange hash and complete directional material under the selected
session context. This last assumption covers the effective key lengths and
expansion. The separate key schedule checks below do not derive it.

* `odh` uses the classical library and the joint group and combiner
  snPRF-ODH assumption.
* `kem` uses the classical library and assumes an IND-CCA2 KEM and a
  pseudorandom combiner keyed by the KEM secret.
* `kem-pq` uses the same KEM model with the post-quantum library. A
  forward-secrecy interpretation requires the corresponding post-quantum
  KEM and PRF assumptions and classical authentication during the exchange.
  Ed25519 does not provide post-quantum authentication.

### 3. Compare the proved roles with the actual client

[bindings.tsv](bindings.tsv) links 52 reviewed fragments to named
observations. [bindings.py](bindings.py) verifies the SHA-256 of each project
model against the file used by the prover. It checks the expanded process,
excluding comments, proof scripts and queries, for exactly one occurrence
of each required token sequence. It requires the corresponding client
observations for every profile and applicable epoch. For example, changing
the order of the two KEXINIT values in the client prefix must fail even if
the model still proves the same final statements.

This syntactic check catches drift in specific expressions. A term can
still occur in an unreachable branch. The [successful executions](#require-successful-executions)
check that the expected events actually occur on the declared paths.
Reviewers must check the guards, the meaning of each constructor, the
correspondence of the observations and whether the profiles cover the change.

The [test driver](witnesses.py) runs the [real client](../kotlin/org/connectbot/sshlib/client/verification/CryptoVerifWitness.kt)
over a piped transport with a controlled dispatcher. The nine profiles are
the Cartesian product of the rows below with `aes128-gcm@openssh.com`,
`aes256-gcm@openssh.com` and `chacha20-poly1305@openssh.com`. Both
directions use the same suite. All use a fresh, pinned `ssh-ed25519` host
identity and negotiate strict key exchange.

| Method | Hash | C_INIT bytes | S_REPLY bytes |
|---|---|---:|---:|
| `mlkem768x25519-sha256` | SHA-256 | 1216 | 1120 |
| `mlkem768nistp256-sha256` | SHA-256 | 1249 | 1153 |
| `mlkem1024nistp384-sha384` | SHA-384 | 1665 | 1665 |

1. [The peer](../kotlin/org/connectbot/sshlib/crypto/MlKemTestServer.kt)
   uses Bouncy Castle ML-KEM and X25519 or JCA ECDH. It computes the
   shared secret independently of the client's hybrid exchange code.
   [The epoch checks](../kotlin/org/connectbot/sshlib/client/verification/CryptoVerifEpoch.kt)
   encode the transcript separately, verify the signature and derive
   expected keys from the peer inputs. The fixture shares some providers,
   parsing and transport code with the client.
2. Hold the trust decision. Compare the proposals, identification strings,
   KEXINIT payloads, shares, host key, encoded secret and hash. Neither
   direction can install new keys while trust is pending. Compare A through
   F, the two extension blocks, widths and the original session identifier.
3. [The reference peer](../kotlin/org/connectbot/sshlib/client/verification/ReferenceProtection.kt)
   uses independent record protection. Compare two packets at the cipher
   boundary in each direction. Require rejection of changed headers,
   ciphertexts and tags, the wrong direction, out-of-order and replayed
   packets and a record from the previous epoch. These are bounded checks
   of the packet cipher API.
4. On acceptance observe the two key installations and the sequence
   numbers. Send and receive two channel messages, initiate rekey with
   that channel open, check the old-key NEWKEYS boundary, reset and
   session identifier, then repeat the transfer. The fixture also checks
   that temporary connection fields are released. It cannot establish
   memory erasure throughout the JVM.
5. Require eight additional scenarios per profile. Short or long server
   shares, an invalid classical share and an invalid signature must fail
   before trust. Test explicit refusal at the first exchange and at rekey.
   At rekey separately test a valid signature by a different host and
   a bad signature by the original host. No rejected epoch may activate.
6. A separate JVM loads private copies compiled from the same sources
   with measurement points at the combiner, exchange hash and cipher
   factories. In each accepted epoch compare the two hash inputs and the
   four installed IV and key arguments byte for byte. Clear the captured
   arrays after comparison. The baseline tests use the ordinary classes.

The baseline requires **2,538 ordered observations in 81 trials**. There
are **108 extra byte comparisons** in nine private-copy replays. Counts
measure only the declared test matrix. The runs sample inputs, random
choices and schedules.

### 4. Check derivation and rekey context

[RFC 4253 sections 7.2 and 9](https://www.rfc-editor.org/rfc/rfc4253.html#section-7.2)
keep the original session identifier for every rekey. The adapted handshake
has separate initial and rekey runs. In the latter, `first_H` is an agreed
public constant. There is no proof that a previous run supplied it.

The [schedule model](key-schedule.ocv) retains `sessionId` across a
parameterized number of rekey calls per installed session. Each call
assumes fresh independent secret material and an agreed public current hash.
The derivation function keyed by the encoded secret is assumed to be a PRF.
For each letter `X`, the first block is
`HASH(string(K) || H || X || sessionId)`. The second block for C and D is
`HASH(string(K) || H || firstBlock)`. The two input formats have distinct
lengths in a fixed profile.

| Labels | Client to server | Server to client |
|---|---|---|
| Initial IV | A | B |
| Encryption key | C, then C2 if needed | D, then D2 if needed |
| Integrity key | E | F |

The correspondence query fixes the seed and extension inputs actually used
and links them to the initial session. Each secrecy query makes the other
15 block variables public. The client tests exercise full blocks including
E and F through the derivation API. The selected AEAD ciphers consume no
separate MAC keys. ChaCha20-Poly1305 consumes no derived IV. Only the
selected widths of A through D are checked at cipher construction.

### 5. Protect data records and the switch to new keys

[records.ocv](records.ocv) assumes agreed session and exchange hashes,
a fresh common secret per epoch, a PRF for full-width key derivation,
and nonce-based authenticated encryption with associated data (AEAD).
The two directions use distinct derivation labels. IV material can be
public. For a fixed IV, distinct positions must map to distinct nonces.
Each position may be written once and successfully accepted once per
direction and epoch.

The peer can choose the order, header and two equal-length alternatives
for each write. A read exposes acceptance only. The first query requires
indistinguishability when choosing all left versus all right alternatives.
The second requires every successful delivery to have a distinct matching
send with the same epoch, direction, position, header and body. Repeated
acceptance is excluded by state in the model. The proof does not establish
the client's counter implementation or general in-order delivery.

* For [AES-GCM](https://www.rfc-editor.org/rfc/rfc5647.html#section-7.1),
  the length is visible authenticated data. The invocation field starts at
  the derived IV value and advances per protected packet.
* For [OpenSSH ChaCha20-Poly1305](https://www.ietf.org/archive/id/draft-ietf-sshm-chacha20-poly1305-04.html),
  the model treats the protected length as part of the record and uses a
  fixed empty associated-data input. The nonce depends on the SSH sequence
  number. The concrete two-key construction and early processing of the
  length are outside the AEAD assumption.

[cutover.ocv](cutover.ocv) narrows the trace to a client-to-server record,
a public NEWKEYS record protected with the old key, and the first record
under an independent new key at the reset position. It fixes the control
record framing and assumes both sides have agreed on the same two hashes.
Require indistinguishability, distinct matching sends for all three reads,
and a preceding successful switch for the new read. This is one ordered
transition per modeled session. It abstracts away concurrent traffic, the
opposite switch, buffering, arbitrary padding and rekey negotiation.
The Kotlin test runs a longer exchange and observes this boundary on an
open channel.

## Prevent false passes

### Require successful executions

The record property says that each successful delivery has a distinct
matching send. A client that never delivers anything satisfies its half
of the implication. In a regression experiment, putting `if false then`
immediately before the `let ok(pD)` in `ReadD` preserved all 105 positive
judgments and every required text fragment. The job must now fail at
`records: ReadD did not return`. A prover's inability to show an event
impossible would be insufficient evidence of a successful path.

[read_game.ml](read_game.ml) links against the parser and type checker of
the same temporary CryptoVerif build. It exports the typed initial process
for each project model with the selected library, before proof transformations.
The replay and the prover must use byte-identical model files. The five
unchanged upstream runs remain reproduction checks only.

[game.py](game.py) interprets the supported oracle calls, continuations,
replication indices, pattern matches, guards, array searches and events.
It uses symbolic constructors and honest primitive equations. Unsupported
operations on the replay path, disabled calls, failed matches and missing
events fail the witness. This small interpreter is part of the test
infrastructure and requires independent review.

[replay.py](replay.py) runs each of `odh`, `kem` and `kem-pq` with both
choices of the equal-length record challenge, giving six bounded traces.

1. Pass the returned proposals, shares, reply and NEWKEYS between the two
   roles. Require qualified server and client events with the same
   independently reconstructed transcript, hash and six outputs.
2. Reuse the pinned host and first hash for rekey. Feed the two agreed
   secret terms into the schedule, record and cutover games as samples.
   Require the initial identifier, both schedule events and all block
   contexts. This connects the stages in the witness. The computational
   proofs still assume the inputs described in sections 2, 4 and 5.
3. Deliver two messages per direction per epoch, check the exact header,
   position, body and key context and exercise duplicate writes and reads.
   Check the six cutover events around the old-key NEWKEYS and first new-key
   message. The cutover game represents a client-to-server subsequence.
4. Compare 28 ordered milestones per accepted Kotlin run with the left
   challenge in all three configurations. Check all nine ordinary runs
   and their nine instrumented counterparts. The right challenge is
   exercised in replay only. Positions 0 and 1 count the selected channel
   messages. The client tests check actual packet counters separately.

The [gate tests](test_verification.py) exercise 2,020 invalid traces or
trace sets. They remove and duplicate each milestone and swap adjacent
milestones in each of the six model and eighteen client traces. They
also remove each milestone from all traces at once, so shared omissions
cannot pass by agreement. These tests measure the sensitivity of the
comparison itself. They add no protocol coverage.

| Trace milestone | Observed client or test peer action |
|---|---|
| `endS`, `endC` | The peer computes its signed exchange and the client accepts the host after signature verification. |
| `Schedule` | The client has staged protection when it enqueues NEWKEYS. The staging field must be empty while trust is pending and after activation or refusal. Separate byte checks inspect the factory arguments. |
| `SendNewKeys`, `ReceiveNewKeys` | The client writer completes NEWKEYS and the peer receives it before activating its new protection. |
| `Active` | Both client installation events and the peer activation are observed, with strict sequence and session checks. |
| `Sent.C`, `Delivered.C`, `Sent.D`, `Delivered.D` | Client write completion, peer receipt, peer send and client receipt, with matching payloads and packet counts. |

The replay also inserts a blocking guard at each of 37 sites in temporary
copies. These cover four calls in each of six hybrid models, three schedule
sites, four record directions and operations, and six cutover events.
Only a block at the intended oracle counts. Another 25 tests remove one
event at a time while preserving the return and subsequent calls. They
cover both roles in each of the six hybrid runs and every event site in
the schedule, record and cutover models. Each omission must fail its
specific event check. No extra proof judgments come from these tests.
Successful calls demonstrate reachability under
the replay semantics. They do not establish liveness, agreement for every
input, or a computational theorem composing the stages.

### Require complete verdicts and sensitive controls

[proofs.py](proofs.py) requires a successful process exit and the exact
multiset of final conclusions, including public variables, quantified events
and query encodings. It keeps symbolic bounds for review. An intermediate
failed tactic can be followed by a valid proof. A bare success message,
missing goal, duplicate conclusion or timeout fails the gate. The original
legacy authentication and keys examples have respectively 14 and 3
identifier or loop-parameter reuse warnings. The other verifier runs must
produce no diagnostics.

| Model control | Required result |
|---|---|
| `wrong-agreement` swaps the client's final transcript and hash in each of six hybrid runs | Lose injective client-to-server agreement. |
| `wrong-initial` exchanges the reported A and B contexts or `wrong-session` uses the latest hash for rekey label A | Lose schedule context correspondence. |
| `wrong-direction` and `wrong-client-direction` relabel one delivery each | Lose injective record delivery separately for each direction. |
| `wrong-old` and `wrong-new` report a different delivered payload | Lose the respective old or new read correspondence. |
| `wrong-cutover` swaps the hashes at switch receipt | Lose switch correspondence and the new-read obligation. |
| `swapped-kexinit` reverses both KEXINIT inputs on **both** sides in each of six hybrid runs | All eight queries still pass in each run. Reject the transcript in replay and both transcript bindings. |

For each of the 19 model controls require the exact changed fragments,
the designated replay divergence and only the listed losses. An unproved
query shows sensitivity to the change. It does not
establish a counterexample. The last control demonstrates a different
failure. Both roles can agree on an encoding that violates the RFC. The
verifier still proves their internal agreement, so an independent
expectation of the correct field order is essential. Control runs never
increase the 105 positive judgments.

The [Kotlin controls](mutations.py) independently perturb transcript order,
host identity, a direction label, expansion, session identifier retention,
strict sequence reset, GCM counter and ChaCha sequence. Run the private
classes unchanged first. Each change must then diverge at its designated
observation. A compiler error, unrelated exception, missing trial or earlier
mismatch fails the job.

### Review assumptions and probability bounds

[reviewed.tsv](reviewed.tsv) records the selected library, expanded
primitive and equivalence names, and declared parameters present in the
probability expressions for each positive run. [review.py](review.py)
also fingerprints the models including proof scripts, ignoring comments
and whitespace runs, and the sorted final result lines including symbolic
time definitions. This catches a changed coefficient or dropped dependency
even when the query still passes. Equivalent changes may require review too.

On a discrepancy inspect the diff and `sshlib/build/cryptoverif/observed.tsv`.
Compare the affected `proofs/<case>/model.ocv` and final `RESULT` lines in
`proof.log` with the passing revision. Explain any changed assumption,
revealed variable, coefficient, missing term or session bound before
updating the affected rows. Keep the expected inventory independent of
the current run. The job never rewrites the checked-in baseline.

The report rechecks all original verifier logs and model digests. It also
reconstructs each JVM request from the profile and scenario inventories.
The local `client`, `clean` and `mutants` inputs and observations must match
those requests, the expected checks and the saved Kotlin summaries. A source
fingerprint covers the verification code, Kotlin sources, protocol schemas
and selected build inputs. Both evidence files must match the current
fingerprint. Rerun the complete job after changing these inputs.

## Change review and remaining obligations

* Trace each protocol change to a standard, a role and a required query.
  Review assumptions and probability terms even when all verdicts pass.
  Do not refresh the [query inventory](queries.tsv) from a run without
  checking every changed conclusion and revealed variable.
* Update [profiles.tsv](profiles.tsv), [bindings.tsv](bindings.tsv), the
  expected observations and the [gate tests](test_verification.py)
  together. Add an independently computed expectation and a control that
  fails at the affected boundary. Explain any narrower coverage in the
  change description.
* For state or ownership changes run `:sshlib:checkTla` too. Review the
  [requirements](../resources/tla/requirements.tsv), in particular
  `KEX-01` through `KEX-03`, `KEX-06` through `KEX-10` and `WIRE-03`.
  A finished proof says nothing about a blocked callback or a lost reply.
* A verifier update requires a reviewed release and SHA-512 pin in
  [proofs.py](proofs.py). Recheck the license and upstream examples,
  rebase the patch against the normalized template, inspect the expanded
  roles and rerun the full gate. The archive pin is independent of mise
  and Renovate's TLC updates.
* Future work includes proving the composition from live key exchange
  through key installation to application data, arbitrary repeated
  bidirectional switches, profile changes, counter limits, and a general
  implementation correspondence theorem. The current model excludes
  algorithm negotiation across competing offers, certificate policy,
  other key exchanges and ciphers, SSH user authentication, traffic
  analysis, timing, side channels and provider implementation correctness.

The SSH model is based on CryptoVerif 2.13 under CeCILL-B.
Copyright (C) ENS, CNRS, INRIA, MPI-SP, 2005-2026.
See the [credits and modification notice](../../../../third_party/cryptoverif/README.md)
and [license](../../../../third_party/cryptoverif/LICENSE).
