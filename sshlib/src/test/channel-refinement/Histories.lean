/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Trace refinement under the scheduling contract. The quantifiers range
  over all event choices. No maximum number of channels, invocations, reply
  values, ID reuses, cancellations, shutdown delays or schedule steps.
-/
import Protocol
import Composition

namespace SSH

-- Prove reflexivity directly from equality. Going through the ordering
-- instances for channel numbers introduces classical choice in Lean 4.26.
scoped instance : ReflBEq Nat := LawfulBEq.toReflBEq
scoped instance : ReflBEq Int := LawfulBEq.toReflBEq

structure World (α : Type) where
  bank : Bank α
  env : Env

abbrev Abstract := World Spec
abbrev Concrete := World Jvm.Fields

def initial : Abstract := ⟨fun _ => {}, {}⟩
def image (w : Abstract) : Concrete := ⟨imageBank w.bank, w.env⟩

def abstractStep (w : Abstract) (event : Event) : Abstract × List Observation :=
  let (bank, env, out) := referenceRun w.bank (schedule w.env event)
  (⟨bank, env⟩, out)

def concreteStep (w : Concrete) (event : Event) : Option (Concrete × List Observation) := do
  let (bank, env, out) ← implementationRun w.bank (schedule w.env event)
  return (⟨bank, env⟩, out)

theorem step_refines (w : Abstract) (event : Event) :
    concreteStep (image w) event =
      some (image (abstractStep w event).1, (abstractStep w event).2) := by
  simp only [concreteStep, image, composition, abstractStep, bind, Option.bind]
  rfl

/-- Keep tick boundaries, even when there were no visible effects. -/
def abstractRun (w : Abstract) : List Event → Abstract × List (List Observation)
  | [] => (w, [])
  | e :: es =>
      let (next, out) := abstractStep w e
      let (last, trace) := abstractRun next es
      (last, out :: trace)

def concreteRun (w : Concrete) : List Event → Option (Concrete × List (List Observation))
  | [] => some (w, [])
  | e :: es => do
      let (next, out) ← concreteStep w e
      let (last, trace) ← concreteRun next es
      return (last, out :: trace)

/-- Totality as well as agreement. No successful-run premise that could
    silently drop unsupported code or difficult schedules. -/
theorem finite_refinement (w : Abstract) (events : List Event) :
    concreteRun (image w) events =
      some (image (abstractRun w events).1, (abstractRun w events).2) := by
  induction events generalizing w with
  | nil => rfl
  | cons e es ih =>
      simp only [concreteRun, step_refines, bind, Option.bind, ih, abstractRun]
      rfl

def stateAt (events : Nat → Event) : Nat → Abstract
  | 0 => initial
  | i + 1 => (abstractStep (stateAt events i) (events i)).1

/-- Any infinite run is matched by *one* abstract execution with the same
    observations at every index, including an unfair, permanently stalled run. -/
theorem infinite_refinement (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i)) :
    ∀ i, actual i = image (stateAt events i) ∧
         abstractStep (stateAt events i) (events i) = (stateAt events (i + 1), seen i) := by
  have linked (i : Nat) : actual i = image (stateAt events i) := by
    induction i with
    | zero => exact start
    | succ i ih =>
        have h := runs i
        rw [ih, step_refines] at h
        exact (congrArg Prod.fst (Option.some.inj h)).symm
  intro i
  refine ⟨linked i, ?_⟩
  have h := runs i
  rw [linked i, step_refines] at h
  have same := congrArg Prod.snd (Option.some.inj h)
  exact Prod.ext rfl same

/-- For every infinite schedule a concrete execution exists. -/
theorem all_schedules (events : Nat → Event) :
    ∃ actual : Nat → Concrete, actual 0 = image initial ∧
      ∀ i, concreteStep (actual i) (events i) =
        some (actual (i + 1), (abstractStep (stateAt events i) (events i)).2) :=
  ⟨fun i => image (stateAt events i), rfl, fun i => step_refines (stateAt events i) (events i)⟩

end SSH
