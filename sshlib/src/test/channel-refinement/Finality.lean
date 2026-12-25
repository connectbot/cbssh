/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  A request's private completion cannot be repeated, even if the caller
  cancelled, the channel closed, or the channel numbers were reassigned.
-/
import Obligations
import Implementation

namespace SSH

def OwnedOnce (s : Slots) (p : Bank (Option Phase)) :=
  ∀ ch id, s ch = some id → p id = some .admitted ∧ ∀ other, s other = some id → other = ch

def Released (id : Nat) (s : Slots) (p : Bank (Option Phase)) :=
  (∃ phase, p id = some phase ∧ phase ≠ .submitted ∧ phase ≠ .selected) ∧
  ∀ ch, s ch ≠ some id

theorem OwnedOnce.advance {s : Slots} {e : Env} {p : Bank (Option Phase)}
    (owned : OwnedOnce s (phases e.calls)) (change : phaseChange e p) : OwnedOnce s p := by
  intro ch id held
  have h := owned ch id held
  refine ⟨?_, h.2⟩
  rcases change id .admitted h.1 with eq | ⟨bad, _⟩ | ⟨bad, _⟩
  · exact eq
  · cases bad
  · cases bad

theorem OwnedOnce.clear {s : Slots} {p : Bank (Option Phase)} (owned : OwnedOnce s p)
    (ch : Nat) : OwnedOnce (put s ch none) p := by
  intro i id held
  simp [put] at held
  have h := owned i id held.2
  refine ⟨h.1, ?_⟩
  intro j same
  simp [put] at same
  exact h.2 j same.2

theorem OwnedOnce.unclaimed {s : Slots} {p : Bank (Option Phase)} (owned : OwnedOnce s p)
    {id : Nat} (ready : p id = some .selected) : ∀ ch, s ch ≠ some id := by
  intro ch held
  have bad := (owned ch id held).1
  rw [ready] at bad
  contradiction

theorem OwnedOnce.claim {s : Slots} {p : Bank (Option Phase)} (owned : OwnedOnce s p)
    (ch id : Nat) (fresh : ∀ i, s i ≠ some id) (phase : p id = some .admitted) :
    OwnedOnce (put s ch (some id)) p := by
  intro i k held
  by_cases eq : i = ch
  · subst i
    simp [put] at held
    subst k
    refine ⟨phase, ?_⟩
    intro j same
    by_cases sameCh : j = ch
    · exact sameCh
    · simp [put, sameCh, fresh j] at same
  · simp [put, eq] at held
    have h := owned i k held
    refine ⟨h.1, ?_⟩
    intro j same
    by_cases sameCh : j = ch
    · simp [put, sameCh] at same
      subst k
      exact False.elim (fresh i held)
    · exact h.2 j (by simpa [put, sameCh] using same)

variable {w : Abstract} {v : SlotSnapshot}

theorem SlotMove.valid (move : SlotMove w v) (owned : OwnedOnce (slots w.bank) (phases w.env.calls))
    (change : phaseChange w.env v.2.1) : OwnedOnce v.1 v.2.1 := by
  have keep := owned.advance change
  cases move with
  | idle | rejected => exact keep
  | clear ch | discharge ch => exact keep.clear ch
  | claim ch id _ ready after => exact keep.claim ch id (owned.unclaimed ready) after

theorem reachable_slots (events : Nat → Event) (i : Nat) :
    OwnedOnce (slots (stateAt events i).bank) (phases (stateAt events i).env.calls) := by
  induction i with
  | zero => intro ch id held; cases held
  | succ i ih =>
      exact (slot_boundary (stateAt events i) (events i)).valid ih
        (phases_step (stateAt events i) (events i))

theorem SlotMove.releases (move : SlotMove w v)
    (owned : OwnedOnce (slots w.bank) (phases w.env.calls))
    (change : phaseChange w.env v.2.1) (id : Nat) (out : Outcome) (mem : (id, out) ∈ v.2.2) :
    v.2.2 = [(id, out)] ∧ Released id v.1 v.2.1 := by
  have keep := owned.advance change
  cases move <;> simp at mem
  case discharge ch n _ _ pending =>
    rcases mem with ⟨rfl, rfl⟩
    have uniq := keep ch id pending
    refine ⟨rfl, ⟨.admitted, uniq.1, by decide, by decide⟩, ?_⟩
    intro j held
    simp [put] at held
    exact held.1 (uniq.2 j held.2)
  case rejected n c _ ready failed =>
    rcases mem with ⟨rfl, rfl⟩
    exact ⟨rfl, ⟨.failed c, failed, by simp, by simp⟩, owned.unclaimed ready⟩

theorem SlotMove.final (move : SlotMove w v) (change : phaseChange w.env v.2.1)
    (id : Nat) (done : Released id (slots w.bank) (phases w.env.calls)) :
    Released id v.1 v.2.1 ∧ ∀ out, (id, out) ∉ v.2.2 := by
  obtain ⟨⟨p, old, submitted, selected⟩, free⟩ := done
  have locked : phases w.env.calls id ≠ some .selected := by simp [old, selected]
  have same : v.2.1 id = some p := by
    rcases change id p old with eq | h | h
    · exact eq
    · exact False.elim (submitted h.1)
    · exact False.elim (selected h.1)
  refine ⟨⟨⟨p, same, submitted, selected⟩, ?_⟩, ?_⟩
  · intro ch
    cases move <;> simp [put, free]
    case claim target n _ ready _ _ =>
      have different : n ≠ id := fun eq => locked (eq ▸ ready)
      split <;> simp [different, free]
  · intro out
    cases move <;> simp
    case discharge ch n _ _ pending =>
      intro eq
      exact False.elim (free ch (eq ▸ pending))
    case rejected n _ _ ready _ =>
      intro eq
      exact False.elim (locked (eq ▸ ready))

/-- Each actual promise settlement is the only one at its tick and the last
    for that identity over the entire remaining execution. -/
theorem settlement_once (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, routedStep (actual i) (events i) = some (actual (i + 1), seen i))
    (i id : Nat) (out : Outcome) (settled : .settled id out ∈ seen i) :
    settlements (seen i) = [(id, out)] ∧
      ∀ j, i < j → ∀ other, .settled id other ∉ seen j := by
  have core := routed_execution events actual seen start runs
  have linked := infinite_refinement events actual seen start core
  have step (k : Nat) : SlotMove (stateAt events k) (slots (stateAt events (k + 1)).bank,
      phases (stateAt events (k + 1)).env.calls, settlements (seen k)) := by
    have h := slot_boundary (stateAt events k) (events k)
    rw [(linked k).2] at h
    exact h
  have release := (step i).releases (reachable_slots events i)
    (phases_step _ _) id out (List.mem_filterMap.mpr ⟨_, settled, rfl⟩)
  refine ⟨release.1, ?_⟩
  intro j lt other again
  have done : Released id (slots (stateAt events j).bank) (phases (stateAt events j).env.calls) := by
    change i + 1 ≤ j at lt
    clear again
    induction lt with
    | refl => exact release.2
    | @step k _ ih => exact ((step k).final (phases_step _ _) id ih).1
  exact ((step j).final (phases_step _ _) id done).2 other
    (List.mem_filterMap.mpr ⟨_, again, rfl⟩)

end SSH
