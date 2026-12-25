/-
  Copyright 2026 Kenny Root
  SPDX-License-Identifier: Apache-2.0

  Teardown can complete outstanding promises, publish exits and resume
  callers. It cannot create new channel traffic or consume another reply.
-/
import Histories

namespace SSH

def stopped (e : Env) : Prop :=
  e.disconnected.isSome = true ∧ e.writerFailure.isSome = true

def quiet (seen : List Observation) : Prop :=
  ∀ o ∈ seen, match o with
    | .queued _ | .writing _ | .settled _ (.returned _) => False
    | _ => True

theorem shutdown_stops (w : Abstract) (cause : Nat) (live : w.env.disconnected = none) :
    stopped (abstractStep w (.shutdown cause)).1.env := by
  cases failed : w.env.writerFailure <;>
    simp [abstractStep, schedule, referenceRun, stopped, live, Env.failWrites, failed]

theorem resumes_are_quiet (e : Env) (id : Nat) (halted : stopped e) :
    stopped (e.resume id).1 ∧ quiet (e.resume id).2 := by
  simp only [Env.resume, Env.finish]
  repeat' first | exact ⟨halted, by simp [quiet]⟩ | split

set_option maxHeartbeats 1000000

theorem no_traffic (w : Abstract) (ev : Event) (halted : stopped w.env) :
    stopped (abstractStep w ev).1.env ∧ quiet (abstractStep w ev).2 := by
  let tick := (referenceRun w.bank (schedule w.env ev)).2
  change stopped tick.1 ∧ quiet tick.2
  unfold tick
  cases ev <;>
    simp only [schedule, Env.dispatch, Env.writer, Env.receipt, Env.finish,
      Env.updateCall, Env.failWrites, Env.report, Env.close, Env.settle, abort,
      retire, pure, bind, Id.run, referenceRun, halted.1, halted.2,
      Bool.or_true, Bool.true_or, ↓reduceIte] <;>
    repeat' first
      | exact resumes_are_quiet _ _ halted
      | simp only [referenceRun]
      | split
      | exact ⟨halted, by simp [quiet]⟩

theorem shutdown_silent (events : Nat → Event) (actual : Nat → Concrete)
    (seen : Nat → List Observation) (start : actual 0 = image initial)
    (runs : ∀ i, concreteStep (actual i) (events i) = some (actual (i + 1), seen i))
    (i cause : Nat) (live : (actual i).env.disconnected = none)
    (stop : events i = .shutdown cause) :
    ∀ j, i < j → stopped (actual j).env ∧ quiet (seen j) := by
  have linked := infinite_refinement events actual seen start runs
  intro j later
  have halted : stopped (stateAt events j).env := by
    change i + 1 ≤ j at later
    induction later with
    | refl =>
        rw [(linked i).1] at live
        rw [stateAt, stop]
        exact shutdown_stops _ _ live
    | @step k _ ih => exact (no_traffic (stateAt events k) (events k) ih).1
  have silent := (no_traffic (stateAt events j) (events j) halted).2
  rw [(linked j).2] at silent
  rw [(linked j).1]
  exact ⟨halted, silent⟩

end SSH
