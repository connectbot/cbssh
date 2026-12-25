/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  The external SSH contract. No implementation state, class files, or
  assumptions about the private representation of a channel occur here.
-/
import Protocol

namespace SSH

/-- The outgoing boundary is handoff to packet I/O. The remote end never
    receives the local caller ID or handle as part of a request packet. -/
inductive Visible where
  | invoke (id channel : Nat) (request : Request)
  | send (peer : Nat) (request : Request)
  | answer (peer : Nat) (success : Bool)
  | result (id : Nat) (outcome : Outcome)
  | exit (channel : Nat) (value : Exit)
  | violation (recipient : Nat)
  deriving Repr, DecidableEq

def visible (out : List Observation) : List Visible :=
  out.filterMap fun o => match o with
    | .invoked id ch r => some (.invoke id ch r)
    | .writing (.request _ peer _ r) => some (.send peer r)
    | .writing (.answer peer ok) => some (.answer peer ok)
    | .result id value => some (.result id value)
    | .exit ch value => some (.exit ch value)
    | .violation n => some (.violation n)
    | .queued _ | .receipt _ | .settled _ _ => none

/-- A second, declarative check on the public packets. These rules use only
    inputs and public observations. No state machine or scheduler is run. -/
structure Binding where
  generation : Nat
  localId : Nat
  peer : Nat
  session : Bool

def allocated (events : Nat → Event) (opened : Nat → Option Binding) : Prop :=
  (∀ i b, opened i = some b → events i = .open b.localId b.peer b.session) ∧
  (∀ i j a b, i < j → opened i = some a → opened j = some b →
    a.generation < b.generation)

def authorized (events : Nat → Event) (observed : Nat → List Visible)
    (opened : Nat → Option Binding) (i : Nat) : Packet → Prop
  | .request ch peer id req =>
      events i = .dispatch id none ∧
      ∃ start n call, opened start = some ⟨ch, n, peer, true⟩ ∧
        start < call ∧ call < i ∧ .invoke id ch req ∈ observed call
  | .answer peer ok =>
      ∃ start ch n session report, opened start = some ⟨ch, n, peer, session⟩ ∧
        start < i ∧ events i = .incoming n true report ∧ ok = (session && report.isSome)

def onWire : Packet → Visible
  | .request _ peer _ r => .send peer r
  | .answer peer ok => .answer peer ok

def traffic (out : List Visible) := out.filter fun x => match x with
  | .send .. | .answer .. => true
  | _ => false

def through (xs : Nat → List α) : Nat → List α
  | 0 => []
  | i + 1 => through xs i ++ xs i

/-- Give every output a distinct earlier authorization in FIFO order.
    A pending or failed transport may leave a suffix unsent. There is one
    assignment for the whole run, even for infinitely many identical packets. -/
def permittedPackets (events : Nat → Event) (observed : Nat → List Visible)
    (opened : Nat → Option Binding) (grant : Nat → Option Packet) : Prop :=
    allocated events opened ∧
    (∀ i p, grant i = some p → authorized events observed opened i p ∧
      traffic (observed i) = []) ∧
    (∀ i j id c d a b r s, grant i = some (.request c a id r) →
      grant j = some (.request d b id s) → i = j) ∧
    ∀ n, ∃ rest, through (fun i => (grant i).toList.map onWire) n =
      through (fun i => traffic (observed i)) n ++ rest

/-- The peer may reply while the transport is still completing the write.
    A local refusal can never have a packet authorization, even later. -/
def permittedReturn (events : Nat → Event) (observed : Nat → List Visible)
    (opened : Nat → Option Binding) (grant : Nat → Option Packet)
    (i id ch : Nat) (req : Request) (ok : Bool) : Prop :=
  (ok = false ∧ ∀ j c peer r, grant j ≠ some (.request c peer id r)) ∨
  ∃ a peer sent ack, grant a = some (.request ch peer id req) ∧
    a < sent ∧ sent < ack ∧ ack < i ∧ .send peer req ∈ observed sent ∧ events ack = .receipt ∧
    ((req.want = false ∧ ok = true) ∨
     (req.want = true ∧ ∃ start n decision, opened start = some ⟨ch, n, peer, true⟩ ∧
        start < a ∧ sent < decision ∧ decision < i ∧ events decision = .reply n ok))

/-- A failure belongs to the whole transport, a particular submission, or
    the close of the channel on which the caller made its request. -/
def failureInput (opened : Nat → Option Binding) (j id ch cause : Nat) : Event → Prop
  | .shutdown c | .writeFailure c => cause = c
  | .dispatch k (some c) | .prepareFailed k c => id = k ∧ cause = c
  | .remoteClose n c => cause = c ∧ ∃ start peer session, start < j ∧
      opened start = some ⟨ch, n, peer, session⟩
  | _ => False

def permittedResult (events : Nat → Event) (observed : Nat → List Visible)
    (opened : Nat → Option Binding) (grant : Nat → Option Packet)
    (i id : Nat) (out : Outcome) : Prop :=
  ∃ k ch r, k < i ∧ .invoke id ch r ∈ observed k ∧
    match out with
    | .cancelled => events i = .cancel id
    | .failed c => events i = .resume id ∧ ∃ j, j < i ∧ failureInput opened j id ch c (events j)
    | .returned b => events i = .resume id ∧ permittedReturn events observed opened grant i id ch r b

def permittedExit (events : Nat → Event) (opened : Nat → Option Binding)
    (i ch : Nat) : Exit → Prop
  | .cancelled => events i = .cancelExit ch
  | .unknown => events i = .localClose ch ∨ events i = .finishExit ch
  | .report value => ∃ start n peer want, opened start = some ⟨ch, n, peer, true⟩ ∧
      start < i ∧ events i = .incoming n want (some value)

def permittedViolation (n : Nat) : Event → Prop
  | .reply recipient _ | .incoming recipient _ _ | .remoteClose recipient _ => n = recipient
  | _ => False

def publicRules (events : Nat → Event) (observed : Nat → List Visible) : Prop :=
  ∃ (opened : Nat → Option Binding) (grant : Nat → Option Packet),
    permittedPackets events observed opened grant ∧
    (∀ i id out, .result id out ∈ observed i →
      permittedResult events observed opened grant i id out ∧
      ∀ j, i < j → ∀ other, .result id other ∉ observed j) ∧
    (∀ i ch x, .exit ch x ∈ observed i → permittedExit events opened i ch x ∧
      ∀ j, i < j → ∀ y, .exit ch y ∉ observed j) ∧
    (∀ i n, .violation n ∈ observed i → permittedViolation n (events i))

def referenceHistory (events : Nat → Event) (observed : Nat → List Visible) : Prop :=
  ∃ (sessions : Nat → Bank Spec) (env : Nat → Env),
    sessions 0 = (fun _ => {}) ∧ env 0 = {} ∧
    ∀ i, let step := referenceRun (sessions i) (schedule (env i) (events i))
         step.1 = sessions (i + 1) ∧ step.2.1 = env (i + 1) ∧ visible step.2.2 = observed i

/-- A single abstract execution must explain the entire trace. The same
    observations must also satisfy the independent public history rules. -/
def permittedHistory (events : Nat → Event) (observed : Nat → List Visible) : Prop :=
  referenceHistory events observed ∧ publicRules events observed

end SSH
