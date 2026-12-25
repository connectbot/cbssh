/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import RegistrySpec

namespace VM.Registry

theorem ownerValid (s : Index) (e : Entry) (h : valid s) (active : s.closed = false) :
    valid { s with owners := put s.owners e.number e.id } := by
  refine ⟨by simp [active], ?_⟩
  intro r l lookup
  obtain ⟨⟨id, old⟩, single⟩ := h.2 r l lookup
  refine ⟨?_, single⟩
  rw [updated]
  split
  · exact ⟨_, rfl⟩
  · exact ⟨_, old⟩

theorem bindValid (s : Index) (e : Entry) (r : Int) (h : valid s) (active : s.closed = false)
    (current : live s e) (free : ∀ n, s.peers.lookup n ≠ some e.number) :
    valid { s with peers := put s.peers r e.number } := by
  refine ⟨by simp [active], ?_⟩
  intro peer l found
  rw [updated] at found
  split at found
  next eq =>
    cases found
    refine ⟨⟨e.id, current⟩, ?_⟩
    intro other same
    rw [updated] at same
    split at same
    · exact Eq.trans ‹other = r› eq.symm
    · exact False.elim (free other same)
  next =>
    obtain ⟨owner, unique⟩ := h.2 peer l found
    refine ⟨owner, ?_⟩
    intro other same
    rw [updated] at same
    split at same
    · cases same
      exact False.elim (free peer found)
    · exact unique other same

theorem removeValid (s : Index) (e : Entry) (h : valid s) (ok : allowed s (.remove e)) :
    valid (advance s (.remove e) (remove s e)) := by
  obtain ⟨owned, bound⟩ := ok
  unfold live at owned
  have active : s.closed = false := by
    cases eq : s.closed with
    | false => rfl
    | true =>
      rw [(h.1 eq).1] at owned
      contradiction
  simp only [remove, if_pos owned]
  cases peer : e.peer with
  | none =>
    refine ⟨by simp [advance, finished, write, active], ?_⟩
    intro r l found
    change s.peers.lookup r = some l at found
    obtain ⟨⟨i, owner⟩, single⟩ := h.2 r l found
    refine ⟨⟨i, ?_⟩, single⟩
    have ne : l ≠ e.number := by
      intro eq
      subst l
      have impossible := (bound r).mp found
      rw [peer] at impossible
      contradiction
    change (erase s.owners e.number).lookup l = some i
    rw [erased, if_neg ne, owner]
  | some n =>
    simp only [if_pos ((bound n).mpr peer)]
    refine ⟨by simp [advance, finished, write, active], ?_⟩
    intro r l found
    change (erase s.peers n).lookup r = some l at found
    rw [erased] at found
    split at found
    · contradiction
    next ne =>
      obtain ⟨⟨i, owner⟩, single⟩ := h.2 r l found
      have diff : l ≠ e.number := by
        intro eq
        subst l
        exact ne (single n ((bound n).mpr peer)).symm
      constructor
      · refine ⟨i, ?_⟩
        change (erase s.owners e.number).lookup l = some i
        rw [erased, if_neg diff, owner]
      · intro x same
        change (erase s.peers n).lookup x = some l at same
        rw [erased] at same
        split at same
        · contradiction
        · exact single x same

theorem preserves (s : Index) (i : Input) (h : valid s) (ok : allowed s i) :
    valid (advance s i (spec s i)) := by
  cases i with
  | detach => simp [spec, detach, advance, returned, write, bit, valid]
  | owns => exact h
  | remove e => exact removeValid s e h ok
  | order xs =>
    obtain ⟨perm, equiv⟩ := ok
    constructor
    · intro closed
      obtain ⟨owners, peers⟩ := h.1 closed
      rw [owners] at perm
      exact ⟨List.perm_nil.mp perm, peers⟩
    · intro r l found
      obtain ⟨⟨id, owner⟩, single⟩ := h.2 r l found
      exact ⟨⟨id, (equiv l).trans owner⟩, single⟩
  | promote e f =>
    simp only [spec, promote]
    split
    next active => exact ownerValid s f h active.1
    · exact h
  | bind e r =>
    simp only [spec, bind]
    split
    next accepted =>
      obtain ⟨active, current, unbound, _⟩ := accepted
      refine bindValid s e r h active current ?_
      intro n eq
      have impossible := (ok current n).mp eq
      rw [unbound] at impossible
      contradiction
    · exact h
  | insert e =>
    simp only [spec, insert]
    split
    next accepted =>
      have first := ownerValid s e h accepted.1
      cases peer : e.peer with
      | none => exact first
      | some r =>
        simp only
        split
        · refine bindValid _ e r first accepted.1 ?_ ?_
          · change (put s.owners e.number e.id).lookup e.number = some e.id
            rw [updated, if_pos rfl]
          · intro n eq
            obtain ⟨⟨id, found⟩, _⟩ := h.2 n e.number eq
            rw [accepted.2] at found
            contradiction
        · exact h
    · exact h

end VM.Registry
