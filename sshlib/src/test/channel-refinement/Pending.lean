/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Publication of a locally opened session, projected at its commit point.
  Interleavings *inside* an open are covered separately by VM.Registry.
  A collision after reservation unwinds the pending entry before rejection.
-/
import IndexEdits

namespace SSH.Actors
open VM.Registry hiding bind put

def pending (l : Link) : VM.Entry := { entry l with id := l.generation + 1, peer := none }

def finishOpen (s : Index) (l : Link) : Option (Index × Bool) := do
  let req := Input.bind (pending l) (number l.peer)
  let out ← step s req
  let bound ← readBool out
  let next := advance s req out
  if !bound then
    let cleanup := Input.remove (pending l)
    let removed ← step next cleanup
    match removed.exit with
    | .done => return (advance next cleanup removed, false)
    | _ => none
  else
    let .call .setPeer [.obj id, .i remote] :: _ := out.effects | none
    if id != (pending l).id then none
    attempt next (.promote { pending l with peer := some remote } (entry l))

def openSession (s : Index) (l : Link) : Option (Index × Bool) := do
  let (next, reserved) ← attempt s (.insert (pending l))
  if reserved then finishOpen next l else return (next, false)

def reserved (s : Index) (l : Link) :=
  { s with owners := (number l.localId, (pending l).id) :: s.owners }

theorem reserve_exact (s : Index) (l : Link) (opened : s.closed = false)
    (free : s.owners.lookup (number l.localId) = none) :
    openSession s l = finishOpen (reserved s l) l := by
  rw [openSession, attempt, insertExact]
  simp only [VM.Registry.insert, pending, entry, opened, free, and_self, ↓reduceIte]
  change finishOpen { s with owners := (number l.localId, (pending l).id) :: erase s.owners (number l.localId) } l = _
  rw [erase_absent _ _ free]
  rfl

theorem unwind (s : Index) (l : Link)
    (free : s.owners.lookup (number l.localId) = none)
    (taken : s.peers.lookup (number l.peer) ≠ none) :
    finishOpen (reserved s l) l = some (s, false) := by
  have same : (reserved s l).owners.lookup (pending l).number = some (pending l).id := by
    simp [reserved, pending, entry]
  have no : ¬((reserved s l).closed = false ∧
      (reserved s l).owners.lookup (pending l).number = some (pending l).id ∧
      (pending l).peer = none ∧ (reserved s l).peers.lookup (number l.peer) = none) :=
    fun h => taken h.2.2.2
  simp only [finishOpen, bindExact, VM.Registry.bind, if_neg no]
  change (do
    let removed ← step (reserved s l) (.remove (pending l))
    match removed.exit with
    | .done => return (advance (reserved s l) (.remove (pending l)) removed, false)
    | _ => none) = _
  rw [removeExact, remove, if_pos same]
  change some ({ s with owners := erase (reserved s l).owners (number l.localId) }, false) = _
  simp only [reserved, erase, List.filter_cons, bne_self_eq_false, Bool.false_eq_true, ↓reduceIte]
  rw [show s.owners.filter (·.1 != number l.localId) = s.owners from erase_absent _ _ free]

theorem promoted (s : Index) (l : Link) (opened : s.closed = false)
    (free : s.owners.lookup (number l.localId) = none)
    (unused : s.peers.lookup (number l.peer) = none) :
    finishOpen (reserved s l) l =
      some (⟨s.closed, byNumber l :: s.owners, byPeer l :: s.peers⟩, true) := by
  let next := { reserved s l with peers := byPeer l :: s.peers }
  have same : (reserved s l).owners.lookup (pending l).number = some (pending l).id := by
    simp [reserved, pending, entry]
  have can : (reserved s l).closed = false ∧
      (reserved s l).owners.lookup (pending l).number = some (pending l).id ∧
      (pending l).peer = none ∧ (reserved s l).peers.lookup (number l.peer) = none :=
    ⟨opened, same, rfl, unused⟩
  simp only [finishOpen, bindExact, VM.Registry.bind, if_pos can, bind, Option.bind, VM.boolResult, VM.returned,
    VM.bit, readBool, Bool.not_true, bne_self_eq_false, Bool.false_eq_true, ↓reduceIte]
  change attempt { reserved s l with peers := byPeer l :: erase s.peers (number l.peer) }
    (.promote { pending l with peer := some (number l.peer) } (entry l)) = _
  rw [erase_absent _ _ unused, attempt, promoteExact _ _ _ (by simp [entry])]
  rw [promote, if_pos ⟨opened, same, rfl, rfl, rfl⟩]
  change some ({ next with owners := byNumber l :: erase next.owners (number l.localId) }, true) = _
  simp only [next, reserved, erase, List.filter_cons, bne_self_eq_false, Bool.false_eq_true, ↓reduceIte]
  rw [show s.owners.filter (·.1 != number l.localId) = s.owners from erase_absent _ _ free]

theorem promotion_matches_insert (s : Index) (l : Link) :
    openSession s l = insertLink s l := by
  by_cases available : s.closed = false ∧ s.owners.lookup (number l.localId) = none
  · obtain ⟨opened, free⟩ := available
    rw [reserve_exact _ _ opened free, insertLink, attempt, insertExact]
    simp only [VM.Registry.insert, entry, opened, free, and_self, ↓reduceIte]
    by_cases unused : s.peers.lookup (number l.peer) = none
    · rw [promoted _ _ opened free unused, if_pos unused]
      change _ = some (Index.mk s.closed (byNumber l :: erase s.owners (number l.localId))
        (byPeer l :: erase s.peers (number l.peer)), true)
      rw [erase_absent _ _ free, erase_absent _ _ unused]
    · rw [unwind _ _ free unused, if_neg unused]
      rfl
  · simp only [openSession, insertLink, attempt, insertExact, VM.Registry.insert, pending, entry, if_neg available]
    rfl

def publishLink (s : Index) (l : Link) :=
  if l.session then openSession s l else insertLink s l

theorem publish_link (s : Index) (l : Link) : publishLink s l = insertLink s l := by
  simp only [publishLink, promotion_matches_insert, ite_self]

end SSH.Actors
