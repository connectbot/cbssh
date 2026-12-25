/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0
-/
import Public
import Implementation
import Starts
import Shutdown
import ChannelRules
import Completion

namespace SSH

/-- The public refinement claim. The only premises are the actual initial
    state and execution of the extracted code in the scheduling environment.
    No fairness, well-behaved peer, or bound on executions is required.
    See every_schedule for totality and finite_execution for finite prefixes. -/
theorem every_execution (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, routedStep (actual i) (events i) = some (actual (i + 1), seen i)) :
    permittedHistory events (fun i => visible (seen i)) := by
  have core := routed_execution events actual seen start runs
  have linked := infinite_refinement events actual seen start core
  have outputs (i : Nat) : (abstractStep (stateAt events i) (events i)).2 = seen i :=
    congrArg Prod.snd (linked i).2
  refine ⟨?_, public_history events actual seen start core⟩
  refine ⟨fun i => (stateAt events i).bank, fun i => (stateAt events i).env, rfl, rfl, ?_⟩
  exact fun i => ⟨rfl, rfl, congrArg visible (outputs i)⟩

/-- Preserve the tick of every input and observation, then stutter forever. -/
def padded (xs : List α) (rest : α) (i : Nat) := xs[i]?.getD rest

theorem prefix_matches (events : List Event) (w : Abstract) (states : Nat → Abstract)
    (out : Nat → List Observation) (start : states 0 = w)
    (steps : ∀ i, abstractStep (states i) (padded events .idle i) = (states (i + 1), out i)) :
    (abstractRun w events).2.length = events.length ∧
    ∀ i, padded (abstractRun w events).2 [] i = out i := by
  induction events generalizing w states out with
  | nil =>
      refine ⟨rfl, ?_⟩
      intro i
      exact congrArg Prod.snd (steps i)
  | cons ev rest ih =>
      have first := steps 0
      rw [start] at first
      change abstractStep w ev = (states 1, out 0) at first
      have tail := ih (abstractStep w ev).1 (fun i => states (i + 1)) (fun i => out (i + 1))
        (congrArg Prod.fst first.symm) (fun i => steps (i + 1))
      refine ⟨congrArg Nat.succ tail.1, ?_⟩
      intro i
      cases i with
      | zero => exact congrArg Prod.snd first
      | succ i => exact tail.2 i

/-- This includes prefixes ending inside a race, before shutdown or while
    receipts are outstanding. No completed-call or quiescence premise. -/
theorem finite_history (events : List Event) (after : Concrete) (out : List (List Observation))
    (runs : routedRun (image initial) events = some (after, out)) :
    out.length = events.length ∧
    permittedHistory (padded events .idle) (fun i => visible (padded out [] i)) := by
  rw [finite_execution] at runs
  have emitted : (abstractRun initial events).2 = out := congrArg Prod.snd (Option.some.inj runs)
  let schedule := padded events .idle
  obtain ⟨actual, start, steps⟩ := every_schedule schedule
  have core := routed_execution schedule actual _ start steps
  have link := infinite_refinement schedule actual _ start core
  have same := prefix_matches events initial (stateAt schedule) _ rfl (fun i => (link i).2)
  rw [emitted] at same
  refine ⟨same.1, ?_⟩
  rw [funext same.2]
  exact every_execution schedule actual _ start steps

end SSH
