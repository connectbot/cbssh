# What cbssh verifies with CryptoVerif

**Claim for a passing revision.** In a qualified SSH epoch, the combined
CryptoVerif games connect the hybrid exchange to both installations and to
protected records in both directions. They prove equal-length challenge
confidentiality and that each accepted record has a unique matching send
under the agreed keys. The assumptions below apply. Separate judgments
cover the secrecy of individual outputs and a strict rekey transition.

The Kotlin client matches the declared encodings and projected event order
in nine strict profiles. The comparison exercises an initial exchange, two
server-initiated rekeys, traffic in either order and selected refusals.
The link between epochs in a real connection is bounded evidence. We have
no general refinement theorem from the JVM code to the models and no proof
of security for all of SSH.

Start a review with the [required judgments](queries.tsv), [assumption
inventory](reviewed.tsv), [symbolic bounds](reviewed-bounds.tsv),
[client profiles](profiles.tsv) and [bindings](bindings.tsv).
Use the [TLA+ strategy](../resources/tla/PROOF_STRATEGY.md) for state,
concurrency, queue admission, cancellation and shutdown. Keep the two reports
separate. A new cryptographic proof does not raise the L4+ coverage percentage.

## Reproduce the checks

Run from the repository root on Linux with Python 3.12, a JDK, an OCaml native
toolchain (`ocamlopt`, `ocamllex`, `ocamlyacc` and a C compiler), GNU m4 and
patch. The [CI job](../../../../.github/workflows/ci.yml) uses Ubuntu 24.04
with Gradle on Java 17 for packaging and Java 25 for the peer. The in-memory peer needs neither Docker nor an SSH server.

```sh
sudo apt-get install ocaml m4 patch
./gradlew --dependency-verification strict :sshlib:checkCryptoVerif -PjdkVersion=25
cat sshlib/build/cryptoverif/coverage.md
```

The verifier downloads the original release from opam’s archive cache using
the pinned SHA-512 digest as the cache key. For an offline build, set
`CRYPTOVERIF_ARCHIVE` to the path of `cryptoverif2.13.tar.gz`. Both paths
verify the downloaded or local bytes against that digest before extraction.
Gradle dependencies and the selected JDK must also be available locally.
There is no preinstalled verifier fallback. Ordinary `build` and `test` do
not fetch or run CryptoVerif.

| Task in `:sshlib` | Evidence |
|---|---|
| `checkCryptoVerifProofs` | Builds the pinned distribution, expands the templates, executes the games, proves the required queries and exercises the model controls. |
| `checkCryptoVerifKotlin` | Executes the client, then builds isolated test copies for byte comparisons and mutation checks. |
| `testCryptoVerif` | Exercises the inventory, verdict parser, input pin, correspondence and incomplete evidence checks. |
| `checkCryptoVerif` | Runs all three, checks raw logs, model identities, ordered traces and reviewed terms, then publishes a report only on success. |

