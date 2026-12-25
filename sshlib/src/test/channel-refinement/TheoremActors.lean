/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Every finite prefix and every infinite sequence of actor opportunities.
  The projection onto channel events depends only on the inputs and the
  reference state. It cannot choose a history after seeing the JVM outputs.
-/
import ActorStep
import Theorem

namespace SSH.Actors

def start : Model := ⟨initial, ⟨⟨none, 0⟩, ⟨none, 0⟩, 0⟩⟩
theorem starts_well : well start := ⟨initial_consistent, by unfold VM.Keys.valid start; decide⟩

def modelAt (xs : Nat → Input) : Nat → Model
  | 0 => start
  | i + 1 => (reference (modelAt xs i) (xs i)).1

def events (xs : Nat → Input) (i : Nat) := normalized (modelAt xs i) (xs i)

theorem well_at (xs : Nat → Input) (i : Nat) : well (modelAt xs i) := by
  induction i with
  | zero => exact starts_well
  | succ i ih => exact progress _ ih _

/-- Including impossible, late or blocked opportunities. A stuck bytecode
    execution would invalidate this theorem, even on silent ticks. -/
theorem actors_total (xs : Nat → Input) :
    ∃ actual : Nat → Machine, actual 0 = encode start ∧
      ∀ i, run (actual i) (xs i) = some (actual (i + 1), (reference (modelAt xs i) (xs i)).2) :=
  ⟨fun i => encode (modelAt xs i), rfl, fun i => step_exact _ (well_at xs i) _⟩

theorem linked (xs : Nat → Input) (actual : Nat → Machine) (seen : Nat → Output)
    (first : actual 0 = encode start)
    (runs : ∀ i, run (actual i) (xs i) = some (actual (i + 1), seen i)) :
    ∀ i, actual i = encode (modelAt xs i) ∧ seen i = (reference (modelAt xs i) (xs i)).2 := by
  have exactRun (i : Nat) (h : actual i = encode (modelAt xs i)) :
      (actual (i + 1), seen i) = (encode (modelAt xs (i + 1)), (reference (modelAt xs i) (xs i)).2) := by
    apply Option.some.inj
    rw [← runs i, h, step_exact _ (well_at xs i)]
    rfl
  have state (i : Nat) : actual i = encode (modelAt xs i) := by
    induction i with
    | zero => exact first
    | succ i ih => exact congrArg Prod.fst (exactRun i ih)
  exact fun i => ⟨state i, congrArg Prod.snd (exactRun i (state i))⟩

theorem every_actor_execution (xs : Nat → Input) (actual : Nat → Machine) (seen : Nat → Output)
    (first : actual 0 = encode start)
    (runs : ∀ i, run (actual i) (xs i) = some (actual (i + 1), seen i)) :
    permittedHistory (events xs) (fun i => visible (seen i).1) ∧
      ∀ i, (seen i).2 = (referenceKeys (modelAt xs i).keys (xs i)).2 := by
  have same := linked xs actual seen first runs
  refine ⟨every_execution (events xs) (fun i => (actual i).world) (fun i => (seen i).1)
    (congrArg Machine.world first) ?_, fun i => congrArg Prod.snd (same i).2⟩
  intro i
  dsimp only
  rw [(same i).1, (same (i + 1)).1, (same i).2, routed_step _ _ (well_at xs i).1]
  exact step_refines _ _

def runList (s : Machine) : List Input → Option (Machine × List Output)
  | [] => some (s, [])
  | cmd :: xs => do
    let (next, out) ← run s cmd
    let (last, rest) ← runList next xs
    return (last, out :: rest)

def referenceList (m : Model) : List Input → Model × List Output
  | [] => (m, [])
  | cmd :: xs =>
    let (next, out) := reference m cmd
    let (last, rest) := referenceList next xs
    (last, out :: rest)

theorem finite_actor_execution (xs : List Input) :
    runList (encode start) xs =
      some (encode (referenceList start xs).1, (referenceList start xs).2) ∧
    (referenceList start xs).2.length = xs.length := by
  suffices same : ∀ m, well m →
      runList (encode m) xs = some (encode (referenceList m xs).1, (referenceList m xs).2) ∧
      (referenceList m xs).2.length = xs.length from same _ starts_well
  induction xs with
  | nil => exact fun _ _ => ⟨rfl, rfl⟩
  | cons cmd xs ih =>
    intro m ok
    obtain ⟨runs, len⟩ := ih _ (progress _ ok cmd)
    simp only [runList, referenceList, step_exact _ ok cmd, bind, Option.bind, runs, List.length_cons, len]
    exact ⟨rfl, trivial⟩

end SSH.Actors
