/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Relate the two JVM maps to the channel scheduler's list of generations.
  Only equality of recipient numbers is used. Out-of-range abstract names
  remain distinct so the lemmas impose no bound on channel histories.
-/
import Registry
import Routing

namespace SSH.Actors
open VM.Registry hiding bind

def number (n : Nat) : Int :=
  if n < 2147483648 then n else if n < 4294967296 then (n : Int) - 4294967296 else (n : Int)

theorem number_injective (a b : Nat) : number a = number b ↔ a = b := by
  unfold number
  (repeat' split) <;> constructor <;> intro <;> omega

def entry (l : Link) : VM.Entry :=
  ⟨l.generation, number l.localId, some (number l.peer), if l.session then 1 else 0, l.generation⟩

def byNumber (l : Link) := (number l.localId, l.generation)
def byPeer (l : Link) := (number l.peer, number l.localId)
def index (e : Env) : Index :=
  ⟨e.disconnected.isSome, e.live.map byNumber, e.live.map byPeer⟩

theorem lookup_map (xs : List Link) (key : Link → Nat) (value : Link → α) (n : Nat) :
    (xs.map (fun l => (number (key l), value l))).lookup (number n) =
      (xs.find? (fun l => key l == n)).map value := by
  induction xs with
  | nil => rfl
  | cons x xs ih =>
    by_cases eq : key x = n
    · simp [eq]
    · have ne : number n ≠ number (key x) := fun h => eq ((number_injective _ _).mp h).symm
      simp only [List.map_cons, List.lookup_cons, List.find?_cons, beq_eq_false_iff_ne.mpr eq,
        beq_eq_false_iff_ne.mpr ne, ih]

theorem lookup_local (e : Env) (n : Nat) :
    (index e).owners.lookup (number n) = (e.byLocal n).map Link.generation :=
  lookup_map e.live Link.localId Link.generation n

theorem lookup_peer (e : Env) (peer : Nat) :
    (index e).peers.lookup (number peer) =
      (e.live.find? (fun l => l.peer == peer)).map (fun l => number l.localId) :=
  lookup_map e.live Link.peer (fun l => number l.localId) peer

def resolve (s : Index) (e : Env) (ch : Nat) : Option Link := do
  let n ← s.peers.lookup (number (e.peerNumber ch))
  let id ← s.owners.lookup n
  e.byHandle id

theorem local_agrees (e : Env) (ok : e.consistent) (l : Link) (mem : l ∈ e.live) :
    (index e).owners.lookup (number l.localId) = some l.generation ∧
    (index e).peers.lookup (number l.peer) = some (number l.localId) := by
  have owner := ok l.binding (List.mem_map.mpr ⟨l, mem, rfl⟩)
  have addr := wire_addresses e ok l mem
  have bound : e.peerNumber l.generation = l.peer := owner.2.1
  unfold Env.byPeerNumber at addr
  rw [bound] at addr
  rw [lookup_local, lookup_peer]
  constructor
  · simpa [Link.binding, Function.comp_def] using congrArg (Option.map Binding.generation) addr.1
  · simpa [Link.binding, Function.comp_def] using
      congrArg (Option.map (fun b : Binding => number b.localId)) addr.2

theorem resolves (e : Env) (ok : e.consistent) (ch : Nat) :
    resolve (index e) e ch = e.byPeerNumber ch := by
  have peer : (index e).peers.lookup (number (e.peerNumber ch)) =
      (e.byPeerNumber ch).map (fun l => number l.localId) := lookup_peer e _
  unfold resolve
  rw [peer]
  cases found : e.byPeerNumber ch with
  | none => rfl
  | some l =>
    have mem := List.mem_of_find?_eq_some found
    have same : e.byHandle l.generation = e.byPeerNumber ch := by
      apply find_same
      intro other member
      have eq : l.peer = e.peerNumber ch := by simpa using List.find?_some found
      have owner := ok l.binding (List.mem_map.mpr ⟨l, mem, rfl⟩)
      have bound : e.peerNumber other.generation = other.peer :=
        (ok other.binding (List.mem_map.mpr ⟨other, member, rfl⟩)).2.1
      apply Bool.eq_iff_iff.mpr
      simp only [beq_iff_eq]
      constructor
      · intro h
        rw [← bound, h, ← eq]
        exact owner.2.1
      · intro h
        exact congrArg Binding.generation
          (owner.2.2 other.binding (List.mem_map.mpr ⟨other, member, rfl⟩) (.inl (h.trans eq.symm)))
    simp only [Option.map, bind, Option.bind, (local_agrees e ok l mem).1, same, found]

theorem erase_absent {α : Type} (m : List (Int × α)) (k : Int)
    (free : m.lookup k = none) : erase m k = m := by
  refine List.filter_eq_self.mpr ?_
  intro a mem
  exact bne_iff_ne.mpr (Ne.symm (bne_iff_ne.mp (List.lookup_eq_none_iff.mp free a mem)))

theorem absent_pair (e : Env) (n peer : Nat) :
    ((index e).closed = false ∧ (index e).owners.lookup (number n) = none ∧
      (index e).peers.lookup (number peer) = none) ↔
      ¬(e.disconnected.isSome || e.live.any (fun l => l.localId == n || l.peer == peer)) = true := by
  simp [List.any_eq_true, index, byPeer, byNumber, number_injective]
  simp [eq_comm]
  intro _
  exact ⟨fun h l m => ⟨h.1 l m, h.2 l m⟩, fun h => ⟨fun l m => (h l m).1, fun l m => (h l m).2⟩⟩

end SSH.Actors
