/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import IndexBridge

namespace SSH.Actors
open VM.Registry hiding bind put

def readBool (outcome : VM.Outcome) : Option Bool :=
  match outcome.exit with
  | .returns (.i 1) => some true
  | .returns (.i 0) => some false
  | _ => none

def attempt (s : Index) (i : Input) : Option (Index × Bool) := do
  let out ← step s i
  let yes ← readBool out
  return (advance s i out, yes)

def insertLink (s : Index) (l : Link) := attempt s (.insert (entry l))

def busy (e : Env) (n r : Nat) :=
  e.disconnected.isSome || e.live.any (fun l => l.localId == n || l.peer == r)

theorem admitted (e : Env) (l : Link) (h : ¬busy e l.localId l.peer = true) :
    insertLink (index e) l = some (index { e with live := l :: e.live }, true) := by
  obtain ⟨opened, free, unused⟩ := (absent_pair e _ _).mpr h
  unfold insertLink attempt
  rw [insertExact]
  simp only [VM.Registry.insert, entry, opened, free, unused, and_self, ↓reduceIte]
  change some (Index.mk (index e).closed
    ((number l.localId, l.generation) :: erase (index e).owners (number l.localId))
    ((number l.peer, number l.localId) :: erase (index e).peers (number l.peer)), true) = _
  rw [erase_absent _ _ free, erase_absent _ _ unused]
  rfl

theorem declined (e : Env) (l : Link) (h : busy e l.localId l.peer = true) :
    insertLink (index e) l = some (index e, false) := by
  unfold insertLink attempt
  rw [insertExact]
  have taken := mt (absent_pair e l.localId l.peer).mp (fun nh => nh h)
  simp only [VM.Registry.insert, entry]
  by_cases pair : (index e).closed = false ∧ (index e).owners.lookup (number l.localId) = none
  · rw [if_pos pair, if_neg (fun r => taken ⟨pair.1, pair.2, r⟩)]
    rfl
  · rw [if_neg pair]
    rfl

/-- A delayed unregister only acts if the entry still owns the object. -/
def unregister (s : Index) (l : Link) (caller : Nat) : Option Index := do
  let owner ← step s (.owns (entry l) caller)
  let current ← readBool owner
  if !current then return s
  let removal := Input.remove (entry l)
  let out ← step s removal
  match out.exit with
  | .done => return advance s removal out
  | _ => none

theorem stale_unregister (s : Index) (l : Link) (caller : Nat) (old : l.generation ≠ caller) :
    unregister s l caller = some s := by
  unfold unregister
  rw [ownsChannel, if_pos (by simp [entry, old])]
  rfl

theorem erase_entries (e : Env) (ok : e.consistent) (l : Link) (mem : l ∈ e.live) :
    erase (index e).owners (number l.localId) =
      (e.live.filter (·.localId != l.localId)).map byNumber ∧
    erase (index e).peers (number l.peer) =
      (e.live.filter (·.localId != l.localId)).map byPeer := by
  have owner := ok l.binding (List.mem_map.mpr ⟨l, mem, rfl⟩)
  simp only [erase, index, List.filter_map]
  constructor
  · apply congrArg (List.map byNumber)
    apply List.filter_congr
    intro x _
    apply Bool.eq_iff_iff.mpr
    simp [byNumber, number_injective]
  · apply congrArg (List.map byPeer)
    apply List.filter_congr
    intro x belongs
    have same : x.peer = l.peer ↔ x.localId = l.localId := by
      have uniq := owner.2.2 x.binding (List.mem_map.mpr ⟨x, belongs, rfl⟩)
      exact ⟨fun h => congrArg Binding.localId (uniq (.inl h)),
        fun h => congrArg Binding.peer (uniq (.inr h))⟩
    apply Bool.eq_iff_iff.mpr
    simp [byPeer, number_injective, same]

theorem unregistered (e : Env) (ok : e.consistent) (l : Link) (mem : l ∈ e.live) :
    unregister (index e) l l.generation =
      some (index { e with live := e.live.filter (·.localId != l.localId) }) := by
  have pair := local_agrees e ok l mem
  have removed := erase_entries e ok l mem
  let removal := Input.remove (entry l)
  unfold unregister
  rw [ownsChannel, if_neg (by simp [entry])]
  change (do
    let out ← step (index e) removal
    match out.exit with
    | .done => return advance (index e) removal out
    | _ => none) = _
  unfold removal
  rw [removeExact]
  simp only [remove, entry, pair.1, pair.2, ↓reduceIte]
  change some (Index.mk (index e).closed (erase (index e).owners (number l.localId))
    (erase (index e).peers (number l.peer))) = _
  rw [removed.1, removed.2]
  rfl

def disconnect (s : Index) : Option Index := do
  let out ← step s .detach
  return advance s .detach out

theorem disconnected (s : Index) : disconnect s = some ⟨true, [], []⟩ := by
  rw [disconnect, detachLocked]
  rfl

end SSH.Actors
