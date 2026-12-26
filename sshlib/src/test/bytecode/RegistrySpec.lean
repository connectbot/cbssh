/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  RFC 4254 §5. IDs are scoped by direction. Changing ownership of a local
  number requires the same object, channel kind and bound peer number.
-/
import Semantics

namespace VM.Registry

structure Index where
  closed : Bool
  owners : List (Int × Nat)
  peers : List (Int × Int)

def empty : Index := ⟨false, [], []⟩

def live (s : Index) (e : Entry) := s.owners.lookup e.number = some e.id
def linked (s : Index) (e : Entry) := ∀ r, s.peers.lookup r = some e.number ↔ e.peer = some r

def valid (s : Index) :=
  (s.closed = true → s.owners = [] ∧ s.peers = []) ∧
  ∀ r l, s.peers.lookup r = some l →
    (∃ id, s.owners.lookup l = some id) ∧ (∀ x, s.peers.lookup x = some l → x = r)

inductive Input where
  | insert (e : Entry)
  | bind (e : Entry) (remote : Int)
  | promote (pending established : Entry)
  | owns (established : Entry) (channel : Nat)
  | remove (e : Entry)
  | detach
  -- A hash table may enumerate its current keys in any order.
  | order (entries : List (Int × Nat))

def allowed (s : Index) : Input → Prop
  | .remove e => live s e ∧ linked s e
  | .bind e _ => live s e → linked s e
  | .promote _ e => e.peer ≠ none
  | .order xs => xs.Perm s.owners ∧ (∀ n, xs.lookup n = s.owners.lookup n)
  | _ => True

def localPut (e : Entry) := Effect.call .putLocal [.i e.number, .obj e.id]
def peerPut (localId remote : Int) := Effect.call .putPeer [.i remote, .i localId]
def deny := boolResult false

def insert (s : Index) (e : Entry) : Outcome :=
  if s.closed = false ∧ s.owners.lookup e.number = none then
    match e.peer with
    | none => boolResult true [localPut e]
    | some r => if s.peers.lookup r = none then boolResult true [localPut e, peerPut e.number r] else deny
  else deny

def bind (s : Index) (e : Entry) (r : Int) : Outcome :=
  if s.closed = false ∧ s.owners.lookup e.number = some e.id ∧ e.peer = none ∧ s.peers.lookup r = none then
    boolResult true [.call .setPeer [.obj e.id, .i r], peerPut e.number r]
  else deny

def promote (s : Index) (e f : Entry) : Outcome :=
  if s.closed = false ∧ s.owners.lookup e.number = some e.id ∧
      f.number = e.number ∧ f.kind = e.kind ∧ f.peer = e.peer then
    boolResult true [localPut f]
  else deny

def remove (s : Index) (e : Entry) : Outcome :=
  let first := Effect.call .removeLocal [.i e.number]
  if s.owners.lookup e.number = some e.id then
    match e.peer with
    | none => finished [first]
    | some r =>
      let log := [first, Effect.call .removePeer [.i r]]
      if s.peers.lookup r = some e.number then finished log else ⟨.raises .state, log⟩
  else ⟨.raises .state, [first]⟩

def detach (s : Index) : Outcome :=
  let values := Word.snapshot (s.owners.map Prod.snd)
  returned values [.put .disconnected (bit true), .call .copyValues [values],
                   .call .clearLocals [], .call .clearPeers []]

def spec (s : Index) : Input → Outcome
  | .insert e => insert s e
  | .bind e r => bind s e r
  | .promote e f => promote s e f
  | .owns e c => boolResult (decide (e.channel = c))
  | .remove e => remove s e
  | .detach => detach s
  | .order _ => finished

def erase {α : Type} (m : List (Int × α)) (k : Int) := m.filter (·.1 != k)
def put {α : Type} (m : List (Int × α)) (k : Int) (v : α) := (k, v) :: erase m k

def write (s : Index) : Effect → Index
  | .put .disconnected (.i 1) => { s with closed := true }
  | .call .putLocal [.i l, .obj id] => { s with owners := put s.owners l id }
  | .call .putPeer [.i r, .i l] => { s with peers := put s.peers r l }
  | .call .removeLocal [.i l] => { s with owners := erase s.owners l }
  | .call .removePeer [.i r] => { s with peers := erase s.peers r }
  | .call .clearLocals [] => { s with owners := [] }
  | .call .clearPeers [] => { s with peers := [] }
  | _ => s

def advance (s : Index) (i : Input) (o : Outcome) : Index :=
  match i with
  | .order xs => { s with owners := xs }
  | _ => o.effects.foldl write s

-- Use integer equality directly. The generic ordering instance depends on classical choice.
local instance : ReflBEq Int := LawfulBEq.toReflBEq

theorem erased {α : Type} (xs : List (Int × α)) (k x : Int) :
    (erase xs k).lookup x = if x = k then none else xs.lookup x := by
  induction xs with
  | nil => simp [erase]
  | cons head rest ih =>
    rcases head with ⟨y, b⟩
    unfold erase at *
    rw [List.filter_cons, List.lookup_cons]
    by_cases eq : y = k
    · subst y
      by_cases h : x = k
      · subst x
        simp only [bne_self_eq_false, Bool.false_eq_true, ↓reduceIte, ih]
      · simp only [bne_self_eq_false, Bool.false_eq_true, ↓reduceIte, ih,
          beq_eq_false_iff_ne.mpr h, h]
    · rw [if_pos (bne_iff_ne.mpr eq), List.lookup_cons]
      by_cases h : x = y
      · subst x
        simp only [beq_self_eq_true, if_neg eq]
      · rw [beq_eq_false_iff_ne.mpr h]
        exact ih

theorem updated {α : Type} (xs : List (Int × α)) (k : Int) (a : α) (x : Int) :
    (put xs k a).lookup x = if x = k then some a else xs.lookup x := by
  unfold put
  rw [List.lookup_cons]
  by_cases h : x = k
  · subst x
    simp
  · rw [beq_eq_false_iff_ne.mpr h]
    simp only [erased, if_neg h]

end VM.Registry