Inspect `sshlib/build/cryptoverif/` for the standalone run. The
[publication check](../bytecode/README.md#what-publication-requires)
runs both tasks in one CI job. They share a Gradle invocation and produce
separate receipts for the aggregate.

* `verifyCryptoProofs` checks the original model files, logs, control edits,
  judgments, assumptions and probability terms. Its `formal-shard-CryptoProofs`
  artifact contains `proofs.json`, the verified process links in `terms.json`,
  `observed.tsv` and `observed-bounds.tsv`.
* `verifyCryptoKotlin` checks the original JVM inputs and responses.
  Its `formal-shard-CryptoKotlin` artifact contains `witnesses.json`
  with public observation names, the ordered client traces and the
  required divergence for each control.

The aggregate requires matching source, run and JAR identities, recomputes
the required process links, query results and control expectations, and
compares every projected trace. The joined report and bindings are in
`sshlib/build/formal/aggregate/cryptoverif/`. Neither producer alone
establishes correspondence. Running `:sshlib:checkCryptoVerif` locally
performs both raw audits and the same comparison in one workspace.

Compare `observed.tsv` and `observed-bounds.tsv` with the two reviewed
inventories. Local `proofs/<case>/` also contains `model.ocv`,
`proof.log` and `diagnostics.log`. Keep generated sources, private
classes, debug logs, keys, transcripts and packet data out of artifacts.
No verifier, models, probes or runtime switches ship in the library.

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
| [Combined exchange and traffic](traffic.patch) | 6 | 18 | One challenge and two injective delivery queries for each epoch and proof configuration. |
| [Key schedule](key-schedule.ocv) | 1 | 17 | Correct context for six labels and two expansions, plus individual secrecy of eight blocks in each stage. |
| [AEAD records](records.ocv) | 1 | 2 | Equal-length challenge confidentiality and injective delivery correspondence in both directions. |
| [Strict rekey](cutover.ocv) | 1 | 7 | Joint challenge confidentiality and three delivery correspondences per direction across one switch. |

That is 34 upstream and 92 project judgments in 20 runs. The 126 judgments include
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

For each key-only configuration require all eight queries.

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

[bindings.tsv](bindings.tsv) links 66 reviewed fragments to named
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
   packets and records from each earlier epoch. These are bounded checks
   of the packet cipher API.
4. On acceptance observe both local installations and the peer's switch.
   Check send and receive counters separately before inspecting the
   connection result. An incorrect reset can already affect the protected
   service request or reply. Exchange two channel messages per direction,
   initiate two successive rekeys with that channel open and repeat the
   transfer after each switch. Check the old-key NEWKEYS boundaries,
   resets, distinct exchange hashes and the unchanged first session ID.
   Run all four combinations of payload choice and first sender.
   The fixture also checks that temporary connection fields are released.
   It cannot establish
   memory erasure throughout the JVM.
5. Require eleven refusal scenarios per profile. Short or long server
   shares, an invalid classical share and an invalid signature must fail
   before trust. Test explicit refusal at each of the three trust
   decisions. At each rekey separately test a valid signature by a
   different host and a bad signature by the original host. No rejected
   epoch may activate.
6. A separate JVM loads private copies compiled from the same sources
   with measurement points at the combiner, exchange hash and cipher
   factories. In each accepted epoch compare the two hash inputs and the
   four installed IV and key arguments byte for byte. Clear the captured
   arrays after comparison. The baseline runs the ordinary packaged JARs.

The baseline requires **8,883 ordered observations in 135 trials**. There
are **648 extra byte comparisons** in 36 private-copy replays. Counts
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

### 5. Compose the exchange, installation and traffic

[traffic.patch](traffic.patch) extends the adapted template to form
`traffic-{initial,rekey}-{odh,kem,kem-pq}`. Each expanded model contains the
two exchange roles, NEWKEYS processing, installation events and record
oracles in **one computational game**. The server sends NEWKEYS with its
signed reply. Each role must process the other role's NEWKEYS and pass
the qualification guard before enabling its own record oracles. The key
and IV for every operation come from that role's actual exchange outputs.

| Direction | Sender key and IV | Receiver key and IV |
|---|---|---|
| C, client to server | `EKCC`, `IVCC` | `EKCS0`, `IVCS0` |
| D, server to client | `EKSS0`, `IVSS0` | `EKSC`, `IVSC` |

For each direction require every receive event to imply a distinct matching
send, both installation events and both exchange completions. The events
agree on the transcript prefix, exchange hash and six outputs. Send and
receive additionally agree on position, authenticated header and body.
The confidentiality query compares a shared left or right choice for all
equal-length challenges. Prove it separately from correspondence queries
whose event arguments include the key material. The key-only games retain
the individual secrecy queries with the other five outputs public.

The game assumes nonce-based authenticated encryption with associated
data (AEAD), unique successful reads and writes per position, and an
injective position-to-nonce function for a fixed IV. The server's early
NEWKEYS is an abstract message. The game does not model its old-key wire
protection or establish where the rekey's `first_H` came from. The following
models and the bounded replay cover distinct parts of that boundary.

### 6. Check the record and cutover rules separately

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

[cutover.ocv](cutover.ocv) models both directions using a shared initial
secret and a fresh independent rekey secret. A/C and B/D separate the
directions. Each side sends an old record, public NEWKEYS protected with
the old key, and a first record at the reset position under the new key.
The model fixes the control framing and assumes the two hashes are agreed.
Require joint indistinguishability for all four data records, distinct
matching sends for the six reads and a preceding successful switch for
each new read in its own direction. The directions can interleave. This
model omits arbitrary buffering, padding and rekey negotiation. The Kotlin
test observes two transitions on an open channel. The cutover game
applies only to the first transition. Its old context uses the first
exchange hash and cannot represent the preceding rekey's distinct hash.

The [compiled key and writer contracts](../bytecode/README.md) cover
directional installation, retirement calls, strict resets and gate depth
for arbitrary finite histories of allowed operations. The
[epoch schedules](../resources/tla/KeyEpochs.tla) additionally exercise
overlapping callbacks, strict and legacy counters, and write failure.
Neither contract proves the provider primitives or supplies the agreed
first hash assumed by a computational game.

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

[replay.py](replay.py) executes nine paths in each of `odh`, `kem` and
`kem-pq`. Four succeed, combining both challenge choices with either the
client or the server sending first in each round. Five stop at a rejected
reply. The gate compares all 27 traces to a separate contract,
`required_trace`, and to the actual projected Kotlin traces.

In the client-first schedule the server sends NEWKEYS early. The client
processes it after the trust decision. In the peer-first schedule the
server sends the first protected channel message in each round.

```mermaid
sequenceDiagram
    participant C as Kotlin client
    participant S as Test peer
    C->>S: Proposal and hybrid share
    S->>C: Signed reply and early NEWKEYS
    Note over C: Verify signature and host, stage keys
    C->>S: NEWKEYS
    Note over S: Receive NEWKEYS and install
    Note over C: Process queued NEWKEYS and finish installation
    loop Two client-first rounds
        C->>S: Protected request
        S->>C: Protected reply
    end
```

1. Pass the proposals, shares, signed reply and NEWKEYS returned by the
   model between the two roles. Require matching exchange events and
   independently reconstruct the transcript, hash and six outputs. The
   key-only and combined interpretations share symbolic cookies, randomness
   and ephemeral inputs within an epoch. Compare the full transcript,
   secret, session identifier and output contexts, even when the event names
   agree. The combined game must expose no record oracle before installation,
   only the server pair after its installation, then both pairs.
2. Reuse the pinned host and first hash for both rekeys. Use distinct
   symbolic randomness and a fresh secret and exchange hash for each
   epoch. Execute `Install` once and `Rekey` twice on the same typed
   schedule process. Check the three schedule events, all A–F blocks,
   both expansions and the replication indices `(rekey, session)`. The
   second rekey must retain the initial session ID even though the
   previous exchange hash now differs. Compare the twelve cutover events
   and the order of the four NEWKEYS operations for the first switch.
   Repeat the per-epoch record and combined games for the second rekey.
   This is a bounded connection across games. No probability bounds are
   combined by the interpreter.
3. Deliver two messages per direction per epoch, with the selected side of
   each equal-length pair. Check exact headers, positions, body values,
   directional key and IV contexts, successful returns and rejection of
   duplicate writes and reads in the combined and standalone record games.
   Compare the observed projections. Positions 0 and 1 count selected
   channel messages. Independent checks use the actual SSH wire counters.
4. For `BadSignature`, `BadRekeySignature`, `ChangedHost`,
   `BadSecondRekeySignature` and `ChangedSecondHost`, require
   the client reply oracle to stop on precisely the signature or host
   comparison before client acceptance or application access. A second
   instance pinned to the replacement key must first accept the replacement
   host's actual signed reply. The original client must reject that same
   reply. For a signature refusal the Kotlin peer signs a zero-filled
   hash of the correct length. Require a valid signature over that input
   and an invalid signature over the actual hash. A decoding exception
   would exercise a different path and fails the test. Kotlin independently
   checks the disconnect reason and absence of installation. The remaining
   six refusal cases are Kotlin-only checks.

Each accepted trace has 54 milestones. Initial, first-rekey and
second-rekey refusals have 3, 21 and 39 respectively. Compare 81
ordinary traces (nine per profile)
and 36 private-copy traces (four per profile) with every configuration,
giving **351 ordered comparisons**. Model and Kotlin must also agree
with the independent contract even if both omit the same action.

The [gate tests](test_verification.py) exercise 18,231 invalid traces or
trace sets. They remove and duplicate each milestone, swap each adjacent
pair in each of the 144 traces and try each omission across all traces for
the same scenario at once. These tests measure the sensitivity of the
comparison itself. They add no protocol coverage.

| Trace milestone | Observed client or test peer action |
|---|---|
| `endS`, `endC` | The peer computes its signed exchange and the client accepts the host after signature verification. |
| `SendNewKeysD`, `ReceiveNewKeysD` | The peer sends NEWKEYS after its reply. The client's inbound protection changes after processing it. On rekey the peer's old-key counter must cover exactly the reply and NEWKEYS. |
| `Schedule` | Protection is staged when the client enqueues NEWKEYS. The staging field must be empty while trust is pending and after activation or refusal. Separate byte checks inspect factory arguments. |
| `SendNewKeys`, `ReceiveNewKeys` | The client writer completes NEWKEYS and the peer receives it before activating its new protection. |
| `InstalledS`, `InstalledC`, `Active` | The peer enables protection. Both client installation callbacks complete. The fixture checks activation, strict sequence counters and the session identifier. |
| `Sent.C`, `Delivered.C`, `Sent.D`, `Delivered.D` | Client write completion, peer receipt, peer send and client receipt. Each delivery carries the observed payload choice and byte count. The fixture checks the full payload and packet counts locally. |
| `Rejected.pin`, `Rejected.signature` | No accepted host or new installation for this epoch. Compare the failed predicate with the reason from the actual client disconnect. A different description fails the check. |

The replay inserts a blocking guard at each of 103 sites in temporary
copies. These cover 24 key-only sites, 60 combined sites, three schedule
sites, four record sites and twelve cutover sites. Only a block at the
intended oracle counts. Another 79 tests remove one event at a time while
preserving the return and subsequent calls. Each omission must fail its
specific event check. No extra proof judgments come from these tests.
Successful calls demonstrate reachability under the replay semantics.
They do not establish liveness or agreement for every input.

### Require complete verdicts and sensitive controls

[proofs.py](proofs.py) requires a successful process exit and the exact
multiset of final conclusions, including public variables, quantified events
and query encodings. It keeps symbolic bounds for review. An intermediate
failed tactic can be followed by a valid proof. A bare success message,
missing goal, duplicate conclusion or timeout fails the gate. The original
legacy authentication and keys examples have respectively 14 and 3
identifier or loop-parameter reuse warnings. The same warnings are expected
in their control copies. The other verifier runs must produce no diagnostics.

| Mutated copies | Count | Required result |
|---|---:|---|
| Reverse two reported fields in one role of each upstream example | 10 | Lose injective agreement independently for each role. |
| Swap the reported transcript and hash on the client or server in each key-only configuration | 12 | Lose injective agreement and reject the affected role's binding. |
| Reverse the KEXINIT inputs on both sides of each key-only configuration | 6 | All eight queries still pass. Reject the transcript in replay and both transcript bindings. |
| Substitute a delivered body in the combined game | 12 | Lose only that direction's delivery query, separately for each configuration. |
| Swap each initial label pair or use the latest hash for one of A–F at rekey | 9 | Lose schedule context correspondence. |
| Extend C or D using the other direction's block at either epoch | 4 | Lose schedule correspondence and the two affected extension secrecy goals. |
| Relabel one delivery in the standalone record game | 2 | Lose injective record delivery separately for each direction. |
| Change an old or new delivered body, or swap the switch hashes, in either direction | 6 | Lose the affected read, or both the switch and subsequent new-read obligations. |

For all **61 controls**, check the entire mutated file against its parent
and require exactly the designated verdicts. The 51 project controls must
also change exactly the specified bindings and fail replay at the named
observation. The ten historical controls exercise temporary copies outside
the client comparison. An unproved query demonstrates sensitivity to the
change. It does not establish a counterexample. Both roles can agree on an
encoding that violates the RFC. The six two-sided KEXINIT controls preserve
the proof and test the independent expectation of the correct field order.
No control contributes to the 126 positive judgments.

The [Kotlin controls](mutations.py) run against isolated copies that first
pass the four success scenarios unchanged. In each profile, perturb the
transcript, host identity, each A–F label, C and D expansion, send and
receive resets, and the applicable cipher's sending and receiving nonce
inputs. Run those 14 controls independently at each epoch. Substitute
the current hash for the session identifier at each rekey. At the
second rekey also substitute the preceding hash. This gives **45 per
profile and 405 total**. A rekey control leaves earlier traffic unchanged. Cipher controls operate
at the independent packet comparison so that the old-key reply stays
intact. Require the exact first divergence. A compiler error, unrelated
exception, missing trial or earlier mismatch fails the job.

### Review assumptions and probability bounds

[reviewed.tsv](reviewed.tsv) records the selected library, expanded
primitives and equivalences, declared parameters and probabilities and
the terms used in each run's bounds. Declarations and actual dependencies
can differ. For example, the ODH game declares `Pkemcca` but its bound uses
`pPRF_ODH`. [reviewed-bounds.tsv](reviewed-bounds.tsv) maps **126 queries to
60 rows**. Only identical expressions in the same run share a row. Names
identify a secret, the first event of an implication or the joint
`diff_bit` challenge. The [query inventory](queries.tsv) fixes the entire
statement. `no probability term` means the final result had no such suffix.

| What to check | Symbols in the model or result |
|---|---|
| Sessions, reads, writes and rekey calls | `N`, `NC`, `NS`, `NReadC/D`, `NSendC/D`, `R` |
| Signature and transcript assumptions | `Psign`, `colH`, cookie space and the explicit collision and weak-key terms |
| Hybrid assumption chosen for each game | `pPRF_ODH` or `Pkemcca` and `Pprf`, followed by the joint `Pprf2` |
| Standalone key schedule | `Pkdf`, output space and the lengths of the seed and extension terms |
| Protected records | `Pintegrity` for the applicable directions and `Pprivacy` for the challenge. Check both call budgets and message lengths. |
| Symbolic running time | `time_*` definitions in the final verifier results. These represent proof terms, independent of elapsed CI time. |

[review.py](review.py) also fingerprints each expanded model including its
proof script, ignoring comments and whitespace runs. It fingerprints the
sorted final results including symbolic time definitions and requires
each time symbol to have one definition. This catches a changed coefficient,
budget, time expression or dependency even when the query still passes.
The tests independently require signature, hash, joint PRF, the selected
hybrid assumptions and directional AEAD terms in the combined bounds.
Equivalent changes can require review too. No part of the gate estimates
a numerical advantage or automatically orders two symbolic expressions.

When a baseline differs, inspect `sshlib/build/cryptoverif/review.diff`,
`observed.tsv` and `observed-bounds.tsv`, also preserved in CI as
`cryptoverif-review`. Compare the affected `proofs/<case>/model.ocv` and
final `RESULT` lines in `proof.log` with the passing revision. Explain any
change in assumptions, revealed variables, coefficients, time definitions
or budgets before updating the affected rows. Keep the expectations
independent of the run. The gate never rewrites the checked-in files.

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
  `KEX-01` through `KEX-03`, `KEX-06` through `KEX-11` and `WIRE-03`.
  A finished proof says nothing about a blocked callback or a lost reply.
* A verifier update requires a reviewed release and SHA-512 pin in
  [proofs.py](proofs.py). Recheck the license and upstream examples,
  rebase the patches against the normalized template, inspect the expanded
  roles and rerun the full gate. The archive pin is independent of mise
  and Renovate's TLC updates.
* Future work includes carrying the actual first hash and installed keys
  through repeated bidirectional rekeys in the same computational game,
  profile changes, counter limits and a general implementation
  correspondence theorem. The current model excludes
  algorithm negotiation across competing offers, certificate policy,
  other key exchanges and ciphers, SSH user authentication, traffic
  analysis, timing, side channels and provider implementation correctness.

The SSH model is based on CryptoVerif 2.13 under CeCILL-B.
Copyright (C) ENS, CNRS, INRIA, MPI-SP, 2005-2026.
See the [credits and modification notice](../../../../third_party/cryptoverif/README.md)
and [license](../../../../third_party/cryptoverif/LICENSE).
