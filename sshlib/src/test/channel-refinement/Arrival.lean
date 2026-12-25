/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  A channel reply can wait behind a rekey. The sender cannot answer a
  reservation, and dispatch cannot transfer a reply to a new promise.
  Project non-reply packets out of the buffer, retaining their actor ticks.
-/
import ActorStep

namespace SSH.Actors

def owedAt (m : Model) (n : Nat) : Option Nat := do
  let l ← m.world.env.byLocal n
  if l.session then (m.world.bank l.generation).issuedOwner else none

def byRecipient (s : Machine) (n : Nat) : Option Link := do
  let id ← s.table.owners.lookup (number n)
  s.world.env.byHandle id

theorem recipient_exact (m : Model) (ok : well m) (n : Nat) :
    byRecipient (encode m) n = m.world.env.byLocal n := by
  let e := m.world.env
  change ((index e).owners.lookup (number n)).bind e.byHandle = e.byLocal n
  rw [lookup_local]
  cases found : e.byLocal n with
  | none => rfl
  | some l =>
    change e.byHandle l.generation = some l
    have owner := ok.1 l.binding (List.mem_map.mpr ⟨l, List.mem_of_find?_eq_some found, rfl⟩)
    have addr : l.localId = n := by simpa using List.find?_some found
    refine Eq.trans ?_ found
    apply find_same
    intro x mem
    have peer := ok.1 x.binding (List.mem_map.mpr ⟨x, mem, rfl⟩)
    apply Bool.eq_iff_iff.mpr
    simp only [beq_iff_eq, ← addr]
    constructor
    · intro h
      have eq : x.peer = l.peer := by
        rw [← show m.world.env.peerNumber x.generation = x.peer from peer.2.1, h]
        exact owner.2.1
      exact congrArg Binding.localId (owner.2.2 x.binding (List.mem_map.mpr ⟨x, mem, rfl⟩) (.inl eq))
    · intro h
      exact congrArg Binding.generation (owner.2.2 x.binding (List.mem_map.mpr ⟨x, mem, rfl⟩) (.inr h))

def issuedAt (s : Machine) (n : Nat) : Option (Option Nat) := do
  let some l := byRecipient s n | return none
  if !l.session then return none
  let r ← Jvm.invoke Jvm.compiled.issuedOwner (s.world.bank l.generation) [.self]
  match r.value, r.calls with
  | some (.promise id), [] => return some id
  | some .nil, [] => return none
  | _, _ => none

theorem issued_exact (m : Model) (ok : well m) (n : Nat) :
    issuedAt (encode m) n = some (owedAt m n) := by
  rw [issuedAt, recipient_exact m ok]
  cases h : m.world.env.byLocal n with
  | none => simp [owedAt, h]
  | some l =>
    cases active : l.session with
    | false => simp [owedAt, h, active]
    | true =>
      simp only [owedAt, h, active, encode, image, imageBank, issued_owner, bind, Option.bind]
      cases (m.world.bank l.generation).issuedOwner <;> rfl

structure Held where
  recipient : Nat
  success : Bool
  owner : Nat

inductive Opportunity where
  | actor (cmd : Input)
  | buffer (recipient : Nat) (success : Bool)
  | drain

inductive Arrival where
  | quiet
  | buffered (id : Nat)
  | dispatch (id : Nat) (success : Bool)
  | violation (recipient : Nat)

/-- None records the first protocol error. The reader stops taking
    packets. Outstanding writer, caller and shutdown ticks are independent. -/
abbrev Backlog := Option (List Held)
abbrev Route := Backlog × Input × Arrival

def pause (q : Backlog) : Route := (q, .channel .idle, .quiet)
def reject (n : Nat) : Route := (none, .channel .idle, .violation n)

/-- A directly dispatched reply may not bypass an earlier buffered one.
    Other ticks include caller continuations, the writer, key callbacks and
    delivery of non-reply packets (including a preceding peer close). -/
def direct (q : Backlog) : Input → Input
  | .channel (.reply n b) ready =>
    match q with
    | some [] => .channel (.reply n b) ready
    | _ => .channel .idle
  | cmd => cmd

def route (m : Model) (q : Backlog) : Opportunity → Route
  | .actor cmd => (q, direct q cmd, .quiet)
  | .buffer n success =>
    match q, owedAt m n with
    | none, _ => pause q
    | some xs, some id =>
      if id ∈ xs.map Held.owner then reject n
      else (some (xs ++ [⟨n, success, id⟩]), .channel .idle, .buffered id)
    | _, _ => reject n
  | .drain =>
    match q with
    | some (x :: rest) =>
      if owedAt m x.recipient = some x.owner then
        (some rest, .channel (.reply x.recipient x.success), .dispatch x.owner x.success)
      else reject x.recipient
    | _ => pause q

def readPacket (s : Machine) (q : Backlog) : Opportunity → Option Route
  | .actor cmd => some (q, direct q cmd, .quiet)
  | .buffer n b => do
    let some xs := q | return pause q
    let some id ← issuedAt s n | return reject n
    if xs.any (fun x => x.owner == id) then return reject n
    return (some (xs ++ [⟨n, b, id⟩]), .channel .idle, .buffered id)
  | .drain => do
    let some (x :: rest) := q | return pause q
    let current ← issuedAt s x.recipient
    if current != some x.owner then return reject x.recipient
    return (some rest, .channel (.reply x.recipient x.success), .dispatch x.owner x.success)

theorem route_exact (m : Model) (ok : well m) (q : Backlog) (op : Opportunity) :
    readPacket (encode m) q op = some (route m q op) := by
  cases op with
  | actor => rfl
  | buffer n b =>
    cases q with
    | none => rfl
    | some xs =>
      simp only [readPacket, issued_exact m ok, route, bind, Option.bind]
      cases owedAt m n with
      | none => rfl
      | some id =>
        have eq : xs.any (fun x => x.owner == id) = true ↔ id ∈ xs.map Held.owner := by
          simp
        simp only [eq]
        split <;> rfl
  | drain =>
    rcases q with _ | _ | ⟨⟨n, b, id⟩, xs⟩
    · rfl
    · rfl
    · simp only [route, readPacket, issued_exact m ok, bind, Option.bind]
      by_cases same : owedAt m n = some id
      · simp [same]
      · simp [same]

theorem claim_once (m : Model) (ok : well m) (xs : List Held) (n : Nat) (b : Bool) (id : Nat)
    (out : Route) (runs : readPacket (encode m) (some xs) (.buffer n b) = some out)
    (accepted : out.2.2 = .buffered id) :
    owedAt m n = some id ∧ id ∉ xs.map Held.owner ∧
      out.1 = some (xs ++ [⟨n, b, id⟩]) := by
  rw [route_exact _ ok] at runs
  rw [← Option.some.inj runs] at accepted ⊢
  simp only [route, reject] at accepted ⊢
  cases h : owedAt m n with
  | none => simp [h] at accepted
  | some k =>
    by_cases used : k ∈ xs.map Held.owner
    · simp [h, used] at accepted
    · simp [h, used] at accepted
      subst k
      simp [used]

theorem dispatch_owner (m : Model) (ok : well m) (x : Held) (xs : List Held) (id : Nat) (b : Bool)
    (out : Route) (runs : readPacket (encode m) (some (x :: xs)) .drain = some out)
    (sent : out.2.2 = .dispatch id b) :
    owedAt m x.recipient = some x.owner ∧ id = x.owner ∧ b = x.success ∧
      out.1 = some xs ∧ out.2.1 = .channel (.reply x.recipient b) := by
  rw [route_exact _ ok] at runs
  have step := Option.some.inj runs
  rw [← step] at sent ⊢
  by_cases current : owedAt m x.recipient = some x.owner
  · simp [route, current] at sent
    rw [← sent.1, ← sent.2]
    simp [route, current]
  · simp [route, current, reject] at sent

end SSH.Actors
